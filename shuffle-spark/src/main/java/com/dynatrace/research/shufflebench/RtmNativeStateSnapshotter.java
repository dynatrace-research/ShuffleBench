/*
 * Optional, opt-in periodic snapshot of the rtm-native stateByKey HashMap.
 *
 * Why this exists:
 *   The rtm-native operator (see {@link RtmNativeMatcherCounterFunction})
 *   keeps per-key state in JVM heap with NO Spark checkpoint. That is the
 *   only way to stay inside the OSS Spark 4.1.1 Real-Time Mode operator
 *   allowlist (no state store, no shuffle), but it makes the latency of
 *   the rtm-native variant incomparable to Flink / Kafka Streams /
 *   Hazelcast Jet / framework-Spark, all of which pay non-trivial overhead
 *   for fault tolerance (periodic state serialization, fsync, sometimes
 *   network replication).
 *
 *   This class lets us SIMULATE that overhead on the rtm-native path by
 *   periodically serializing {@code Map<String, State>} to local disk
 *   (atomic rename + fsync).
 *
 *   The serialize + fsync + rename runs on a per-task BACKGROUND thread.
 *   Only the cheap defensive copy (a few ms even for 100k keys) is done on
 *   the data path. This matches Flink's async barrier-aligned checkpointing
 *   semantics: the operator thread snapshots its keyed state and returns
 *   immediately while a background thread persists it to durable storage.
 *   Running the I/O inline on the hot path (the previous behaviour) caused
 *   end-to-end latency spikes proportional to fsync latency on the backing
 *   storage — on PVC-backed volumes (EFS/EBS/NFS) that is 50–500 ms per
 *   snapshot, and produced an unfair 3× latency penalty vs Flink in the
 *   2-second-checkpoint comparison.
 *
 * Configuration (env vars; read once per task at construction):
 *   SPARK_RTM_NATIVE_SNAPSHOT_MODE        none | local-disk           (default none)
 *   SPARK_RTM_NATIVE_SNAPSHOT_INTERVAL_MS positive long, ms           (default 10000)
 *   SPARK_RTM_NATIVE_SNAPSHOT_DIR         filesystem path             (default /tmp/spark/rtm-state)
 *
 * Where the snapshots actually land:
 *   The LOCAL_DISK mode name is historical and describes the write
 *   mechanism (plain file I/O), NOT the storage medium. In the
 *   shuffle-sparkStructuredStreaming deployment the default
 *   directory /tmp/spark/rtm-state falls INSIDE the spark-checkpoint-pvc
 *   mount — an EFS-backed ReadWriteMany volume mounted at /tmp/spark on
 *   the master and on every worker. Snapshots are therefore
 *   network-attached and durable, written to the same store that holds
 *   Flink's checkpoints and Spark's own offset commits. That storage
 *   parity is what makes the cross-framework comparison fair.
 *
 * Failure semantics:
 *   - Per-partition files (partition-%05d.snap) on a shared RWX mount, so a
 *     task restarted on a DIFFERENT node still reads its predecessor's
 *     snapshot and hydrates from it on cold start. Recovery is therefore
 *     real, with at most intervalMs of state updates lost.
 *   - Async write means the most recent in-memory state may not be persisted
 *     when a task dies; this is the same trade-off Flink makes with async
 *     checkpoints (the snapshot is consistent as of the copy time, not the
 *     fsync completion time). At most one snapshot's worth of progress may
 *     be lost — bounded by intervalMs.
 *   - What this still does NOT provide, and Flink/Kafka Streams do: a
 *     changelog, exactly-once coupling of state with output commits, and
 *     rescaling. Recovery granularity is the whole per-partition map rather
 *     than incremental.
 *   - Because the directory lives on a volume that outlives a Theodolite run,
 *     it MUST be wiped between experiments or a run will hydrate the previous
 *     experiment's state. The spark-master `wipe-checkpoint` init container
 *     does this.
 *   - The IO/serialization overhead is what we want to measure for the paper.
 */
