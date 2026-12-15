#!/usr/bin/env python3
"""
generate.py: Theodolite Execution YAMLs for one study, from `shared-config.yaml` +
`scenarios.yaml` in the study folder.

Layout produced (inside the study folder):
    <W>w/<scenario>-sel<NNNN>-ss<NNNNN>/execution.yaml
e.g.
    stateful/7w/spark-rtm-tws-sel1000-ss08192/execution.yaml
    stateful/6w/flink-stateful-sel1000-ss08192/execution.yaml
    stateless/10w/flink-filter-1m-f10m-sel1000-ss00032/execution.yaml

Processing per framework:
    Flink / Kafka Streams : PROCESSING_MODE (default stateful: matcher -> keyBy/repartition
                            -> aggregate; `processing_mode: filter` = stateless study).
                            PROCESSING_MODE is emitted only when a scenario sets it.
    Spark                 : SPARK_STATEFUL_MODE per scenario (`transform-with-state` for
                            spark-rtm-tws / spark-mb-tws).

Usage:
    ./generate.py                  # stateful study (folder stateful/)
    ./generate.py --dir stateless  # stateless study

--dir names the folder that holds shared-config.yaml and scenarios.yaml; the
executions are written there too. One generator serves both studies, so their
executions cannot drift apart.
"""
from pathlib import Path
import yaml

import argparse

_ap = argparse.ArgumentParser(description="Generate Theodolite executions for one study folder.")
_ap.add_argument("--dir", default=None,
                 help="Study folder with shared-config.yaml and scenarios.yaml; executions are "
                      "written there (default: this script's folder).")
_ARGS = _ap.parse_args()
HERE = Path(_ARGS.dir).resolve() if _ARGS.dir else Path(__file__).parent / "stateful"
SHARED = yaml.safe_load((HERE / "shared-config.yaml").read_text())
SCENARIOS = yaml.safe_load((HERE / "scenarios.yaml").read_text())


# SLOs Theodolite should evaluate (and therefore write CSVs for) on every
# execution. `lagTrend` and `lagTrend_shuffle` are real pass/fail criteria
# (generic, repetitionAggregation=max). `lagTrend_shuffle` uses `or vector(0)`
# so single-stage arms (Flink, KStreams, spark-mb-tws) always pass it; it only
# bites the two-stage Spark arms when stage 2 falls behind stage 1.
# `lag trend` (sloType=lag trend, hardcoded median) is kept commented out in the
# benchmark CRs for reference. The rest are operator='true'/threshold=0 recorders
# present only so Theodolite persists the Prometheus series.
RECORDED_SLOS = [
    "lagTrend",
    "lagTrend_shuffle",
    "input_throughput",
    "output_throughput",
    "latency_p50",
    "latency_p90",
    "latency_p95",
    "latency_p99",
    "latency_p05_total",
    "latency_p10_total",
    "latency_p25_total",
    "latency_p50_total",
    "latency_p75_total",
    "latency_p90_total",
    "latency_p95_total",
    "latency_p99_total",
    "latency_p999_total",
    # Raw histogram buckets (one series per `le`) over the steady-state window,
    # so any percentile / full distribution can be reconstructed offline. The
    # benchmark CR sets takeOnlyFirstMetric=False so all `le` series are kept.
    "latency_raw_total",
    "consumer_lag",
    "node_cpu_sut_pct",
    "node_cpu_manager_pct",
    "node_cpu_loadgen_pct",
    "node_cpu_infra_pct",
    # Per-node CPU% for the kafka nodegroup. Strimzi pins one broker pod
    # per kafka node, so this is per-broker CPU. Multi-series (one per
    # node); Theodolite's SLO CSV keeps only the first, but the wide
    # per-node CSV comes from scripts/dump-per-series-metrics.sh.
    "node_cpu_kafka_pct",
    "node_memory_sut_bytes",
    "node_memory_manager_bytes",
    "node_memory_loadgen_bytes",
    "node_memory_infra_bytes",
    "node_network_rx_sut_bps",
    "node_network_rx_manager_bps",
    "node_network_rx_loadgen_bps",
    "node_network_rx_infra_bps",
    "node_network_tx_sut_bps",
    "node_network_tx_manager_bps",
    "node_network_tx_loadgen_bps",
    "node_network_tx_infra_bps",
]



# ── Patcher helpers ──────────────────────────────────────────────────

