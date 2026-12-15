package com.dynatrace.research.shufflebench;

import org.rocksdb.BlockBasedTableConfig;
import org.rocksdb.Checkpoint;
import org.rocksdb.LRUCache;
import org.rocksdb.Options;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteBatchWithIndex;
import org.rocksdb.WriteBufferManager;
import org.rocksdb.WriteOptions;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Executor-side embedded RocksDB state store for the rtm-native-shuffle counter
 * stage. Mirrors the behaviour of Spark's {@code RocksDBStateStoreProvider} used
 * by the spark-mb-tws and spark-rtm-filter-mb-aggregate arms:
 *
 * <ul>
 *   <li>One RocksDB instance per Spark partition, working dir on node-local disk.
 *   <li>Reads go through {@code WriteBatchWithIndex.getFromBatchAndDB} so
 *       uncommitted puts in the current batch are visible.
 *   <li>Every {@code commit()} writes the batch to the DB, streams the changelog
 *       to EFS, and clears the batch — identical to Spark's per-micro-batch commit.
 *   <li>Every {@code minDeltasForSnapshot} versions a background thread uploads
 *       a RocksDB checkpoint (incremental SST copy) to EFS.
 *   <li>A separate 60-second maintenance timer runs the retention sweep, mirroring
 *       Spark's {@code RocksDB.doMaintenance()}.
 * </ul>
 *
 * <p>Key/value encoding: keys are raw UTF-8 bytes; values are the raw
 * {@code State.getData()} byte array. Spark uses UnsafeRow wrappers adding
 * ~16–20 bytes of header — omitted here as a constant &lt;0.3% overhead on an
 * 8192-byte value. See class-level note in {@link RtmNativeRocksDbConfig}.
 */
public final class RtmNativeRocksDbStateStore implements AutoCloseable {

    static { RocksDB.loadLibrary(); }

    // JVM-wide set of open stores so the shutdown hook can close them all.
    /** Upper bound on how long close() waits for an in-flight native checkpoint. */
    private static final long SNAPSHOT_DRAIN_TIMEOUT_SEC = 60;

    private static final Set<RtmNativeRocksDbStateStore> OPEN_STORES =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final AtomicBoolean SHUTDOWN_HOOK_REGISTERED = new AtomicBoolean(false);

    private final RtmNativeRocksDbConfig cfg;
    private final int partitionId;
    private final Path localPartDir;
    private final Path durablePartDir;

    private RocksDB db;
    // ── Shared RocksDB memory pool (one per executor JVM) ────────────────────
    // Flink bounds RocksDB with a single managed-memory pool shared by every slot
    // (RocksDBSharedResources); this is the same arrangement. Allocating a cache
    // per partition instead makes the executor's native footprint a function of
    // how many partitions the scheduler co-locates, which is exactly what produced
    // the OOMKills — and forced the per-partition cache down to a size far smaller
    // than one partition's state. Sharing makes the ceiling independent of
    // placement, so the pool can be sized for the working set.
    //
    // Deliberately never closed: the pool outlives individual stores and closing it
    // from one store's close() would free native memory another partition's open DB
    // is still using. The JVM reclaims it on exit.
    private static final Object SHARED_MEM_LOCK = new Object();
    private static LRUCache sharedBlockCache;
    private static WriteBufferManager sharedWriteBufferManager;

    private static void ensureSharedMemory(RtmNativeRocksDbConfig cfg) {
        synchronized (SHARED_MEM_LOCK) {
            if (sharedBlockCache != null) return;
            long totalBytes = cfg.sharedMemoryMb * 1024L * 1024L;
            long writeBufferBytes = Math.max(1L, (long) (totalBytes * cfg.writeBufferRatio));
            sharedBlockCache = new LRUCache(totalBytes);
            // Charging memtables to the same cache makes the pool a true ceiling for
            // cache + memtables together, rather than two budgets that each grow.
            sharedWriteBufferManager = new WriteBufferManager(writeBufferBytes, sharedBlockCache);
            System.out.println("RTM_ROCKSDB shared-memory-pool"
                    + " total_mb=" + cfg.sharedMemoryMb
                    + " write_buffer_mb=" + (writeBufferBytes / (1024L * 1024L)));
        }
    }
    private WriteBatchWithIndex writeBatch;
    private final ReadOptions readOptions = new ReadOptions();
    private final WriteOptions writeOptions = new WriteOptions();

