/*
* Runs on IntelliJ require the following VM options (to run in Java 21):
* --add-opens=java.base/java.nio=ALL-UNNAMED --add-opens=java.base/sun.nio.ch=ALL-UNNAMED --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.util=ALL-UNNAMED --add-opens=java.base/java.lang.invoke=ALL-UNNAMED --add-opens=java.base/java.io=ALL-UNNAMED
*  */

package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.consumer.*;
import com.dynatrace.research.shufflebench.matcher.MatcherService;
import com.dynatrace.research.shufflebench.matcher.SimpleMatcherService;
import com.dynatrace.research.shufflebench.record.TimestampedRecord;
import io.smallrye.config.SmallRyeConfig;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.spark.api.java.function.FlatMapFunction;
import org.apache.spark.api.java.function.MapFunction;
import org.apache.spark.sql.execution.streaming.RealTimeTrigger;
import org.apache.spark.sql.execution.streaming.state.StateStoreConf;
import org.apache.spark.sql.streaming.*;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.spi.ConfigProviderResolver;
import scala.Tuple2;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Encoders;

import static org.apache.spark.sql.functions.lit;
import static org.apache.spark.sql.functions.pmod;
import static org.apache.spark.sql.functions.spark_partition_id;

public class SparkStructuredStreamingShuffle {

    private static final String APPLICATION_ID = "shufflebench-sparkStructuredStreaming";

