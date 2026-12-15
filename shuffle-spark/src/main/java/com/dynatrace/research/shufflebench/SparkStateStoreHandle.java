package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.consumer.State;
import org.apache.spark.sql.catalyst.expressions.GenericInternalRow;
import org.apache.spark.sql.catalyst.expressions.UnsafeProjection;
import org.apache.spark.sql.catalyst.expressions.UnsafeRow;
import org.apache.spark.sql.execution.streaming.state.StateStore;
import org.apache.spark.sql.types.BinaryType$;
import org.apache.spark.sql.types.StringType$;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.types.StructType;
import org.apache.spark.unsafe.types.UTF8String;

import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link RtmNativeStateHandle} backed by Spark's own {@link StateStore} API
 * (RocksDBStateStoreProvider), versioned by the Spark batch id exactly as
 * StateStoreRDD does. One handle per task (per RTM batch); the store is loaded at
 * version {@code batchId}, committed at the batch boundary (returns batchId + 1) and
 * aborted on close if it was never committed.
 */
final class SparkStateStoreHandle implements RtmNativeStateHandle {

    static final StructType KEY_SCHEMA = new StructType(new StructField[] {
            new StructField("key", StringType$.MODULE$, false,
                    org.apache.spark.sql.types.Metadata.empty())});
    static final StructType VALUE_SCHEMA = new StructType(new StructField[] {
            new StructField("value", BinaryType$.MODULE$, false,
                    org.apache.spark.sql.types.Metadata.empty())});

    private static final String COL_FAMILY = StateStore.DEFAULT_COL_FAMILY_NAME();
    private static final AtomicLong COMMITS = new AtomicLong();

    private final StateStore store;
    private final int partitionId;
    private final long batchId;
    private final UnsafeProjection keyProjection = UnsafeProjection.create(KEY_SCHEMA);
    private final UnsafeProjection valueProjection = UnsafeProjection.create(VALUE_SCHEMA);
    private final GenericInternalRow keyRow = new GenericInternalRow(1);
    private final GenericInternalRow valueRow = new GenericInternalRow(1);
    private long puts = 0;

    SparkStateStoreHandle(StateStore store, int partitionId, long batchId) {
        this.store = store;
        this.partitionId = partitionId;
        this.batchId = batchId;
    }

    private UnsafeRow keyOf(String key) {
        keyRow.update(0, UTF8String.fromString(key));
        return keyProjection.apply(keyRow);
    }

    @Override
    public State get(String key) {
        UnsafeRow row = store.get(keyOf(key), COL_FAMILY);
        if (row == null) return null;
        // getBinary copies out of the store-owned row.
        return new State(row.getBinary(0));
    }

    @Override
    public void put(String key, State value) {
        // The store encodes (copies) both rows on put, so reusing the projections' output is safe.
        UnsafeRow k = keyOf(key);
        valueRow.update(0, value.getData());
        store.put(k, valueProjection.apply(valueRow), COL_FAMILY);
        puts++;
    }

    @Override
    public void onBatchBoundary() {
        long t0 = System.nanoTime();
        long newVersion = store.commit();
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        long n = COMMITS.incrementAndGet();
        if (n == 1 || n % 10 == 0) {
            System.out.println("RTM_STATESTORE commit partition=" + partitionId
                    + " batchId=" + batchId + " newVersion=" + newVersion
                    + " elapsed_ms=" + elapsedMs + " puts=" + puts);
        }
    }

    @Override
    public void onRecordProcessed() { /* no-op */ }

    @Override
    public void close() {
        if (!store.hasCommitted()) {
            store.abort();
        }
    }
}