def env_patcher(resource, container, name, value):
    return {
        "patcher": {
            "type": "EnvVarPatcher",
            "resource": resource,
            "properties": {"container": container, "variableName": name},
        },
        "value": str(value),
    }


def node_patcher(resource, value):
    return {
        "patcher": {
            "type": "NodeSelectorPatcher",
            "resource": resource,
            "properties": {"variableName": "type"},
        },
        "value": value,
    }


def get(scenario, key, default=None):
    """Look up a value: scenario override > shared config > default."""
    return scenario.get(key, SHARED.get(key, default))


# Consumer fetch sizes. Optional shared-config / scenario keys; unset
# keeps Kafka's defaults (the stateful study). When set, every framework gets the same
# values: Flink and Spark through KAFKA_CONSUMER_* (read by the job), Kafka Streams through
# its kafkastreams."consumer.*" passthrough.
CONSUMER_FETCH_KEYS = [
    ("kafka_consumer_max_partition_fetch_bytes", "MAX_PARTITION_FETCH_BYTES"),
    ("kafka_consumer_fetch_max_bytes", "FETCH_MAX_BYTES"),
    ("kafka_consumer_receive_buffer_bytes", "RECEIVE_BUFFER_BYTES"),
]


def consumer_fetch_envs(resource, container, scenario, framework):
    out = []
    for key, suffix in CONSUMER_FETCH_KEYS:
        v = get(scenario, key)
        if v is None:
            continue
        name = (f"KAFKASTREAMS__CONSUMER_{suffix}__" if framework == "kstreams"
                else f"KAFKA_CONSUMER_{suffix}")
        out.append(env_patcher(resource, container, name, str(v)))
    return out


# ── Load / worker resolution ─────────────────────────────────────────
#
# LOAD LADDER lookup priority (highest wins):
#   1. scenario['load_per_cluster'][cluster_name]        (dict of str -> "[..]")
#   2. scenario['load']                                  (scalar "[..]" for all clusters)
#   3. SHARED['load_ladders'][scenario_name][cluster_name]
#   4. SHARED['load_ladders'][scenario_name]['default']
#   5. SHARED['default_load_ladder']
#   6. SHARED['load_filter']                             (legacy single default)
#
# WORKER lookup priority (highest wins):
#   1. scenario['workers_per_cluster'][cluster_name]
#   2. cluster['workers']                                (anchor cluster default)
#
# When a scenario overrides workers_per_cluster (dynamic-scaling phase),
# the generator auto-derives the framework-specific parallelism knobs
# (`flink_parallelism`, `spark_sql_shuffle_partitions_rtm`) from the
# resolved worker count unless the scenario also overrides them
# explicitly (via `flink_parallelism_per_cluster` etc.). Kafka Streams
# uses one stream thread per pod, so its total threads scale with
# workers automatically.

def _as_ladder(value):
    """Accept either a Python list already, or a YAML/JSON string like '[1,2,3]'."""
    if isinstance(value, list):
        return value
    return yaml.safe_load(value)


def resolve_load(scenario, scenario_name, cluster_name):
    scen_matrix = scenario.get("load_per_cluster")
    if isinstance(scen_matrix, dict) and cluster_name in scen_matrix:
        return _as_ladder(scen_matrix[cluster_name])
    if "load" in scenario:
        return _as_ladder(scenario["load"])

    ladders = SHARED.get("load_ladders", {})
    scen_ladder = ladders.get(scenario_name)
    if isinstance(scen_ladder, dict):
        if cluster_name in scen_ladder:
            return _as_ladder(scen_ladder[cluster_name])
        if "default" in scen_ladder:
            return _as_ladder(scen_ladder["default"])

    if "default_load_ladder" in SHARED:
        return _as_ladder(SHARED["default_load_ladder"])
    if "load_filter" in SHARED:  # legacy single-value fallback
        return _as_ladder(SHARED["load_filter"])
    raise KeyError(
        f"No load ladder resolvable for scenario={scenario_name!r} cluster={cluster_name!r}. "
        "Set shared-config.yaml:load_ladders[<scenario>][<cluster>] or a scenario override."
    )


def resolve_workers(scenario, cluster_name, cluster_defaults):
    scen_workers = scenario.get("workers_per_cluster")
    if isinstance(scen_workers, dict) and cluster_name in scen_workers:
        return int(scen_workers[cluster_name])
    return int(cluster_defaults["workers"])