    public static void main(String[] args) throws StreamingQueryException, TimeoutException {

        SparkSession spark = SparkSession.builder()
                //.master("local[1]")
                .appName(APPLICATION_ID)
                .config("spark.serializer", "org.apache.spark.serializer.KryoSerializer")
                .config("spark.kryo.registrator", CustomKryoRegistrator.class.getName())
                .config("spark.sql.streaming.stateStore.providerClass",
                        "org.apache.spark.sql.execution.streaming.state.RocksDBStateStoreProvider")
                .config("spark.serializer.objectStreamReset", 0)
                .config("spark.sql.streaming.metricsEnabled", "false")
                //.config("","false")

                .getOrCreate();
        //Config config = ConfigProviderResolver.instance().getConfig();
        // Try to load MicroProfile Config, but fall back to environment variables
        Config config = loadMicroProfileConfig();
        SmallRyeConfig smallRyeConfig = tryUnwrapSmallRye(config);

        final String kafkaBootstrapServers = getRequiredString(config, "kafka.bootstrap.servers");
        final String kafkaInputTopic = getRequiredString(config, "kafka.topic.input");
        final String kafkaOutputTopic = getRequiredString(config, "kafka.topic.output");
        // Optional intermediate (repartition) topic for the rtm-native-shuffle
        // variant. Defaults to "<input>-shuffle". Must exist with the same
        // partition count as the input topic (one long-running stateful task
        // per partition under RTM).
        final String kafkaShuffleTopic = getOptionalString(config, "kafka.topic.shuffle")
                .orElse(kafkaInputTopic + "-shuffle");
        // Intermediate topic bootstrap servers. Defaults to the main cluster.
        // KAFKA_SHUFFLE_BOOTSTRAP_SERVERS (→ kafka.shuffle.bootstrap.servers) can point
        // the intermediate topic elsewhere. The 4.1.1 study used a dedicated cluster;
        // the deployment points it at the main brokers, as
        // Kafka Streams' repartition and changelog topics.
        final String kafkaShuffleBootstrapServers = getOptionalString(config, "kafka.shuffle.bootstrap.servers")
                .orElse(kafkaBootstrapServers);
        final String sparkTriggerInterval = getRequiredString(config, "spark.trigger.realtime");
        // Trigger interval for micro-batch stages (transform-with-state and
        // rtm-filter-mb-aggregate stage 2). Kept separate from sparkTriggerInterval
        // so the RTM checkpoint cadence and the micro-batch batching floor can be
        // tuned independently: lowering this reduces MB latency without touching the
        // 2s fairness anchor shared with Flink / KStreams / RTM checkpoint cadence.
        // Defaults to sparkTriggerInterval so existing single-knob configs work unchanged.
        final String sparkMbTriggerInterval = getOptionalString(config, "spark.trigger.mb.interval")
                .orElse(sparkTriggerInterval);
        final String sparkTriggerMode = getOptionalString(config, "spark.trigger.mode").orElse("realtime");
        // Stateful operator strategy:
        //   "transform-with-state" (default) — uses Spark's own keyed stateful
        //       operator. NOT in OSS RTM allowlist; runs as micro-batch under
        //       Trigger.RealTime. Use for the micro-batch baseline runs.
        //   "rtm-native" — hand-rolled in-heap state inside mapPartitions.
        //       In OSS RTM allowlist; the engine actually runs RTM. State is
        //       lost on task restart (at-least-once + state loss on failure).
        //       NOTE: assumes upstream Kafka co-partitioning by match-key,
        //       which does NOT hold for the stock ShuffleBench load generator
        //       (null Kafka keys). Treat as optimistic upper bound only.
        //   "rtm-native-shuffle" — two-stage native pipeline that performs a
        //       Kafka-based repartition between matcher and stateful counter
        //       (analogous to Kafka Streams' repartition topic). Correct even
        //       when the upstream load generator does not key by id.
        //   "rtm-filter-mb-aggregate" — RTM matcher -> intermediate topic ->
        //       transformWithState in a micro-batch query (design (b)).
        //   "rtm-decoupled-tws" — the same split with the second query also in
        //       RTM: native shuffle + transformWithState, i.e. spark-rtm-tws cut
        //       into two queries at the intermediate topic.
        // Selectable from env via SPARK_STATEFUL_MODE.
        final String statefulMode = getOptionalString(config, "spark.stateful.mode")
                .orElse("transform-with-state")
                .toLowerCase(Locale.ROOT);
        Optional<Integer> maxOffsetsPerTrigger = getOptionalInt(config, "spark.max.offsets.per.trigger");
        Optional<Integer> minOffsetsPerTrigger = getOptionalInt(config, "spark.min.offsets.per.trigger");
        DataStreamReader kafkaReader = spark.readStream()
                .format("kafka")
                .option("kafka.bootstrap.servers", kafkaBootstrapServers)
                .option("subscribe", kafkaInputTopic)
                // earliest on every Spark source: Flink uses
                // OffsetsInitializer.earliest() and Kafka Streams defaults to earliest, so
                // all engines process records produced before they were ready. With
                // "latest", Spark skipped them and a slow start cost it less. Topics are
                // created per execution, and restarts resume from the checkpoint either way.
                .option("startingOffsets", "earliest")
                // failOnDataLoss=false: Spark resumes from committed offsets, but
                // the broker prunes `input` on its retention window. If this query
                // falls far enough behind, the next fetch requests an offset the
                // broker has already deleted and Spark ABORTS the query with
                // OffsetOutOfRangeException — turning a legitimate "did not sustain
                // the load" data point into a lost run and a crash-looping driver.
                // With false, Spark skips ahead to the earliest available offset and
                // keeps running. This ALIGNS the micro-batch baseline with Flink and
                // Kafka Streams, which already skip ahead via auto.offset.reset; it
                // is a fairness fix, not an advantage. Same setting the two-stage
                // rtm-native-shuffle readers use.
                // Consumer fetch settings: Kafka defaults, as for Flink and Kafka Streams
                // (evaluation/latency-cost/experiments/CONFIG.md, "Kafka clients"). The earlier
                // Spark-only fetch tuning (64 KiB min / 8 MiB max / 2 MiB per partition)
                // was removed.
                .option("failOnDataLoss", "false");

        // Optional consumer fetch sizes. Unset = Kafka defaults (the
        // stateful study); the stateless study sets the same values for all three systems
        // (KAFKA_CONSUMER_MAX_PARTITION_FETCH_BYTES, _FETCH_MAX_BYTES, _RECEIVE_BUFFER_BYTES).
        // Applied to this shared reader only (transform-with-state and filter modes).
        for (String key : new String[] {"max.partition.fetch.bytes", "fetch.max.bytes", "receive.buffer.bytes"}) {
            final Optional<String> value = getOptionalString(config, "kafka.consumer." + key);
            if (value.isPresent()) {
                kafkaReader = kafkaReader.option("kafka." + key, value.get());
                System.out.println("RTM_CHECK kafka consumer " + key + "=" + value.get() + " (explicit)");
            }
        }

        // maxOffsetsPerTrigger/minOffsetsPerTrigger are micro-batch-only rate
        // limiters: they compute a bounded offset range per micro-batch and are
        // silently ignored under Trigger.RealTime (Continuous) in OSS Spark.
        // Only apply them when NOT running in realtime mode (i.e. the micro-batch
        // baseline), so RTM runs are not misconfigured with dead options.
        if (!"realtime".equalsIgnoreCase(sparkTriggerMode)) {
            if (maxOffsetsPerTrigger.isPresent()) {
                kafkaReader = kafkaReader.option("maxOffsetsPerTrigger", maxOffsetsPerTrigger.get());
            }
            if (minOffsetsPerTrigger.isPresent()) {
                kafkaReader = kafkaReader.option("minOffsetsPerTrigger", minOffsetsPerTrigger.get());
            }
        }

        final Dataset<Row> kafkaStream = kafkaReader
                .load()
                .select("value", "timestamp");

        // Extract config values to local final variables (these ARE serializable)
        final Map<Double, Integer> selectivities =
                smallRyeConfig != null
                        ? smallRyeConfig.getOptionalValues("matcher.selectivities", Double.class, Integer.class).orElse(null)
                        : null;
        final double totalSelectivity = getRequiredDouble(config, "matcher.zipf.total.selectivity");
        final int numRules = getRequiredInt(config, "matcher.zipf.num.rules");
        final double s = getRequiredDouble(config, "matcher.zipf.s");
        final int outputRate = getRequiredInt(config, "consumer.output.rate");
        final int stateSizeBytes = getRequiredInt(config, "consumer.state.size.bytes");
        final boolean initCountRandom = getRequiredBoolean(config, "consumer.init.count.random");
        final long initCountSeed = getRequiredLong(config, "consumer.init.count.seed");

        Dataset<Tuple2<String, byte[]>> statefulAggregation;
        switch (statefulMode) {
            case "rtm-native-shuffle": {
                runNativeShufflePipeline(
                        spark, config, kafkaBootstrapServers, kafkaShuffleBootstrapServers, kafkaInputTopic,
                        kafkaShuffleTopic, kafkaOutputTopic, sparkTriggerMode,
                        sparkTriggerInterval, maxOffsetsPerTrigger, minOffsetsPerTrigger,
                        selectivities, totalSelectivity, numRules, s,
                        outputRate, stateSizeBytes, initCountRandom, initCountSeed);
                return; // self-contained: it starts both queries and awaits.
            }
            case "rtm-filter-mb-aggregate": {
                // Scenario 2: stage 1 is the RTM-legal filter/matcher,
                // identical to rtm-native-shuffle's stage 1. Stage 2 is
                // Spark's idiomatic transformWithState, run as its native
                // micro-batch (ProcessingTime) instead of RTM —
                // by design (design (a)); on 4.1.1 transformWithState was not RTM-allowlisted.
                // Both queries run in this one driver JVM, coupled via
                // kafkaShuffleTopic on the intermediate broker cluster
                // (kafkaShuffleBootstrapServers). The intermediate topic
                // isolates input-shuffle I/O from the main input/output
                // brokers, eliminating cross-topic page-cache interference.
                // This isolates the stage-2 implementation variable against
                // spark-mb-tws; see runFilterMicrobatchPipeline() for details.
                runFilterMicrobatchPipeline(
                        spark, kafkaBootstrapServers, kafkaShuffleBootstrapServers, kafkaInputTopic,
                        kafkaShuffleTopic, kafkaOutputTopic,
                        sparkTriggerInterval, sparkMbTriggerInterval, maxOffsetsPerTrigger, minOffsetsPerTrigger,
                        selectivities, totalSelectivity, numRules, s,
                        outputRate, stateSizeBytes, initCountRandom, initCountSeed,
                        false, null);
                return; // self-contained: it starts both queries and awaits.
            }
            case "rtm-decoupled-tws": {
                // Native stateful RTM split into two queries at the intermediate topic
                //. Stage 1 is rtm-filter-mb-aggregate's matcher;
                // stage 2 is spark-rtm-tws's stateful part (native shuffle Exchange +
                // transformWithState, checkpoint format v2) under Trigger.RealTime.
                // Differs from spark-rtm-tws only in the split (each query has its own
                // batch boundary) and the Kafka hop. Diagnostic arm: does decoupling the
                // stateful commit from the matcher recover the median?
                // Stage 1's async progress tracking defaults to OFF so that both queries
                // commit synchronously, as spark-rtm-tws does; Spark 4.3 would turn it on
                // for the stateless stage 1. SPARK_ASYNC_PROGRESS_TRACKING overrides it.
                final String stage1Apt = getOptionalString(config, "spark.async.progress.tracking")
                        .orElse("false");
                runFilterMicrobatchPipeline(
                        spark, kafkaBootstrapServers, kafkaShuffleBootstrapServers, kafkaInputTopic,
                        kafkaShuffleTopic, kafkaOutputTopic,
                        sparkTriggerInterval, sparkMbTriggerInterval, maxOffsetsPerTrigger, minOffsetsPerTrigger,
                        selectivities, totalSelectivity, numRules, s,
                        outputRate, stateSizeBytes, initCountRandom, initCountSeed,
                        true, stage1Apt);
                return; // self-contained: it starts both queries and awaits.
            }
            case "rtm-filter":
            case "filter": {
                // Stateless filter study: a record is
                // forwarded once iff it matches >= 1 rule. One MapPartitionsExec, no shuffle,
                // no state store. The same job runs as RTM (SPARK_TRIGGER_MODE=realtime) or
                // micro-batch (processing). It uses the shared reader and sink below, so its
                // Kafka client settings equal the stateful arms'; the filter
                // branch's own reader/sink (latest, enlarged fetches, 64 KiB batches, in-job
                // checkpoint wipe) were not ported. "rtm-filter" is an alias.
                final boolean realtime = "realtime".equalsIgnoreCase(sparkTriggerMode);
                System.out.println("RTM_CHECK stateful.mode=" + statefulMode
                        + " (stateless selective forward, MapPartitionsExec; "
                        + (realtime ? "Real-Time Mode" : "micro-batch") + ")");
                if (realtime) {
                    spark.conf().set("spark.sql.streaming.realTimeMode.allowlistCheck", "true");
                    System.out.println("RTM_CHECK spark.sql.streaming.realTimeMode.allowlistCheck=true "
                            + "(forced for the realtime filter)");
                }
                Dataset<TimestampedRecord> filterRecords = kafkaStream
                        .as(Encoders.tuple(Encoders.BINARY(), Encoders.TIMESTAMP()))
                        .map(
                                (MapFunction<Tuple2<byte[], Timestamp>, TimestampedRecord>) t ->
                                        new TimestampedRecord(t._2.getTime(), t._1),
                                Encoders.kryo(TimestampedRecord.class)
                        );
                statefulAggregation = filterRecords.mapPartitions(
                        new RtmFilterFunction(
                                selectivities, totalSelectivity, numRules, s,
                                stateSizeBytes, initCountRandom, initCountSeed),
                        Encoders.tuple(Encoders.STRING(), Encoders.BINARY())
                );
                break;
            }
            case "rtm-native": {
                System.out.println("RTM_CHECK stateful.mode=rtm-native (hand-rolled in-heap state, "
                        + "MapPartitionsExec — RTM-allowlisted)");
                // Force the engine's allowlist check on for this mode so any
                // future plan regression that re-introduces a shuffle/state op
                // crashes the pod loudly instead of silently degrading to
                // micro-batch. Must be set BEFORE the query starts.
                spark.conf().set("spark.sql.streaming.realTimeMode.allowlistCheck", "true");
                System.out.println("RTM_CHECK spark.sql.streaming.realTimeMode.allowlistCheck=true (forced for rtm-native)");

                // Surface the periodic-snapshot config on the driver too so
                // it's grep-able from `kubectl logs spark-master`. The actual
                // snapshotter is built per-task on executors via
                // RtmNativeStateSnapshotter.fromEnv(); we rebuild it here only
                // to print its resolved config (cheap; no I/O).
                RtmNativeStateSnapshotter previewSnapshotter = RtmNativeStateSnapshotter.fromEnv();
                System.out.println("RTM_CHECK rtm-native.snapshot.mode=" + previewSnapshotter.getMode()
                        + " intervalMs=" + previewSnapshotter.getIntervalMs()
                        + " dir=" + previewSnapshotter.getBaseDir());

                // Direct path: kafkaStream → TimestampedRecord → mapPartitions
                // (no groupByKey, no flatMap, no shuffle).
                Dataset<TimestampedRecord> records = kafkaStream
                        .as(Encoders.tuple(Encoders.BINARY(), Encoders.TIMESTAMP()))
                        .map(
                                (MapFunction<Tuple2<byte[], Timestamp>, TimestampedRecord>) t ->
                                        new TimestampedRecord(t._2.getTime(), t._1),
                                Encoders.kryo(TimestampedRecord.class)
                        );
                statefulAggregation = records.mapPartitions(
                        new RtmNativeMatcherCounterFunction(
                                selectivities, totalSelectivity, numRules, s,
                                outputRate, stateSizeBytes, initCountRandom, initCountSeed),
                        Encoders.tuple(Encoders.STRING(), Encoders.BINARY())
                );
                break;
            }
            case "transform-with-state":
            default: {
                // Same job for two arms; only the trigger differs:
                //   SPARK_TRIGGER_MODE=processing -> Spark micro-batch (spark-mb-tws)
                //   SPARK_TRIGGER_MODE=realtime   -> native stateful RTM (spark-rtm-tws).
                // Spark 4.3.0 allowlists TransformWithStateExec and the pipelined
                // ShuffleExchangeExec under Trigger.RealTime. Force the allowlist
                // check on in realtime mode so an unsupported plan fails at start
                // instead of degrading.
                System.out.println("RTM_CHECK stateful.mode=transform-with-state trigger.mode=" + sparkTriggerMode);
                if ("realtime".equalsIgnoreCase(sparkTriggerMode)) {
                    spark.conf().set("spark.sql.streaming.realTimeMode.allowlistCheck", "true");
                    System.out.println("RTM_CHECK spark.sql.streaming.realTimeMode.allowlistCheck=true "
                            + "(forced for transform-with-state under Trigger.RealTime)");
                }
                statefulAggregation = buildTransformWithStatePipeline(kafkaStream,
                        selectivities, totalSelectivity, numRules, s,
                        outputRate, stateSizeBytes, initCountRandom, initCountSeed);
                break;
            }
        }

        // Use sparkMbTriggerInterval for micro-batch so the batching floor is
        // tunable independently of the 2s RTM / Flink / KStreams fairness anchor.
        String effectiveTriggerInterval = "processing".equalsIgnoreCase(sparkTriggerMode)
                ? sparkMbTriggerInterval : sparkTriggerInterval;
        Trigger trigger = createTrigger(sparkTriggerMode, effectiveTriggerInterval);

        // ── RTM pre-flight (fail fast if we requested RTM but the session is not
        //    configured for it). We deliberately throw before .start() so the pod
        //    crash-loops with a clear cause instead of silently degrading to
        //    micro-batch ProcessingTime.
        assertRealTimeModeConsistent(spark, sparkTriggerMode, trigger);

        // Async progress tracking (filter study only). Spark 4.3 turns it on by default
        // for stateless Real-Time Mode queries (SPARK-58131), i.e. the realtime filter.
        // SPARK_ASYNC_PROGRESS_TRACKING=true|false sets it explicitly (the control run
        // uses false); unset keeps the engine default. Stateful queries do not support
        // it, so the option is never set for them.
        final Optional<String> asyncProgressTracking =
                getOptionalString(config, "spark.async.progress.tracking");
        final boolean filterMode = "filter".equals(statefulMode) || "rtm-filter".equals(statefulMode);
        DataStreamWriter<Row> writer = statefulAggregation
                .toDF("key", "value")
                .writeStream();
        if (filterMode && asyncProgressTracking.isPresent()) {
            writer = writer.option("asyncProgressTrackingEnabled", asyncProgressTracking.get());
            System.out.println("RTM_CHECK asyncProgressTrackingEnabled=" + asyncProgressTracking.get()
                    + " (explicit)");
        } else if (filterMode) {
            System.out.println("RTM_CHECK asyncProgressTrackingEnabled=<engine default>");
        }
        StreamingQuery query = writer
                .outputMode(OutputMode.Update())
                .format("kafka")
                .option("kafka.bootstrap.servers", kafkaBootstrapServers)
                .option("topic", kafkaOutputTopic)
                // PRODUCER TUNING: identical to the rtm-native-shuffle sinks. Without
                // these the path runs on Kafka defaults (acks=all, no compression,
                // 16 KiB batches, linger=0) while the RTM arms run acks=1 + lz4 +
                // 64 KiB + linger=5ms, which would make any micro-batch-vs-RTM result
                // attributable to producer configuration rather than to the execution
                // model. acks=all in particular waits for full-replica durability on
                // every write. The paper's cross-framework configuration table reports
                // a single producer setting applied to all systems under test, so this
                // arm must match it.
                .option("kafka.acks", "1")
                .option("kafka.batch.size", "204800")  // same on every SUT producer
                .option("kafka.linger.ms", "5")
                .option("kafka.compression.type", "lz4")
                .option("kafka.max.in.flight.requests.per.connection", "5")
                .option("checkpointLocation", "/tmp/spark/checkpoint")
                .trigger(trigger)
                .start();

        System.out.println("App build marker: " + System.getenv("IMAGE_BUILD_ID"));

        // ── Runtime RTM verifier: once the first StreamingQueryProgress is
        //    available, inspect its JSON for the trigger the *engine* used.
        //    If we asked for RTM but the engine fell back to ProcessingTime
        //    (e.g. because the allowlist rejected an op even with the check
        //    disabled), stop the query so the pod restarts with an obvious
        //    error in the logs instead of silently producing micro-batch
        //    numbers in a paper.
        if ("realtime".equalsIgnoreCase(sparkTriggerMode)) {
            startRealTimeModeVerifier(query);
        }

        query.awaitTermination();
    }

