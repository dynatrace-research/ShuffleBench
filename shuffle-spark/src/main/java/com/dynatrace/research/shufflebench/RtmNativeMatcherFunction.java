/*
 * Stage 1 of the rtm-native-shuffle pipeline: stateless matcher-only mapPartitions.
 *
 * Why this exists:
 *   The ShuffleBench load generator publishes records to Kafka with NULL keys
 *   (see {@code load-generator/.../KafkaSender}). Kafka therefore distributes
 *   records to partitions using its default partitioner (sticky / round-robin),
 *   not by record id. This means records that the matcher will fan out into
 *   the same logical key can land on different Kafka partitions and therefore
 *   on different Spark workers.
 *
 *   The original Spark variant fixes this with {@code groupByKey}, which
 *   inserts a Spark shuffle. The single-stage rtm-native variant relies on
 *   upstream co-partitioning, which does NOT hold for this load generator —
 *   it is only valid as an optimistic upper bound.
 *
 *   This stage performs the same role as Kafka Streams' repartition topic:
 *   it republishes matched records to an intermediate Kafka topic, keyed by
 *   the matcher's match-key, so that downstream stateful processing receives
 *   correctly co-partitioned input.
 *
 * Wire format on the intermediate Kafka topic:
 *   key   = UTF-8(matchKey)
 *   value = [8 bytes BE long: original event timestamp][original record bytes]
 *
 *   The original event timestamp is preserved inside the value (not relying
 *   on Kafka record timestamps) so the latency exporter's offset-24 read
 *   (see {@code LatencyExporter}) keeps producing correct per-event latencies
 *   end-to-end.
 *
 * RTM compatibility:
 *   This is a pure {@code Dataset#mapPartitions}, which lowers to
 *   {@code MapPartitionsExec} — on the OSS Spark 4.1.1 Real-Time Mode
 *   allowlist (see {@link RtmAllowlist}). No state, no shuffle.
 */
package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.matcher.MatcherService;
import com.dynatrace.research.shufflebench.matcher.SimpleMatcherService;
import com.dynatrace.research.shufflebench.record.TimestampedRecord;
import org.apache.spark.api.java.function.MapPartitionsFunction;
import scala.Tuple2;

import java.io.Serializable;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentHashMap;

