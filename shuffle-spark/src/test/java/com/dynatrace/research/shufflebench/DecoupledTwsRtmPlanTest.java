package com.dynatrace.research.shufflebench;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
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
 * Plan test for rtm-decoupled-tws: both queries' production
 * plans ({@link SparkStructuredStreamingShuffle#buildTwoQueryStage1},
 * {@link SparkStructuredStreamingShuffle#buildTwoQueryStage2} with realtime=true)
 * start under Trigger.RealTime with the 4.3.0 allowlist check on, and emit records
 * while their first (30 s) batch is still open, i.e. genuine RTM. Kafka is replaced
 * by Spark's in-memory low-latency source; everything after the source is the
 * production plan.
 */
class DecoupledTwsRtmPlanTest {

    private static final int PARTITIONS = 2;
    private static final int RECORDS_PER_PARTITION = 2_000;
    private static final int KEYS = 10;

    static final ConcurrentLinkedQueue<String> OUTPUT = new ConcurrentLinkedQueue<>();

    private static SparkSession spark;

    @BeforeAll
    static void startSpark() {
        spark = SparkSession.builder()
                .master("local[6]")
                .appName("decoupled-tws-rtm-plan")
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

    @Test
    void stage1MatcherRunsAsGenuineRtm() throws Exception {
        Encoder<Tuple2<byte[], Timestamp>> enc = Encoders.tuple(Encoders.BINARY(), Encoders.TIMESTAMP());
        LowLatencyMemoryStream<Tuple2<byte[], Timestamp>> source =
                LowLatencyMemoryStream$.MODULE$.apply(spark, PARTITIONS, enc);
        Dataset<Row> out = SparkStructuredStreamingShuffle.buildTwoQueryStage1(
                source.toDF().toDF("value", "timestamp"),
                null, 1.0, 100, 0.0,   // Zipf rules, most records match
                PARTITIONS);
        StreamingQuery q = start(out, "stage1");
        try {
            Random rnd = new Random(42);
            for (int p = 0; p < PARTITIONS; p++) {
                List<Tuple2<byte[], Timestamp>> part = new ArrayList<>();
                for (int i = 0; i < RECORDS_PER_PARTITION; i++) {
                    byte[] data = new byte[1024];
                    rnd.nextBytes(data);
                    part.add(new Tuple2<>(data, new Timestamp(1_000_000L + i)));
                }
                source.addData(p, CollectionConverters.asScala(part));
            }
            int n = awaitStableOutput(q, 25, 2_000);
            assertThat(q.exception().isEmpty()).as("stage 1 failed: %s", q.exception()).isTrue();
            assertThat(n).as("stage 1 emitted records within the open 30 s batch").isPositive();
            assertThat(q.lastProgress()).as("output before the first batch completed").isNull();
            System.out.println("PLANTEST stage1.output=" + n);
        } finally {
            q.stop();
        }
    }

    @Test
    void stage2TransformWithStateRunsAsGenuineRtm() throws Exception {
        Encoder<Tuple2<byte[], byte[]>> enc = Encoders.tuple(Encoders.BINARY(), Encoders.BINARY());
        LowLatencyMemoryStream<Tuple2<byte[], byte[]>> source =
                LowLatencyMemoryStream$.MODULE$.apply(spark, PARTITIONS, enc);
        // As in production: the Kafka source's (key, value) columns, typed as a tuple.
        Dataset<Tuple2<byte[], byte[]>> keyed = source.toDF().toDF("key", "value").as(enc);
        Dataset<Tuple2<String, byte[]>> out = SparkStructuredStreamingShuffle.buildTwoQueryStage2(
                keyed, true,
                1,        // output on every update
                64,       // state size (bytes)
                false, 0L);
        StreamingQuery q = start(out.toDF("key", "value"), "stage2");
        try {
            Random rnd = new Random(7);
            for (int p = 0; p < PARTITIONS; p++) {
                List<Tuple2<byte[], byte[]>> part = new ArrayList<>();
                for (int i = 0; i < RECORDS_PER_PARTITION; i++) {
                    byte[] data = new byte[256];
                    rnd.nextBytes(data);
                    byte[] key = ("rule-" + (i % KEYS)).getBytes(StandardCharsets.UTF_8);
                    part.add(new Tuple2<>(key, RtmNativeMatcherFunction.encodeValue(2_000_000L + i, data)));
                }
                source.addData(p, CollectionConverters.asScala(part));
            }
            int n = awaitStableOutput(q, 25, 2_000);
            assertThat(q.exception().isEmpty()).as("stage 2 failed: %s", q.exception()).isTrue();
            assertThat(q.lastProgress()).as("output before the first batch completed").isNull();
            System.out.println("PLANTEST stage2.output=" + n + " input=" + (PARTITIONS * RECORDS_PER_PARTITION));
            assertThat(n).as("one output per update (output rate 1)")
                    .isEqualTo(PARTITIONS * RECORDS_PER_PARTITION);
        } finally {
            q.stop();
        }
    }

    private static StreamingQuery start(Dataset<Row> result, String name) throws Exception {
        return result.writeStream()
                .outputMode("update")
                .option("checkpointLocation", Files.createTempDirectory("decoupled-" + name).toString())
                .foreach(new CollectingWriter())
                .trigger(Trigger.RealTime("30 seconds"))
                .start();
    }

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

    static final class CollectingWriter extends ForeachWriter<Row> {
        private static final long serialVersionUID = 1L;

        @Override
        public boolean open(long partitionId, long epochId) {
            return true;
        }

        @Override
        public void process(Row row) {
            OUTPUT.add(String.valueOf(row.get(0)));
        }

        @Override
        public void close(Throwable errorOrNull) {
        }
    }
}