def _workers_overridden(scenario, cluster_name):
    scen_workers = scenario.get("workers_per_cluster")
    return isinstance(scen_workers, dict) and cluster_name in scen_workers


def resolve_cluster_scalar(scenario, cluster_name, cluster_defaults,
                            scenario_key, cluster_key, derived_when_scaled):
    """Resolve a per-cluster parallelism knob.

    Priority (highest first):
      1. scenario[scenario_key][cluster]        (explicit scenario override)
      2. cluster[cluster_key]                    (anchor cluster default) —
         but only when the scenario has NOT overridden workers for this
         cluster. Otherwise the stale anchor value would silently shadow
         the scaled derivation, e.g. Flink parallelism=4 on a 2-worker
         scaled pod set.
      3. derived_when_scaled                     (fallback derived from the
         resolved worker count — typically `workers`, but `1` for
         Kafka Streams' per-pod thread count).
    """
    scen_map = scenario.get(scenario_key)
    if isinstance(scen_map, dict) and cluster_name in scen_map:
        return str(scen_map[cluster_name])
    if not _workers_overridden(scenario, cluster_name) and cluster_key in cluster_defaults:
        return str(cluster_defaults[cluster_key])
    return str(derived_when_scaled)


def workload_envs(resource, container, scenario, selectivity, state_size):
    """Common ShuffleBench workload env vars.

    `selectivity` and `state_size` are swept per run (they are the two
    independent variables of the stateful design), so they are passed in
    explicitly rather than read from the scenario/shared config.
    """
    return [
        env_patcher(resource, container, "MATCHER_ZIPF_NUM_RULES",
                    get(scenario, "matcher_zipf_num_rules")),
        env_patcher(resource, container, "MATCHER_ZIPF_TOTAL_SELECTIVITY",
                    selectivity),
        env_patcher(resource, container, "MATCHER_ZIPF_S",
                    get(scenario, "matcher_zipf_s")),
        env_patcher(resource, container, "CONSUMER_INIT_COUNT_RANDOM",
                    get(scenario, "consumer_init_count_random")),
        env_patcher(resource, container, "CONSUMER_OUTPUT_RATE",
                    get(scenario, "consumer_output_rate")),
        env_patcher(resource, container, "CONSUMER_STATE_SIZE_BYTES",
                    state_size),
    ]


def topic_partition_patchers(cluster_defaults):
    """ConfigOverride patchers that align input/output Kafka topic partition counts
    with the cluster's worker count.  Returns an empty list when `num_partitions`
    is not configured for the cluster (preserves the base topic-YAML default)."""
    num_partitions = cluster_defaults.get("num_partitions")
    if num_partitions is None:
        return []
    return [
        {
            "patcher": {
                "type": "GenericResourcePatcher",
                "resource": "input-topic.yaml",
                "properties": {"path": "spec/partitions", "type": "integer"},
            },
            "value": str(num_partitions),
        },
        {
            "patcher": {
                "type": "GenericResourcePatcher",
                "resource": "output-topic.yaml",
                "properties": {"path": "spec/partitions", "type": "integer"},
            },
            "value": str(num_partitions),
        },
    ]


def common_node_selectors(scenario, master_resource, sut_resource):
    return [
        node_patcher(master_resource, get(scenario, "node_master")),
        node_patcher(sut_resource, get(scenario, "node_sut")),
        node_patcher("shuffle-load-generator-deployment.yaml",
                     get(scenario, "node_loadgen")),
        node_patcher("shuffle-latency-exporter-deployment.yaml",
                     get(scenario, "node_infra")),
    ] + latency_exporter_envs(scenario)


def latency_exporter_envs(scenario):
    """Latency exporter consumer isolation level (Kafka Streams exactly-once).
    Unset: Kafka's default read_uncommitted, as in every paper run."""
    v = get(scenario, "latency_exporter_isolation_level")
    if v is None:
        return []
    return [env_patcher("shuffle-latency-exporter-deployment.yaml", "shuffle-latency-exporter",
                        "KAFKA_ISOLATION_LEVEL", v)]


