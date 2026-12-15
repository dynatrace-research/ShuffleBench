# Configuration of the systems, side by side

The complete configuration of the stateful study (500k records/s, selectivity 1000, 8 KiB
state), one row per setting, with the three systems side by side. The variants and the
stateless study have sections at the end that list only where they differ.

Systems: Flink 2.0, Kafka Streams 4.2, Spark 4.3. Spark Real-Time Mode is the scenario
`spark-rtm-tws`; Spark micro-batch (`spark-mb-tws`) is the same job with a micro-batch
trigger. The scenario per system depends on the result view (see "Guarantees and result
views"): main view `flink-stateful` / `kstreams-2t-eos` / Spark; second view
`flink-stateful-alos` / `kstreams-stateful-rdbparity-2t` / Spark. The two Kafka Streams
scenarios differ only in `processing.guarantee`, the two Flink scenarios only in the
checkpointing mode. W = number of workers. Scenario names refer to `stateful/scenarios.yaml` and
`stateless/scenarios.yaml`.

## The rule

Every setting falls in exactly one class:

| Class | Rule |
|---|---|
| **RES** resources | Equal for all systems. |
| **APP** application code | Equivalent work per record in all systems (same logic, same serialization cost). |
| **KAFKA** Kafka clients | Identical values on every producer and consumer of the systems under test. Kafka is the shared environment, not part of an engine. |
| **JVM** JVM flags | Identical: Java 21 defaults (G1); diagnostics (GC log, heap dump) and module opens allowed. |
| **ENG** engine production settings | Each engine keeps the settings its own documentation recommends for stateful production jobs. Allowed to differ; listed here and in the paper. |
| **DEF** engine defaults | Not tuned on any engine. Stated in the paper. |
| **HARN** harness | Identical by construction (load generator, topics, measurement). |

Status column: ✅ equal, or equivalent, by the rule · 📝 differs by design, reported in the
paper · ❔ not verified.

## Guarantees and result views

The main latency-cost results use the same **state** guarantee for every system. No setting
equalizes both state and delivery: Spark's Kafka sink is at-least-once only and its state
cannot be weakened; Kafka Streams cannot separate exactly-once state from transactional
output.

| View | Flink | Kafka Streams | Spark | Status |
|---|---|---|---|---|
| **Main**: exactly-once state | `flink-stateful`: EXACTLY_ONCE checkpoints, unaligned; at-least-once sink | `kstreams-2t-eos`: `exactly_once_v2` (transactional producers; its consumers forced to `read_committed`) | always (state committed with its offsets); at-least-once sink | ✅ state equal; 📝 Kafka Streams' delivery is stronger (transactional) |
| **Second**: at-least-once state where possible | `flink-stateful-alos`: AT_LEAST_ONCE checkpoints, unaligned off | `kstreams-stateful-rdbparity-2t`: `at_least_once` | unchanged (cannot be weakened) | 📝 Spark keeps the stronger guarantee |

- Measured effect: Flink is identical under both modes at a 2 s interval (latency, CPU,
  provisioning point 6 workers). Kafka Streams has the same provisioning point (5 workers)
  and about one core less worker CPU under exactly-once, but p50 ~1.7 s / p99 ~2.1 s at 2 s
  commits (the stateful sub-topology reads the repartition topic only after the upstream
  transaction commits), against 11 ms / ~150 ms with at-least-once state.
- The latency exporter reads `read_uncommitted` in every view (Kafka's default); a
  `read_committed` control (`kstreams-2t-eos-rc`, 6 workers) adds only ~0.15 s.

## RES: resources

| Setting | Flink | Kafka Streams | Spark | Status |
|---|---|---|---|---|
| Pod CPU (request = limit) | 1.5 vCPU | 1.5 vCPU | 1.5 vCPU | ✅ |
| Pod memory (request = limit) | 4608 Mi | 4608 Mi | 4608 Mi | ✅ |
| Workers per node (m6in.large, 1930m allocatable) | 1 | 1 | 1 | ✅ |
| Processing threads per worker | 2 (1 slot, 2 tasks: source+matcher chain, keyed aggregation) | 2 (`num.stream.threads=2`; one input task, one repartition task per pod) | 2 (2 cores, `task.cpus=1`; one task per stage) | ✅ |
| Input partitions / parallelism | W / `parallelism=W` | W (repartition topic: W) | W / `shuffle.partitions=W` | ✅ |
| JVM heap | ~1416 MiB task heap (`process.size` 4000m) | 3072 MiB (`-Xms=-Xmx`) | 3 GiB executor (+512 MiB overhead, 256 MiB off-heap; the worker daemon JVM shares the pod) | 📝 each engine's memory model; same pod budget |
| RocksDB memory | 1338 MiB managed pool, bounded, cache + memtables shared | 128 MiB cache + 4 x 128 MiB write buffers per store (memory setter) | 128 MiB cache + 4 x 128 MiB write buffers per store | ✅ state fits in memory everywhere (781/W MiB per worker, 156 MiB at 5 workers) |
| Coordinator off the worker nodes | JobManager (manager node) | none | driver (manager node, ~0.15-0.3 vCPU) | 📝 |

## APP: application code

| Setting | Flink | Kafka Streams | Spark | Status |
|---|---|---|---|---|
| Matcher | `SimpleMatcherService.createFromZipf`, seed `0x2e3fac4f58fc98b4` | same | same | ✅ |
| State logic | `AdvancedStateConsumer`, 8 KiB state, output every update | same | same | ✅ |
| State accesses per update | 1 read + 1 write | 1 read + 1 write | 1 read + 1 write | ✅ |
| Timestamp step -> matcher | chained, no serialization | same thread, no serialization | `MapElements` -> `MapPartitions`, no serialization (optimized plan, test `noSerializationBetweenTimestampMapAndMatcher`) | ✅ |
| Shuffled record | Kryo, generic (1031 B for a 1 KiB record, ~0.2 us round trip) | hand-written serde (8 B timestamp + bytes) | Kryo, registered `TimestampedRecordKyroSerializer` | ✅ measured equivalent (`FlinkSerializationConfigTest`) |
| State value in RocksDB | Kryo, generic (8197 B, ~1.1 us round trip; registered serializer: 8198 B, same time) | raw bytes (`StateSerde`) | raw bytes (`Encoders.BINARY`) | ✅ measured equivalent |
| Output record | `ConsumerEventKafkaRecordSerializationSchema` | `ConsumerEventSerde` | (`String`, `byte[]`) tuple | ❔ same bytes assumed, not checked |

## KAFKA: Kafka clients (identical by rule)

| Setting | Flink | Kafka Streams | Spark | Status |
|---|---|---|---|---|
| Producer `compression.type` | lz4 | lz4 | lz4 | ✅ |
| Producer `linger.ms` | 5 (set; its kafka-clients 3.9 default is 0) | 5 (Kafka 4.x default) | 5 (set) | ✅ |
| Producer `batch.size` | 200 KiB (default 16 KiB) | 200 KiB | 200 KiB | ✅ |
| Producer `acks` | all (default) | all (default) | 1 | 📝 equivalent while every topic has replication factor 1 |
| Consumer fetch sizes, `max.poll.records` | defaults | defaults | defaults | ✅ (stateless study: see its section) |
| Starting offsets | earliest | earliest | earliest | ✅ |
| Replication factor | 1 | 1 (internal topics: broker default, unset = 1) | 1 | ✅ |
| Topic timestamps | LogAppendTime | LogAppendTime | LogAppendTime | ✅ |

## JVM (identical by rule)

| Setting | Flink | Kafka Streams | Spark | Status |
|---|---|---|---|---|
| Java / GC | 21, G1 defaults | 21, G1 defaults | 21, G1 defaults | ✅ |
| Diagnostics | none | JMX agent | GC log, heap dump on OOM | ✅ allowed |
| `-Xms` = `-Xmx` | ❔ (Flink's launcher) | yes | ❔ (Spark's launcher) | ❔ |

## ENG: engine production settings (allowed to differ)

| Engine | Settings |
|---|---|
| Flink | RocksDB backend, incremental checkpoints, checkpointing mode EXACTLY_ONCE with unaligned checkpoints (main view) or AT_LEAST_ONCE with unaligned off (second view; `flink.checkpointing.mode`), `object-reuse`, `force-kryo` (no measurable effect, see APP), checkpoint storage on EFS, `min-pause` 1 s |
| Kafka Streams | persistent RocksDB store with changelog topic (logging on, caching off), RocksDB memory setter, 2 stream threads, `processing.guarantee` `exactly_once_v2` (main view) or `at_least_once` (second view). `cache.max.bytes.buffering` = 64 MiB has **no effect** (the store is built without caching) |
| Spark | `RocksDBStateStoreProvider`, changelog checkpointing, checkpoint format v2, `minDeltasForSnapshot` 10, Kryo serializer + registrator + `kryo.unsafe`, off-heap 256 MiB, AQE off, strict distribution, locality wait 0, Real-Time Mode `minBatchDuration` 100 ms, Kafka preferred-locations patch off for `spark-rtm-tws`, checkpoints on EFS |

## Durability cadence (equal)

| Setting | Flink | Kafka Streams | Spark | Status |
|---|---|---|---|---|
| Checkpoint / commit interval | 2 s | 2 s (`commit.interval.ms`) | 2 s (Real-Time Mode trigger) | ✅ |
| State durable every | 2 s (incremental checkpoint) | continuously (changelog), offsets every 2 s; with exactly-once state, state, offsets and output committed together in one transaction every 2 s | 2 s (changelog checkpoint per epoch); snapshot every 10 epochs | ✅ |
| Interval sweep (diagnostic, at each system's provisioning point) | 2/5/10/30 s, both modes (6 workers) | 2/5/10/30 s, both guarantees (5 workers); exactly-once at 30 s needs producer `transaction.timeout.ms` 60 s | 2/5/10/30 s trigger (7 workers), 5 s also at 6 workers | 📝 diagnostic only |

## DEF: engine defaults (not tuned anywhere)

| Setting | Flink | Kafka Streams | Spark | Status |
|---|---|---|---|---|
| Shuffle flush timeout | `execution.buffer-timeout` 100 ms | repartition producer `linger.ms` 5 ms | `networkBufferMaxWaitTimeMs` 50 ms | 📝 defaults kept; no single value is neutral. A 10 ms check (`flink-stateful-bt10`, `spark-rtm-tws-bt10`): Flink has a better median with spare workers at +0.5-1.6 cores, Spark is worse at both worker counts |
| State consistency after failure / output delivery | see "Guarantees and result views" | | | |
| RocksDB compaction / compression | level / Snappy (Flink 2.0 defaults) | universal / none (Kafka Streams defaults) | level / lz4 (Spark default `stateStore.rocksdb.compression=lz4`, RocksDB default compaction) | 📝 state value 8 KiB -> ~1.1 KiB with lz4 |
| Network buffers | 10% of Flink memory (334 MiB) | n/a (Kafka) | Spark defaults | 📝 |

## HARN: harness (identical)

Load generator (2 pods, 1 KiB records, 500k records/s, adaptive partitioning off, 512 MiB
buffer), latency exporter (broker LogAppendTime to output), topics recreated per execution,
1200 s per repetition, 3 repetitions, 180 s warm-up, `lagTrend` SLO test (1% of
Theodolite's load value 250000 = 2.5k records/s), Prometheus metrics as in
`kubernetes/scripts/dump-per-series-metrics.sh`. Kafka: 3 brokers (m6in.2xlarge, 2500 GiB
gp3), replication factor 1; every topic of every system on these brokers, including Kafka
Streams' internal topics, its transaction log under exactly-once, and the `input-shuffle`
topic of the Spark variants below. The Kafka exporter's topic regex includes `input-shuffle`
(`kubernetes/values.yaml`).

## Images

Image tags of the paper runs; the README maps each tag to the commit that builds it.

| System | Image | Note |
|---|---|---|
| Flink | `shuffle-flink:gb0929eb1` | adds the optional `flink.buffer.timeout.ms` and `flink.checkpointing.mode` settings; with both unset, the job equals the `g8b00db0f` image used by the `flink-stateful` runs |
| Kafka Streams | `shuffle-kstreams:g2026c1b1` | all stateful Kafka Streams runs |
| Spark | `shuffle-spark:spark4.3.0-v8` | v8 adds only the two-query mode; the `spark-rtm-tws` / `spark-mb-tws` code path is unchanged from v7 |

## Optional settings (unset in every main-view run)

| Scenario key -> environment variable | Effect | Used by |
|---|---|---|
| `flink_checkpointing_mode` -> `FLINK_CHECKPOINTING_MODE` | AT_LEAST_ONCE, unaligned off | second view |
| `flink_buffer_timeout_ms` -> `FLINK_BUFFER_TIMEOUT_MS` | network buffer timeout | `flink-stateful-bt10` |
| `spark_shuffle_streaming_buffer_wait_ms` -> `SPARK_SHUFFLE_STREAMING_BUFFER_WAIT_MS` | `spark.shuffle.streaming.networkBufferMaxWaitTimeMs` | `spark-rtm-tws-bt10` |
| `kstreams_producer_transaction_timeout_ms` -> `KAFKASTREAMS__PRODUCER_TRANSACTION_TIMEOUT_MS__` | producer `transaction.timeout.ms` | `kstreams-2t-eos-int30s` |
| `latency_exporter_isolation_level` -> `KAFKA_ISOLATION_LEVEL` (exporter) | `read_committed` | `kstreams-2t-eos-rc` |
| `spark_worker_cores` -> `SPARK_WORKER_CORES` | task slots per worker | `spark-rtm-decoupled-tws` |
| `spark_async_progress_tracking` -> `SPARK_ASYNC_PROGRESS_TRACKING` | async progress tracking on/off | stateless synchronous-commit control, two-query and Kafka-shuffle variants |

## Worker counts

- Every curve: the provisioning point plus four more worker counts at step 1 (stateful
  Flink and Kafka Streams up to 12 workers). Stateless Spark micro-batch: provisioning point
  only; stateful micro-batch 5-12 workers.
- Diagnostics (interval sweeps, flush timeouts, the two Spark variants below, Kafka Streams
  commit-interval checks) are not on the Pareto fronts.

## Kafka-shuffle variant `spark-rtm-shuffle-rocksdb` (paper Section 7.5): differences from `spark-rtm-tws`

Same engine (Spark 4.3), state store settings, state encoding, Kafka client settings and JVM
flags as `spark-rtm-tws`; per-record state access in both. Not on the fronts; runs at 5-8
workers with async progress tracking off and at 7 workers with it on.

| Setting | `spark-rtm-tws` | Kafka shuffle | Status |
|---|---|---|---|
| Shuffle | pipelined streaming shuffle (in-engine) | Kafka topic `input-shuffle`, keyed by rule, W partitions, on the main brokers | 📝 the comparison's subject |
| Stateful operator | `TransformWithStateExec` | `mapPartitions` opening Spark's RocksDB `StateStore` (application code) | 📝 |
| Queries | 1 | 2 (matcher, counter), one driver | 📝 |
| Async progress tracking | off (stateful Real-Time Mode) | off on both queries (set explicitly; Spark would enable it) | ✅ |
| State store checkpoint format | v2 | v1 (application code cannot keep v2's lineage) | 📝 limitation: v1 rerun hazard on executor failure |
| Kafka preferred-locations patch / locality wait | off / 0 | on / 30 s (keeps each partition's store on one executor) | 📝 |
| Executor heap | 3 GiB | 3 GiB | ✅ |
| Features | timers, TTL, event time, rescaling available | none | 📝 |

## Two-query diagnostic `spark-rtm-decoupled-tws`: differences from `spark-rtm-tws`

| Setting | `spark-rtm-tws` | Two queries | Status |
|---|---|---|---|
| Queries | 1 | 2, split at `input-shuffle` (identity partitions), Spark's shuffle stays in query 2 | 📝 |
| Task slots per worker | 2 | 3 (`SPARK_WORKER_CORES=3`, same 1.5 vCPU pod): Real-Time Mode holds slots for all stages of each query | 📝 |
| Async progress tracking | off | off on both (one variant: on for query 1, `stateful/runs/spark-rtm-decoupled-tws-apt-7w.yaml`) | ✅ |
| State guarantee | exactly-once | at-least-once (a replay of query 1 is counted again) | 📝 diagnostic only |

## Stateless study (filter): differences

Same pods, JVM flags, producer settings, intervals, durations and SLO test.

| Setting | Stateless study | Status |
|---|---|---|
| Processing | filter: forward a record once if it matches a rule; no shuffle, no state; 32 B output | 📝 |
| Load / load generators | 1M (4 pods), 2M (8 pods) records/s | 📝 |
| Kafka brokers | 3 at 1M, 6 at 2M (same load per broker) | 📝 |
| Processing threads per worker | 1 (Flink 1 task, Kafka Streams 1 thread, Spark `task.cpus=2`: one per stage) | ✅ same rule |
| Consumer fetch sizes | 10 MiB per partition, 64 MiB per request, 4 MiB receive buffer, all three systems | 📝 Kafka's 1 MiB per-partition default capped every system at 1M records/s |
| Spark Real-Time Mode async progress tracking | engine default (on for stateless Real-Time Mode in 4.3); synchronous-commit control `spark-rtm-filter-sync` | 📝 |
| Guarantees | no state: offsets only; at-least-once delivery for all. Flink EXACTLY_ONCE (single chained task, one input channel, so the mode changes nothing), Kafka Streams `at_least_once` | ✅ |
| Execution names | `...-f10m-...` (`run_name_tag` in `stateless/shared-config.yaml`) | |
