package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.consumer.State;

/**
 * Abstraction over per-key state access for the rtm-native-shuffle counter stage.
 * Two implementations: HeapStateHandle (existing HashMap + async snapshotter) and
 * RocksDbStateHandle (embedded RocksDB, changelog on EFS, periodic SST snapshots).
 * The interface keeps CountingIterator branch-free on the per-record hot path.
 */
interface RtmNativeStateHandle {
    /** Look up state for key; returns null if the key has never been seen. */
    State get(String key);

    /** Persist updated state for key into the active write batch. */
    void put(String key, State value);

    /**
     * Called once when the input iterator is exhausted (i.e. at the RTM
     * coordination-boundary). Heap: no-op (snapshotter runs on its own timer).
     * RocksDB: synchronously commits the write batch and the changelog.
     */
    void onBatchBoundary();

    /**
     * Called after every processed record. Heap: drives the interval-based
     * async snapshotter. RocksDB: no-op (durability comes from the changelog
     * written per put and committed at the boundary).
     */
    void onRecordProcessed();

    /** Release resources; idempotent. */
    void close();
}