def loadgen_replica_patchers(scenario):
    """Number of load-generator pods (each produces the per-pod load value), so the
    offered load is load_generators x load value. Emitted only when a scenario or
    shared-config sets load_generators; otherwise the replicas in the load-generator
    StatefulSet apply (2, i.e. the stateful study's 500k records/s)."""
    n = get(scenario, "load_generators")
    if n is None:
        return []
    return [{
        "patcher": {"type": "ReplicaPatcher",
                    "resource": "shuffle-load-generator-deployment.yaml"},
        "value": str(n),
    }]


def execution_envelope(name, scenario, scenario_name, cluster_name, cluster,
                       benchmark, overrides, workers):
    overrides = overrides + loadgen_replica_patchers(scenario)
    return {
        "apiVersion": "theodolite.rocks/v1beta1",
        "kind": "execution",
        "metadata": {
            # Keep <= 63 chars: Theodolite propagates this into KafkaTopic labels.
            "name": f"shufflebench-{cluster_name}-{name}",
        },
        "spec": {
            "benchmark": benchmark,
            "load": {
                "loadType": "MessagesPerSecond",
                "loadValues": resolve_load(scenario, scenario_name, cluster_name),
            },
            "resources": {
                "resourceType": "Instances",
                "resourceValues": [workers],
            },
            "slos": [
                {"name": slo_name, "properties": {"warmup": get(scenario, "warmup")}}
                for slo_name in RECORDED_SLOS
            ],
            "execution": {
                "metric": "capacity",
                "strategy": {"name": get(scenario, "search_strategy", "FullSearch")},
                "duration": get(scenario, "duration"),
                "loadGenerationDelay": get(scenario, "load_gen_delay"),
                "repetitions": get(scenario, "repetitions"),
            },
            "configOverrides": overrides,
        },
    }


# ── Per-framework builders ───────────────────────────────────────────

