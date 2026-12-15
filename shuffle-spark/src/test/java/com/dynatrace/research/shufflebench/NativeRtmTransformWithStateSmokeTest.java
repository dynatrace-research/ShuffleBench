package com.dynatrace.research.shufflebench;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Encoder;
import org.apache.spark.sql.Encoders;
import org.apache.spark.sql.ForeachWriter;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.execution.streaming.runtime.MemoryStream;
import org.apache.spark.sql.execution.streaming.runtime.MemoryStream$;
import org.apache.spark.sql.execution.streaming.sources.LowLatencyMemoryStream;
import org.apache.spark.sql.execution.streaming.sources.LowLatencyMemoryStream$;
import org.apache.spark.sql.streaming.StreamingQuery;
import org.apache.spark.sql.streaming.Trigger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import scala.Tuple2;
import scala.jdk.javaapi.CollectionConverters;

/**
 * Smoke test for the Spark 4.3.0 port of the transform-with-state job
 * ({@link SparkStructuredStreamingShuffle#buildTransformWithStatePipeline}), the
 * code behind both spark-mb-tws (micro-batch) and spark-rtm-tws (native RTM).
 *
 * <ul>
 *   <li>Under Trigger.RealTime with the allowlist check on, the query starts and
 *       emits records while its first (30 s) batch is still open: genuine RTM,
 *       not a micro-batch fallback.</li>
 *   <li>The same seeded input under Trigger.ProcessingTime emits the same number
 *       of records: both arms do the same work; only the trigger differs.</li>
 * </ul>
 *
 * Kafka is replaced by Spark's in-memory sources; everything after the source is
 * the production plan.
 */
class NativeRtmTransformWithStateSmokeTest {

    private static final int PARTITIONS = 2;
    private static final int RECORDS_PER_PARTITION = 2_000;

    /** Executors run in this JVM (local mode), so a static queue collects the sink output. */
    static final ConcurrentLinkedQueue<String> OUTPUT = new ConcurrentLinkedQueue<>();

    private static final Encoder<Tuple2<byte[], Timestamp>> INPUT_ENCODER =
            Encoders.tuple(Encoders.BINARY(), Encoders.TIMESTAMP());

    private static SparkSession spark;

    @BeforeAll
    static void startSpark() {
        spark = SparkSession.builder()
                // RTM runs the source tasks and the shuffle-partition tasks concurrently.
                .master("local[6]")
                .appName("native-rtm-tws-smoke")
                .config("spark.serializer", "org.apache.spark.serializer.KryoSerializer")
                .config("spark.kryo.registrator", CustomKryoRegistrator.class.getName())
                .config("spark.sql.streaming.stateStore.providerClass",
                        "org.apache.spark.sql.execution.streaming.state.RocksDBStateStoreProvider")
                .config("spark.sql.shuffle.partitions", String.valueOf(PARTITIONS))
                .config("spark.sql.streaming.realTimeMode.minBatchDuration", "1000")
                .config("spark.sql.streaming.realTimeMode.allowlistCheck", "true")
                .config("spark.ui.enabled", "false")
                .getOrCreate();
    }

    @AfterAll
    static void stopSpark() {
        if (spark != null) {
            spark.stop();
        }
    }

    @BeforeEach
    void clearOutput() {
        OUTPUT.clear();
    }

    /** Same records for both tests (fixed seed), split into PARTITIONS lists. */
    private static List<List<Tuple2<byte[], Timestamp>>> inputData() {
        Random rnd = new Random(42);
        List<List<Tuple2<byte[], Timestamp>>> parts = new ArrayList<>();
        for (int p = 0; p < PARTITIONS; p++) {
            List<Tuple2<byte[], Timestamp>> part = new ArrayList<>();
            for (int i = 0; i < RECORDS_PER_PARTITION; i++) {
                byte[] data = new byte[1024];
                rnd.nextBytes(data);
                part.add(new Tuple2<>(data, new Timestamp(1_000_000L + i)));
            }
            parts.add(part);
        }
        return parts;
    }

    private static Dataset<Tuple2<String, byte[]>> pipeline(Dataset<Row> input) {
        return SparkStructuredStreamingShuffle.buildTransformWithStatePipeline(
                input,
                null,      // no explicit selectivity map: Zipf rules, as in the paper runs
                1.0,       // total selectivity: most records match a rule, so output is non-empty
                100, 0.0,  // rules, Zipf s
                1,         // consumer output rate: emit on every update
                64,        // state size (bytes)
                false, 0L);
    }

    private static StreamingQuery start(Dataset<Tuple2<String, byte[]>> result, Trigger trigger)
            throws Exception {
        return result.toDF("key", "value")
                .writeStream()
                .outputMode("update")
                .option("checkpointLocation", Files.createTempDirectory("tws-ckpt").toString())
                .foreach(new CollectingWriter())
                .trigger(trigger)
                .start();
    }

