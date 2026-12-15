package com.dynatrace.research.shufflebench;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.RocksDBException;

import java.io.DataInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class RtmNativeRocksDbStateStoreTest {

    @TempDir Path localBase;
    @TempDir Path durableBase;

    private RtmNativeRocksDbConfig cfg;
    private RtmNativeRocksDbStateStore store;

    @BeforeEach
    void setup() {
        cfg = makeConfig(localBase, durableBase, /*minDeltas*/ 10, /*retain*/ 5);
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            store.close();
            store = null;
        }
    }

    // ── §6.1 put/get round-trip before commit reads through write batch ───────

    @Test
    void putGetRoundTripBeforeCommit() throws IOException, RocksDBException {
        store = RtmNativeRocksDbStateStore.open(cfg, 0);
        store.put("alpha", bytes("v1"));
        // Should be visible through WriteBatchWithIndex before commit.
        assertThat(store.get("alpha")).isEqualTo(bytes("v1"));
        assertThat(store.get("missing")).isNull();
    }

    // ── commit persists; fresh open sees the values ───────────────────────────

    @Test
    void commitPersistsAndFreshOpenSeesValues() throws IOException, RocksDBException {
        store = RtmNativeRocksDbStateStore.open(cfg, 0);
        store.put("k1", bytes("v1"));
        store.put("k2", bytes("v2"));
        store.commit();
        store.close();
        store = null;

        // Reopen — cold start reads the changelog.
        store = RtmNativeRocksDbStateStore.open(cfg, 0);
        assertThat(store.get("k1")).isEqualTo(bytes("v1"));
        assertThat(store.get("k2")).isEqualTo(bytes("v2"));
    }

    // ── changelog file appears per commit with expected byte layout ───────────

    @Test
    void changelogFileAppearsAfterCommit() throws IOException, RocksDBException {
        store = RtmNativeRocksDbStateStore.open(cfg, 0);
        byte[] key = "hello".getBytes(StandardCharsets.UTF_8);
        byte[] val = new byte[]{1, 2, 3};
        store.put("hello", val);
        long versionBefore = store.version(); // 0 before first commit
        store.commit();

        Path durablePartDir = durableBase.resolve("partition-00000");
        Path changelog = durablePartDir.resolve(versionBefore + ".changelog");
        assertThat(changelog).exists();

        // Parse and verify layout: [4B keyLen][key][4B valLen][val]
        try (DataInputStream dis = new DataInputStream(Files.newInputStream(changelog))) {
            int kLen = dis.readInt();
            assertThat(kLen).isEqualTo(key.length);
            byte[] k = new byte[kLen];
            dis.readFully(k);
            assertThat(k).isEqualTo(key);
            int vLen = dis.readInt();
            assertThat(vLen).isEqualTo(val.length);
            byte[] v = new byte[vLen];
            dis.readFully(v);
            assertThat(v).isEqualTo(val);
        }
    }

    // ── snapshot layout: SSTs self-contained per-version, no shared pool ────────

    /**
     * SSTs live inside v&lt;V&gt;/ alongside MANIFEST and CURRENT. There is no shared
     * flat sst/ pool, so a second executor writing the same-named SST at the same
     * size can never silently leave a stale file that makes the MANIFEST fail with
     * "Mismatch in unique ID on table file N".
     *
     * <p>Additionally: a legacy sst/ directory left by pre-v8 code must be purged
     * on a cold open so it cannot interfere with the new layout.
     */
    @Test
    void snapshotSstsArePerVersionAndLegacySstDirIsPurgedOnColdStart()
            throws IOException, RocksDBException {
        store = RtmNativeRocksDbStateStore.open(cfg, 0);
        for (int i = 0; i < 25; i++) {
            store.put("gen1-" + i, bytes("v1-" + i));
            store.commit();
        }
        store.close();
        store = null;

        Path partDir = durableBase.resolve(String.format("partition-%05d", 0));

        // v<V>/ dirs must exist and each must contain SSTs — no shared sst/ pool.
        List<String> vDirs = listNames(partDir).stream()
                .filter(n -> n.startsWith("v")).collect(java.util.stream.Collectors.toList());
        assertThat(vDirs).as("at least one v<V>/ snapshot dir must exist").isNotEmpty();
        for (String vDir : vDirs) {
            List<String> ssts = listNames(partDir.resolve(vDir)).stream()
                    .filter(n -> n.endsWith(".sst")).collect(java.util.stream.Collectors.toList());
            assertThat(ssts).as(vDir + " must contain SSTs").isNotEmpty();
        }
        // No shared sst/ pool should exist.
        assertThat(Files.isDirectory(partDir.resolve("sst")))
                .as("shared sst/ pool must not exist in v8+ layout")
                .isFalse();

        // Simulate a legacy sst/ directory left by pre-v8 code.
        Path legacySstDir = partDir.resolve("sst");
        Files.createDirectories(legacySstDir);
        Files.writeString(legacySstDir.resolve("000001.sst"), "fake");

        // Drop snapshot descriptors (meta + v<V>/ dirs) to force a cold open.
        for (String name : listNames(partDir)) {
            if (name.endsWith(".meta") || name.startsWith("v")) {
                deleteTree(partDir.resolve(name));
            }
        }

        // Cold open: changelogs replayed, legacy sst/ dir purged.
        store = RtmNativeRocksDbStateStore.open(cfg, 0);

        assertThat(Files.isDirectory(legacySstDir))
                .as("legacy sst/ dir must be purged on cold start")
                .isFalse();

        for (int i = 0; i < 25; i++) {
            assertThat(store.get("gen1-" + i))
                    .as("gen1-" + i + " should survive the generation change via changelogs")
                    .isEqualTo(bytes("v1-" + i));
        }

        // Build a snapshot in the new generation, then reopen from it.
        for (int i = 0; i < 25; i++) {
            store.put("gen2-" + i, bytes("v2-" + i));
            store.commit();
        }
        store.close();
        store = null;

        store = RtmNativeRocksDbStateStore.open(cfg, 0);
        for (int i = 0; i < 25; i++) {
            assertThat(store.get("gen2-" + i))
                    .as("gen2-" + i + " should be readable after restore")
                    .isEqualTo(bytes("v2-" + i));
        }
    }

    private static List<String> listNames(Path dir) throws IOException {
        List<String> names = new ArrayList<>();
        if (!Files.isDirectory(dir)) return names;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) names.add(p.getFileName().toString());
        }
        return names;
    }

    private static void deleteTree(Path path) throws IOException {
        if (!Files.exists(path)) return;
        if (Files.isDirectory(path)) {
            for (String child : listNames(path)) deleteTree(path.resolve(child));
        }
        Files.deleteIfExists(path);
    }

    // ── kill-and-reopen mid-sequence replays changelogs correctly ─────────────

    @Test
    void killAndReopenReplaysChangelogs() throws IOException, RocksDBException {
        store = RtmNativeRocksDbStateStore.open(cfg, 0);
        // 25 commits with different keys
        for (int i = 0; i < 25; i++) {
            store.put("key-" + i, bytes("val-" + i));
            store.commit();
        }
        store.close();
        store = null;

        // Reopen — hydrate from snapshot + changelogs.
        store = RtmNativeRocksDbStateStore.open(cfg, 0);
        for (int i = 0; i < 25; i++) {
            assertThat(store.get("key-" + i))
                    .as("key-" + i + " should survive kill-and-reopen")
                    .isEqualTo(bytes("val-" + i));
        }
    }

    // ── .meta file appears every minDeltasForSnapshot commits and not otherwise ─

    @Test
    void metaAppearsEveryMinDeltasForSnapshot() throws IOException, RocksDBException, InterruptedException {
        int minDeltas = 5;
        cfg = makeConfig(localBase, durableBase, minDeltas, 100);
        store = RtmNativeRocksDbStateStore.open(cfg, 0);

        // First 5 commits trigger snapshot at version 5.
        for (int i = 0; i < 5; i++) {
            store.put("k" + i, bytes("v" + i));
            store.commit();
        }
        // Wait for v5 snapshot to complete before triggering v10 — avoids backpressure drop.
        waitForSnapshotExec(store, 5, TimeUnit.SECONDS);

        // Next 5 commits trigger snapshot at version 10.
        for (int i = 5; i < 10; i++) {
            store.put("k" + i, bytes("v" + i));
            store.commit();
        }
        waitForSnapshotExec(store, 5, TimeUnit.SECONDS);

        // 2 more commits; no snapshot yet (version 12 is not a multiple of 5).
        for (int i = 10; i < 12; i++) {
            store.put("k" + i, bytes("v" + i));
            store.commit();
        }

        Path durablePartDir = durableBase.resolve("partition-00000");
        Set<Long> metaVersions = new HashSet<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(durablePartDir, "*.meta")) {
            for (Path p : ds) {
                long v = RtmNativeRocksDbStateStore.parseLongPrefix(
                        p.getFileName().toString(), ".meta");
                if (v >= 0) metaVersions.add(v);
            }
        }
        // Snapshots at version 5 and 10.
        assertThat(metaVersions).contains(5L, 10L);
        // No meta at versions that aren't multiples of minDeltas.
        for (long v : metaVersions) {
            assertThat(v % minDeltas)
                    .as("meta version " + v + " should be a multiple of " + minDeltas)
                    .isEqualTo(0);
        }
    }

    // ── retention: old changelogs and metas are swept; total size stops growing ─

    @Test
    void retentionSweepDeletesOldVersions() throws IOException, RocksDBException, InterruptedException, Exception {
        int retain = 3;
        cfg = makeConfig(localBase, durableBase, 5, retain);
        store = RtmNativeRocksDbStateStore.open(cfg, 0);

        // Write 15 commits (so we'll have changelogs 0..14 and snapshots at 5, 10).
        for (int i = 0; i < 15; i++) {
            store.put("k" + i, bytes("v" + i));
            store.commit();
        }
        // Wait for snapshot uploads.
        waitForSnapshotExec(store, 5, TimeUnit.SECONDS);

        // Trigger the retention sweep manually via reflection.
        invokeRetentionSweep(store);

        Path durablePartDir = durableBase.resolve("partition-00000");
        long currentVersion = store.version(); // 15
        long cutoff = currentVersion - retain; // 12

        // All changelogs with version <= cutoff must be gone.
        for (long v = 0; v <= cutoff; v++) {
            assertThat(durablePartDir.resolve(v + ".changelog"))
                    .as("changelog " + v + " should be deleted (cutoff=" + cutoff + ")")
                    .doesNotExist();
        }
        // Changelogs > cutoff must survive.
        for (long v = cutoff + 1; v < currentVersion; v++) {
            assertThat(durablePartDir.resolve(v + ".changelog"))
                    .as("changelog " + v + " must survive (cutoff=" + cutoff + ")")
                    .exists();
        }
    }

    // ── backpressure: slow snapshot is dropped, not queued ────────────────────

    @Test
    void backpressureDropsSnapshotWhenInFlight() throws Exception {
        cfg = makeConfig(localBase, durableBase, 1, 100); // snapshot every commit
        store = RtmNativeRocksDbStateStore.open(cfg, 0);

        // Occupy the snapshotInFlight flag manually.
        Field inFlight = RtmNativeRocksDbStateStore.class.getDeclaredField("snapshotInFlight");
        inFlight.setAccessible(true);
        java.util.concurrent.atomic.AtomicBoolean flag =
                (java.util.concurrent.atomic.AtomicBoolean) inFlight.get(store);
        flag.set(true); // pretend a snapshot is in flight

        Field dropped = RtmNativeRocksDbStateStore.class.getDeclaredField("droppedSnapshots");
        dropped.setAccessible(true);
        java.util.concurrent.atomic.AtomicLong droppedCount =
                (java.util.concurrent.atomic.AtomicLong) dropped.get(store);

        // Trigger a snapshot — should be dropped, not queued.
        store.put("k", bytes("v"));
        store.commit(); // snapshot would fire here if not blocked

        // The snapshot was dropped.
        assertThat(droppedCount.get()).isGreaterThan(0);

        flag.set(false); // release
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static RtmNativeRocksDbConfig makeConfig(
            Path localBase, Path durableBase, int minDeltas, int retain) {
        // Directly construct via reflection since the constructor is private.
        try {
            java.lang.reflect.Constructor<?> ctor =
                    RtmNativeRocksDbConfig.class.getDeclaredConstructor(
                            boolean.class, String.class, String.class, String.class,
                            boolean.class, int.class, int.class, int.class,
                            double.class, int.class, int.class, boolean.class, int.class);
            ctor.setAccessible(true);
            return (RtmNativeRocksDbConfig) ctor.newInstance(
                    true,
                    localBase.toString(),
                    durableBase.toString(),
                    "test-run",
                    true, minDeltas, retain,
                    /*sharedMemoryMb*/ 32, /*writeBufferRatio*/ 0.5,
                    /*writeBufferMb*/ 8, /*maxWriteBuffers*/ 2, false, 5);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** Wait until the snapshot executor queue drains (best-effort, for async tests). */
    private static void waitForSnapshotExec(RtmNativeRocksDbStateStore store, long timeout,
                                             TimeUnit unit) throws InterruptedException {
        try {
            Field f = RtmNativeRocksDbStateStore.class.getDeclaredField("snapshotExecutor");
            f.setAccessible(true);
            java.util.concurrent.ExecutorService exec =
                    (java.util.concurrent.ExecutorService) f.get(store);
            // Submit a sentinel task and wait for it — guarantees prior tasks finished.
            exec.submit(() -> {}).get(timeout, unit);
        } catch (Exception e) {
            // If this fails (e.g. executor shut down), just sleep briefly.
            Thread.sleep(2000);
        }
    }

    private static void invokeRetentionSweep(RtmNativeRocksDbStateStore store) throws Exception {
        Method m = RtmNativeRocksDbStateStore.class.getDeclaredMethod("runRetentionSweep");
        m.setAccessible(true);
        m.invoke(store);
    }
}