def build_spark(name, scenario_name, scenario, cluster_name, cluster, selectivity, state_size):
    sm = "spark-master-deployment.yaml"
    sw = "spark-worker-deployment.yaml"
    workers = resolve_workers(scenario, cluster_name, cluster)

    overrides = topic_partition_patchers(cluster)
    # input-shuffle is a Spark-only repartition topic; must match input partition count.
    num_partitions = cluster.get("num_partitions")
    if num_partitions is not None:
        overrides.append({
            "patcher": {
                "type": "GenericResourcePatcher",
                "resource": "input-shuffle-topic.yaml",
                "properties": {"path": "spec/partitions", "type": "integer"},
            },
            "value": str(num_partitions),
        })
    overrides += workload_envs(sm, "spark-submit", scenario, selectivity, state_size)
    overrides += consumer_fetch_envs(sm, "spark-submit", scenario, "spark")

    # Stateful path: the two-stage native pipeline (matcher -> Kafka repartition
    # -> in-heap stateful counter), which is RTM-allowlisted (pure
    # MapPartitionsExec on both stages). Default to "rtm-native-shuffle"; a
    # scenario may pin "rtm-native" (single-stage, assumes co-partitioning) or
    # "transform-with-state" (micro-batch state store) explicitly.
    overrides.append(env_patcher(sm, "spark-submit", "SPARK_STATEFUL_MODE",
                                 get(scenario, "spark_stateful_mode", "rtm-native-shuffle")))
    # Explicit async progress tracking (true/false), honoured by the filter and
    # rtm-native-shuffle modes. Unset keeps Spark's default for the filter (on for
    # stateless Real-Time Mode in 4.3) and off for rtm-native-shuffle; the
    # app ignores it for the other modes. Emitted only when a scenario sets it.
    apt = get(scenario, "spark_async_progress_tracking")
    if apt is not None:
        overrides.append(env_patcher(sm, "spark-submit", "SPARK_ASYNC_PROGRESS_TRACKING",
                                     str(apt).lower()))

    overrides.append(env_patcher(sm, "spark-submit", "SPARK_EXECUTOR_MEMORY",
                                 get(scenario, "spark_executor_memory")))
    executor_cores = int(get(scenario, "spark_executor_cores"))
    cores_max = workers * executor_cores
    overrides.append(env_patcher(sm, "spark-submit", "SPARK_EXECUTOR_CORES", executor_cores))
    overrides.append(env_patcher(sm, "spark-submit", "SPARK_CORES_MAX", cores_max))
    overrides.append(env_patcher(sm, "spark-submit", "SPARK_TASK_CPUS",
                                 get(scenario, "spark_task_cpus", executor_cores)))
    # Task slots each Spark worker offers. Unset: the worker JVM's processor count
    # (2 for a 1.5 vCPU pod). Real-Time Mode runs every stage of a query at once, so
    # a query needs as many free slots as its stages' tasks combined; the two-query
    # arm needs 3 per worker. Emitted only when a scenario sets it.
    worker_cores = get(scenario, "spark_worker_cores")
    if worker_cores is not None:
        overrides.append(env_patcher(sw, "spark-worker", "SPARK_WORKER_CORES", worker_cores))
    # Streaming-shuffle flush timeout (Spark 4.3 spark.shuffle.streaming.
    # networkBufferMaxWaitTimeMs, default 50 ms). Emitted only when set.
    buffer_wait = get(scenario, "spark_shuffle_streaming_buffer_wait_ms")
    if buffer_wait is not None:
        overrides.append(env_patcher(sm, "spark-submit", "SPARK_SHUFFLE_STREAMING_BUFFER_WAIT_MS",
                                     buffer_wait))
    overrides.append(env_patcher(sm, "spark-submit", "SPARK_LOCALITY_WAIT",
                                 get(scenario, "spark_locality_wait")))
    overrides.append(env_patcher(
        sm, "spark-submit", "SPARK_SQL_SHUFFLE_PARTITIONS",
        resolve_cluster_scalar(
            scenario, cluster_name, cluster,
            scenario_key="spark_sql_shuffle_partitions_per_cluster",
            cluster_key="spark_sql_shuffle_partitions_rtm",
            derived_when_scaled=workers)))

    is_microbatch = str(get(scenario, "spark_trigger_mode", "realtime")).lower() == "processing"
    for env_name, key in [
        ("SPARK_TRIGGER_MODE",       "spark_trigger_mode"),
        ("SPARK_TRIGGER_REALTIME",   "spark_trigger_realtime"),
        ("SPARK_MIN_BATCH_DURATION", "spark_min_batch_duration"),
        ("SPARK_REALTIME_MODE_ENABLED", "spark_realtime_mode_enabled"),
        # Independent micro-batch trigger interval — tunes the batching floor
        # for spark-mb-tws and rtm-filter-mb-aggregate stage 2 without changing
        # the RTM / Flink / KStreams 2s fairness anchor (SPARK_TRIGGER_REALTIME).
        ("SPARK_TRIGGER_MB_INTERVAL", "spark_trigger_mb_interval"),
    ]:
        # SPARK_MIN_BATCH_DURATION only applies to Real-Time Mode; under
        # ProcessingTime it is silently ignored by the engine. Emitting it
        # would just be misleading noise in the execution YAML, so we skip.
        if env_name == "SPARK_MIN_BATCH_DURATION" and is_microbatch:
            continue
        v = get(scenario, key)
        if v is not None:
            overrides.append(env_patcher(sm, "spark-submit", env_name, v))

    # State-store checkpoint format version (Spark 4.3.0). Only emitted when the
    # scenario pins it; otherwise Spark decides (v1 micro-batch, v2 RTM soft default).
    ckpt_fmt = get(scenario, "spark_state_store_checkpoint_format_version")
    if ckpt_fmt is not None:
        overrides.append(env_patcher(sm, "spark-submit",
                                     "SPARK_STATE_STORE_CHECKPOINT_FORMAT_VERSION", str(ckpt_fmt)))

    # Kafka RTM preferred-location patch. Emitted for every Spark
    # arm so the execution YAML states it explicitly; default on.
    overrides.append(env_patcher(
        sm, "spark-submit", "SPARK_KAFKA_RTM_PREFERRED_LOCATIONS",
        str(get(scenario, "spark_kafka_rtm_preferred_locations", True)).lower()))

    # Application-level state snapshotting for the rtm-native paths. These are
    # forwarded to the executors via spark.executorEnv.* and consumed by
    # RtmNativeStateSnapshotter. They MUST be emitted explicitly: without them
    # every run silently falls back to mode=none, i.e. the RTM arm persists no
    # state at all while Flink checkpoints RocksDB and KStreams keeps a
    # changelog — an unfair comparison. The "local-disk" mode name refers to the
    # write mechanism, not the medium: the default directory sits inside the
    # EFS-backed spark-checkpoint-pvc mount, so snapshots are storage-matched
    # with Flink's checkpoints.
    #
    # Only meaningful for the rtm-native* modes; transform-with-state uses
    # Spark's own state store, so emitting them there would be misleading.
    stateful_mode = str(get(scenario, "spark_stateful_mode", "rtm-native-shuffle"))
    if stateful_mode.startswith("rtm-native"):
        for env_name, key in [
            ("SPARK_RTM_NATIVE_SNAPSHOT_MODE", "spark_rtm_native_snapshot_mode"),
            ("SPARK_RTM_NATIVE_SNAPSHOT_INTERVAL_MS", "spark_rtm_native_snapshot_interval_ms"),
            ("SPARK_RTM_NATIVE_SNAPSHOT_DIR", "spark_rtm_native_snapshot_dir"),
        ]:
            v = get(scenario, key)
            if v is not None:
                overrides.append(env_patcher(sm, "spark-submit", env_name, v))

        # RTM-native embedded RocksDB state backend.
        # Falls back to global state_backend so "state_backend: rocksdb" moves all
        # four Spark/Flink arms together. Can be overridden per-scenario with
        # spark_rtm_native_state_backend for finer control.
        rtm_state_backend = str(get(scenario, "spark_rtm_native_state_backend",
                                    get(scenario, "state_backend", "heap")))
        overrides.append(env_patcher(sm, "spark-submit",
                                     "SPARK_RTM_NATIVE_STATE_BACKEND", rtm_state_backend))
        if rtm_state_backend in ("rocksdb", "spark-statestore"):
            # Both backends provide their own durability; running the heap
            # snapshotter alongside would double-count the write cost.
            overrides.append(env_patcher(sm, "spark-submit",
                                         "SPARK_RTM_NATIVE_SNAPSHOT_MODE", "none"))
        if rtm_state_backend == "rocksdb":
            # Changelog on/off for the hand-rolled RTM store. Falls back to the
            # cross-arm spark_changelog_checkpointing so the two Spark RocksDB
            # implementations stay aligned unless deliberately diverged.
            # NOT emitted for "spark-statestore": that backend is Spark's own
            # RocksDBStateStoreProvider and obeys SPARK_ROCKSDB_CHANGELOG_CHECKPOINTING
            # (emitted below for every Spark arm).
            overrides.append(env_patcher(
                sm, "spark-submit", "SPARK_RTM_NATIVE_ROCKSDB_CHANGELOG_ENABLED",
                str(get(scenario, "spark_rtm_native_rocksdb_changelog_enabled",
                        get(scenario, "spark_changelog_checkpointing", False))).lower()))

    # Changelog checkpointing for Spark's own RocksDB state store. Emitted for every
    # Spark arm, since it is the engine-managed store behind transform-with-state
    # (spark-mb-tws, and stage 2 of rtm-filter-mb-aggregate) rather than anything
    # specific to the RTM native path. Driven by the same shared key as the knob
    # above so all Spark arms use one durability mechanism by default.
    overrides.append(env_patcher(
        sm, "spark-submit", "SPARK_ROCKSDB_CHANGELOG_CHECKPOINTING",
        str(get(scenario, "spark_rocksdb_changelog_checkpointing",
                get(scenario, "spark_changelog_checkpointing", False))).lower()))

    # Snapshot cadence. Applies to every Spark arm: the engine-managed state store
    # reads these directly, and the RTM native store mirrors their meaning. The
    # effective snapshot interval is this count x the trigger interval, so it must
    # be revisited whenever spark_trigger_realtime changes.
    for key, env_name in (
        ("spark_min_deltas_for_snapshot", "SPARK_MIN_DELTAS_FOR_SNAPSHOT"),
        ("spark_min_batches_to_retain", "SPARK_MIN_BATCHES_TO_RETAIN"),
    ):
        v = get(scenario, key, None)
        if v is not None:
            overrides.append(env_patcher(sm, "spark-submit", env_name, v))

    state_backend = get(scenario, "state_backend", "heap")
    provider_class = (
        "org.apache.spark.sql.execution.streaming.state.HDFSBackedStateStoreProvider"
        if state_backend == "heap"
        else "org.apache.spark.sql.execution.streaming.state.RocksDBStateStoreProvider"
    )
    overrides.append(env_patcher(sm, "spark-submit", "SPARK_STATE_STORE_PROVIDER", provider_class))

    overrides += common_node_selectors(scenario, sm, sw)

    return execution_envelope(
        name, scenario, scenario_name, cluster_name, cluster,
        benchmark=get(scenario, "benchmark", "shuffle-spark"),
        overrides=overrides,
        workers=workers,
    )