    /**
     * Two-stage RTM-native pipeline with a Kafka-based repartition between
     * matcher (stage 1) and stateful counter (stage 2). This is the correct
     * native variant when the upstream load generator does not co-partition
     * records by match-key (the stock ShuffleBench load generator sends
     * records with NULL Kafka keys, so Kafka uses sticky/round-robin
     * partitioning — see {@link RtmNativeMatcherFunction} for the rationale).
     *
     * Architecturally analogous to Kafka Streams' repartition topic: stage 1
     * republishes {@code (matchKey, [ts][record])} to an intermediate Kafka
     * topic, stage 2 consumes that topic with Kafka providing the keyed
     * partitioning, maintains task-local state, and emits results.
     *
     * Both queries must run together; this method starts them and blocks on
     * {@code spark.streams().awaitAnyTermination()} so a failure in either
     * query stops the application.
     */
    private static void runNativeShufflePipeline(
            SparkSession spark,
            Config config,
            String kafkaBootstrapServers,
            String kafkaShuffleBootstrapServers,
            String kafkaInputTopic,
            String kafkaShuffleTopic,
            String kafkaOutputTopic,
            String sparkTriggerMode,
            String sparkTriggerInterval,
            Optional<Integer> maxOffsetsPerTrigger,
            Optional<Integer> minOffsetsPerTrigger,
            Map<Double, Integer> selectivities,
            double totalSelectivity,
            int numRules,
            double s,
            int outputRate,
            int stateSizeBytes,
            boolean initCountRandom,
            long initCountSeed) throws StreamingQueryException, TimeoutException {

        // Build marker emitted FIRST so we can tell from logs whether the
        // currently running image actually contains this version of the code.
        // Bump RTM_NATIVE_SHUFFLE_BUILD whenever rtm-native-shuffle changes.
        System.out.println("RTM_CHECK rtm-native-shuffle.build=2026-11-23.spark43-apt-off-main-brokers");

        // Checkpoints are NOT wiped here: they are wiped only at pod creation by the
        // `wipe-checkpoint` init container, so a restarted driver container resumes from
        // its checkpoint. The matcher's checkpoint must stay at /tmp/spark/checkpoint for
        // the offset-committer sidecar (it translates offsets into the Kafka consumer-group
        // commit behind the Grafana lag metric); the counter's lives at
        // /tmp/spark/checkpoint-counter.

        System.out.println("RTM_CHECK stateful.mode=rtm-native-shuffle "
                + "(two-stage native pipeline; Kafka-based repartition between matcher and counter)");
        System.out.println("RTM_CHECK rtm-native-shuffle.intermediate.topic=" + kafkaShuffleTopic);

        // Force the engine's allowlist check on so any plan regression that
        // reintroduces a shuffle/state op crashes loudly. Must be set BEFORE
        // any streaming query starts.
        spark.conf().set("spark.sql.streaming.realTimeMode.allowlistCheck", "true");
        System.out.println("RTM_CHECK spark.sql.streaming.realTimeMode.allowlistCheck=true "
                + "(forced for rtm-native-shuffle)");

        // Driver-side log of the snapshot config (used only by stage 2 on executors).
        RtmNativeStateSnapshotter previewSnapshotter = RtmNativeStateSnapshotter.fromEnv();
        System.out.println("RTM_CHECK rtm-native-shuffle.snapshot.mode=" + previewSnapshotter.getMode()
                + " intervalMs=" + previewSnapshotter.getIntervalMs()
                + " dir=" + previewSnapshotter.getBaseDir());

        // Driver-side log of the RocksDB state config (resolved values match executor env).
        // "preview" runId is a placeholder — the real runId is set per-function instance.
        RtmNativeRocksDbConfig previewRocksDbCfg = RtmNativeRocksDbConfig.fromEnv("preview");
        final String nativeStateBackend = Optional.ofNullable(System.getenv("SPARK_RTM_NATIVE_STATE_BACKEND"))
                .orElse("heap").toLowerCase(Locale.ROOT);
        final boolean useSparkStateStore =
                RtmNativeStatefulCounterFunction.BACKEND_SPARK_STATESTORE.equals(nativeStateBackend);
        final String stateRoot = "/tmp/spark/checkpoint-counter/state";
        StateStoreConf sparkStoreConf = null;
        if (useSparkStateStore) {
            org.apache.spark.sql.internal.SQLConf sqlConf =
                    ((org.apache.spark.sql.classic.SparkSession) spark).sessionState().conf();
            sparkStoreConf = StateStoreConf.apply(sqlConf);
            String providerClass = sqlConf.stateStoreProviderClass();
            if (!providerClass.endsWith("RocksDBStateStoreProvider")) {
                throw new IllegalStateException("rtm-native-shuffle spark-statestore backend requires "
                        + "RocksDBStateStoreProvider but spark.sql.streaming.stateStore.providerClass="
                        + providerClass);
            }
            System.out.println("RTM_CHECK rtm-native-shuffle.state.backend=spark-statestore provider="
                    + providerClass
                    + " changelog=" + spark.conf().get(
                        "spark.sql.streaming.stateStore.rocksdb.changelogCheckpointing.enabled", "false")
                    + " minDeltasForSnapshot=" + spark.conf().get(
                        "spark.sql.streaming.stateStore.minDeltasForSnapshot", "<default>")
                    + " stateRoot=" + stateRoot);
        } else {
            System.out.println("RTM_CHECK rtm-native-shuffle.state.backend="
                    + (previewRocksDbCfg.enabled ? "rocksdb" : "heap"));
        }

        Trigger trigger = createTrigger(sparkTriggerMode, sparkTriggerInterval);
        assertRealTimeModeConsistent(spark, sparkTriggerMode, trigger);

        // Async progress tracking OFF on both queries. Spark 4.3
        // turns it on by default for every Real-Time Mode query whose plan has no
        // stateful operator (StreamingQueryManager.useAsyncProgressTracking), and both
        // stages qualify: Spark does not see the state store that stage 2 opens itself.
        //   - Stage 2 loads and commits its store by batch id, synchronously at the batch
        //     boundary, as Spark's stateful operators do; its offsets must be committed
        //     with the batch for the same reason Spark refuses async tracking for them.
        //   - Stage 1 off keeps the commit path equal to spark-rtm-tws (stateful RTM
        //     commits synchronously), so design (c) and native stateful RTM differ in the
        //     shuffle and the operator, not in the commit.
        // SPARK_ASYNC_PROGRESS_TRACKING overrides both, for a control run only.
        final String asyncProgressTracking =
                getOptionalString(config, "spark.async.progress.tracking").orElse("false");
        System.out.println("RTM_CHECK asyncProgressTrackingEnabled=" + asyncProgressTracking
                + " (rtm-native-shuffle, both queries)");

        // State store checkpoint format: the store below is opened by application code
        // with the driver session's StateStoreConf, i.e. format v1 unless set
        // explicitly. Real-Time Mode defaults v2 only inside each query's own session,
        // and v2 needs the checkpoint-id lineage that Spark keeps in its commit log,
        // which application code cannot write. Design (c) therefore runs v1; locality
        // wait 30 s keeps one writer per partition (see scenarios.yaml).
        System.out.println("RTM_CHECK rtm-native-shuffle.stateStore.checkpointFormatVersion="
                + spark.conf().get("spark.sql.streaming.stateStore.checkpointFormatVersion", "1"));

        // ── Stage 1: matcher (stateless mapPartitions) ─────────────────────
        // failOnDataLoss=false: under high producer rate + broker retention, the
        // log-start offset can advance past where Spark resumed/fetched. Without
        // this flag, the query aborts with OffsetOutOfRangeException, which then
        // tears down the SparkSession and cascades into the counter query as a
        // NullPointerException on SparkPlan.session(). This is the same default
        // Kafka Streams and Flink use implicitly for `latest`/`earliest` starts.
        //
        // Consumer settings: Kafka defaults, as on every other SUT consumer
        //.
        DataStreamReader stage1Reader = spark.readStream()
                .format("kafka")
                .option("kafka.bootstrap.servers", kafkaBootstrapServers)
                .option("subscribe", kafkaInputTopic)
                .option("startingOffsets", "earliest")
                .option("failOnDataLoss", "false");
        // Micro-batch-only rate limiters (see note in the main entry point):
        // ignored under Trigger.RealTime, so only apply when not in realtime mode.
        if (!"realtime".equalsIgnoreCase(sparkTriggerMode)) {
            if (maxOffsetsPerTrigger.isPresent()) {
                stage1Reader = stage1Reader.option("maxOffsetsPerTrigger", maxOffsetsPerTrigger.get());
            }
            if (minOffsetsPerTrigger.isPresent()) {
                stage1Reader = stage1Reader.option("minOffsetsPerTrigger", minOffsetsPerTrigger.get());
            }
        }
        final Dataset<Row> stage1KafkaStream = stage1Reader.load().select("value", "timestamp");

        Dataset<TimestampedRecord> stage1Records = stage1KafkaStream
                .as(Encoders.tuple(Encoders.BINARY(), Encoders.TIMESTAMP()))
                .map(
                        (MapFunction<Tuple2<byte[], Timestamp>, TimestampedRecord>) t ->
                                new TimestampedRecord(t._2.getTime(), t._1),
                        Encoders.kryo(TimestampedRecord.class)
                );

        Dataset<Tuple2<byte[], byte[]>> stage1Matched = stage1Records.mapPartitions(
                new RtmNativeMatcherFunction(selectivities, totalSelectivity, numRules, s),
                Encoders.tuple(Encoders.BINARY(), Encoders.BINARY())
        );

        // RTM requires Update output mode (Append is rejected by
        // STREAMING_REAL_TIME_MODE.OUTPUT_MODE_NOT_SUPPORTED). For a stateless
        // mapPartitions sink, Update is semantically equivalent to Append --
        // every output row is a new record, never an in-place key update.
        //
        // PRODUCER TUNING: defaults (acks=all, no batching) bottleneck the
        // matcher under high input rate -> matcher lags -> input retention
        // deletes records -> OffsetOutOfRangeException tears down the driver.
        // Tuning rationale (each option is the same pattern Kafka Streams uses
        // for its repartition producer):
        //   * acks=1            : leader-only ack; the repartition topic is a
        //                         transient hop, not a source of truth, so we
        //                         do not need full-replica durability here.
        //   * batch.size=204800 : 200 KiB batches, the same value on every SUT
        //                         producer (was 64 KiB).
        //   * linger.ms=5       : wait up to 5ms to fill a batch; latency cost
        //                         is bounded and trivial vs. the RTM trigger.
        //   * compression=lz4   : roughly 2x network reduction at sub-ms CPU
        //                         cost; matches Kafka Streams default.
        //   * max.in.flight=5   : default, but stated explicitly so we don't
        //                         regress to 1 if some other config flips it.
        StreamingQuery matcherQuery = stage1Matched
                .toDF("key", "value")
                .writeStream()
                .option("asyncProgressTrackingEnabled", asyncProgressTracking)
                .outputMode(OutputMode.Update())
                .format("kafka")
                .option("kafka.bootstrap.servers", kafkaShuffleBootstrapServers)
                .option("topic", kafkaShuffleTopic)
                .option("kafka.acks", "1")
                .option("kafka.batch.size", "204800")  // same on every SUT producer
                .option("kafka.linger.ms", "5")
                .option("kafka.compression.type", "lz4")
                .option("kafka.max.in.flight.requests.per.connection", "5")
                .option("checkpointLocation", "/tmp/spark/checkpoint")
                .queryName("rtm-native-shuffle-matcher")
                .trigger(trigger)
                .start();

        // ── Stage 2: stateful counter (stateful mapPartitions) ─────────────
        // failOnDataLoss=false: same rationale as stage 1. If `input-shuffle`
        // retention is short and the counter lags behind stage-1 producers,
        // we want to skip ahead rather than abort the entire driver.
        // Consumer settings (max.poll.records, fetch sizes): Kafka defaults, as on
        // every other SUT consumer. This stage used to raise
        // max.poll.records to 10000 and the fetch caps to 50 MiB / 16 MiB.
        DataStreamReader stage2Reader = spark.readStream()
                .format("kafka")
                .option("kafka.bootstrap.servers", kafkaShuffleBootstrapServers)
                .option("subscribe", kafkaShuffleTopic)
                .option("startingOffsets", "earliest")
                .option("failOnDataLoss", "false");
        final Dataset<Tuple2<byte[], byte[]>> stage2Keyed = stage2Reader.load()
                .select("key", "value")
                .as(Encoders.tuple(Encoders.BINARY(), Encoders.BINARY()));

        Dataset<Tuple2<String, byte[]>> stage2Counted = stage2Keyed.mapPartitions(
                useSparkStateStore
                        ? new RtmNativeStatefulCounterFunction(
                                outputRate, stateSizeBytes, initCountRandom, initCountSeed,
                                sparkStoreConf, stateRoot,
                                RtmNativeStatefulCounterFunction.BACKEND_SPARK_STATESTORE)
                        : new RtmNativeStatefulCounterFunction(
                                outputRate, stateSizeBytes, initCountRandom, initCountSeed),
                Encoders.tuple(Encoders.STRING(), Encoders.BINARY())
        );

        StreamingQuery counterQuery = stage2Counted
                .toDF("key", "value")
                .writeStream()
                .option("asyncProgressTrackingEnabled", asyncProgressTracking)
                .outputMode(OutputMode.Update())
                .format("kafka")
                .option("kafka.bootstrap.servers", kafkaBootstrapServers)
                .option("topic", kafkaOutputTopic)
                // PRODUCER TUNING: this is the sink that writes the FINAL `output`
                // topic, the one end-to-end latency is measured from. It previously
                // ran on Kafka defaults (acks=all, no compression) while stage 1's
                // repartition sink was tuned, so the two-stage path paid full-replica
                // durability on its user-visible output while the micro-batch and
                // filter arms did not. Matching the settings here keeps every arm's
                // write to `output` identical, so latency differences reflect the
                // execution model rather than producer configuration.
                .option("kafka.acks", "1")
                .option("kafka.batch.size", "204800")  // same on every SUT producer
                .option("kafka.linger.ms", "5")
                .option("kafka.compression.type", "lz4")
                .option("kafka.max.in.flight.requests.per.connection", "5")
                .option("checkpointLocation", "/tmp/spark/checkpoint-counter")
                .queryName("rtm-native-shuffle-counter")
                .trigger(trigger)
                .start();

        System.out.println("App build marker: " + System.getenv("IMAGE_BUILD_ID"));
        System.out.println("RTM_CHECK rtm-native-shuffle started queries: matcher="
                + matcherQuery.id() + " counter=" + counterQuery.id());

        if ("realtime".equalsIgnoreCase(sparkTriggerMode)) {
            startRealTimeModeVerifier(matcherQuery);
            startRealTimeModeVerifier(counterQuery);
        }

        // Block until either query terminates (success or failure).
        spark.streams().awaitAnyTermination();
    }