public final class RtmNativeMatcherFunction
        implements MapPartitionsFunction<TimestampedRecord, Tuple2<byte[], byte[]>>, Serializable {

    private static final long serialVersionUID = 1L;

    /** Same seed the existing matcher paths use; keeps matched keys identical. */
    private static final long MATCHER_SEED = 0x2e3fac4f58fc98b4L;

    // Driver-side configuration (Serializable):
    private final Map<Double, Integer> selectivities;   // may be null
    private final double totalSelectivity;
    private final int numRules;
    private final double s;

    public RtmNativeMatcherFunction(Map<Double, Integer> selectivities,
                                    double totalSelectivity,
                                    int numRules,
                                    double s) {
        this.selectivities = selectivities;
        this.totalSelectivity = totalSelectivity;
        this.numRules = numRules;
        this.s = s;
    }

    /**
     * JVM-static cache of matcher instances. In OSS Spark 4.1.1 RTM the
     * {@code call(Iterator)} method is invoked once per logical micro-batch
     * (not once per task lifetime), so rebuilding a 20k-rule Zipf-distributed
     * {@link SimpleMatcherService} every call would dominate the latency for
     * the matcher stage. We cache one matcher per JVM keyed by the
     * Zipf parameter tuple; for a single benchmark run there is only ever
     * one key, so this collapses to "one matcher per executor lifetime".
     */
    private static final ConcurrentHashMap<MatcherKey, MatcherService<TimestampedRecord>> MATCHERS =
            new ConcurrentHashMap<>();

    private static final class MatcherKey {
        final Map<Double, Integer> selectivities;
        final double totalSelectivity;
        final int numRules;
        final double s;
        MatcherKey(Map<Double, Integer> selectivities, double totalSelectivity,
                   int numRules, double s) {
            this.selectivities = selectivities;
            this.totalSelectivity = totalSelectivity;
            this.numRules = numRules;
            this.s = s;
        }
        @Override public int hashCode() {
            int h = (selectivities == null) ? 0 : selectivities.hashCode();
            h = 31 * h + Double.hashCode(totalSelectivity);
            h = 31 * h + Integer.hashCode(numRules);
            h = 31 * h + Double.hashCode(s);
            return h;
        }
        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof MatcherKey)) return false;
            MatcherKey k = (MatcherKey) o;
            return Double.compare(totalSelectivity, k.totalSelectivity) == 0
                    && numRules == k.numRules
                    && Double.compare(s, k.s) == 0
                    && (selectivities == null ? k.selectivities == null
                        : selectivities.equals(k.selectivities));
        }
    }

    @Override
    public Iterator<Tuple2<byte[], byte[]>> call(Iterator<TimestampedRecord> input) {
        MatcherKey key = new MatcherKey(selectivities, totalSelectivity, numRules, s);
        MatcherService<TimestampedRecord> matcher = MATCHERS.computeIfAbsent(key, k -> {
            // First batch on this JVM: build the matcher once. Subsequent
            // batches (and other partitions on the same JVM) reuse it.
            MatcherService<TimestampedRecord> m = buildMatcher();
            System.out.println("RTM_NATIVE_MATCHER built matcher numRules=" + numRules
                    + " selectivity=" + totalSelectivity + " s=" + s);
            return m;
        });
        return new MatchingIterator(input, matcher);
    }

    private MatcherService<TimestampedRecord> buildMatcher() {
        if (selectivities != null) {
            return SimpleMatcherService.createFromFrequencyMap(selectivities, MATCHER_SEED);
        }
        return SimpleMatcherService.createFromZipf(numRules, totalSelectivity, s, MATCHER_SEED);
    }

    /** Visible-for-test: clear the JVM-static matcher cache between tests. */
    static void clearMatcherCacheForTest() {
        MATCHERS.clear();
    }

    /**
     * Encode a (timestamp, data) pair into Kafka value bytes:
     *   [8 bytes BE long: timestamp][record data bytes]
     */
    public static byte[] encodeValue(long timestampMs, byte[] data) {
        byte[] out = new byte[Long.BYTES + data.length];
        ByteBuffer.wrap(out).putLong(timestampMs).put(data);
        return out;
    }

    /**
     * Decode the timestamp embedded as the first 8 bytes of the value.
     * Exposed for use by the downstream stateful counter and for tests.
     */
    public static long decodeTimestamp(byte[] value) {
        return ByteBuffer.wrap(value, 0, Long.BYTES).getLong();
    }

    /**
     * Decode the original record data (everything after the leading 8-byte
     * timestamp). Exposed for the downstream stateful counter and tests.
     */
    public static byte[] decodeData(byte[] value) {
        byte[] data = new byte[value.length - Long.BYTES];
        System.arraycopy(value, Long.BYTES, data, 0, data.length);
        return data;
    }

    /**
     * Visible-for-test factory: lets unit tests drive the matching iterator
     * without spinning up a Spark session.
     */
    static Iterator<Tuple2<byte[], byte[]>> drainForTest(
            Iterator<TimestampedRecord> input,
            MatcherService<TimestampedRecord> matcher) {
        return new MatchingIterator(input, matcher);
    }

    /**
     * Pull-based iterator. A single inbound record may produce 0..k matches.
     * {@link #hasNext()} is idempotent so Spark's iterator-style pull semantics
     * work correctly.
     */
    static final class MatchingIterator implements Iterator<Tuple2<byte[], byte[]>> {

        private final Iterator<TimestampedRecord> input;
        private final MatcherService<TimestampedRecord> matcher;
        private final Deque<Tuple2<byte[], byte[]>> pending = new ArrayDeque<>();

        MatchingIterator(Iterator<TimestampedRecord> input,
                         MatcherService<TimestampedRecord> matcher) {
            this.input = input;
            this.matcher = matcher;
        }

        @Override
        public boolean hasNext() {
            advance();
            return !pending.isEmpty();
        }

        @Override
        public Tuple2<byte[], byte[]> next() {
            advance();
            Tuple2<byte[], byte[]> head = pending.pollFirst();
            if (head == null) throw new NoSuchElementException();
            return head;
        }

        private void advance() {
            while (pending.isEmpty() && input.hasNext()) {
                TimestampedRecord rec = input.next();
                Collection<Map.Entry<String, TimestampedRecord>> matches = matcher.match(rec);
                for (Map.Entry<String, TimestampedRecord> m : matches) {
                    byte[] keyBytes = m.getKey().getBytes(StandardCharsets.UTF_8);
                    byte[] valueBytes = encodeValue(rec.getTimestamp(), rec.getData());
                    pending.add(new Tuple2<>(keyBytes, valueBytes));
                }
            }
        }
    }
}

