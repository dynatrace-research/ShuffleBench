package com.dynatrace.research.shufflebench;

import static org.assertj.core.api.Assertions.assertThat;

import com.dynatrace.research.shufflebench.consumer.ConsumerEvent;
import com.dynatrace.research.shufflebench.matcher.MatcherService;
import com.dynatrace.research.shufflebench.matcher.SimpleMatcherService;
import com.dynatrace.research.shufflebench.record.TimestampedRecord;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.flink.api.java.tuple.Tuple2;
import org.apache.flink.util.Collector;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link FilterForwardFunction}, the stateless filter-only stage.
 */
class FilterForwardFunctionTest {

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
    // Put some non-zero payload so the consumer's "sum" read (first 8 bytes) is exercised.
    ByteBuffer.wrap(data).putLong(0x0102030405060708L);
    return new TimestampedRecord(timestamp, data);
  }

  @Test
  void forwardsMatchingRecordWithTimestampAtOffset24() {
    final FilterForwardFunction fn =
        new FilterForwardFunction(matchAll(), STATE_SIZE_BYTES, false, 0L);
    final CapturingCollector out = new CapturingCollector();

    final long ts = 1_782_722_562_227L;
    fn.flatMap(record(ts), out);

    assertThat(out.items).hasSize(1);
    final ConsumerEvent event = out.items.get(0).f1;
    assertThat(event.getData()).hasSize(STATE_SIZE_BYTES);
    // The latency exporter reads the event timestamp at byte offset 24.
    assertThat(ByteBuffer.wrap(event.getData()).getLong(TS_OFFSET)).isEqualTo(ts);
    // Key must be the id of the matched rule (non-null / non-empty).
    assertThat(out.items.get(0).f0).isNotBlank();
  }

  @Test
  void dropsNonMatchingRecord() {
    final FilterForwardFunction fn =
        new FilterForwardFunction(matchNone(), STATE_SIZE_BYTES, false, 0L);
    final CapturingCollector out = new CapturingCollector();

    fn.flatMap(record(123L), out);

    assertThat(out.items).isEmpty();
  }

  @Test
  void forwardsEachMatchingRecordExactlyOnceStatelessly() {
    final FilterForwardFunction fn =
        new FilterForwardFunction(matchAll(), STATE_SIZE_BYTES, false, 0L);
    final CapturingCollector out = new CapturingCollector();

    final long[] timestamps = {10L, 20L, 30L, 40L, 50L};
    for (final long ts : timestamps) {
      fn.flatMap(record(ts), out);
    }

    // One output per record (no aggregation / no state carried across records).
    assertThat(out.items).hasSize(timestamps.length);
    for (int i = 0; i < timestamps.length; i++) {
      final ConsumerEvent event = out.items.get(i).f1;
      assertThat(ByteBuffer.wrap(event.getData()).getLong(TS_OFFSET)).isEqualTo(timestamps[i]);
    }
  }

  @Test
  void producesConfiguredOutputValueSize() {
    final int biggerState = 64;
    final FilterForwardFunction fn =
        new FilterForwardFunction(matchAll(), biggerState, false, 0L);
    final CapturingCollector out = new CapturingCollector();

    fn.flatMap(record(7L), out);

    assertThat(out.items).hasSize(1);
    assertThat(out.items.get(0).f1.getData()).hasSize(biggerState);
    assertThat(ByteBuffer.wrap(out.items.get(0).f1.getData()).getLong(TS_OFFSET)).isEqualTo(7L);
  }

  /** Minimal {@link Collector} that records everything emitted for assertions. */
  private static final class CapturingCollector
      implements Collector<Tuple2<String, ConsumerEvent>> {
    private final List<Tuple2<String, ConsumerEvent>> items = new ArrayList<>();

    @Override
    public void collect(final Tuple2<String, ConsumerEvent> record) {
      this.items.add(record);
    }

    @Override
    public void close() {
      // no-op
    }
  }
}