    /**
     * Scenario 2 (single-app variant): stage 1 (RTM filter/matcher) and
     * stage 2 (idiomatic Spark stateful aggregation) run as two independent
     * streaming queries in this one driver, exactly like
     * {@link #runNativeShufflePipeline}, but stage 2 uses
     * {@code transformWithState} under {@code Trigger.ProcessingTime} instead
     * of the hand-rolled in-heap counter under RTM.
     * <p>
     * Mixing trigger types across queries in one SparkSession is safe here
     * because {@code .trigger(...)} is a per-query property — Spark clones
     * the session per {@code StreamingQuery} at {@code .start()}, the same
     * per-query-conf-snapshot behavior {@link #runNativeShufflePipeline}
     * already relies on for {@code allowlistCheck}. No {@code spark.conf()}
     * toggling between the two {@code .start()} calls is needed: RTM-only
     * confs ({@code allowlistCheck}, {@code minBatchDuration}) are inert
     * under {@code Trigger.ProcessingTime}, so setting {@code allowlistCheck
     * = true} once before either query starts only constrains stage 1.
     */
    private static void runFilterMicrobatchPipeline(
            SparkSession spark,
            String kafkaBootstrapServers,
            String kafkaShuffleBootstrapServers,
            String kafkaInputTopic,
            String kafkaShuffleTopic,
            String kafkaOutputTopic,
            String sparkTriggerInterval,
            String sparkMbTriggerInterval,
            Optional<Integer> maxOffsetsPerTrigger,
            Optional<Integer> minOffsetsPerTrigger,
            Map<Double, Integer> selectivities,
            double totalSelectivity,
            int numRules,
            double s,
            int outputRate,
            int stateSizeBytes,
            boolean initCountRandom,
            long initCountSeed,
            boolean stage2Realtime,
            String stage1AsyncProgressTracking) throws StreamingQueryException, TimeoutException {

        // stage2Realtime=false: design (b), unchanged. stage2Realtime=true: rtm-decoupled-tws
        // (stage 2 under Trigger.RealTime, grouped without AppendColumns; stage 1's async
        // progress tracking set explicitly when stage1AsyncProgressTracking is not null).
        final String mode = stage2Realtime ? "rtm-decoupled-tws" : "rtm-filter-mb-aggregate";
        if (stage2Realtime) {
            System.out.println("RTM_CHECK rtm-decoupled-tws.build=2026-11-24.v1");
            System.out.println("RTM_CHECK stateful.mode=rtm-decoupled-tws "
                    + "(stage1=RTM matcher -> input-shuffle, stage2=transformWithState RTM -> output)");
        } else {
            System.out.println("RTM_CHECK rtm-filter-mb-aggregate.build=2026-09-08.smoke-test.v1");
            System.out.println("RTM_CHECK stateful.mode=rtm-filter-mb-aggregate "
                    + "(stage1=RTM filter -> input-shuffle, stage2=transformWithState micro-batch -> output)");
        }

        // Checkpoints are wiped only at pod creation by the `wipe-checkpoint` init container,
        // so container restarts recover.

        System.out.println("RTM_CHECK " + mode + ".intermediate.topic=" + kafkaShuffleTopic);

        // Sizes the stage-1 identity partition mapping below. Read from the
        // brokers rather than from a config value so there is a single source of
        // truth: Theodolite patches the Strimzi KafkaTopic manifests per run, and
        // a second copy of the partition count in app config could silently drift
        // from what the topics actually have. Logged because these two numbers
        // being equal is the evidence that the mapping is 1:1.
        final int shuffleTopicPartitions =
                describeTopicPartitionCount(kafkaShuffleBootstrapServers, kafkaShuffleTopic);
        final int inputTopicPartitions =
                describeTopicPartitionCount(kafkaBootstrapServers, kafkaInputTopic);
        System.out.println("RTM_CHECK rtm-filter-mb-aggregate.partitions.input=" + inputTopicPartitions
                + " intermediate=" + shuffleTopicPartitions);
        if (inputTopicPartitions != shuffleTopicPartitions) {
            System.out.println("RTM_CHECK WARNING rtm-filter-mb-aggregate.partition.mapping=NOT_1TO1"
                    + " (input=" + inputTopicPartitions
                    + " intermediate=" + shuffleTopicPartitions + "):"
                    + " stage-1 tasks fold onto intermediate partitions modulo "
                    + shuffleTopicPartitions + ", so per-partition volume will be uneven."
                    + " Keep num_partitions equal for both topics.");
        }

        // Constrains stage 1 only — see the class-level javadoc above for why
        // this is safe to set once, before either query starts.
        spark.conf().set("spark.sql.streaming.realTimeMode.allowlistCheck", "true");
        System.out.println("RTM_CHECK spark.sql.streaming.realTimeMode.allowlistCheck=true "
                + "(forced for rtm-filter-mb-aggregate stage 1)");

        Trigger stage1Trigger = createTrigger("realtime", sparkTriggerInterval);
        assertRealTimeModeConsistent(spark, "realtime", stage1Trigger);

        // ── Stage 1: RTM filter/matcher (stateless mapPartitions) ──────────
        // Identical to runNativeShufflePipeline's stage 1 — see that method's
        // comments for the failOnDataLoss/consumer-tuning/producer-tuning
        // rationale, all of which apply unchanged here.
        DataStreamReader stage1Reader = spark.readStream()
                .format("kafka")
                .option("kafka.bootstrap.servers", kafkaBootstrapServers)
                .option("subscribe", kafkaInputTopic)
                .option("startingOffsets", "earliest")
                .option("failOnDataLoss", "false");
        final Dataset<Row> stage1KafkaStream = stage1Reader.load().select("value", "timestamp");

        // Plan built in buildTwoQueryStage1 (shared with the RTM plan test).
        final Dataset<Row> stage1Out = buildTwoQueryStage1(stage1KafkaStream,
                selectivities, totalSelectivity, numRules, s, shuffleTopicPartitions);

        // Explicit identity partition mapping, NOT a producer partitioner:
        // stage-1 task i writes intermediate-topic partition i, so this hop
        // performs no repartitioning at all. Writing a `partition` column
        // bypasses the partitioner entirely — KafkaWriteTask forwards it into
        // new ProducerRecord(topic, partition, key, value).
        //
        // Stage 2's transformWithState always forces its own Spark Exchange (the
        // Kafka source reports unknown partitioning, so Catalyst cannot elide
        // it), and that Exchange is the only load-bearing shuffle. Key-hashing
        // here would therefore repartition by key twice: once on the wire, once
        // in the Exchange. Round-robin avoids the double key-routing but still
        // scatters each task's output across every partition, shrinking produce
        // batches by a factor of the partition count. Pass-through leaves all
        // key routing — and all key-skew cost — to Spark, exactly as in the
        // single-query spark-mb-tws baseline, without paying that batching
        // penalty. The key column is still written and is still read back by
        // stage 2; it just never decides placement.
        //
        // pmod is a range guard: task indices run 0..T-1 while valid partitions
        // run 0..N-1. T == N here because generate.py patches both topics to the
        // worker count, so pmod is an identity in the configured setup. If that
        // ever drifts so T > N, pmod folds the surplus tasks onto low partitions
        // instead of failing the run on a nonexistent partition.
        //
        // Do NOT copy this to runNativeShufflePipeline: there the Kafka key
        // partitioning IS the shuffle (no Exchange downstream).
        DataStreamWriter<Row> matcherWriter = stage1Out.writeStream();
        if (stage1AsyncProgressTracking != null) {
            matcherWriter = matcherWriter.option("asyncProgressTrackingEnabled", stage1AsyncProgressTracking);
            System.out.println("RTM_CHECK asyncProgressTrackingEnabled=" + stage1AsyncProgressTracking
                    + " (" + mode + " stage 1; stage 2 is stateful, always synchronous)");
        }
        StreamingQuery matcherQuery = matcherWriter
                .outputMode(OutputMode.Update())
                .format("kafka")
                .option("kafka.bootstrap.servers", kafkaShuffleBootstrapServers)
                .option("topic", kafkaShuffleTopic)
                .option("kafka.acks", "1")
                .option("kafka.batch.size", "204800")  // same on every SUT producer
                .option("kafka.linger.ms", "5")
                .option("kafka.compression.type", "lz4")
                .option("kafka.max.in.flight.requests.per.connection", "5")
                // Checkpoint MUST stay at exactly /tmp/spark/checkpoint — the
                // offset-committer sidecar polls this path to populate the
                // Grafana kafka_consumergroup_lag metric. See the identical
                // note in runNativeShufflePipeline.
                .option("checkpointLocation", "/tmp/spark/checkpoint")
                .queryName(mode + "-matcher")
                .trigger(stage1Trigger)
                .start();

        // ── Stage 2: idiomatic transformWithState, native micro-batch ─────
        // Reads the SAME intermediate topic stage 1 just wrote — the only
        // difference from the transform-with-state case (below) is the
        // source (kafkaShuffleTopic, already matched+keyed) instead of
        // kafkaInputTopic (raw, unmatched). No re-matching here: stage 1
        // already decided which records match and what their key is.
        DataStreamReader stage2Reader = spark.readStream()
                .format("kafka")
                .option("kafka.bootstrap.servers", kafkaShuffleBootstrapServers)
                .option("subscribe", kafkaShuffleTopic)
                .option("startingOffsets", "earliest")
                .option("failOnDataLoss", "false");
        // Unlike rtm-native-shuffle's stage 2 (also RealTime, so these are
        // dead options), stage 2 here is ProcessingTime — these rate
        // limiters are live and apply, same as the transform-with-state case.
        // rtm-decoupled-tws: stage 2 is RealTime, so they are not set.
        if (!stage2Realtime && maxOffsetsPerTrigger.isPresent()) {
            stage2Reader = stage2Reader.option("maxOffsetsPerTrigger", maxOffsetsPerTrigger.get());
        }
        if (!stage2Realtime && minOffsetsPerTrigger.isPresent()) {
            stage2Reader = stage2Reader.option("minOffsetsPerTrigger", minOffsetsPerTrigger.get());
        }

        Dataset<Tuple2<byte[], byte[]>> stage2Keyed = stage2Reader.load()
                .select("key", "value")
                .as(Encoders.tuple(Encoders.BINARY(), Encoders.BINARY()));

        // Plan built in buildTwoQueryStage2 (shared with the RTM plan test).
        final Dataset<Tuple2<String, byte[]>> stage2Aggregated = buildTwoQueryStage2(stage2Keyed,
                stage2Realtime, outputRate, stateSizeBytes, initCountRandom, initCountSeed);

        final String stage2Mode = stage2Realtime ? "realtime" : "processing";
        Trigger stage2Trigger = createTrigger(stage2Mode,
                stage2Realtime ? sparkTriggerInterval : sparkMbTriggerInterval);
        assertRealTimeModeConsistent(spark, stage2Mode, stage2Trigger);

        StreamingQuery aggregatorQuery = stage2Aggregated
                .toDF("key", "value")
                .writeStream()
                .outputMode(OutputMode.Update())
                .format("kafka")
                .option("kafka.bootstrap.servers", kafkaBootstrapServers)
                .option("topic", kafkaOutputTopic)
                // Same producer tuning as every other arm's output sink —
                // see the identical note in the transform-with-state case.
                .option("kafka.acks", "1")
                .option("kafka.batch.size", "204800")  // same on every SUT producer
                .option("kafka.linger.ms", "5")
                .option("kafka.compression.type", "lz4")
                .option("kafka.max.in.flight.requests.per.connection", "5")
                // The offset-committer-aggregator sidecar reads this path and commits
                // input-shuffle offsets under group shufflebench-spark (lagTrend_shuffle).
                .option("checkpointLocation", "/tmp/spark/checkpoint-aggregator")
                .queryName(mode + "-aggregator")
                .trigger(stage2Trigger)
                .start();

        System.out.println("App build marker: " + System.getenv("IMAGE_BUILD_ID"));
        System.out.println("RTM_CHECK " + mode + " started queries: matcher="
                + matcherQuery.id() + " aggregator=" + aggregatorQuery.id());

        // Stage 1 is always asserted at runtime to genuinely be RTM. In design (b)
        // stage 2 is deliberately micro-batch — startRealTimeModeVerifier would stop
        // it on the very signal (no realtime marker) we expect there.
        startRealTimeModeVerifier(matcherQuery);
        if (stage2Realtime) {
            startRealTimeModeVerifier(aggregatorQuery);
        }

        // Block until either query terminates (success or failure).
        spark.streams().awaitAnyTermination();
    }

