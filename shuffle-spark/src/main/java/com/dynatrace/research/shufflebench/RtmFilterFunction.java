/*
 * Stateless filter (selective-forward) stage for the ShuffleBench filter-only benchmark.
 *
 * This is the Spark Real-Time Mode counterpart of the Flink {@code FilterForwardFunction}
 * and the Kafka Streams {@code FilterForward}. It performs only the matching step of the
 * pipeline: a record is forwarded to the output topic if and only if it matches at least
 * one rule of the configured matcher. There is no {@code groupByKey}, no shuffle, and no
 * state store.
 *
 * Contrast with {@link RtmNativeMatcherFunction} (the repartition producer of the
 * rtm-native-shuffle variant), which is a 1..k fan-out that re-encodes each match into the
 * intermediate {@code (matchKey, [ts][data])} wire format. This filter is a 1..(0 or 1)
 * transform that forwards a matched record ONCE, in the standard {@code ConsumerEvent}
 * output layout so the latency exporter (which reads the event timestamp at byte offset
 * {@code 3 * Long.BYTES = 24}) keeps working unchanged.
 *
 * To keep that output layout byte-identical to the stateful benchmark without duplicating
 * the canonical layout code, the forwarded event is produced by an {@link AdvancedStateConsumer}
 * configured with {@code outputRate = 1}: with an output rate of one and a fresh state per
 * record, the consumer emits exactly one event per accepted record while holding no
 * cross-record state -- precisely the semantics of a stateless per-record filter.
 *
 * RTM compatibility: this is a pure {@code Dataset#mapPartitions}, which lowers to
 * {@code MapPartitionsExec} -- on the OSS Spark 4.1.1 Real-Time Mode allowlist
 * (see {@link RtmAllowlist}). No state, no shuffle.
 */
package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.consumer.AdvancedStateConsumer;
import com.dynatrace.research.shufflebench.consumer.ConsumerEvent;
import com.dynatrace.research.shufflebench.consumer.ConsumerResult;
import com.dynatrace.research.shufflebench.consumer.StatefulConsumer;
import com.dynatrace.research.shufflebench.matcher.MatcherService;
import com.dynatrace.research.shufflebench.matcher.SimpleMatcherService;
import com.dynatrace.research.shufflebench.record.TimestampedRecord;
import org.apache.spark.api.java.function.MapPartitionsFunction;
import scala.Tuple2;

import java.io.Serializable;
import java.util.Collection;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

public final class RtmFilterFunction
        implements MapPartitionsFunction<TimestampedRecord, Tuple2<String, byte[]>>, Serializable {

    private static final long serialVersionUID = 1L;

    /** Same seed the existing matcher paths use; keeps matched keys identical. */
    private static final long MATCHER_SEED = 0x2e3fac4f58fc98b4L;

    /** Output rate of one => emit an event on every accepted (matched) record, statelessly. */
    private static final int FILTER_OUTPUT_RATE = 1;

    // Driver-side configuration (Serializable):
    private final Map<Double, Integer> selectivities;   // may be null
    private final double totalSelectivity;
    private final int numRules;
    private final double s;
    private final int stateSizeBytes;
    private final boolean initCountRandom;
    private final long initCountSeed;

    public RtmFilterFunction(Map<Double, Integer> selectivities,
                             double totalSelectivity,
                             int numRules,
                             double s,
                             int stateSizeBytes,
                             boolean initCountRandom,
                             long initCountSeed) {
        this.selectivities = selectivities;
        this.totalSelectivity = totalSelectivity;
        this.numRules = numRules;
        this.s = s;
        this.stateSizeBytes = stateSizeBytes;
        this.initCountRandom = initCountRandom;
        this.initCountSeed = initCountSeed;
    }

    /**
     * JVM-static cache of matcher instances. In OSS Spark 4.1.1 RTM the
     * {@code call(Iterator)} method is invoked once per logical micro-batch
     * (not once per task lifetime), so rebuilding a large Zipf-distributed
     * {@link SimpleMatcherService} on every call would dominate the filter
     * stage's latency. We cache one matcher per JVM keyed by the matcher
     * parameter tuple; for a single benchmark run there is only ever one key.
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
    public Iterator<Tuple2<String, byte[]>> call(Iterator<TimestampedRecord> input) {
        MatcherKey key = new MatcherKey(selectivities, totalSelectivity, numRules, s);
        MatcherService<TimestampedRecord> matcher = MATCHERS.computeIfAbsent(key, k -> {
            MatcherService<TimestampedRecord> m = buildMatcher();
            System.out.println("RTM_FILTER built matcher numRules=" + numRules
                    + " selectivity=" + totalSelectivity + " s=" + s);
            return m;
        });
        // One event builder per batch iterator; outputRate=1 + fresh state per
        // record => stateless per-record emission with the canonical layout.
        StatefulConsumer eventBuilder = new AdvancedStateConsumer(
                "filter", FILTER_OUTPUT_RATE, stateSizeBytes, initCountRandom, initCountSeed);
        return new FilterIterator(input, matcher, eventBuilder);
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
     * Visible-for-test factory: lets unit tests drive the filtering iterator
     * without spinning up a Spark session.
     */
    static Iterator<Tuple2<String, byte[]>> drainForTest(
            Iterator<TimestampedRecord> input,
            MatcherService<TimestampedRecord> matcher,
            int stateSizeBytes,
            boolean initCountRandom,
            long initCountSeed) {
        StatefulConsumer eventBuilder = new AdvancedStateConsumer(
                "filter", FILTER_OUTPUT_RATE, stateSizeBytes, initCountRandom, initCountSeed);
        return new FilterIterator(input, matcher, eventBuilder);
    }

    /**
     * Pull-based iterator. Each inbound record produces 0 or 1 output tuples:
     * one iff the record matches at least one rule. {@link #hasNext()} is
     * idempotent so Spark's iterator-style pull semantics work correctly.
     */
    static final class FilterIterator implements Iterator<Tuple2<String, byte[]>> {

        private final Iterator<TimestampedRecord> input;
        private final MatcherService<TimestampedRecord> matcher;
        private final StatefulConsumer eventBuilder;
        private Tuple2<String, byte[]> next;

        FilterIterator(Iterator<TimestampedRecord> input,
                       MatcherService<TimestampedRecord> matcher,
                       StatefulConsumer eventBuilder) {
            this.input = input;
            this.matcher = matcher;
            this.eventBuilder = eventBuilder;
        }

        @Override
        public boolean hasNext() {
            advance();
            return next != null;
        }

        @Override
        public Tuple2<String, byte[]> next() {
            advance();
            Tuple2<String, byte[]> head = next;
            if (head == null) throw new NoSuchElementException();
            next = null;
            return head;
        }

        private void advance() {
            while (next == null && input.hasNext()) {
                TimestampedRecord rec = input.next();
                Collection<Map.Entry<String, TimestampedRecord>> matches = matcher.match(rec);
                if (matches.isEmpty()) {
                    continue; // filtered out
                }
                // A record may match several rules; a filter forwards it once.
                String matchKey = matches.iterator().next().getKey();
                ConsumerResult result = eventBuilder.accept(rec, null);
                Optional<ConsumerEvent> event = result.getEvent();
                if (event.isPresent()) { // always true for outputRate == 1
                    next = new Tuple2<>(matchKey, event.get().getData());
                }
            }
        }
    }
}

