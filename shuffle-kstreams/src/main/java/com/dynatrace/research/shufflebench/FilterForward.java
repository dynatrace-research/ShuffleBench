package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.consumer.AdvancedStateConsumer;
import com.dynatrace.research.shufflebench.consumer.ConsumerEvent;
import com.dynatrace.research.shufflebench.consumer.ConsumerResult;
import com.dynatrace.research.shufflebench.consumer.StatefulConsumer;
import com.dynatrace.research.shufflebench.matcher.MatcherService;
import com.dynatrace.research.shufflebench.record.TimestampedRecord;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import org.apache.kafka.streams.KeyValue;

/**
 * Stateless filter (selective-forward) stage for the ShuffleBench filter-only benchmark.
 *
 * <p>This is the Kafka Streams counterpart of the Flink {@code FilterForwardFunction}. It performs
 * only the matching step of the pipeline: a record is forwarded to the output topic if and only if
 * it matches at least one rule of the configured {@link MatcherService}. There is no repartition,
 * no state store, and no keyed aggregation, so the resulting topology is a single stateless
 * sub-topology (source &rarr; map &rarr; sink) with neither a repartition nor a changelog topic.
 *
 * <p>To keep the output wire format byte-identical to the stateful benchmark — so the existing
 * latency exporter (which reads the event timestamp at byte offset {@code 3 * Long.BYTES = 24} of
 * the output value) keeps working unchanged — the forwarded event is produced by an
 * {@link AdvancedStateConsumer} configured with {@code outputRate = 1}. With an output rate of one
 * and a fresh {@link com.dynatrace.research.shufflebench.consumer.State State} per record, the
 * consumer emits exactly one event per accepted record while holding no cross-record state, which
 * is precisely the semantics of a stateless per-record filter and avoids duplicating the canonical
 * output-layout code.
 *
 * <p>The instance is safe to share across Kafka Streams stream threads: {@link #apply} passes a
 * {@code null} state on every call, so {@link AdvancedStateConsumer} allocates and mutates only
 * call-local state and never touches shared mutable fields.
 */
public final class FilterForward {

  /** Output rate of one => emit an event on every accepted (matched) record, statelessly. */
  private static final int FILTER_OUTPUT_RATE = 1;

  private final MatcherService<TimestampedRecord> matcherService;
  private final StatefulConsumer eventBuilder;

  /**
   * Creates a stateless filter-forward stage.
   *
   * @param matcherService  the matcher used to decide whether a record is forwarded
   * @param stateSizeBytes  size in bytes of the produced output value (keeps parity with the
   *                        stateful benchmark's {@code consumer.state.size.bytes}); must be
   *                        {@code >= 4 * Long.BYTES}
   * @param initCountRandom whether to randomize the initial count (irrelevant for filtering since
   *                        the output rate is one, but preserved for output-format parity)
   * @param initCountSeed   seed used when {@code initCountRandom} is enabled
   */
  public FilterForward(
      final MatcherService<TimestampedRecord> matcherService,
      final int stateSizeBytes,
      final boolean initCountRandom,
      final long initCountSeed) {
    this.matcherService = matcherService;
    this.eventBuilder =
        new AdvancedStateConsumer(
            "filter", FILTER_OUTPUT_RATE, stateSizeBytes, initCountRandom, initCountSeed);
  }

  /**
   * Applies the filter to a single record.
   *
   * @param record the timestamped input record
   * @return the {@code (key, event)} pair to forward if the record matches at least one rule, or
   *         {@link Optional#empty()} if the record is filtered out
   */
  public Optional<KeyValue<String, ConsumerEvent>> apply(final TimestampedRecord record) {
    final Collection<Map.Entry<String, TimestampedRecord>> matches =
        this.matcherService.match(record);
    if (matches.isEmpty()) {
      return Optional.empty(); // record does not match any rule -> filtered out
    }

    // A record may match several rules; a filter forwards it once. Use the first matched rule id
    // as the output key (analogous to the keyed output of the stateful pipeline).
    final String key = matches.iterator().next().getKey();

    // outputRate == 1 with a fresh (null) state guarantees exactly one event, statelessly.
    final ConsumerResult result = this.eventBuilder.accept(record, null);
    return result.getEvent().map(event -> KeyValue.pair(key, event));
  }
}

