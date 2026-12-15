package com.dynatrace.research.shufflebench;

import static org.assertj.core.api.Assertions.assertThat;

import com.dynatrace.research.shufflebench.matcher.MatcherService;
import com.dynatrace.research.shufflebench.matcher.SimpleMatcherService;
import com.dynatrace.research.shufflebench.record.TimestampedRecord;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import scala.Tuple2;

/**
 * Unit tests for {@link RtmFilterFunction}, the Spark RTM stateless filter-only stage.
 */
class RtmFilterFunctionTest {

  private static final long SEED = 0x2e3fac4f58fc98b4L;
  private static final int STATE_SIZE_BYTES = 32; // 4 * Long.BYTES
  private static final int TS_OFFSET = 3 * Long.BYTES; // 24: where the latency exporter reads

  @AfterEach
  void clearCache() {
    RtmFilterFunction.clearMatcherCacheForTest();
  }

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

  private static List<Tuple2<String, byte[]>> drain(final Iterator<Tuple2<String, byte[]>> it) {
    final List<Tuple2<String, byte[]>> out = new ArrayList<>();
    while (it.hasNext()) {
      out.add(it.next());
    }
    return out;
  }

  @Test
  void forwardsMatchingRecordWithTimestampAtOffset24() {
    final long ts = 1_782_722_562_227L;
    final Iterator<Tuple2<String, byte[]>> it =
        RtmFilterFunction.drainForTest(
            List.of(record(ts)).iterator(), matchAll(), STATE_SIZE_BYTES, false, 0L);

    final List<Tuple2<String, byte[]>> out = drain(it);

    assertThat(out).hasSize(1);
    final byte[] value = out.get(0)._2();
    assertThat(value).hasSize(STATE_SIZE_BYTES);
    // The latency exporter reads the event timestamp at byte offset 24.
    assertThat(ByteBuffer.wrap(value).getLong(TS_OFFSET)).isEqualTo(ts);
    assertThat(out.get(0)._1()).isNotBlank();
  }

  @Test
  void dropsNonMatchingRecord() {
    final Iterator<Tuple2<String, byte[]>> it =
        RtmFilterFunction.drainForTest(
            List.of(record(123L)).iterator(), matchNone(), STATE_SIZE_BYTES, false, 0L);

    assertThat(drain(it)).isEmpty();
  }

  @Test
  void forwardsEachMatchingRecordExactlyOnceStatelessly() {
    final long[] timestamps = {10L, 20L, 30L, 40L, 50L};
    final List<TimestampedRecord> records = new ArrayList<>();
    for (final long ts : timestamps) {
      records.add(record(ts));
    }

    final Iterator<Tuple2<String, byte[]>> it =
        RtmFilterFunction.drainForTest(
            records.iterator(), matchAll(), STATE_SIZE_BYTES, false, 0L);
    final List<Tuple2<String, byte[]>> out = drain(it);

    // One output per record (no aggregation / no state carried across records).
    assertThat(out).hasSize(timestamps.length);
    for (int i = 0; i < timestamps.length; i++) {
      assertThat(ByteBuffer.wrap(out.get(i)._2()).getLong(TS_OFFSET)).isEqualTo(timestamps[i]);
    }
  }

  @Test
  void producesConfiguredOutputValueSize() {
    final int biggerState = 64;
    final Iterator<Tuple2<String, byte[]>> it =
        RtmFilterFunction.drainForTest(
            List.of(record(7L)).iterator(), matchAll(), biggerState, false, 0L);

    final List<Tuple2<String, byte[]>> out = drain(it);

    assertThat(out).hasSize(1);
    assertThat(out.get(0)._2()).hasSize(biggerState);
    assertThat(ByteBuffer.wrap(out.get(0)._2()).getLong(TS_OFFSET)).isEqualTo(7L);
  }

  @Test
  void hasNextIsIdempotent() {
    final Iterator<Tuple2<String, byte[]>> it =
        RtmFilterFunction.drainForTest(
            List.of(record(1L)).iterator(), matchAll(), STATE_SIZE_BYTES, false, 0L);

    // Calling hasNext repeatedly must not consume or duplicate elements.
    assertThat(it.hasNext()).isTrue();
    assertThat(it.hasNext()).isTrue();
    final Tuple2<String, byte[]> first = it.next();
    assertThat(first).isNotNull();
    assertThat(it.hasNext()).isFalse();
    assertThat(it.hasNext()).isFalse();
  }
}