    /**
     * Stage 1 of the two-query pipelines (design (b), rtm-decoupled-tws): Kafka
     * (value, timestamp) -> TimestampedRecord -> matcher -> (key, [ts][record],
     * partition). The partition column is the identity mapping described in
     * {@link #runFilterMicrobatchPipeline}. Package-private for the RTM plan test.
     */
    static Dataset<Row> buildTwoQueryStage1(
            Dataset<Row> valueAndTimestamp,
            Map<Double, Integer> selectivities, double totalSelectivity, int numRules, double s,
            int shuffleTopicPartitions) {
        Dataset<TimestampedRecord> records = valueAndTimestamp
                .as(Encoders.tuple(Encoders.BINARY(), Encoders.TIMESTAMP()))
                .map(
                        (MapFunction<Tuple2<byte[], Timestamp>, TimestampedRecord>) t ->
                                new TimestampedRecord(t._2.getTime(), t._1),
                        Encoders.kryo(TimestampedRecord.class)
                );
        Dataset<Tuple2<byte[], byte[]>> matched = records.mapPartitions(
                new RtmNativeMatcherFunction(selectivities, totalSelectivity, numRules, s),
                Encoders.tuple(Encoders.BINARY(), Encoders.BINARY())
        );
        return matched
                .toDF("key", "value")
                .withColumn("partition", pmod(spark_partition_id(), lit(shuffleTopicPartitions)));
    }

