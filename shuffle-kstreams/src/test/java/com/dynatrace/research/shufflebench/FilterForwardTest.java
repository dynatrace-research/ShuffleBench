package com.dynatrace.research.shufflebench;

import static org.assertj.core.api.Assertions.assertThat;

import com.dynatrace.research.shufflebench.consumer.ConsumerEvent;
import com.dynatrace.research.shufflebench.matcher.MatcherService;
import com.dynatrace.research.shufflebench.matcher.SimpleMatcherService;
import com.dynatrace.research.shufflebench.record.TimestampedRecord;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Optional;
import org.apache.kafka.streams.KeyValue;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link FilterForward}, the Kafka Streams stateless filter-only stage.
 */
class FilterForwardTest {

  private static final long SEED = 0x2e3fac4f58fc98b4L;
  private static final int STATE_SIZE_BYTES = 32; // 4 * Long.BYTES
  private static final int TS_OFFSET = 3 * Long.BYTES; // 24: where the latency exporter reads

  /** A matcher whose single rule has selectivity 1.0 => every record matches. */
  private static MatcherService<TimestampedRecord> matchAll() {
    return SimpleMatcherService.createFromFrequencyMap(Map.of(1.0, 1), SEED);
  }

  /** A matcher whose single rule has selectivity 0.0 => no record matches. */
  private static MatcherService<TimestampedRecord> matchNone() {
    return SimpleMatcherService.createFromFrequencyMap(Map.of(0.0, 1), SEED);
  }

  private static TimestampedRecord record(final long timestamp) {
    final byte[] data = new byte[STATE_SIZE_BYTES];
    ByteBuffer.wrap(data).putLong(0x0102030405060708L);
    return new TimestampedRecord(timestamp, data);
  }

  @Test
  void forwardsMatchingRecordWithTimestampAtOffset24() {
    final FilterForward filter = new FilterForward(matchAll(), STATE_SIZE_BYTES, false, 0L);

    final long ts = 1_782_722_562_227L;
    final Optional<KeyValue<String, ConsumerEvent>> out = filter.apply(record(ts));

    assertThat(out).isPresent();
    final ConsumerEvent event = out.get().value;
    assertThat(event.getData()).hasSize(STATE_SIZE_BYTES);
    // The latency exporter reads the event timestamp at byte offset 24.
    assertThat(ByteBuffer.wrap(event.getData()).getLong(TS_OFFSET)).isEqualTo(ts);
    assertThat(out.get().key).isNotBlank();
  }

  @Test
  void dropsNonMatchingRecord() {
    final FilterForward filter = new FilterForward(matchNone(), STATE_SIZE_BYTES, false, 0L);

    assertThat(filter.apply(record(123L))).isEmpty();
  }

  @Test
  void forwardsEachMatchingRecordExactlyOnceStatelessly() {
    final FilterForward filter = new FilterForward(matchAll(), STATE_SIZE_BYTES, false, 0L);

    final long[] timestamps = {10L, 20L, 30L, 40L, 50L};
    for (final long ts : timestamps) {
      final Optional<KeyValue<String, ConsumerEvent>> out = filter.apply(record(ts));
      assertThat(out).isPresent();
      // No state carried across records: the emitted timestamp always equals the current record's.
      assertThat(ByteBuffer.wrap(out.get().value.getData()).getLong(TS_OFFSET)).isEqualTo(ts);
    }
  }

  @Test
  void producesConfiguredOutputValueSize() {
    final int biggerState = 64;
    final FilterForward filter = new FilterForward(matchAll(), biggerState, false, 0L);

    final Optional<KeyValue<String, ConsumerEvent>> out = filter.apply(record(7L));

    assertThat(out).isPresent();
    assertThat(out.get().value.getData()).hasSize(biggerState);
    assertThat(ByteBuffer.wrap(out.get().value.getData()).getLong(TS_OFFSET)).isEqualTo(7L);
  }
}