package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.consumer.State;
import org.apache.spark.TaskContext;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class RtmNativeStateSnapshotter implements Serializable {

    private static final long serialVersionUID = 1L;

    public enum Mode {
        /** No snapshotting (current rtm-native behaviour). */
        NONE,
        /** Async serialize+fsync+atomic-rename to a per-partition file on the
         *  configured directory (typically PVC-backed). Hot path only does
         *  the defensive HashMap copy; serialize+fsync runs on a background
         *  thread. Name is historical: it denotes plain file I/O, not
         *  node-local storage — see the class javadoc. */
        LOCAL_DISK
    }

    // ── Driver-side configuration (must remain Serializable) ────────────────
    private final Mode mode;
    private final long intervalMs;
    private final String baseDir;

    // ── Executor-side runtime fields (initialised lazily, NOT serialized) ───
    private transient long lastSnapshotMs;
    private transient Path snapshotPath;
    private transient int partitionId = -1;
    /** Single-thread background writer per task. Lazily created on first
     *  snapshot. We keep it bounded to ONE pending snapshot at a time
     *  (in-flight flag) so a slow PVC cannot accumulate a backlog of stale
     *  in-memory copies. */
    private transient ExecutorService writerExecutor;
    private transient AtomicBoolean writeInFlight;
    private transient AtomicLong droppedDueToBackpressure;
    /** Counts successful writes so we can throttle the per-write log line
     *  to one in every {@link #LOG_EVERY_NTH_WRITE} snapshots. */
    private transient AtomicLong writeCounter;

    /** Log one out of every N successful writes (per partition). With a
     *  2-second snapshot interval this means one log line every ~20 s
     *  per partition — enough to confirm the writer is alive without
     *  flooding the log. */
    private static final long LOG_EVERY_NTH_WRITE = 10L;

    public RtmNativeStateSnapshotter(Mode mode, long intervalMs, String baseDir) {
        if (intervalMs <= 0) {
            throw new IllegalArgumentException("intervalMs must be > 0, got " + intervalMs);
        }
        this.mode = mode;
        this.intervalMs = intervalMs;
        this.baseDir = baseDir;
    }

    /**
     * Build a snapshotter from environment variables. Driver-side call: the
     * resulting object is shipped to executors as part of the
     * {@link RtmNativeMatcherCounterFunction} closure, so the env vars must
     * be set on the driver pod (which they are, via the spark-master
     * deployment ConfigMap).
     */
    public static RtmNativeStateSnapshotter fromEnv() {
        String modeStr = orDefault(System.getenv("SPARK_RTM_NATIVE_SNAPSHOT_MODE"), "none")
                .toLowerCase(Locale.ROOT);
        Mode mode;
        switch (modeStr) {
            case "local-disk":
            case "local":
            case "disk":
                mode = Mode.LOCAL_DISK;
                break;
            case "none":
            case "":
            case "off":
            case "false":
                mode = Mode.NONE;
                break;
            default:
                System.err.println("RTM_NATIVE_SNAPSHOT unknown mode '" + modeStr
                        + "', defaulting to NONE");
                mode = Mode.NONE;
                break;
        }
        long interval;
        try {
            interval = Long.parseLong(
                    orDefault(System.getenv("SPARK_RTM_NATIVE_SNAPSHOT_INTERVAL_MS"), "10000"));
        } catch (NumberFormatException nfe) {
            interval = 10_000L;
        }
        String dir = orDefault(System.getenv("SPARK_RTM_NATIVE_SNAPSHOT_DIR"),
                "/tmp/spark/rtm-state");
        System.out.println("RTM_NATIVE_SNAPSHOT config mode=" + mode
                + " intervalMs=" + interval + " dir=" + dir);
        return new RtmNativeStateSnapshotter(mode, interval, dir);
    }

    public Mode getMode() { return mode; }
    public long getIntervalMs() { return intervalMs; }
    public String getBaseDir() { return baseDir; }

    /**
     * Hydrate {@code stateByKey} from a previous snapshot for this partition,
     * if one exists. Called once at task start. No-op when mode == NONE or
     * no snapshot file exists yet (cold start).
     */
    public void hydrateIfPresent(Map<String, State> stateByKey) {
        if (mode == Mode.NONE) return;
        ensurePath();
        if (snapshotPath == null || !Files.exists(snapshotPath)) {
            System.out.println("RTM_NATIVE_SNAPSHOT cold-start partition=" + partitionId
                    + " path=" + snapshotPath);
            this.lastSnapshotMs = System.currentTimeMillis();
            return;
        }
        long t0 = System.nanoTime();
        try (ObjectInputStream in = new ObjectInputStream(
                new BufferedInputStream(Files.newInputStream(snapshotPath)))) {
            Object obj = in.readObject();
            if (obj instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, State> loaded = (Map<String, State>) obj;
                stateByKey.putAll(loaded);
                long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
                System.out.println("RTM_NATIVE_SNAPSHOT hydrate partition=" + partitionId
                        + " keys=" + loaded.size()
                        + " elapsed_ms=" + elapsedMs
                        + " path=" + snapshotPath);
            }
        } catch (IOException | ClassNotFoundException | ClassCastException e) {
            System.err.println("RTM_NATIVE_SNAPSHOT hydrate failed partition=" + partitionId
                    + " path=" + snapshotPath + " err=" + e);
        }
        this.lastSnapshotMs = System.currentTimeMillis();
    }

    /**
     * If the snapshot interval has elapsed since the last successful write,
     * take a defensive copy of {@code stateByKey} and hand it to the
     * background writer. The hot path stalls only for the duration of the
     * copy (a few ms even at 100k keys), not the fsync.
     *
     * If a previous snapshot is still being written (i.e. the PVC is slow
     * and the interval is short), we DROP this snapshot rather than queue
     * it. Queuing would defeat the purpose: it would let the background
     * worker accumulate stale state copies and eventually OOM. Dropped
     * snapshots are counted so we can tell from the logs whether the
     * background writer is keeping up.
     */
    public void maybeSnapshot(Map<String, State> stateByKey) {
        if (mode == Mode.NONE) return;
        long now = System.currentTimeMillis();
        if (now - lastSnapshotMs < intervalMs) return;
        ensurePath();
        if (snapshotPath == null) return;
        ensureWriterThread();

        // Backpressure: drop if a write is still in flight. The background
        // worker holds the most recent successful snapshot; dropping does
        // not lose any data the next snapshot would not also capture.
        if (!writeInFlight.compareAndSet(false, true)) {
            long dropped = droppedDueToBackpressure.incrementAndGet();
            if ((dropped & 31L) == 1L) {
                System.err.println("RTM_NATIVE_SNAPSHOT backpressure partition=" + partitionId
                        + " dropped_so_far=" + dropped
                        + " (write is slower than intervalMs=" + intervalMs + ")");
            }
            // Treat as "attempted" so we do not immediately retry next call.
            this.lastSnapshotMs = now;
            return;
        }

        // Defensive copy on the hot path. O(n) over the HashMap but cheap
        // (~ms even for 10^5 keys) — orders of magnitude faster than the
        // serialize + fsync the writer thread will do.
        final HashMap<String, State> copy = new HashMap<>(stateByKey);
        final long snapshotStartedMs = now;
        this.lastSnapshotMs = now;

        writerExecutor.execute(() -> {
            try {
                writeSnapshot(copy, snapshotStartedMs);
            } finally {
                writeInFlight.set(false);
            }
        });
    }

    /**
     * Force a snapshot immediately, bypassing interval gating. Used as a
     * task-end flush so short-lived tasks still persist at least one
     * snapshot. Runs SYNCHRONOUSLY because the task is shutting down and
     * we must complete the write before the executor exits.
     */
    public void snapshotNow(Map<String, State> stateByKey) {
        if (mode == Mode.NONE) return;
        ensurePath();
        if (snapshotPath == null) return;
        // Synchronous (task-end flush).
        writeSnapshot(new HashMap<>(stateByKey), System.currentTimeMillis());
    }

    /**
     * Best-effort shutdown of the background writer. Should be called when
     * the {@code mapPartitions} iterator is exhausted or the task is being
     * cancelled. Idempotent.
     */
    public void shutdown() {
        if (writerExecutor == null) return;
        writerExecutor.shutdown();
    }

    /**
     * Visible-for-test: block until any in-flight background snapshot has
     * completed. Returns immediately if no writer thread was ever started
     * or if no snapshot is currently being written.
     */
    void waitForPendingWrites(long timeoutMs) {
        if (writeInFlight == null) return;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (writeInFlight.get() && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(2); } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void ensureWriterThread() {
        if (writerExecutor != null) return;
        writeInFlight = new AtomicBoolean(false);
        droppedDueToBackpressure = new AtomicLong(0L);
        writeCounter = new AtomicLong(0L);
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "rtm-snap-p" + partitionId);
            t.setDaemon(true);
            return t;
        };
        writerExecutor = Executors.newSingleThreadExecutor(tf);
        // First-write marker is unthrottled so we always know snapshotting
        // is alive — even before LOG_EVERY_NTH_WRITE writes have completed.
        System.out.println("RTM_NATIVE_SNAPSHOT writer-thread-started partition=" + partitionId
                + " intervalMs=" + intervalMs + " dir=" + baseDir);
    }

    private void ensurePath() {
        if (snapshotPath != null) return;
        TaskContext ctx;
        try {
            ctx = TaskContext.get();
        } catch (Throwable t) {
            ctx = null;
        }
        partitionId = (ctx == null) ? 0 : ctx.partitionId();
        Path dir = Paths.get(baseDir);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            System.err.println("RTM_NATIVE_SNAPSHOT mkdir failed dir=" + dir + " err=" + e);
            return;
        }
        snapshotPath = dir.resolve(String.format(Locale.ROOT, "partition-%05d.snap", partitionId));
    }

    /**
     * Serialize {@code copy} and atomically replace the snapshot file with
     * an fsync barrier in between. Called either from the background writer
     * thread (periodic snapshots) or synchronously from the data-path
     * thread (task-end flush).
     */
    private void writeSnapshot(HashMap<String, State> copy, long now) {
        long t0 = System.nanoTime();
        Path tmp = snapshotPath.resolveSibling(snapshotPath.getFileName().toString() + ".tmp");
        try (ObjectOutputStream out = new ObjectOutputStream(
                new BufferedOutputStream(Files.newOutputStream(tmp,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE)))) {
            out.writeObject(copy);
            out.flush();
        } catch (IOException e) {
            System.err.println("RTM_NATIVE_SNAPSHOT write failed partition=" + partitionId
                    + " err=" + e);
            return;
        }
        // fsync the file so post-crash recovery sees a complete snapshot.
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
            ch.force(true);
        } catch (IOException e) {
            System.err.println("RTM_NATIVE_SNAPSHOT fsync failed partition=" + partitionId
                    + " err=" + e);
        }
        try {
            Files.move(tmp, snapshotPath,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicErr) {
            // ATOMIC_MOVE not supported on some FUSE filesystems → fall back.
            try {
                Files.move(tmp, snapshotPath, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                System.err.println("RTM_NATIVE_SNAPSHOT rename failed partition=" + partitionId
                        + " err=" + e);
                return;
            }
        }
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        // Throttle to 1-in-N writes (per partition) to avoid log spam at
        // short intervals while still emitting steady liveness evidence.
        long n = (writeCounter == null) ? 1L : writeCounter.incrementAndGet();
        if (n == 1L || (n % LOG_EVERY_NTH_WRITE) == 0L) {
            System.out.println("RTM_NATIVE_SNAPSHOT write partition=" + partitionId
                    + " seq=" + n
                    + " keys=" + copy.size()
                    + " elapsed_ms=" + elapsedMs
                    + " path=" + snapshotPath);
        }
    }

    private static String orDefault(String v, String def) {
        return (v == null || v.isBlank()) ? def : v;
    }
}