def build_flink(name, scenario_name, scenario, cluster_name, cluster, selectivity, state_size):
    jm = "jobmanager-deployment.yaml"
    tm = "taskmanager-deployment.yaml"
    workers = resolve_workers(scenario, cluster_name, cluster)

    overrides = topic_partition_patchers(cluster)
    overrides += workload_envs(jm, "jobmanager", scenario, selectivity, state_size)
    overrides += consumer_fetch_envs(jm, "jobmanager", scenario, "flink")
    # processing_mode: "filter" selects the stateless filter study (no keyBy); unset
    # leaves the app on its "stateful" default, so existing executions are unchanged.
    processing_mode = get(scenario, "processing_mode")
    if processing_mode is not None:
        overrides.append(env_patcher(jm, "jobmanager", "PROCESSING_MODE", processing_mode))
    overrides.append(env_patcher(
        jm, "jobmanager", "FLINK_PARALLELISM",
        resolve_cluster_scalar(
            scenario, cluster_name, cluster,
            scenario_key="flink_parallelism_per_cluster",
            cluster_key="flink_parallelism",
            derived_when_scaled=workers)))

    for env_name, key in [
        ("FLINK_DELIVERY_GUARANTEE", "flink_delivery_guarantee"),
        ("FLINK_CHECKPOINTING_ENABLE", "flink_checkpointing_enable"),
        ("FLINK_CHECKPOINTING_INTERVAL_MS", "flink_checkpointing_interval_ms"),
        ("FLINK_KAFKA_ENABLE_AUTO_COMMIT", "flink_kafka_enable_auto_commit"),
        # Flush-timeout sensitivity: unset = Flink's default buffer timeout.
        ("FLINK_BUFFER_TIMEOUT_MS", "flink_buffer_timeout_ms"),
        # Checkpointing mode: unset = EXACTLY_ONCE, Flink's default.
        ("FLINK_CHECKPOINTING_MODE", "flink_checkpointing_mode"),
    ]:
        v = get(scenario, key)
        if v is not None:
            overrides.append(env_patcher(jm, "jobmanager", env_name, v))

    overrides += common_node_selectors(scenario, jm, tm)

    flink_benchmark = (
        "shuffle-flink-hashmap" if get(scenario, "state_backend") == "heap" else "shuffle-flink"
    )
    return execution_envelope(
        name, scenario, scenario_name, cluster_name, cluster,
        benchmark=flink_benchmark,
        overrides=overrides,
        workers=workers,
    )


