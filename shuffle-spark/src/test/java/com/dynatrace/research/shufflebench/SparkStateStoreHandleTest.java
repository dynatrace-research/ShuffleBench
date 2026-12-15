/*
 * Tests for {@link SparkStateStoreHandle}: Spark's own RocksDBStateStoreProvider driven through
 * the StateStore API with batch-id versioning, as RtmNativeStatefulCounterFunction does.
 * Needs a local SparkSession (SparkEnv + StateStoreCoordinator), parameterised over changelog on/off.
 */
package com.dynatrace.research.shufflebench;

import com.dynatrace.research.shufflebench.consumer.AdvancedStateConsumer;
import com.dynatrace.research.shufflebench.consumer.State;
import com.dynatrace.research.shufflebench.consumer.StatefulConsumer;
import com.dynatrace.research.shufflebench.record.TimestampedRecord;
import org.apache.hadoop.conf.Configuration;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.execution.streaming.state.NoPrefixKeyStateEncoderSpec;
import org.apache.spark.sql.execution.streaming.state.StateStore;
import org.apache.spark.sql.execution.streaming.state.StateStore$;
import org.apache.spark.sql.execution.streaming.state.StateStoreConf;
import org.apache.spark.sql.execution.streaming.state.StateStoreId;
import org.apache.spark.sql.execution.streaming.state.StateStoreProviderId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import scala.Tuple2;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class SparkStateStoreHandleTest {

    private SparkSession spark;
    private StateStoreConf storeConf;
    private String root;
    private UUID runId;

    private void init(Path tmp, boolean changelog) {
        spark = SparkSession.builder().master("local[2]").appName("SparkStateStoreHandleTest")
                .config("spark.ui.enabled", "false")
                .config("spark.sql.shuffle.partitions", "2")
                .config("spark.sql.streaming.stateStore.providerClass",
                        "org.apache.spark.sql.execution.streaming.state.RocksDBStateStoreProvider")
                .config("spark.sql.streaming.stateStore.rocksdb.changelogCheckpointing.enabled",
                        Boolean.toString(changelog))
                .getOrCreate();
        // Constructing the StreamingQueryManager registers the StateStoreCoordinator endpoint
        // that StateStore.get reports to (a real query does this implicitly).
        spark.streams();
        storeConf = StateStoreConf.apply(
                ((org.apache.spark.sql.classic.SparkSession) spark).sessionState().conf());
        root = tmp.resolve("state").toString();
        runId = UUID.randomUUID();
    }

    @AfterEach
    void tearDown() {
        try {
            StateStore$.MODULE$.stop();
        } finally {
            if (spark != null) spark.stop();
        }
    }

    private SparkStateStoreHandle open(long version) {
        StateStoreProviderId pid = new StateStoreProviderId(
                new StateStoreId(root, 0L, 0, StateStoreId.DEFAULT_STORE_NAME()), runId);
        StateStore store = StateStore$.MODULE$.get(pid,
                SparkStateStoreHandle.KEY_SCHEMA, SparkStateStoreHandle.VALUE_SCHEMA,
                new NoPrefixKeyStateEncoderSpec(SparkStateStoreHandle.KEY_SCHEMA),
                version, scala.Option.empty(), scala.Option.empty(), false,
                storeConf, new Configuration(), false);
        return new SparkStateStoreHandle(store, 0, version);
    }

    private static State st(String s) {
        return new State(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String str(State s) {
        return s == null ? null : new String(s.getData(), StandardCharsets.UTF_8);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void chain(boolean changelog, @TempDir Path tmp) {
        init(tmp, changelog);
        SparkStateStoreHandle h0 = open(0);
        assertThat(h0.get("k")).isNull();
        h0.put("k", st("a"));
        h0.onBatchBoundary();
        h0.close();

        SparkStateStoreHandle h1 = open(1);
        assertThat(str(h1.get("k"))).isEqualTo("a");
        h1.close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rollback(boolean changelog, @TempDir Path tmp) {
        init(tmp, changelog);
        SparkStateStoreHandle h0 = open(0);
        h0.put("k", st("a"));
        h0.onBatchBoundary();
        h0.close();

        SparkStateStoreHandle h1 = open(1);
        h1.put("k2", st("b"));
        h1.onBatchBoundary();   // -> version 2
        h1.close();

        // Retry / driver-restart case: batch 1 runs again and must see version 1 only.
        SparkStateStoreHandle retry = open(1);
        assertThat(retry.get("k2")).isNull();
        assertThat(str(retry.get("k"))).isEqualTo("a");
        retry.close();

        SparkStateStoreHandle h2 = open(2);
        assertThat(str(h2.get("k2"))).isEqualTo("b");
        h2.close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void abort(boolean changelog, @TempDir Path tmp) {
        init(tmp, changelog);
        SparkStateStoreHandle h0 = open(0);
        h0.put("k", st("a"));
        h0.onBatchBoundary();
        h0.close();
        SparkStateStoreHandle h1 = open(1);
        h1.put("k2", st("b"));
        h1.onBatchBoundary();
        h1.close();

        SparkStateStoreHandle h2 = open(2);
        h2.put("c", st("x"));
        h2.close();             // never committed -> abort

        SparkStateStoreHandle again = open(2);
        assertThat(again.get("c")).isNull();
        assertThat(str(again.get("k2"))).isEqualTo("b");
        again.close();
    }

    private static TimestampedRecord rec(long ts, byte b) {
        byte[] data = new byte[16];
        java.util.Arrays.fill(data, b);
        return new TimestampedRecord(ts, data);
    }

    private static Tuple2<byte[], byte[]> wire(String key, TimestampedRecord r) {
        return new Tuple2<>(key.getBytes(StandardCharsets.UTF_8),
                RtmNativeMatcherFunction.encodeValue(r.getTimestamp(), r.getData()));
    }

    private static List<Tuple2<String, byte[]>> drain(Iterator<Tuple2<String, byte[]>> it) {
        List<Tuple2<String, byte[]>> out = new ArrayList<>();
        while (it.hasNext()) out.add(it.next());
        return out;
    }

    /** Heap handle vs SparkStateStoreHandle over two batches (commit between): identical output. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void heapAndSparkStateStoreHandleProduceIdenticalOutput(boolean changelog, @TempDir Path tmp) {
        init(tmp, changelog);
        List<List<Tuple2<byte[], byte[]>>> batches = new ArrayList<>();
        for (int bi = 0; bi < 2; bi++) {
            List<Tuple2<byte[], byte[]>> w = new ArrayList<>();
            for (int i = 0; i < 30; i++) {
                TimestampedRecord r = rec(100L + bi * 100 + i, (byte) i);
                w.add(wire("x", r));
                w.add(wire("y", r));
            }
            batches.add(w);
        }

        Map<String, State> heapState = new HashMap<>();
        StatefulConsumer heapConsumer = new AdvancedStateConsumer("c", 4, 32, false, 0L);
        List<Tuple2<String, byte[]>> heapOut = new ArrayList<>();
        for (List<Tuple2<byte[], byte[]>> b : batches) {
            heapOut.addAll(drain(RtmNativeStatefulCounterFunction.drainForTest(
                    b.iterator(), heapConsumer, heapState)));
        }

        List<Tuple2<String, byte[]>> ssOut = new ArrayList<>();
        for (int bi = 0; bi < batches.size(); bi++) {
            SparkStateStoreHandle h = open(bi);
            StatefulConsumer c = new AdvancedStateConsumer("c", 4, 32, false, 0L);
            ssOut.addAll(drain(RtmNativeStatefulCounterFunction.drainForTest(
                    batches.get(bi).iterator(), c, h)));
            h.close();
        }

        assertThat(ssOut).hasSameSizeAs(heapOut);
        for (int i = 0; i < heapOut.size(); i++) {
            assertThat(ssOut.get(i)._1).as("key at " + i).isEqualTo(heapOut.get(i)._1);
            assertThat(ssOut.get(i)._2).as("value at " + i).isEqualTo(heapOut.get(i)._2);
        }
    }
}