    /**
     * Stage 2 of the two-query pipelines: intermediate-topic (key, [ts][record]) ->
     * (matchKey, TimestampedRecord with the ORIGINAL input timestamp) ->
     * transformWithState(StatefulMatcherProcessor), the processor spark-rtm-tws uses.
     * <ul>
     *   <li>realtime=true (rtm-decoupled-tws): groups on the existing key column, as
     *       {@link #buildTransformWithStatePipeline} does; a typed groupByKey(lambda)
     *       plans AppendColumns, which is not on the 4.3.0 RTM allowlist. Spark adds
     *       its pipelined shuffle Exchange in front of transformWithState (the Kafka
     *       source reports unknown partitioning), so Spark does the keying.</li>
     *   <li>realtime=false (design (b), micro-batch): unchanged typed groupByKey.</li>
     * </ul>
     * Package-private for the RTM plan test.
     */
    static Dataset<Tuple2<String, byte[]>> buildTwoQueryStage2(
            Dataset<Tuple2<byte[], byte[]>> keyed, boolean realtime,
            int outputRate, int stateSizeBytes, boolean initCountRandom, long initCountSeed) {
        Dataset<Tuple2<String, TimestampedRecord>> decoded = keyed.map(
                (MapFunction<Tuple2<byte[], byte[]>, Tuple2<String, TimestampedRecord>>) kv -> {
                    String matchKey = new String(kv._1, StandardCharsets.UTF_8);
                    long ts = RtmNativeMatcherFunction.decodeTimestamp(kv._2);
                    byte[] data = RtmNativeMatcherFunction.decodeData(kv._2);
                    return new Tuple2<>(matchKey, new TimestampedRecord(ts, data));
                },
                Encoders.tuple(Encoders.STRING(), Encoders.kryo(TimestampedRecord.class))
        );
        if (realtime) {
            return decoded
                    .groupBy(org.apache.spark.sql.functions.col("_1"))
                    .as(Encoders.STRING(),
                            Encoders.tuple(Encoders.STRING(), Encoders.kryo(TimestampedRecord.class)))
                    .transformWithState(
                            new StatefulMatcherProcessor(
                                    outputRate, stateSizeBytes, initCountRandom, initCountSeed),
                            TimeMode.None(),
                            OutputMode.Update(),
                            Encoders.tuple(Encoders.STRING(), Encoders.BINARY())
                    );
        }
        return decoded
                .groupByKey(
                        (MapFunction<Tuple2<String, TimestampedRecord>, String>) value -> value._1,
                        Encoders.STRING()
                )
                .transformWithState(
                        new StatefulMatcherProcessor(
                                outputRate, stateSizeBytes, initCountRandom, initCountSeed),
                        TimeMode.None(),
                        OutputMode.Update(),
                        Encoders.tuple(Encoders.STRING(), Encoders.BINARY())
                );
    }