    private long version = 0;

    // Per-batch counters (reset each commit).
    private int putsThisBatch = 0;
    private long changelogBytesThisBatch = 0;

    /** Bytes staged in the current write batch, reset on every spill and on commit. */
    private long writeBatchBytes = 0;
    private long spilledBatches = 0;

    /**
     * Spill the write batch into the DB once it holds this many bytes. 16 MB keeps the
     * worst case (every partition on one executor) at 4 x 16 MB, which the pod's native
     * budget absorbs alongside the block caches and memtables.
     */
    private static final long WRITE_BATCH_FLUSH_BYTES = 16L * 1024 * 1024;
    private long commitCount = 0;

    // Changelog (one .tmp file open between commits, renamed at commit).
    private DataOutputStream changelogDos;
    // changelogChannel removed: we no longer call force(true) per commit (see commit() comment)
    private Path changelogTmpPath;

    // Background snapshot (AtomicBoolean writeInFlight pattern from RtmNativeStateSnapshotter).
    private ExecutorService snapshotExecutor;
    private final AtomicBoolean snapshotInFlight = new AtomicBoolean(false);
    private final AtomicLong droppedSnapshots = new AtomicLong(0);

    // Maintenance (retention sweep every 60 s — same cadence as Spark's doMaintenance).
    private ScheduledExecutorService maintenanceExecutor;

    private RtmNativeRocksDbStateStore(RtmNativeRocksDbConfig cfg, int partitionId) {
        this.cfg = cfg;
        this.partitionId = partitionId;
        this.localPartDir  = Paths.get(cfg.localDir,  String.format("partition-%05d", partitionId));
        this.durablePartDir = Paths.get(cfg.durableDir, String.format("partition-%05d", partitionId));
    }