    /** Waits until OUTPUT has stopped growing for {@code quietMs}, or the deadline passes. */
    private static int awaitStableOutput(StreamingQuery q, long timeoutS, long quietMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutS);
        int last = -1;
        long lastChange = System.nanoTime();
        while (System.nanoTime() < deadline && q.isActive()) {
            int now = OUTPUT.size();
            if (now != last) {
                last = now;
                lastChange = System.nanoTime();
            } else if (now > 0 && System.nanoTime() - lastChange > TimeUnit.MILLISECONDS.toNanos(quietMs)) {
                break;
            }
            Thread.sleep(100);
        }
        return OUTPUT.size();
    }

    /**
     * The job converts each input row to a TimestampedRecord in a separate map before
     * the matcher's flatMap. Both use Encoders.kryo(TimestampedRecord), so Catalyst's
     * EliminateSerialization should remove the serialize/deserialize pair between them;
     * otherwise every input record would pay an extra Kryo round trip that Flink and
     * Kafka Streams (chained operators) do not.
     */
    @Test
    void noSerializationBetweenTimestampMapAndMatcher() {
        // Same pipeline on a batch input: a streaming plan cannot be optimized outside
        // writeStream.start(), and the optimizer rules involved are the same.
        Dataset<Row> batch = spark.createDataset(inputData().get(0), INPUT_ENCODER)
                .toDF("value", "timestamp");
        String plan = pipeline(batch).queryExecution().optimizedPlan().toString();
        System.out.println("OPTIMIZED PLAN\n" + plan);
        int mapElements = plan.indexOf("MapElements");
        int mapPartitions = plan.indexOf("MapPartitions");
        // The optimized plan prints the outermost operator first: MapPartitions (the
        // matcher) above MapElements (the timestamp map). Nothing between them may be
        // a SerializeFromObject / DeserializeToObject.
        org.junit.jupiter.api.Assertions.assertTrue(mapElements > 0 && mapPartitions > 0
                && mapPartitions < mapElements, "unexpected plan shape");
        String between = plan.substring(mapPartitions, mapElements);
        org.junit.jupiter.api.Assertions.assertFalse(
                between.contains("SerializeFromObject") || between.contains("DeserializeToObject"),
                "extra (de)serialization between map and flatMap:\n" + between);
    }

    @Test
    void realTimeTriggerRunsAsGenuineRtmAndMatchesMicroBatchOutput() throws Exception {
        List<List<Tuple2<byte[], Timestamp>>> data = inputData();

        // ── Real-Time Mode ────────────────────────────────────────────────
        LowLatencyMemoryStream<Tuple2<byte[], Timestamp>> rtmSource =
                LowLatencyMemoryStream$.MODULE$.apply(spark, PARTITIONS, INPUT_ENCODER);
        // A long batch (30 s): output observed before the first progress report was
        // produced mid-batch, which only happens in Real-Time Mode.
        StreamingQuery rtm = start(pipeline(rtmSource.toDF().toDF("value", "timestamp")),
                Trigger.RealTime("30 seconds"));
        int rtmCount;
        try {
            for (int p = 0; p < PARTITIONS; p++) {
                rtmSource.addData(p, CollectionConverters.asScala(data.get(p)));
            }
            rtmCount = awaitStableOutput(rtm, 25, 2_000);
            assertThat(rtm.exception().isEmpty()).as("RTM query failed: %s", rtm.exception()).isTrue();
            assertThat(rtmCount).as("RTM emitted records within the open 30 s batch").isPositive();
            assertThat(rtm.lastProgress())
                    .as("RTM output arrived before the first batch completed")
                    .isNull();
        } finally {
            rtm.stop();
        }

        // ── Micro-batch, same input ───────────────────────────────────────
        OUTPUT.clear();
        MemoryStream<Tuple2<byte[], Timestamp>> mbSource =
                MemoryStream$.MODULE$.apply(spark, PARTITIONS, INPUT_ENCODER);
        StreamingQuery mb = start(pipeline(mbSource.toDF().toDF("value", "timestamp")),
                Trigger.ProcessingTime("200 milliseconds"));
        try {
            List<Tuple2<byte[], Timestamp>> all = new ArrayList<>();
            data.forEach(all::addAll);
            mbSource.addData(CollectionConverters.asScala(all));
            mb.processAllAvailable();
            assertThat(mb.exception().isEmpty()).as("micro-batch query failed: %s", mb.exception()).isTrue();
            System.out.println("SMOKE rtm.output=" + rtmCount + " microbatch.output=" + OUTPUT.size()
                    + " input=" + (PARTITIONS * RECORDS_PER_PARTITION));
            assertThat(OUTPUT.size())
                    .as("micro-batch and RTM emit the same number of records for the same input")
                    .isEqualTo(rtmCount);
        } finally {
            mb.stop();
        }
    }

    static final class CollectingWriter extends ForeachWriter<Row> {
        private static final long serialVersionUID = 1L;

        @Override
        public boolean open(long partitionId, long epochId) {
            return true;
        }

        @Override
        public void process(Row row) {
            OUTPUT.add(row.getString(0));
        }

        @Override
        public void close(Throwable errorOrNull) {
        }
    }
}