    /**
     * Reads a topic's live partition count from the brokers. Used to size the
     * stage-1 identity partition mapping in {@link #runFilterMicrobatchPipeline}.
     *
     * <p>Fails the run rather than falling back to a default: an unknown
     * partition count means the pass-through mapping cannot be sized, and
     * silently degrading to a different partitioning strategy mid-sweep would
     * invalidate the methodology the arm is measuring.
     */
    private static int describeTopicPartitionCount(String bootstrapServers, String topic) {
        Properties props = new Properties();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 30_000);

        // Strimzi's topic operator is eventually consistent, so the topic can
        // still be missing when the driver starts. Retry rather than fail on the
        // first miss: a spurious startup failure would burn a whole
        // multi-repetition Theodolite slot.
        final int attempts = 10;
        Exception lastFailure = null;
        try (AdminClient admin = AdminClient.create(props)) {
            for (int attempt = 1; attempt <= attempts; attempt++) {
                try {
                    TopicDescription description = admin.describeTopics(List.of(topic))
                            .allTopicNames()
                            .get(30, TimeUnit.SECONDS)
                            .get(topic);
                    if (description != null) {
                        return description.partitions().size();
                    }
                    lastFailure = new IllegalStateException("broker returned no description");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(
                            "interrupted while describing topic " + topic, e);
                } catch (Exception e) {
                    lastFailure = e;
                }
                System.out.println("RTM_CHECK waiting for " + topic + " metadata (attempt "
                        + attempt + "/" + attempts + "): " + lastFailure);
                if (attempt < attempts) {
                    try {
                        TimeUnit.SECONDS.sleep(10);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(
                                "interrupted while waiting for topic " + topic, e);
                    }
                }
            }
        }
        throw new IllegalStateException(
                "could not read the partition count of topic " + topic + " via "
                        + bootstrapServers + " after " + attempts + " attempts; refusing to"
                        + " start because the stage-1 pass-through partition mapping cannot"
                        + " be sized", lastFailure);
    }

    /**
     * Verifies the SparkSession is configured for RTM when the user requested
     * the "realtime" trigger mode. Prints unambiguous marker lines that are
     * trivial to grep for in kubectl logs:
     *
     *   RTM_CHECK trigger.class=org.apache.spark.sql.execution.streaming.RealTimeTrigger
     *   RTM_CHECK spark.sql.streaming.realTimeMode.enabled=true
     *   RTM_CHECK_OK preflight passed
     *
     * Throws if anything is inconsistent.
     */
    private static void assertRealTimeModeConsistent(SparkSession spark,
                                                     String sparkTriggerMode,
                                                     Trigger trigger) {
        String triggerClass = trigger.getClass().getName();
        String rtmEnabled;
        try {
            rtmEnabled = spark.conf().get("spark.sql.streaming.realTimeMode.enabled");
        } catch (Throwable t) {
            rtmEnabled = "<unset>";
        }
        String minBatchDuration;
        try {
            minBatchDuration = spark.conf().get("spark.sql.streaming.realTimeMode.minBatchDuration");
        } catch (Throwable t) {
            minBatchDuration = "<unset>";
        }
        System.out.println("RTM_CHECK trigger.mode=" + sparkTriggerMode);
        System.out.println("RTM_CHECK trigger.class=" + triggerClass);
        System.out.println("RTM_CHECK spark.sql.streaming.realTimeMode.enabled=" + rtmEnabled);
        System.out.println("RTM_CHECK spark.sql.streaming.realTimeMode.minBatchDuration=" + minBatchDuration);

        if (!"realtime".equalsIgnoreCase(sparkTriggerMode)) {
            // User explicitly asked for processing/continuous — nothing to check.
            System.out.println("RTM_CHECK_SKIP non-realtime trigger requested");
            return;
        }
        if (!(trigger instanceof RealTimeTrigger)) {
            throw new IllegalStateException("RTM_CHECK_FAIL: SPARK_TRIGGER_MODE=realtime but "
                    + "Trigger is not RealTimeTrigger (got " + triggerClass + "). "
                    + "Refusing to run — this would silently fall back to micro-batch.");
        }
        if (!"true".equalsIgnoreCase(rtmEnabled)) {
            throw new IllegalStateException("RTM_CHECK_FAIL: SPARK_TRIGGER_MODE=realtime but "
                    + "spark.sql.streaming.realTimeMode.enabled=" + rtmEnabled + ". "
                    + "Set --conf spark.sql.streaming.realTimeMode.enabled=true on spark-submit, "
                    + "otherwise Trigger.RealTime is rejected and the engine downgrades to "
                    + "ProcessingTime micro-batches.");
        }
        System.out.println("RTM_CHECK_OK preflight passed");
    }

    /**
     * Background thread that polls the running StreamingQuery for its first
     * progress event and verifies the engine actually ran the batch in RTM.
     * The {@link org.apache.spark.sql.streaming.StreamingQueryProgress#json()}
     * blob carries the trigger record the engine used; anything other than
     * "RealTimeTrigger" / "type":"RealTime" means a silent downgrade happened.
     */
    private static void startRealTimeModeVerifier(StreamingQuery query) {
        Thread t = new Thread(() -> {
            long deadlineMs = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(3);
            try {
                while (System.currentTimeMillis() < deadlineMs && query.isActive()) {
                    StreamingQueryProgress p = query.lastProgress();
                    if (p != null) {
                        String json = p.json();
                        boolean hasTriggerField = json != null && json.contains("\"trigger\"");
                        boolean hasRealtimeMarker = json != null
                                && json.toLowerCase(Locale.ROOT).contains("realtime");
                        System.out.println("RTM_CHECK runtime.progress.trigger.snippet="
                                + extractTriggerSnippet(json));
                        if (hasTriggerField && !hasRealtimeMarker) {
                            System.err.println("RTM_CHECK_FAIL runtime: progress JSON contains a trigger field "
                                    + "but it is not RealTime. Stopping query to surface silent downgrade.");
                            try { query.stop(); } catch (Throwable ignored) {}
                        } else if (!hasTriggerField) {
                            // OSS Spark progress JSON (4.1.1 and 4.3.0) has no trigger field. With
                            // allowlistCheck=true, structural RTM validation is enforced by
                            // the engine; we therefore log and continue.
                            System.out.println("RTM_CHECK_WARN runtime: progress JSON has no trigger field "
                                    + "(expected in OSS Spark). Relying on "
                                    + "spark.sql.streaming.realTimeMode.allowlistCheck=true for enforcement.");
                            System.out.println("RTM_CHECK_OK runtime progress observed");
                        } else {
                            System.out.println("RTM_CHECK_OK runtime confirmed engine ran in Real-Time Mode");
                        }
                        return;
                    }
                    Thread.sleep(1000);
                }
                if (query.isActive()) {
                    System.err.println("RTM_CHECK_WARN no StreamingQueryProgress observed within 3 minutes; "
                            + "cannot confirm runtime trigger type.");
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Throwable th) {
                System.err.println("RTM_CHECK_WARN verifier thread error: " + th);
            }
        }, "rtm-verifier");
        t.setDaemon(true);
        t.start();
    }

    private static String extractTriggerSnippet(String json) {
        if (json == null) return "<null>";
        int idx = json.indexOf("\"trigger\"");
        if (idx < 0) return "<no-trigger-field>";
        int end = Math.min(json.length(), idx + 160);
        return json.substring(idx, end).replace('\n', ' ');
    }

    /**
     * Serializable FlatMap function for matching records.
     * Uses transient field for MatcherService to avoid serialization issues.
     */
    /**
     * The transform-with-state job (spark-mb-tws and spark-rtm-tws): matcher flatMap,
     * groupByKey, then transformWithState with {@link StatefulMatcherProcessor}.
     * {@code input} has columns {@code value} (binary) and {@code timestamp}, as read
     * from Kafka. Package-private so the RTM smoke test runs exactly this plan.
     *
     * Under Trigger.RealTime on 4.3.0, groupByKey plans to a pipelined streaming
     * shuffle and handleInputRows receives one row per call; the processor handles
     * both granularities. (flatMapGroupsWithState is not on the RTM allowlist.)
     */
    static Dataset<Tuple2<String, byte[]>> buildTransformWithStatePipeline(
            Dataset<Row> input,
            Map<Double, Integer> selectivities, double totalSelectivity, int numRules, double s,
            int outputRate, int stateSizeBytes, boolean initCountRandom, long initCountSeed) {
        Dataset<Tuple2<String, TimestampedRecord>> streamingWithKeys = input
                .as(Encoders.tuple(Encoders.BINARY(), Encoders.TIMESTAMP()))
                .map(
                        (MapFunction<Tuple2<byte[], Timestamp>, TimestampedRecord>) timestampedArray ->
                                new TimestampedRecord(timestampedArray._2.getTime(), timestampedArray._1),
                        Encoders.kryo(TimestampedRecord.class)
                )
                .flatMap(
                        new MatcherFlatMapFunction(selectivities, totalSelectivity, numRules, s),
                        Encoders.tuple(Encoders.STRING(), Encoders.kryo(TimestampedRecord.class))
                );
        // Group on the key column the matcher already emits (_1) rather than with a
        // typed groupByKey(lambda): after the flatMap, the optimizer turns the lambda's
        // AppendColumns into AppendColumnsWithObjectExec, which is NOT on the 4.3.0 RTM
        // allowlist (the query fails at start). Grouping by the existing column plans
        // no AppendColumns at all. Same keys, same processor, both triggers.
        return streamingWithKeys
                .groupBy(org.apache.spark.sql.functions.col("_1"))
                .as(Encoders.STRING(),
                        Encoders.tuple(Encoders.STRING(), Encoders.kryo(TimestampedRecord.class)))
                .transformWithState(
                        new StatefulMatcherProcessor(
                                outputRate, stateSizeBytes,
                                initCountRandom, initCountSeed),
                        TimeMode.None(),
                        OutputMode.Update(),
                        Encoders.tuple(Encoders.STRING(), Encoders.BINARY())
                );
    }

    private static class MatcherFlatMapFunction
            implements FlatMapFunction<TimestampedRecord, Tuple2<String, TimestampedRecord>>, Serializable {

        private static final long serialVersionUID = 1L;

        private final Map<Double, Integer> selectivities;
        private final double totalSelectivity;
        private final int numRules;
        private final double s;
        private final long seed = 0x2e3fac4f58fc98b4L;

        // Transient - will be initialized on each executor
        private transient MatcherService<TimestampedRecord> matcherService;

        public MatcherFlatMapFunction(Map<Double, Integer> selectivities,
                                      double totalSelectivity,
                                      int numRules,
                                      double s) {
            this.selectivities = selectivities;
            this.totalSelectivity = totalSelectivity;
            this.numRules = numRules;
            this.s = s;
        }

        /**
         * Lazy initialization of MatcherService on executor.
         * This avoids serializing the service itself.
         */
        private MatcherService<TimestampedRecord> getMatcherService() {
            if (matcherService == null) {
                if (selectivities != null) {
                    matcherService = SimpleMatcherService.createFromFrequencyMap(
                            selectivities,
                            seed
                    );
                } else {
                    matcherService = SimpleMatcherService.createFromZipf(
                            numRules,
                            totalSelectivity,
                            s,
                            seed
                    );
                }
            }
            return matcherService;
        }

        @Override
        public Iterator<Tuple2<String, TimestampedRecord>> call(TimestampedRecord record) throws Exception {
            List<Tuple2<String, TimestampedRecord>> tuples = new ArrayList<>();
            Collection<Map.Entry<String, TimestampedRecord>> entries = getMatcherService().match(record);

            for (Map.Entry<String, TimestampedRecord> entry : entries) {
                tuples.add(new Tuple2<>(entry.getKey(), entry.getValue()));
            }

            return tuples.iterator();
        }
    }

    /**
     * Note: the previous {@code StatefulUpdateFunction} (FlatMapGroupsWithState
     * implementation) was removed when we ported the stateful stage to
     * {@link StatefulMatcherProcessor} / {@code transformWithState}. RTM does
     * not allow {@code flatMapGroupsWithState}; see the comment at the call
     * site in {@link #main(String[])}.
     */

    private static Config loadMicroProfileConfig() {
        boolean useMpConfig = Boolean.parseBoolean(System.getenv("USE_MICROPROFILE_CONFIG"));
        if (!useMpConfig) {
            System.out.println("USE_MICROPROFILE_CONFIG not set; using environment variables.");
            return null;
        }
        try {
            return ConfigProviderResolver.instance().getConfig();
        } catch (Throwable t) {
            System.out.println("MicroProfile Config not available, falling back to environment variables.");
            return null;
        }
    }

    private static SmallRyeConfig tryUnwrapSmallRye(Config config) {
        if (config == null) {
            return null;
        }
        try {
            return config.unwrap(SmallRyeConfig.class);
        } catch (Throwable t) {
            System.out.println("SmallRyeConfig not available; continuing without it.");
            return null;
        }
    }

    private static String getRequiredString(Config config, String key) {
        if (config != null) {
            return config.getValue(key, String.class);
        }
        return getRequiredEnv(key);
    }

    private static int getRequiredInt(Config config, String key) {
        if (config != null) {
            return config.getValue(key, Integer.class);
        }
        return Integer.parseInt(getRequiredEnv(key));
    }

    private static long getRequiredLong(Config config, String key) {
        if (config != null) {
            return config.getValue(key, Long.class);
        }
        return Long.parseLong(getRequiredEnv(key));
    }

    private static double getRequiredDouble(Config config, String key) {
        if (config != null) {
            return config.getValue(key, Double.class);
        }
        return Double.parseDouble(getRequiredEnv(key));
    }

    private static boolean getRequiredBoolean(Config config, String key) {
        if (config != null) {
            return config.getValue(key, Boolean.class);
        }
        return Boolean.parseBoolean(getRequiredEnv(key));
    }

    private static Optional<Integer> getOptionalInt(Config config, String key) {
        if (config != null) {
            return config.getOptionalValue(key, Integer.class);
        }
        String val = System.getenv(toEnvKey(key));
        return (val == null || val.isBlank()) ? Optional.empty() : Optional.of(Integer.parseInt(val));
    }

    private static Optional<String> getOptionalString(Config config, String key) {
        if (config != null) {
            return config.getOptionalValue(key, String.class);
        }
        String val = System.getenv(toEnvKey(key));
        return (val == null || val.isBlank()) ? Optional.empty() : Optional.of(val);
    }

    /**
     * Create a Spark streaming trigger based on the configured mode.
     * Supported modes: "realtime" (default), "processing", "continuous".
     */
    private static Trigger createTrigger(String mode, String interval) {
        switch (mode.toLowerCase(Locale.ROOT)) {
            case "processing":
                System.out.println("Using ProcessingTime trigger with interval: " + interval);
                return Trigger.ProcessingTime(interval);
            case "continuous":
                System.out.println("Using Continuous trigger with interval: " + interval);
                return Trigger.Continuous(interval);
            case "realtime":
            default:
                System.out.println("Using RealTime trigger with interval: " + interval);
                return Trigger.RealTime(interval);
        }
    }

    private static String getRequiredEnv(String key) {
        String envKey = toEnvKey(key);
        String val = System.getenv(envKey);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("Missing config: " + key + " (env " + envKey + ")");
        }
        return val;
    }

    private static String toEnvKey(String key) {
        return key.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_');
    }
}
