package com.dynatrace.research.shufflebench;

import java.io.Serializable;
import java.util.Locale;

/**
 * Driver-side config holder for the embedded RocksDB state store used by the
 * rtm-native-shuffle arm when SPARK_RTM_NATIVE_STATE_BACKEND=rocksdb. Serialized
 * into the mapPartitions closure and shipped to executors — same pattern as
 * {@link RtmNativeStateSnapshotter}.
 *
 * <p>Key/value encoding deviation from Spark's RocksDBStateStoreProvider: Spark
 * encodes both key and value as UnsafeRow, adding ~16–20 bytes of header per
 * field. This store uses raw UTF-8 bytes for keys and the raw State.getData()
 * byte array for values (no UnsafeRow wrapper). The deviation is a constant
 * overhead on an 8192-byte value (&lt;0.3%) and favours nothing in particular.
 */
public final class RtmNativeRocksDbConfig implements Serializable {

    private static final long serialVersionUID = 1L;

    final boolean enabled;           // SPARK_RTM_NATIVE_STATE_BACKEND == "rocksdb"
    final String  localDir;          // SPARK_RTM_NATIVE_ROCKSDB_LOCAL_DIR
    final String  durableDir;        // SPARK_RTM_NATIVE_ROCKSDB_DURABLE_DIR (includes runId subdir)
    final String  runId;             // UUID generated on driver, same across all executors in one run
    final boolean changelogEnabled;  // always true; mirrors Spark's changelogCheckpointing.enabled
    final int     minDeltasForSnapshot; // SPARK_MIN_DELTAS_FOR_SNAPSHOT (shared with Spark arms)
    final int     minBatchesToRetain;   // SPARK_MIN_BATCHES_TO_RETAIN  (shared with Spark arms)
    /**
     * Total RocksDB native budget for the whole executor JVM, in MB — one bounded
     * pool shared by every partition, the analogue of Flink's
     * {@code taskmanager.memory.managed.size}. Default 1338 MB matches the Flink
     * RocksDB arm exactly on an identical 4608 MiB pod, so the two arms get the
     * same state-backend memory and the comparison isolates the engine rather
     * than the budget. SPARK_RTM_NATIVE_ROCKSDB_SHARED_MEMORY_MB.
     */
    final int     sharedMemoryMb;
    /** Fraction of the shared pool charged to memtables; mirrors Flink's write-buffer-ratio 0.5. */
    final double  writeBufferRatio;
    final int     writeBufferMb;     // SPARK_RTM_NATIVE_ROCKSDB_WRITE_BUFFER_MB  (per-CF memtable size)
    final int     maxWriteBuffers;   // SPARK_RTM_NATIVE_ROCKSDB_MAX_WRITE_BUFFERS(default 2)
    final boolean compactOnCommit;   // always false; implement for completeness
    final int     formatVersion;     // always 5; matches Spark default

    private RtmNativeRocksDbConfig(boolean enabled, String localDir, String durableDir,
                                   String runId,
                                   boolean changelogEnabled, int minDeltasForSnapshot,
                                   int minBatchesToRetain, int sharedMemoryMb,
                                   double writeBufferRatio, int writeBufferMb,
                                   int maxWriteBuffers, boolean compactOnCommit, int formatVersion) {
        this.enabled = enabled;
        this.localDir = localDir;
        this.durableDir = durableDir;
        this.runId = runId;
        this.changelogEnabled = changelogEnabled;
        this.minDeltasForSnapshot = minDeltasForSnapshot;
        this.minBatchesToRetain = minBatchesToRetain;
        this.sharedMemoryMb = sharedMemoryMb;
        this.writeBufferRatio = writeBufferRatio;
        this.writeBufferMb = writeBufferMb;
        this.maxWriteBuffers = maxWriteBuffers;
        this.compactOnCommit = compactOnCommit;
        this.formatVersion = formatVersion;
    }