    /**
     * Open (or recover) the store for {@code partitionId}. Registers a JVM
     * shutdown hook on first call so all stores flush cleanly on executor teardown.
     */
    public static RtmNativeRocksDbStateStore open(RtmNativeRocksDbConfig cfg, int partitionId)
            throws IOException, RocksDBException {
        RtmNativeRocksDbStateStore store = new RtmNativeRocksDbStateStore(cfg, partitionId);
        try {
            store.initialize();
        } catch (Throwable t) {
            // initialize() may already have allocated native objects (block cache,
            // db handle). Those are not reclaimed by GC, and the store never reaches
            // OPEN_STORES, so without this the native memory is orphaned for the life
            // of the executor — a few task retries then OOM-kill the pod.
            try { store.close(); } catch (Exception suppressed) { t.addSuppressed(suppressed); }
            throw t;
        }
        OPEN_STORES.add(store);
        if (SHUTDOWN_HOOK_REGISTERED.compareAndSet(false, true)) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                for (RtmNativeRocksDbStateStore s : OPEN_STORES) {
                    try { s.close(); } catch (Exception e) { /* best-effort on shutdown */ }
                }
            }, "rtm-rocksdb-shutdown"));
        }
        return store;
    }

    // ── Initialisation ──────────────────────────────────────────────────────

    private void initialize() throws IOException, RocksDBException {
        // The local dir is scratch: it is always rebuilt from durable storage below.
        // Wipe it first because a container restart keeps the pod's /tmp, so SSTs left
        // truncated by the previous (killed) executor would otherwise be reused and
        // fail RocksDB.open with "Sst file size mismatch".
        deleteRecursively(localPartDir);
        Files.createDirectories(localPartDir);
        Files.createDirectories(durablePartDir);

        this.version = hydrateIfPresent();  // opens this.db if snapshot found

        if (db == null) {
            Options opts = buildOptions();
            try {
                db = RocksDB.open(opts, localPartDir.toString());
            } finally {
                opts.close();
            }
        }

        writeBatch = new WriteBatchWithIndex();
        writeOptions.setDisableWAL(true);   // WAL disabled; changelog is the write-ahead log.

        if (cfg.changelogEnabled) {
            openNextChangelog();
        }

        startBackgroundThreads();
    }

    private Options buildOptions() {
        ensureSharedMemory(cfg);
        BlockBasedTableConfig table = new BlockBasedTableConfig()
                .setBlockCache(sharedBlockCache)
                .setFormatVersion(cfg.formatVersion)
                // Index and filter blocks otherwise live outside the cache and grow
                // with the SST count, so the pool would not actually be the ceiling.
                // Routing them through it keeps the bound honest; pinning L0's copies
                // keeps the blocks consulted on every read from being evicted.
                .setCacheIndexAndFilterBlocks(true)
                .setCacheIndexAndFilterBlocksWithHighPriority(true)
                .setPinL0FilterAndIndexBlocksInCache(true);
        return new Options()
                .setCreateIfMissing(true)
                .setTableFormatConfig(table)
                // Bounds memtables across every partition in this JVM, so co-located
                // partitions share one budget instead of each adding their own.
                .setWriteBufferManager(sharedWriteBufferManager)
                .setWriteBufferSize(cfg.writeBufferMb * 1024L * 1024L)
                .setMaxWriteBufferNumber(cfg.maxWriteBuffers)
                // More L0 files accumulate per epoch than the defaults assume; raise
                // the triggers so compaction can drain them without stalling writes.
                .setLevel0SlowdownWritesTrigger(40)
                .setLevel0StopWritesTrigger(64)
                .setAvoidFlushDuringShutdown(true);
    }

    private void startBackgroundThreads() {
        snapshotExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "rtm-rocksdb-snap-p" + partitionId);
            t.setDaemon(true);
            return t;
        });
        maintenanceExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "rtm-rocksdb-maint-p" + partitionId);
            t.setDaemon(true);
            return t;
        });
        maintenanceExecutor.scheduleAtFixedRate(this::runRetentionSweep, 60, 60, TimeUnit.SECONDS);
    }

    // ── Public API ───────────────────────────────────────────────────────────

    /**
     * Read state for key. Reads through the current write batch so uncommitted
     * puts are visible — matching Spark's {@code WriteBatchWithIndex.getFromBatchAndDB}.
     */
    public byte[] get(String key) {
        byte[] kBytes = key.getBytes(StandardCharsets.UTF_8);
        try {
            return writeBatch.getFromBatchAndDB(db, readOptions, kBytes);
        } catch (RocksDBException e) {
            throw new RuntimeException("RTM_ROCKSDB get failed partition=" + partitionId, e);
        }
    }

    /**
     * Stage a put into the current write batch and append to the open changelog.
     * The changelog file is not finalised until {@link #commit()}. The write batch is
     * spilled into the DB once it exceeds {@link #WRITE_BATCH_FLUSH_BYTES}; see below.
     */
    public void put(String key, byte[] value) {
        byte[] kBytes = key.getBytes(StandardCharsets.UTF_8);
        try {
            writeBatch.put(kBytes, value);
            writeBatchBytes += (long) kBytes.length + value.length;
            if (cfg.changelogEnabled) {
                // Record layout: [4B keyLen][key UTF-8][4B valLen][val]
                changelogDos.writeInt(kBytes.length);
                changelogDos.write(kBytes);
                changelogDos.writeInt(value.length);
                changelogDos.write(value);
                changelogBytesThisBatch += 4L + kBytes.length + 4L + value.length;
            }
            putsThisBatch++;
            // WriteBatchWithIndex is native memory, invisible to -Xmx, and held until
            // commit. An epoch's worth of 8 KB values reached ~94 MB per partition, and
            // all Kafka partitions can land on one executor, so the unbounded batch
            // alone could add ~400 MB and OOM-kill the pod. Spilling early is
            // transparent: getFromBatchAndDB() consults the DB as well as the batch, so
            // a flushed key still reads back, and durability comes from the changelog
            // (already appended above) plus the snapshot — not from batch residency.
            // A partial spill left by a failed task is discarded anyway, because
            // initialize() wipes the local dir and re-hydrates from durable storage.
            if (writeBatchBytes >= WRITE_BATCH_FLUSH_BYTES) {
                db.write(writeOptions, writeBatch);
                writeBatch.clear();
                writeBatchBytes = 0;
                spilledBatches++;
            }
        } catch (RocksDBException | IOException e) {
            throw new RuntimeException("RTM_ROCKSDB put failed partition=" + partitionId, e);
        }
    }

    /**
     * Commit the current batch synchronously — one call per RTM coordination boundary,
     * mirroring Spark's per-micro-batch {@code RocksDB.commit()}.
     *
     * <ol>
     *   <li>Write batch to DB.
     *   <li>Flush, fsync, and atomically rename the changelog .tmp file.
     *   <li>Clear batch, bump version, open next changelog .tmp.
     *   <li>Hand a snapshot to the background thread every minDeltasForSnapshot versions.
     *   <li>Optionally compact (always false; implemented for completeness).
     * </ol>
     */
    public void commit() throws IOException, RocksDBException {
        long t0 = System.nanoTime();

        // 1. Write batch to DB.
        db.write(writeOptions, writeBatch);

        // 2. Flush and finalise changelog.
        // Write a completion sentinel (Integer.MIN_VALUE) so hydrateIfPresent() can
        // distinguish a fully-written changelog from one truncated by a crash.
        // No explicit fsync: changelogs are on EFS (NFS) and NFSv4 CLOSE commits
        // pending writes to stable storage (close-to-open consistency), so the
        // force(true) it replaces was redundant. It is not a throughput fix — EFS
        // measured 308 MB/s sequential and 670 ms for 94 MB in 64 KB chunks, so this
        // path was never the bottleneck. The sentinel guards against partial
        // changelogs, so a hard crash loses at most the in-flight NFS buffer and
        // recovery falls back to a snapshot at most minDeltasForSnapshot batches old.
        if (cfg.changelogEnabled && changelogDos != null) {
            changelogDos.writeInt(Integer.MIN_VALUE);
            changelogDos.flush();
            changelogDos.close();   // NFS CLOSE commits data; no explicit fsync needed
            changelogDos = null;
        }

        // 3. Reset for next batch.
        int puts  = putsThisBatch;
        long bytes = changelogBytesThisBatch;
        long spills = spilledBatches;
        writeBatch.clear();
        long committedVersion = version;
        version++;
        putsThisBatch = 0;
        changelogBytesThisBatch = 0;
        writeBatchBytes = 0;
        spilledBatches = 0;

        if (cfg.changelogEnabled) {
            openNextChangelog();
        }

        // 4. Maybe snapshot.
        if (version % cfg.minDeltasForSnapshot == 0) {
            triggerSnapshot(version);
        }

        // 5. Maybe compact (always false in practice).
        if (cfg.compactOnCommit) {
            db.compactRange();
        }

        // 6. Throttled commit log (1 in 10).
        commitCount++;
        if (commitCount == 1 || commitCount % 10 == 0) {
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            System.out.println("RTM_ROCKSDB commit"
                    + " partition=" + partitionId
                    + " version=" + committedVersion
                    + " puts=" + puts
                    + " changelog_bytes=" + bytes
                    + " batch_spills=" + spills
                    + " elapsed_ms=" + elapsedMs);
        }
    }

    public long version() { return version; }

    @Override
    public void close() {
        OPEN_STORES.remove(this);
        if (maintenanceExecutor != null) {
            maintenanceExecutor.shutdownNow();
        }
        if (snapshotExecutor != null) {
            // An in-flight snapshot sits inside native RocksDB code that holds `db` and
            // is writing SSTs to durable storage. Native calls do not observe interrupts,
            // so shutdownNow() here would let the db.close() below free memory the
            // checkpoint is still writing through: SIGSEGV, and a truncated SST left on
            // durable storage that poisons every later restore. Wait for it instead.
            snapshotExecutor.shutdown();
            try {
                if (!snapshotExecutor.awaitTermination(SNAPSHOT_DRAIN_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                    System.err.println("RTM_ROCKSDB snapshot-drain-timeout partition=" + partitionId
                            + " after_sec=" + SNAPSHOT_DRAIN_TIMEOUT_SEC);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        try {
            if (changelogDos != null) {
                changelogDos.close();
                changelogDos = null;
            }
        } catch (IOException e) {
            System.err.println("RTM_ROCKSDB close changelog failed partition=" + partitionId + ": " + e);
        }
        if (writeBatch  != null) { writeBatch.close();  writeBatch  = null; }
        if (readOptions != null) { readOptions.close();  }
        if (writeOptions != null) { writeOptions.close(); }
        if (db          != null) { db.close();          db          = null; }
        // sharedBlockCache / sharedWriteBufferManager are intentionally not closed:
        // they are shared with every other partition open in this JVM.
    }

    // ── Changelog ────────────────────────────────────────────────────────────

    private void openNextChangelog() throws IOException {
        if (changelogDos != null) {
            try { changelogDos.close(); } catch (IOException ignored) {}
        }
        // Write directly to the final filename — no .tmp rename on EFS/NFS where
        // rename() of a newly-created file returns ENOENT even after close().
        // Completeness is signalled by a sentinel written at commit time instead.
        changelogTmpPath = durablePartDir.resolve(version + ".changelog");
        FileOutputStream fos = new FileOutputStream(changelogTmpPath.toFile());
        changelogDos = new DataOutputStream(new BufferedOutputStream(fos, 64 * 1024));
    }

    // ── Background snapshot ───────────────────────────────────────────────────

    private void triggerSnapshot(long snapshotVersion) {
        if (!snapshotInFlight.compareAndSet(false, true)) {
            long dropped = droppedSnapshots.incrementAndGet();
            if ((dropped & 31L) == 1L) {
                System.err.println("RTM_ROCKSDB snapshot-backpressure partition=" + partitionId
                        + " dropped_so_far=" + dropped);
            }
            return;
        }
        snapshotExecutor.execute(() -> {
            try {
                doSnapshot(snapshotVersion);
            } finally {
                snapshotInFlight.set(false);
            }
        });
    }

    private void doSnapshot(long snapshotVersion) {
        long t0 = System.nanoTime();
        Path localCkptDir = localPartDir.resolve("ckpt-" + snapshotVersion);
        try {
            // 1. Hardlink SSTs into local checkpoint dir.
            try (Checkpoint ckpt = Checkpoint.create(db)) {
                ckpt.createCheckpoint(localCkptDir.toString());
            }

            // 2+3. Copy SSTs + CURRENT + MANIFEST + OPTIONS to durable v<V>/.
            // Each version's SSTs live exclusively in their own v<V>/ directory so
            // there is no shared sst/ pool that a concurrent executor on a different
            // generation could corrupt with a same-named, same-size, wrong-unique-ID SST.
            // Cross-run version-number collisions are eliminated by the per-run runId
            // subdirectory in durableDir — each container start writes into its own
            // EFS namespace, so v<V>/ names never clash across runs.
            int newSsts = 0;
            long newBytes = 0;
            Path vDir = durablePartDir.resolve("v" + snapshotVersion);
            Files.createDirectories(vDir);
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(localCkptDir)) {
                for (Path p : ds) {
                    String name = p.getFileName().toString();
                    boolean isSst = name.endsWith(".sst");
                    boolean isControl = name.equals("CURRENT")
                            || name.startsWith("MANIFEST-")
                            || name.startsWith("OPTIONS-");
                    if (!isSst && !isControl) continue;
                    Path dst = vDir.resolve(name);
                    Files.copy(p, dst, StandardCopyOption.REPLACE_EXISTING);
                    if (isSst) {
                        long srcSize = Files.size(p);
                        if (Files.size(dst) != srcSize) {
                            throw new IOException("short SST copy " + name
                                    + " expected=" + srcSize + " actual=" + Files.size(dst));
                        }
                        newSsts++;
                        newBytes += srcSize;
                    }
                }
            }

            // 4. Write <V>.meta: one SST filename per line, plus the MANIFEST name.
            Path metaTmp = durablePartDir.resolve(snapshotVersion + ".meta.tmp");
            StringBuilder metaContent = new StringBuilder();
            // "<name>\t<size>" so restore can reject a truncated SST instead of
            // handing it to RocksDB and crash-looping the executor.
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(localCkptDir, "*.sst")) {
                for (Path p : ds) {
                    metaContent.append(p.getFileName()).append('\t')
                            .append(Files.size(p)).append('\n');
                }
            }
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(localCkptDir, "MANIFEST-*")) {
                for (Path p : ds) metaContent.append(p.getFileName()).append('\n');
            }
            Files.writeString(metaTmp, metaContent.toString());
            try (FileChannel fc = FileChannel.open(metaTmp,
                    java.nio.file.StandardOpenOption.WRITE)) {
                fc.force(true);
            }
            atomicRename(metaTmp, durablePartDir.resolve(snapshotVersion + ".meta"));

            // 5. Delete local checkpoint dir.
            deleteRecursively(localCkptDir);

            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            System.out.println("RTM_ROCKSDB snapshot"
                    + " partition=" + partitionId
                    + " version=" + snapshotVersion
                    + " new_ssts=" + newSsts
                    + " bytes=" + newBytes
                    + " elapsed_ms=" + elapsedMs);

        } catch (Exception e) {
            System.err.println("RTM_ROCKSDB snapshot failed partition=" + partitionId
                    + " version=" + snapshotVersion + ": " + e);
            try { deleteRecursively(localCkptDir); } catch (IOException ignored) {}
        }
    }

    // ── Retention sweep (every 60 s) ─────────────────────────────────────────

    private void runRetentionSweep() {
        try {
            long cutoff = version - cfg.minBatchesToRetain;
            if (cutoff <= 0) return;

            int deletedChangelogs = 0;

            if (Files.isDirectory(durablePartDir)) {
                // Delete old changelogs.
                try (DirectoryStream<Path> ds =
                             Files.newDirectoryStream(durablePartDir, "*.changelog")) {
                    for (Path p : ds) {
                        long v = parseLongPrefix(p.getFileName().toString(), ".changelog");
                        if (v >= 0 && v <= cutoff) {
                            Files.deleteIfExists(p);
                            deletedChangelogs++;
                        }
                    }
                }

                // Delete old .meta files and their v<V>/ dirs (SSTs live inside v<V>/ now).
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(durablePartDir, "*.meta")) {
                    for (Path p : ds) {
                        long v = parseLongPrefix(p.getFileName().toString(), ".meta");
                        if (v >= 0 && v <= cutoff) {
                            Files.deleteIfExists(p);
                            Path vDir = durablePartDir.resolve("v" + v);
                            if (Files.isDirectory(vDir)) deleteRecursively(vDir);
                        }
                    }
                }
            }

            System.out.println("RTM_ROCKSDB retention"
                    + " partition=" + partitionId
                    + " deleted_changelogs=" + deletedChangelogs);

        } catch (Exception e) {
            System.err.println("RTM_ROCKSDB retention failed partition=" + partitionId + ": " + e);
        }
    }

    // ── Recovery / hydration ─────────────────────────────────────────────────

    /**
     * Find the highest snapshot and replay any changelogs on top of it.
     * Returns the version to start from (0 on cold start). Opens {@link #db}
     * when a snapshot is found.
     */
    private long hydrateIfPresent() throws IOException, RocksDBException {
        if (!Files.isDirectory(durablePartDir)) {
            logColdStart("no durable dir");
            return 0;
        }

        // Newest snapshot first, then walk back: a snapshot whose SSTs are missing or
        // truncated must be rejected here rather than handed to RocksDB, which would
        // fail the task with "Sst file size mismatch" and crash-loop the executor.
        List<Long> snapshotCandidates = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(durablePartDir, "*.meta")) {
            for (Path p : ds) {
                long v = parseLongPrefix(p.getFileName().toString(), ".meta");
                if (v >= 0) snapshotCandidates.add(v);
            }
        }
        Collections.sort(snapshotCandidates, Collections.reverseOrder());

        long snapshotVersion = -1;
        for (long candidate : snapshotCandidates) {
            String defect = snapshotDefect(candidate);
            if (defect == null) {
                snapshotVersion = candidate;
                break;
            }
            System.err.println("RTM_ROCKSDB snapshot-rejected partition=" + partitionId
                    + " version=" + candidate + " reason=" + defect);
        }

        if (snapshotVersion < 0) {
            // About to open a fresh DB, which restarts SST numbering at 000001. RocksDB
            // file numbers are only unique within one DB, but sst/ is keyed by filename
            // alone, so files left by the previous generation would collide by name while
            // holding unrelated content. The upload dedup then skips the new file
            // whenever the stale one happens to match in size, and the restored MANIFEST
            // fails with "Mismatch in unique ID on table file N". Dropping the old
            // generation's artifacts keeps sst/ owned by exactly one generation.
            purgeDurableSnapshotArtifacts();
        }

        // Collect changelogs to replay (all versions > snapshotVersion; or all if no snapshot).
        List<Long> changelogVersions = new ArrayList<>();
        if (Files.isDirectory(durablePartDir)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(durablePartDir, "*.changelog")) {
                for (Path p : ds) {
                    long v = parseLongPrefix(p.getFileName().toString(), ".changelog");
                    // >= not >: triggerSnapshot() runs after version++, so <V>.meta holds
                    // state through version V-1 and changelog V is not yet in it. Replay is
                    // idempotent (entries are whole key->value records), so an overlap is safe.
                    if (v >= 0 && v >= snapshotVersion) changelogVersions.add(v);
                }
            }
        }
        Collections.sort(changelogVersions);

        if (snapshotVersion < 0 && changelogVersions.isEmpty()) {
            logColdStart("no meta or changelog files");
            return 0;
        }

        long t0 = System.nanoTime();

        if (snapshotVersion >= 0) {
            // Restore snapshot: copy everything from v<V>/ (SSTs + MANIFEST + CURRENT + OPTIONS).
            // snapshotDefect() already verified every SST is present at its recorded size.
            // SSTs and control files are co-located in v<V>/ so there is no shared sst/
            // pool that a concurrent executor on a different generation could corrupt.
            Path vDir = durablePartDir.resolve("v" + snapshotVersion);
            if (Files.isDirectory(vDir)) {
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(vDir)) {
                    for (Path p : ds) {
                        Files.copy(p, localPartDir.resolve(p.getFileName()),
                                StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }

        // Open the DB (from restored checkpoint, or empty if no snapshot).
        Options opts = buildOptions();
        try {
            db = RocksDB.open(opts, localPartDir.toString());
        } finally {
            opts.close();
        }

        long keysReplayed = 0;
        long maxReplayedVersion = -1; // -1 = nothing replayed yet
        WriteOptions replayWo = new WriteOptions();
        boolean replayFailed = false;
        try {
            for (long changelogV : changelogVersions) {
                if (replayFailed) break;
                Path clPath = durablePartDir.resolve(changelogV + ".changelog");
                boolean thisDone = false;
                try (WriteBatch replayBatch = new WriteBatch();
                     DataInputStream dis = new DataInputStream(
                             new BufferedInputStream(Files.newInputStream(clPath)))) {
                    while (true) {
                        int keyLen;
                        try { keyLen = dis.readInt(); } catch (EOFException e) { break; }
                        // Integer.MIN_VALUE is the completion sentinel written by commit().
                        if (keyLen == Integer.MIN_VALUE) { thisDone = true; break; }
                        if (keyLen < 0) break; // corrupt entry, treat as incomplete
                        byte[] k = new byte[keyLen];
                        try { dis.readFully(k); } catch (EOFException e) { break; }
                        int valLen;
                        try { valLen = dis.readInt(); } catch (EOFException e) { break; }
                        if (valLen == -1) {
                            replayBatch.delete(k);
                        } else {
                            byte[] v2 = new byte[valLen];
                            try { dis.readFully(v2); } catch (EOFException e) { break; }
                            replayBatch.put(k, v2);
                            keysReplayed++;
                        }
                    }
                    if (thisDone) {
                        db.write(replayWo, replayBatch);
                        maxReplayedVersion = changelogV;
                    } else {
                        // Incomplete changelog — stop here; later changelogs cannot be applied.
                        replayFailed = true;
                    }
                }
            }
        } finally {
            replayWo.close();
        }

        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        System.out.println("RTM_ROCKSDB hydrate"
                + " partition=" + partitionId
                + " from_version=" + snapshotVersion
                + " replayed_changelogs=" + changelogVersions.size()
                + " keys_replayed=" + keysReplayed
                + " elapsed_ms=" + elapsedMs);

        // Return the next version to write. A replayed changelog V means version V is
        // already durable, so writing resumes at V+1; with nothing replayed the snapshot
        // version is itself the next one (<V>.meta holds state through V-1).
        long nextVersion = (maxReplayedVersion >= 0) ? maxReplayedVersion + 1 : snapshotVersion;
        return Math.max(nextVersion, 0);
    }

    /**
     * Drop every durable artifact belonging to a previous DB generation: the shared
     * {@code sst/} files, the {@code <V>.meta} descriptors and the {@code v<V>/}
     * metadata dirs. Changelogs are deliberately kept — they are generation-independent
     * key/value records and are the only way to recover state once the snapshots are gone.
     */
    private void purgeDurableSnapshotArtifacts() {
        int removed = 0;
        try {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(durablePartDir)) {
                for (Path p : ds) {
                    String name = p.getFileName().toString();
                    if (name.endsWith(".meta") || name.endsWith(".meta.tmp")
                            || (name.startsWith("v") && Files.isDirectory(p))
                            || name.equals("sst")) { // legacy flat sst/ dir (pre-v8 layout)
                        deleteRecursively(p);
                        removed++;
                    }
                }
            }
            System.out.println("RTM_ROCKSDB purge-stale-generation partition=" + partitionId
                    + " removed=" + removed);
        } catch (IOException e) {
            System.err.println("RTM_ROCKSDB purge failed partition=" + partitionId + ": " + e);
        }
    }

    /**
     * SST name to recorded size for a snapshot's {@code .meta}. Lines are
     * "{@code <name>\t<size>}"; a line without a size yields -1 (size unknown).
     */
    private Map<String, Long> readMetaSstSizes(long snapshotVersion) throws IOException {
        Map<String, Long> sizes = new LinkedHashMap<>();
        for (String line : Files.readAllLines(durablePartDir.resolve(snapshotVersion + ".meta"))) {
            line = line.trim();
            if (line.isEmpty()) continue;
            int tab = line.indexOf('\t');
            String name = (tab < 0) ? line : line.substring(0, tab);
            if (!name.endsWith(".sst")) continue;
            long size = -1;
            if (tab >= 0) {
                try {
                    size = Long.parseLong(line.substring(tab + 1).trim());
                } catch (NumberFormatException ignored) {
                    size = -1;
                }
            }
            sizes.put(name, size);
        }
        return sizes;
    }

    /**
     * Returns null when the snapshot is safe to restore, otherwise a short reason.
     * Guards against a snapshot whose SSTs were only partially written to durable
     * storage — restoring one of those makes RocksDB fail on open.
     */
    private String snapshotDefect(long snapshotVersion) {
        try {
            Path vDir = durablePartDir.resolve("v" + snapshotVersion);
            if (!Files.isDirectory(vDir)) return "missing v" + snapshotVersion + " dir";
            if (!Files.exists(vDir.resolve("CURRENT"))) return "missing CURRENT";
            // SSTs live inside v<V>/ (not in a shared sst/ pool) so each snapshot's
            // SSTs can only have been written by the single executor that owned the
            // partition at version V — no cross-generation unique-ID collision possible.
            Map<String, Long> sizes = readMetaSstSizes(snapshotVersion);
            if (sizes.isEmpty()) return "meta lists no SSTs";
            for (Map.Entry<String, Long> e : sizes.entrySet()) {
                Path sst = vDir.resolve(e.getKey());
                if (!Files.exists(sst)) return "missing SST " + e.getKey();
                long expected = e.getValue();
                long actual = Files.size(sst);
                if (expected >= 0 && actual != expected) {
                    return "truncated SST " + e.getKey()
                            + " expected=" + expected + " actual=" + actual;
                }
            }
            return null;
        } catch (IOException e) {
            return "meta unreadable: " + e;
        }
    }

    private void logColdStart(String reason) {
        System.out.println("RTM_ROCKSDB hydrate partition=" + partitionId
                + " from_version=0 replayed_changelogs=0 keys_replayed=0 elapsed_ms=0"
                + " (cold start: " + reason + ")");
    }

    // ── Utilities ────────────────────────────────────────────────────────────

    /** Parse the numeric prefix before {@code suffix} from a filename, or -1 on failure. */
    static long parseLongPrefix(String filename, String suffix) {
        if (!filename.endsWith(suffix)) return -1;
        try {
            return Long.parseLong(filename.substring(0, filename.length() - suffix.length()));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void atomicRename(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            // Fallback for FUSE filesystems (same fallback as RtmNativeStateSnapshotter).
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        if (!Files.isDirectory(dir)) {
            Files.deleteIfExists(dir);
            return;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                if (Files.isDirectory(p)) deleteRecursively(p);
                else Files.deleteIfExists(p);
            }
        }
        Files.deleteIfExists(dir);
    }
}
