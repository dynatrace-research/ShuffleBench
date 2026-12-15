/*
 * StatefulProcessor port of the previous StatefulUpdateFunction
 * (flatMapGroupsWithState). Required because Spark Real-Time Mode does NOT
 * allow flatMapGroupsWithState in the operator allow-list — the only
 * RTM-supported custom-stateful primitive is transformWithState. See
 * https://docs.databricks.com/en/structured-streaming/real-time-mode.html
 *
 * RTM-specific behaviour (per Databricks doc):
 *   - handleInputRows() is invoked PER ROW; the inputRows iterator returns a
 *     single value. The while-loop below still handles both micro-batch
 *     (multiple rows per key) and RTM (1 row per call) without modification.
 *   - Event-time timers are not supported in RTM, so we use TimeMode.None()
 *     at the call site.
 */
package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.consumer.AdvancedStateConsumer;
import com.dynatrace.research.shufflebench.consumer.ConsumerResult;
import com.dynatrace.research.shufflebench.consumer.State;
import com.dynatrace.research.shufflebench.consumer.StatefulConsumer;
import com.dynatrace.research.shufflebench.record.TimestampedRecord;
import org.apache.spark.sql.Encoders;
import org.apache.spark.sql.streaming.OutputMode;
import org.apache.spark.sql.streaming.StatefulProcessor;
import org.apache.spark.sql.streaming.TTLConfig;
import org.apache.spark.sql.streaming.TimeMode;
import org.apache.spark.sql.streaming.TimerValues;
import org.apache.spark.sql.streaming.ValueState;
import scala.Tuple2;
import scala.collection.Iterator;
import scala.jdk.javaapi.CollectionConverters;

import java.util.ArrayList;
import java.util.List;

/**
 * Per-key stateful processor that reproduces the semantics of the previous
 * {@code flatMapGroupsWithState}-based pipeline:
 *
 *   for each (key, record):
 *       result = consumer.accept(record, state)
 *       state  = result.state
 *       if result.event.isPresent: emit (key, event.data)
 */
public class StatefulMatcherProcessor
        extends StatefulProcessor<String,
                                  Tuple2<String, TimestampedRecord>,
                                  Tuple2<String, byte[]>> {

    private static final long serialVersionUID = 1L;

    // Configuration captured from the driver — must be Serializable.
    private final int outputRate;
    private final int stateSizeBytes;
    private final boolean initCountRandom;
    private final long initCountSeed;

    // Initialised on the executor in init().
    private transient StatefulConsumer consumer;
    private transient ValueState<byte[]> valueState;

    public StatefulMatcherProcessor(int outputRate,
                                    int stateSizeBytes,
                                    boolean initCountRandom,
                                    long initCountSeed) {
        this.outputRate = outputRate;
        this.stateSizeBytes = stateSizeBytes;
        this.initCountRandom = initCountRandom;
        this.initCountSeed = initCountSeed;
    }

    @Override
    public void init(OutputMode outputMode, TimeMode timeMode) {
        this.consumer = new AdvancedStateConsumer(
                "counter",
                outputRate,
                stateSizeBytes,
                initCountRandom,
                initCountSeed);
        // Single value-state per key holding the raw state bytes (State is only a
        // byte[] wrapper). Same representation as every other arm: Kafka Streams'
        // StateSerde stores state.getData() as-is, Flink writes the byte[] through
        // forced Kryo (pipeline.force-kryo), and the RTM state-store arm (SparkStateStoreHandle) keeps it
        // in a binary column. This replaces Encoders.javaSerialization(State.class),
        // which this fork had used since its first commit (upstream ShuffleBench used
        // Encoders.kryo) and which added an ObjectInputStream/ObjectOutputStream round
        // trip per update that no other arm pays.
        // TTLConfig.NONE() disables state expiration (behavioural parity with the old
        // pipeline, which used GroupStateTimeout.NoTimeout()).
        this.valueState = getHandle().getValueState(
                "counter",
                Encoders.BINARY(),
                TTLConfig.NONE());
    }

    @Override
    public Iterator<Tuple2<String, byte[]>> handleInputRows(
            String key,
            Iterator<Tuple2<String, TimestampedRecord>> inputRows,
            TimerValues timerValues) {

        // One state-store read per call: ValueState.get() returns null for an absent
        // key. The previous exists()-then-get() did two RocksDB reads per update. That
        // pattern came from flatMapGroupsWithState, where GroupState is loaded once
        // and both calls are in-memory; on transformWithState each call hits the store.
        byte[] stored = valueState.get();
        State current = stored != null ? new State(stored) : new State();
        List<Tuple2<String, byte[]>> out = new ArrayList<>();

        // Iterate the Scala iterator via the standard Java<->Scala bridge.
        // In RTM this iterator yields a single record per call (Databricks doc);
        // in micro-batch fallback it may yield many — the same loop handles both.
        java.util.Iterator<Tuple2<String, TimestampedRecord>> jIter =
                CollectionConverters.asJava(inputRows);
        while (jIter.hasNext()) {
            Tuple2<String, TimestampedRecord> recordWithKey = jIter.next();
            ConsumerResult result = consumer.accept(recordWithKey._2, current);
            current = result.getState();
            result.getEvent().ifPresent(ev ->
                    out.add(new Tuple2<>(key, ev.getData())));
        }

        // AdvancedStateConsumer always allocates the state array on first use, so
        // getData() is non-null here.
        valueState.update(current.getData());
        return CollectionConverters.asScala(out.iterator());
    }
}



