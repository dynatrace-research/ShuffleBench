package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.consumer.*;
import com.dynatrace.research.shufflebench.matcher.MatcherService;
import com.dynatrace.research.shufflebench.matcher.SerializableMatcherService;
import com.dynatrace.research.shufflebench.matcher.SimpleMatcherService;
import com.dynatrace.research.shufflebench.record.*;
import com.dynatrace.research.shufflebench.record.Record;
import io.smallrye.config.SmallRyeConfig;
import org.apache.flink.api.common.eventtime.WatermarkStrategy;
import org.apache.flink.api.common.typeinfo.TypeHint;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.tuple.Tuple2;
import org.apache.flink.connector.base.DeliveryGuarantee;
import org.apache.flink.connector.kafka.sink.KafkaRecordSerializationSchema;
import org.apache.flink.connector.kafka.sink.KafkaSink;
import org.apache.flink.connector.kafka.sink.KafkaSinkBuilder;
import org.apache.flink.connector.kafka.source.KafkaSource;
import org.apache.flink.connector.kafka.source.KafkaSourceBuilder;
import org.apache.flink.connector.kafka.source.enumerator.initializer.OffsetsInitializer;
import org.apache.flink.connector.kafka.source.reader.deserializer.KafkaRecordDeserializationSchema;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Optional;

/**
 * Flink implementation of the ShuffleBench stream-processing pipeline.
 */
public class FlinkShuffle {

  private static final Logger LOGGER = LoggerFactory.getLogger(FlinkShuffle.class);

  private static final String APPLICATION_ID = "shufflebench-flink";

  private final StreamExecutionEnvironment env;

