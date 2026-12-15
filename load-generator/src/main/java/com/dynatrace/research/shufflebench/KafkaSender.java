package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.record.Record;
import com.dynatrace.research.shufflebench.record.RecordSerializer;
import org.apache.kafka.clients.producer.*;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.Closeable;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

public class KafkaSender implements Consumer<Record>, Closeable {

  private static final Logger LOGGER = LogManager.getLogger(KafkaSender.class);

  /**
   * How records (which carry no key) are spread over the topic's partitions.
   *
   * <p>KAFKA_DEFAULT leaves it to Kafka's built-in sticky partitioner. Even with adaptive
   * partitioning disabled it is not uniform: it stays on a partition until batch.size bytes
   * are produced, but only switches early if that partition's last batch is full, otherwise
   * it stays up to 2x batch.size. A partition whose leader broker drains batches faster
   * therefore receives more per visit. With 5 partitions over 3 brokers (2/2/1 leaders) the
   * partition alone on its broker received ~10% more input, which made the capacity result
   * depend on the partition count modulo the broker count.
   *
   * <p>ROUND_ROBIN assigns partitions explicitly in turn, so every partition receives the
   * same number of records regardless of broker speed.
   */
  public enum Partitioning {
    ROUND_ROBIN, KAFKA_DEFAULT;

    public static Partitioning parse(String value) {
      String v = value.trim().toLowerCase(Locale.ROOT).replace('_', '-');
      switch (v) {
        case "round-robin":
          return ROUND_ROBIN;
        case "kafka-default":
          return KAFKA_DEFAULT;
        default:
          throw new IllegalArgumentException(
              "Unknown kafka.partitioning '" + value + "' (expected round-robin or kafka-default)");
      }
    }
  }

  private final KafkaProducer<Void, Record> kafkaProducer;

  private final String topic;

  private final Consumer<Record> callback; // May be null

  private final Partitioning partitioning;

  private final AtomicLong recordCounter = new AtomicLong();

  private volatile int numPartitions = -1; // resolved lazily from topic metadata

  public KafkaSender(final String bootstrapServers, Map<String, String> kafkaProducerConfig, final String topic) {
    this(bootstrapServers, topic, kafkaProducerConfig, null, Partitioning.ROUND_ROBIN);
  }

  public KafkaSender(final String bootstrapServers, final String topic, Map<String, String> kafkaProducerConfig, final Consumer<Record> callback) {
    this(bootstrapServers, topic, kafkaProducerConfig, callback, Partitioning.ROUND_ROBIN);
  }

  public KafkaSender(final String bootstrapServers, final String topic, Map<String, String> kafkaProducerConfig, final Consumer<Record> callback, final Partitioning partitioning) {
    Properties properties = new Properties();
    properties.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
    properties.putAll(kafkaProducerConfig);
    this.kafkaProducer = new KafkaProducer<>(properties, new NullKeySerializer(), new RecordSerializer());
    this.topic = topic;
    this.callback = callback;
    this.partitioning = partitioning;
    LOGGER.info("Kafka partitioning for topic {}: {}", topic, partitioning);
  }

  @Override
  public void accept(Record record) {
    ProducerRecord<Void, Record> producerRecord = new ProducerRecord<>(this.topic, nextPartition(), null, record);
    LOGGER.debug("Send record to Kafka: {}", producerRecord);
    Future<RecordMetadata> result = this.produceKafkaRecord(producerRecord);
  }

  /** Returns the explicit partition for the next record, or null to let Kafka choose. */
  private Integer nextPartition() {
    if (partitioning == Partitioning.KAFKA_DEFAULT) {
      return null;
    }
    int n = numPartitions;
    if (n <= 0) {
      // Topic partition count is fixed for the duration of an experiment.
      n = this.kafkaProducer.partitionsFor(this.topic).size();
      numPartitions = n;
      LOGGER.info("Round-robin over {} partitions of topic {}", n, topic);
    }
    return (int) Math.floorMod(recordCounter.getAndIncrement(), (long) n);
  }

  private Future<RecordMetadata> produceKafkaRecord(ProducerRecord<Void, Record> producerRecord) {
    if (callback == null) {
      return this.kafkaProducer.send(producerRecord);
    } else {
      return this.kafkaProducer.send(producerRecord, (metadata, exception) -> callback.accept(producerRecord.value()));
    }
  }

  @Override
  public void close() {
    this.kafkaProducer.close();
  }
}