def build_kstreams(name, scenario_name, scenario, cluster_name, cluster, selectivity, state_size):
    ks = "shuffle-kstreams-deployment.yaml"
    workers = resolve_workers(scenario, cluster_name, cluster)

    overrides = topic_partition_patchers(cluster)
    overrides += workload_envs(ks, "shuffle-kstreams", scenario, selectivity, state_size)
    overrides += consumer_fetch_envs(ks, "shuffle-kstreams", scenario, "kstreams")
    # As for Flink: processing_mode "filter" selects the stateless topology (no
    # repartition, no state store); unset keeps the stateful default.
    processing_mode = get(scenario, "processing_mode")
    if processing_mode is not None:
        overrides.append(env_patcher(ks, "shuffle-kstreams", "PROCESSING_MODE", processing_mode))

    for env_name, v in [
        ("KAFKASTREAMS__NUM_STREAM_THREADS__",
         resolve_cluster_scalar(
             scenario, cluster_name, cluster,
             scenario_key="kstreams_num_stream_threads_per_cluster",
             cluster_key="kstreams_num_stream_threads",
             derived_when_scaled=1)),
        ("KAFKASTREAMS__COMMIT_INTERVAL_MS__", get(scenario, "kstreams_commit_interval_ms")),
        ("KAFKASTREAMS__PROCESSING_GUARANTEE__", get(scenario, "kstreams_processing_guarantee")),
        # exactly_once_v2 requires producer transaction.timeout.ms >= commit.interval.ms
        # (Kafka Streams throws otherwise; default 10 s). Emitted only when set.
        ("KAFKASTREAMS__PRODUCER_TRANSACTION_TIMEOUT_MS__",
         get(scenario, "kstreams_producer_transaction_timeout_ms")),
        ("KAFKASTREAMS__CACHE_MAX_BYTES_BUFFERING__", get(scenario, "kstreams_cache_max_bytes_buffering")),
        # RocksDB memory parity with Spark. Always emitted so
        # the execution YAML states which RocksDB memory configuration ran.
        ("KS_ROCKSDB_MEMORY_PARITY",
         str(get(scenario, "kstreams_rocksdb_memory_parity", False)).lower()),
    ]:
        if v is not None:
            overrides.append(env_patcher(ks, "shuffle-kstreams", env_name, v))

    # Kafka Streams has no separate master pod — point both selectors at SUT.
    overrides += [
        node_patcher(ks, get(scenario, "node_sut")),
        node_patcher("shuffle-load-generator-deployment.yaml", get(scenario, "node_loadgen")),
        node_patcher("shuffle-latency-exporter-deployment.yaml", get(scenario, "node_infra")),
    ] + latency_exporter_envs(scenario)

    return execution_envelope(
        name, scenario, scenario_name, cluster_name, cluster,
        benchmark="shuffle-kstreams",
        overrides=overrides,
        workers=workers,
    )