    /**
     * Build config from environment variables. Logs one RTM_ROCKSDB config line
     * with every resolved value — call once on the driver, ship the object.
     */
    public static RtmNativeRocksDbConfig fromEnv(String runId) {
        String backendStr = orDefault(System.getenv("SPARK_RTM_NATIVE_STATE_BACKEND"), "heap")
                .toLowerCase(Locale.ROOT);
        boolean enabled = "rocksdb".equals(backendStr);

        String localDir = orDefault(System.getenv("SPARK_RTM_NATIVE_ROCKSDB_LOCAL_DIR"),
                "/tmp/rocksdb-rtm");
        // Append the run ID as a subdirectory so each container-start gets its own
        // EFS namespace. Eliminates cross-run v<V>/ collisions when version numbers
        // reset to 0 after a container restart within the same pod.
        String durableBase = orDefault(System.getenv("SPARK_RTM_NATIVE_ROCKSDB_DURABLE_DIR"),
                "/tmp/spark/rtm-rocksdb");
        String durableDir = durableBase + "/" + runId;

        // Shared tuning vars — same knobs the spark-submit conf interpolates for Spark arms.
        int minDeltasForSnapshot = parseInt(System.getenv("SPARK_MIN_DELTAS_FOR_SNAPSHOT"), 10);
        int minBatchesToRetain   = parseInt(System.getenv("SPARK_MIN_BATCHES_TO_RETAIN"), 100);

        // Per-epoch changelog of every state change, mirroring Spark's
        // changelogCheckpointing.enabled. Switchable so a run can isolate what the
        // changelog costs: with it off, durability rests solely on the periodic SST
        // snapshot, so state is only as fresh as minDeltasForSnapshot x epoch.
        // That is NOT equivalent to Flink's incremental checkpoints — those are a
        // coordinated cut of state AND source offsets, whereas this store records no
        // offsets, so an off run trades a real guarantee away rather than matching
        // another engine's. Use it to measure the changelog, not to claim parity.
        boolean changelogEnabled = !"false".equalsIgnoreCase(
                orDefault(System.getenv("SPARK_RTM_NATIVE_ROCKSDB_CHANGELOG_ENABLED"), "true").trim());

        // RocksDB memory is native, outside -Xmx, so the pod limit — not the heap —
        // is what bounds it. Earlier revisions gave each partition its own LRUCache,
        // which made the total scale with however many partitions the scheduler
        // happened to co-locate; sizing that per-partition budget small enough to
        // survive the worst case (16 MB of cache) left the cache far below the
        // ~205 MB of state a partition holds at 100k keys x 8 KB, so nearly every
        // read missed. One shared pool decouples the two: the total is fixed no
        // matter how partitions land, so it can be sized for performance instead of
        // for the worst-case placement. This is what Flink does via
        // RocksDBSharedResources, and 1338 MB is the managed-memory size its RocksDB
        // arm runs with on an identically sized pod.
        int sharedMemoryMb = parseInt(
                System.getenv("SPARK_RTM_NATIVE_ROCKSDB_SHARED_MEMORY_MB"), 1338);
        double writeBufferRatio = parseDouble(
                System.getenv("SPARK_RTM_NATIVE_ROCKSDB_WRITE_BUFFER_RATIO"), 0.5);
        int writeBufferMb = parseInt(System.getenv("SPARK_RTM_NATIVE_ROCKSDB_WRITE_BUFFER_MB"), 64);
        int maxWriteBuffers = parseInt(System.getenv("SPARK_RTM_NATIVE_ROCKSDB_MAX_WRITE_BUFFERS"), 2);

        System.out.println("RTM_ROCKSDB config"
                + " enabled=" + enabled
                + " runId=" + runId
                + " localDir=" + localDir
                + " durableDir=" + durableDir
                + " changelogEnabled=" + changelogEnabled
                + " minDeltasForSnapshot=" + minDeltasForSnapshot
                + " minBatchesToRetain=" + minBatchesToRetain
                + " sharedMemoryMb=" + sharedMemoryMb
                + " writeBufferRatio=" + writeBufferRatio
                + " writeBufferMb=" + writeBufferMb
                + " maxWriteBuffers=" + maxWriteBuffers
                + " compactOnCommit=false"
                + " formatVersion=5");

        return new RtmNativeRocksDbConfig(enabled, localDir, durableDir, runId,
                changelogEnabled, minDeltasForSnapshot, minBatchesToRetain,
                sharedMemoryMb, writeBufferRatio, writeBufferMb, maxWriteBuffers, false, 5);
    }

    private static String orDefault(String val, String def) {
        return (val == null || val.isEmpty()) ? def : val;
    }

    private static double parseDouble(String val, double def) {
        if (val == null || val.isEmpty()) return def;
        try {
            return Double.parseDouble(val.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static int parseInt(String val, int def) {
        if (val == null || val.isEmpty()) return def;
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
