package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.consumer.AdvancedStateConsumer;
import com.dynatrace.research.shufflebench.consumer.ConsumerEvent;
import com.dynatrace.research.shufflebench.consumer.ConsumerResult;
import com.dynatrace.research.shufflebench.consumer.StatefulConsumer;
import com.dynatrace.research.shufflebench.matcher.MatcherService;
import com.dynatrace.research.shufflebench.record.TimestampedRecord;
import org.apache.flink.api.common.functions.FlatMapFunction;
import org.apache.flink.api.java.tuple.Tuple2;
import org.apache.flink.util.Collector;

import java.util.Collection;
import java.util.Map;

/**
 * Stateless filter (selective-forward) stage for the ShuffleBench filter-only benchmark.
 *
 * <p>Unlike the full stateful pipeline ({@code matcher -> keyBy -> AggregateFunction}), this
 * function performs only the matching step: a record is forwarded to the output topic if and only
 * if it matches at least one rule of the configured {@link MatcherService}. There is no keyed
 * state, no {@code keyBy}, and no aggregation, so the operator is embarrassingly parallel and can
 * run as a single narrow (map-only) stage.
 *
 * <p>To keep the output wire format byte-identical to the stateful benchmark — so the existing
 * latency exporter (which reads the event timestamp at byte offset {@code 3 * Long.BYTES = 24} of
 * the output value) keeps working unchanged — the forwarded event is produced by an
 * {@link AdvancedStateConsumer} configured with {@code outputRate = 1}. With an output rate of one
 * and a fresh {@link com.dynatrace.research.shufflebench.consumer.State State} per record, the
 * consumer emits exactly one event per accepted record while holding no cross-record state, which
 * is precisely the semantics of a stateless per-record filter. This avoids duplicating (and risking
 * drift from) the canonical output-layout code.
 */
public class FilterForwardFunction
    implements FlatMapFunction<TimestampedRecord, Tuple2<String, ConsumerEvent>> {

  private static final long serialVersionUID = 1L;

  /** Output rate of one => emit an event on every accepted (matched) record, statelessly. */
  private static final int FILTER_OUTPUT_RATE = 1;

  private final MatcherService<TimestampedRecord> matcherService;
  private final int stateSizeBytes;
  private final boolean initCountRandom;
  private final long initCountSeed;

  /**
   * Lazily built, per-task event builder. Kept {@code transient} because
   * {@link AdvancedStateConsumer} holds a non-serializable hasher; it is reconstructed from the
   * serializable configuration fields on first use in each task.
   */
  private transient StatefulConsumer eventBuilder;

  /**
   * Creates a stateless filter-forward function.
   *
   * @param matcherService  the (serializable) matcher used to decide whether a record is forwarded
   * @param stateSizeBytes  size in bytes of the produced output value (keeps parity with the
   *                        stateful benchmark's {@code consumer.state.size.bytes}); must be
   *                        {@code >= 4 * Long.BYTES}
   * @param initCountRandom whether to randomize the initial count (irrelevant for filtering since
   *                        the output rate is one, but preserved for output-format parity)
   * @param initCountSeed   seed used when {@code initCountRandom} is enabled
   */
  public FilterForwardFunction(
      final MatcherService<TimestampedRecord> matcherService,
      final int stateSizeBytes,
      final boolean initCountRandom,
      final long initCountSeed) {
    this.matcherService = matcherService;
    this.stateSizeBytes = stateSizeBytes;
    this.initCountRandom = initCountRandom;
    this.initCountSeed = initCountSeed;
  }

  @Override
  public void flatMap(
      final TimestampedRecord record, final Collector<Tuple2<String, ConsumerEvent>> out) {
    final Collection<Map.Entry<String, TimestampedRecord>> matches =
        this.matcherService.match(record);
    if (matches.isEmpty()) {
      return; // record does not match any rule -> filtered out
    }

    if (this.eventBuilder == null) {
      this.eventBuilder =
          new AdvancedStateConsumer(
              "filter", FILTER_OUTPUT_RATE, this.stateSizeBytes, this.initCountRandom,
              this.initCountSeed);
    }

    // A record may match several rules; a filter forwards it once. Use the first matched rule id
    // as the output key (analogous to the keyed output of the stateful pipeline).
    final String key = matches.iterator().next().getKey();

    // outputRate == 1 with a fresh (null) state guarantees exactly one event, statelessly.
    final ConsumerResult result = this.eventBuilder.accept(record, null);
    result.getEvent().ifPresent(event -> out.collect(Tuple2.of(key, event)));
  }
}