BUILDERS = {
    "spark": build_spark,
    "flink": build_flink,
    "kstreams": build_kstreams,
}


# ── I/O ───────────────────────────────────────────────────────────────

def sel_tag(selectivity):
    """Encode selectivity as a zero-padded per-10000 integer so that
    fractional selectivities do NOT collide in the tag.

    Examples:
        0.5    -> 'sel5000'
        1.0    -> 'sel10000'
        0.10   -> 'sel1000'
        0.01   -> 'sel0100'
        0.001  -> 'sel0010'
        0.0    -> 'sel0000'

    Prior implementation used per-100 (2 decimal digits) which caused a
    silent collision between 0.001 and 0.0 (both produced 'sel000'), so
    generating both selectivities in one sweep overwrote one run's YAML.
    """
    return f"sel{int(round(float(selectivity) * 10000)):04d}"


def ss_tag(state_size):
    """Encode the per-key state size (bytes) as a zero-padded integer so runs
    with different state sizes get distinct directory names.

    Examples:
        32    -> 'ss00032'
        512   -> 'ss00512'
        8192  -> 'ss08192'
    """
    return f"ss{int(state_size):05d}"


def write_yaml(path: Path, doc: dict, header: str):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w") as f:
        f.write(f"# {header}\n")
        f.write("# AUTO-GENERATED by generate.py — do not edit by hand.\n")
        f.write("# Edit shared-config.yaml or scenarios.yaml, then re-run ./generate.py\n\n")
        yaml.safe_dump(doc, f, sort_keys=False, default_flow_style=False)


def main():
    print("Generating executions ...")
    selectivities = SHARED["selectivities_sweep"]
    state_sizes = SHARED["state_sizes_sweep"]
    count = 0
    for n in SHARED["worker_counts"]:
        cluster_name = f"{n}w"
        cluster = {
            "workers": n,
            "num_partitions": n,
            "flink_parallelism": str(n),
            "kstreams_num_stream_threads": "1",
            "spark_sql_shuffle_partitions_rtm": str(n),
        }
        for scenario_name, scenario in SCENARIOS.items():
            framework = scenario["framework"]
            builder = BUILDERS[framework]
            for selectivity in selectivities:
                for state_size in state_sizes:
                    # Optional campaign tag (shared-config `run_name_tag`, e.g. "-f10m" in the
                    # stateless study) keeps reruns with changed settings from
                    # colliding with earlier executions and result folders of the same name.
                    run_name = (f"{scenario_name}{get(scenario, 'run_name_tag', '')}"
                                f"-{sel_tag(selectivity)}-{ss_tag(state_size)}")
                    assert len(f"shufflebench-{cluster_name}-{run_name}") <= 63, run_name
                    doc = builder(run_name, scenario_name, scenario,
                                  cluster_name, cluster, selectivity, state_size)
                    desc = (f"{scenario.get('description', '')} | "
                            f"selectivity={selectivity} | state_size={state_size}B")
                    out = HERE / cluster_name / run_name / "execution.yaml"
                    write_yaml(out, doc, f"{cluster_name} / {run_name} — {desc}")
                    count += 1
                    print(f"  ✔ {cluster_name}/{run_name}/execution.yaml  ({framework})")
    print(f"Done. {count} executions generated.")


if __name__ == "__main__":
    main()