  /**
   * Creates and configures the Flink job from the benchmark configuration.
   */
  public FlinkShuffle() {
    final Config config = ConfigProvider.getConfig();

    final String kafkaBootstrapServers = config.getValue("kafka.bootstrap.servers", String.class);
    final String kafkaInputTopic = config.getValue("kafka.topic.input", String.class);
    final String kafkaOutputTopic = config.getValue("kafka.topic.output", String.class);

    // "stateful" (default): matcher -> keyBy -> aggregate. "filter": the stateless
    // study's selective forward (no keyBy, no keyed state; one chained stage).
    // Set with PROCESSING_MODE. Source and sink settings are the same in both modes.
    final String processingMode =
        config.getOptionalValue("processing.mode", String.class).orElse("stateful");

    final int parallelism = config.getValue("flink.parallelism", Integer.class);
    final boolean autoCommit = config.getValue("flink.kafka.enable.auto.commit", Boolean.class);
    final Optional<String> deliveryGuarantee = config.getOptionalValue("flink.delivery.guarantee", String.class);
    final boolean checkpointingEnabled = config.getValue("flink.checkpointing.enable", Boolean.class);
    final int checkpointingIntervalMs = config.getValue("flink.checkpointing.interval.ms", Integer.class);

    final SmallRyeConfig smallRyeConfig = config.unwrap(SmallRyeConfig.class);
    final Map<Double, Integer> selectivities =
        smallRyeConfig.getOptionalValues("matcher.selectivities", Double.class, Integer.class).orElse(null);
    final double totalSelectivity = config.getValue("matcher.zipf.total.selectivity", Double.class);
    final int numRules = config.getValue("matcher.zipf.num.rules", Integer.class);
    final double s = config.getValue("matcher.zipf.s", Double.class);
    final MatcherService<TimestampedRecord> matcherService = new SerializableMatcherService<>(
        () -> {
          if (selectivities != null) {
            return SimpleMatcherService.createFromFrequencyMap(selectivities, 0x2e3fac4f58fc98b4L);
          } else {
            return SimpleMatcherService.createFromZipf(
                numRules,
                totalSelectivity,
                s,
                0x2e3fac4f58fc98b4L);
          }
        });
    final int outputRate = config.getValue("consumer.output.rate", Integer.class);
    final int stateSizeBytes = config.getValue("consumer.state.size.bytes", Integer.class);
    final boolean initCountRandom = config.getValue("consumer.init.count.random", Boolean.class);
    final long initCountSeed = config.getValue("consumer.init.count.seed", Long.class);

    final StatefulConsumer consumer = new SerializableStatefulConsumer(
            () -> new AdvancedStateConsumer("counter", outputRate, stateSizeBytes, initCountRandom, initCountSeed));

    this.env = StreamExecutionEnvironment.getExecutionEnvironment();
    // Optional network buffer timeout (flush-timeout sensitivity). Unset =
    // Flink's default (execution.buffer-timeout, 100 ms), as in every paper run.
    final Optional<Long> bufferTimeoutMs = config.getOptionalValue("flink.buffer.timeout.ms", Long.class);
    if (bufferTimeoutMs.isPresent()) {
      this.env.setBufferTimeout(bufferTimeoutMs.get());
      LOGGER.info("Network buffer timeout = {} ms (explicit)", bufferTimeoutMs.get());
    } else {
      LOGGER.info("Network buffer timeout = Flink default");
    }

//    this.env.getConfig().registerTypeWithKryoSerializer(Record.class, new RecordKyroSerializer());
//    this.env.getConfig().registerTypeWithKryoSerializer(TimestampedRecord.class, new  TimestampedRecordKyroSerializer());
//    this.env.getConfig().registerTypeWithKryoSerializer(State.class, new StateKyroSerializer());
//    //this.env.getConfig().addDefaultKryoSerializer(Record.class, new RecordKyroSerializer());
//    this.env.getConfig().getRegisteredTypesWithKryoSerializers().forEach(
//            (type, serializer) -> LOGGER.info("Registered Kryo serializer for type '{}'.", type)
//    );
//    //this.env.getConfig().disableGenericTypes();
//    this.env.getConfig().disableAutoTypeRegistration();
//    this.env.getConfig().enableForceKryo();
//    this.env.getConfig().enableObjectReuse();

    // Flink 2.x removed several legacy ExecutionConfig Kryo registration APIs.
    // Keep object reuse enabled; revisit serializer tuning via Flink 2.x serialization config.
    this.env.getConfig().enableObjectReuse();

    this.env.setParallelism(parallelism);
    if (checkpointingEnabled) {
      // Checkpointing mode. Unset = EXACTLY_ONCE (Flink's default):
      // state consistent with the input offsets after a failure.
      // AT_LEAST_ONCE: barriers are not aligned, so state may count a replayed record twice,
      // the guarantee Kafka Streams gives by default. Unaligned checkpoints apply only to
      // EXACTLY_ONCE and are switched off explicitly in that mode.
      final String mode = config.getOptionalValue("flink.checkpointing.mode", String.class)
          .orElse("EXACTLY_ONCE").trim().toUpperCase();
      if ("AT_LEAST_ONCE".equals(mode)) {
        this.env.enableCheckpointing(checkpointingIntervalMs,
            org.apache.flink.core.execution.CheckpointingMode.AT_LEAST_ONCE);
        this.env.getCheckpointConfig().enableUnalignedCheckpoints(false);
      } else if ("EXACTLY_ONCE".equals(mode)) {
        this.env.enableCheckpointing(checkpointingIntervalMs);
      } else {
        throw new IllegalArgumentException("flink.checkpointing.mode must be EXACTLY_ONCE or AT_LEAST_ONCE: " + mode);
      }
      LOGGER.info("Checkpointing mode = {}, interval = {} ms, unaligned = {}", mode,
          checkpointingIntervalMs, this.env.getCheckpointConfig().isUnalignedCheckpointsEnabled());
    }

    KafkaSourceBuilder<Record> sourceBuilder = KafkaSource.<Record>builder()
        .setBootstrapServers(kafkaBootstrapServers)
        .setTopics(kafkaInputTopic)
        .setGroupId(APPLICATION_ID)
        .setStartingOffsets(OffsetsInitializer.earliest())
        .setDeserializer(KafkaRecordDeserializationSchema.valueOnly(RecordSerde.RecordDeserializer.class))
        .setProperty(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, Boolean.toString(autoCommit));
    // Optional consumer fetch sizes. Unset = Kafka defaults (the
    // stateful study); the stateless study sets the same values for all three systems
    // (KAFKA_CONSUMER_MAX_PARTITION_FETCH_BYTES, _FETCH_MAX_BYTES, _RECEIVE_BUFFER_BYTES).
    for (String key : new String[] {
        ConsumerConfig.MAX_PARTITION_FETCH_BYTES_CONFIG,
        ConsumerConfig.FETCH_MAX_BYTES_CONFIG,
        ConsumerConfig.RECEIVE_BUFFER_CONFIG}) {
      final Optional<String> value = config.getOptionalValue("kafka.consumer." + key, String.class);
      if (value.isPresent()) {
        sourceBuilder.setProperty(key, value.get());
        LOGGER.info("Kafka source consumer {} = {} (explicit)", key, value.get());
      }
    }
    KafkaSource<Record> source = sourceBuilder.build();

    KafkaSinkBuilder<Tuple2<String, ConsumerEvent>> sinkBuilder = KafkaSink.<Tuple2<String,ConsumerEvent>>builder()
          .setBootstrapServers(kafkaBootstrapServers)
          // Matches the lz4 already configured on the Spark and Kafka Streams
          // sinks. Kafka's producer default is `none` and no framework overrides
          // it (Flink's KafkaSinkBuilder sets only the serializers and the
          // transaction timeout), so leaving this unset made Flink the only arm
          // writing `output` uncompressed. That is not a neutral difference for
          // the stateful workload: the emitted state array is ~87% zeros and
          // compresses ~7.4x, so Flink would have put ~8x more bytes on the
          // shared broker tier than the other two while also skipping the
          // producer-side compression CPU they pay -- unfair in both directions
          // at once, and enough to make the brokers rather than the SUT the
          // bottleneck. Applied uniformly, so it removes a measurement artefact
          // without advantaging any engine.
          .setProperty(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4")
          // flink-connector-kafka bundles kafka-clients 3.9.1 whose linger.ms
          // default is 0; Kafka Streams and the load generator use 4.2.0 whose
          // default is 5. Explicit value gives parity across all four SUTs.
          //
          .setProperty(ProducerConfig.LINGER_MS_CONFIG, "5")
          // Same producer batch size on every SUT producer
          // (evaluation/latency-cost/experiments/CONFIG.md, "Kafka clients"). The default (16 KiB) holds only ~2 of
          // the 8 KiB output records per batch.
          .setProperty(ProducerConfig.BATCH_SIZE_CONFIG, "204800")
          .setRecordSerializer(new ConsumerEventKafkaRecordSerializationSchema(kafkaOutputTopic));
    KafkaSink<Tuple2<String,ConsumerEvent>> sink;
    if (deliveryGuarantee.isPresent()) {
      sink = sinkBuilder
          .setDeliveryGuarantee(DeliveryGuarantee.valueOf(deliveryGuarantee.get()))
          .setTransactionalIdPrefix(APPLICATION_ID)
          .build();
    } else {
      sink = sinkBuilder.build();
    }

    if ("filter".equalsIgnoreCase(processingMode)) {
      LOGGER.info("Starting Flink job in stateless FILTER mode (no keyed state).");
      env.fromSource(source, WatermarkStrategy.noWatermarks(), "Kafka Source")
          .process(new TimestampAssignerFunction())
          .flatMap(
              new FilterForwardFunction(matcherService, stateSizeBytes, initCountRandom, initCountSeed),
              TypeInformation.of(new TypeHint<Tuple2<String, ConsumerEvent>>() {
              }))
          .sinkTo(sink);
      return;
    }
    LOGGER.info("Starting Flink job in STATEFUL mode.");
    env.fromSource(source, WatermarkStrategy.noWatermarks(), "Kafka Source")
        .process(new TimestampAssignerFunction())
        .flatMap(
            (record, out) -> matcherService
                .match(record)
                .forEach(entry -> out.collect(Tuple2.of(entry.getKey(), entry.getValue()))),
            TypeInformation.of(new TypeHint<Tuple2<String, TimestampedRecord>>() {
            })
        )
        .keyBy(tuple -> tuple.f0)
        .process(new AggregateFunction(consumer))
        .sinkTo(sink);
  }

  /**
   * Starts the configured Flink job.
   */
  public void start() {
    try {
      this.env.execute();
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  /**
   * Stops the Flink execution environment.
   */
  public void stop() {
    try {
      this.env.close();
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  /**
   * Application entry point.
   *
   * @param args command-line arguments, currently unused
   */
  public static void main(String[] args) {
    FlinkShuffle flinkShuffle = new FlinkShuffle();
    flinkShuffle.start();
  }
}
