# Latency–Cost Benchmarking of Stream Processing Frameworks: Replication Package

Material for the paper *Latency–Cost Benchmarking Analysis of Stream Processing Frameworks*.
It compares Apache Flink 2.0, Kafka Streams 4.2 and Apache Spark 4.3
(Real-Time Mode and micro-batch) on a stateless and a stateful ShuffleBench workload, on Kubernetes
(Amazon EKS).

This folder lives on the branch `ShuffleBench-Latency-Cost-PVLDB` of
[ShuffleBench](https://github.com/dynatrace-research/ShuffleBench). The archived version of the
branch and the raw results are on Zenodo: <https://doi.org/10.5281/zenodo.25236916>.

## Contents

```
evaluation/latency-cost/
├── README.md            this file
├── experiments/
│   ├── generate.py      Theodolite executions from shared-config.yaml + scenarios.yaml
│   ├── run-executions.sh  runs the executions of one worker count, one at a time
│   ├── CONFIG.md        side-by-side configuration of the three systems
│   ├── stateful/        stateful study: shared-config.yaml, scenarios.yaml, runs/ (two hand-written runs)
│   └── stateless/       stateless study: shared-config.yaml, scenarios.yaml
├── analysis/            scripts for the figures, tables and per-run plots
├── figures/             the paper's data figures (PDF), as make_paper_figures.sh writes them
├── per-run-plots/       one index per load level: SLO test, latency, CPU and drain time per repetition
└── data/                README.md: layout of the raw results (download from Zenodo into data/raw/)
```

The benchmark code is in the ShuffleBench modules at the root of the branch, and the Kubernetes
manifests and Theodolite benchmarks in [`kubernetes/`](../../kubernetes).

## Paper-to-repository map

| Paper | Where |
|---|---|
| Workloads (Sec. 3.1): stateless filter, stateful consumer | `commons/` (matcher, `AdvancedStateConsumer`), `processing.mode` in each implementation |
| Implementations (Sec. 2, 4.3) | `shuffle-flink/`, `shuffle-kstreams/`, `shuffle-spark/` (micro-batch, Real-Time Mode, the two-query and Kafka-shuffle variants of Sec. 7) |
| SLO test and provisioning point (Sec. 3.2) | `lagTrend` SLO in `kubernetes/theodolite-benchmark-*.yaml`; per-repetition verdicts: `analysis/capacity.py` |
| Cluster (Sec. 4.1, Table 1) | `kubernetes/cluster.yaml`, `kubernetes/values*.yaml` |
| Framework configuration (Sec. 4.3, Table 2) | [`experiments/CONFIG.md`](experiments/CONFIG.md); the manifests in `kubernetes/shuffle-*/` |
| Measurement (Sec. 4.4) | latency exporter (`latency-exporter/`), Theodolite SLO and metric queries; "Measurement" below |
| Experiments (Sec. 5-7) | `experiments/stateless/`, `experiments/stateful/` (`scenarios.yaml` names every configuration) |
| Figures 4-7 | `analysis/make_paper_figures.sh` |
| Tables 3-5 | "Tables" below |
| Startup drain, micro-batch durations (Sec. 6) | `analysis/drain_time.py`, `analysis/spark_progress.py` |

## Path A: figures and tables from the results (no cluster)

Requirements: Python 3.12 and the packages in `analysis/requirements.txt` (the figures were made
with matplotlib 3.6.3).

```sh
cd evaluation/latency-cost
# Download latency-cost-raw-stateful.tar.gz and latency-cost-raw-stateless.tar.gz from Zenodo
# and unpack them in data/ (see data/README.md), or point LATENCY_COST_DATA at a folder with
# the same layout.
pip install -r analysis/requirements.txt
analysis/make_paper_figures.sh /tmp/figures    # default output: figures/
```

The output is pixel-identical to the PDFs in `figures/`:

| Figure | Files |
|---|---|
| Figure 4: stateless latency-cost fronts | `stateless_cdp_{p50,p99}_{1M,2M}.pdf` |
| Figure 5: stateful worker CPU | `stateful_cpu.pdf` |
| Figure 6: stateful latency-cost fronts | `stateful_cdp_{p50,p99}.pdf` (exactly-once state), `stateful_alos_cdp_{p50,p99}.pdf` (at-least-once state), `legend_cdp.pdf` |
| Figure 7: epoch length (checkpoint/commit interval) | `interval_sweep.pdf` |

### Tables

The tables are not generated; their values come from these commands, run in `analysis/` on the
result folders in `data/raw/` (one folder per configuration,
`shufflebench-<W>w-<scenario>-sel1000-ss<state size>`). Cores are the mean of the three repetitions
over 600-1200 s; latency is the steady-state p50/p99 of each repetition (see "Measurement"), and
the table gives the median of the three.

| Table | Source |
|---|---|
| Table 1 (cluster) | `kubernetes/cluster.yaml`, `kubernetes/values.yaml` |
| Table 2 (framework configuration) | `experiments/CONFIG.md` |
| Table 3 (provisioning points) | provisioning point: `capacity.py <run folders>`; cores: `resource_summary.py --brief <run folder at the provisioning point>` |
| Table 4 (state guarantees) | latency: `steady_state_stats()` in `plot_cost_delay_scatter.py`; cores: `resource_summary.py --brief` |
| Table 5 (Spark Real-Time Mode, epoch and query structure) | epoch rows: `plot_interval_sweep.py` (prints medians and per-repetition values); 6-worker and two-query rows: `resource_summary.py --brief` and `steady_state_stats()` on their run folders |

### Per-run plots

`analysis/plot_per_run.py` draws one figure per configuration, one column per repetition:
throughput, latency, consumer lag, worker CPU, CPU throttling, memory, worker and broker network,
and broker CPU, with the 600-1200 s window shaded. `per-run-plots/` lists every repetition with its
SLO-test verdict, latency, cores and startup drain time; the PDFs are on Zenodo
(`latency-cost-per-run-plots.zip`, unpack into `per-run-plots/`).

```sh
analysis/plot_per_run.py data/raw/stateful/500k/shufflebench-7w-spark-rtm-tws-sel1000-ss08192 --out-dir /tmp/per-run
```

Broker CPU shows short spikes, one 5 s sample wide, on all brokers at once. These are Kafka rolling
the log segments of the `input` topic, not the system under test. Each partition receives the same
share of the input, so all partitions reach the 1 GiB segment size (Kafka's default) together,
about every 2 s × workers, and on each roll the broker flushes the closed segment to disk. The
spikes appear at the same spacing in every system with the same worker count, and before any
retention deletion starts. Because the series is sampled every 5 s, they appear at a multiple of
the roll period (25 s at 6 workers, 45 s at 11). In the 600-1200 s mean they add 0.3-0.7 broker
cores (4-13 %), about the same for every system at a given worker count. Node CPU is 100 % minus
idle time, so time spent waiting on the disk counts as busy.

## Path B: running the experiments (Kubernetes cluster)

The experiments ran on Amazon EKS; any Kubernetes cluster with the same node types works the same
way. A full study takes days of cluster time, and the Kafka brokers and their volumes are the
largest cost.

1. **Build and publish the images.** The manifests refer to `your.registry.example/...`: the paper's
   images are in an internal registry. Build your own and replace the registry in every manifest
   under `kubernetes/` (keep the tags, or update them everywhere). See "Images" below.
2. **Create the cluster and install Theodolite**: [`kubernetes/README.md`](../../kubernetes/README.md)
   (`cluster.yaml`, EFS for the Flink and Spark checkpoints, `scripts/install-theodolite.sh`).
3. **Generate the executions** of a study:
   ```sh
   cd evaluation/latency-cost/experiments
   ./generate.py                 # stateful study  -> stateful/<W>w/<run>/execution.yaml
   ./generate.py --dir stateless # stateless study -> stateless/<W>w/<run>/execution.yaml
   ```
4. **Scale the node groups** to the worker count, brokers and load generators of the runs
   (Table 1; `kubernetes/scripts/scale-cluster.sh`), and **run** them:
   ```sh
   ./run-executions.sh --list stateful/7w
   ./run-executions.sh stateful/7w spark-rtm-tws-sel1000-ss08192
   ```
   The two runs in `stateful/runs/` (asynchronous progress tracking on) are applied with
   `kubectl apply -f`.
5. **Collect the results.** Theodolite writes them to its results volume; copy each execution's
   folder into `data/raw/<study>/<load>/` (`kubernetes/scripts/unattended/fetch-queue-results.sh`
   does this) and continue as in path A.

## Measurement

- **Latency**: from the broker's `LogAppendTime` of an input record to that of the output record it
  causes, measured by the latency exporter as a histogram and scraped every second. The reported
  p50/p99 of a repetition is computed over the last 600 s of the 1200 s run.
- **SLO test**: Theodolite's `lagTrend` SLO: the slope of the consumer lag after a 180 s warm-up
  must stay below 1 % of Theodolite's load value (250k, so 2.5k records/s). A worker count passes
  when all three repetitions pass; the provisioning point is the smallest one that passes.
- **Cost**: worker CPU (cores, summed over the worker pods) and broker CPU (summed over the broker
  nodes), averaged over 600-1200 s.
- **Startup drain**: time from the largest consumer lag in the first 300 s until the lag first
  falls to at most twice its steady-state median (or 100k records) (`analysis/drain_time.py`).

## Images

The paper ran these images. Their tags carry the commit they were built from in the internal
repository, which is not public. The code of all of them is the first commit of this branch on top
of ShuffleBench `main`: later images only add optional settings, unset in the runs that used the
earlier ones.

Rebuilt images run the same code but are not byte-identical to the paper's: the base images and
the Java 21 package resolve to their current patch releases at build time.

| Image | Tag | Runs | Build |
|---|---|---|---|
| `shuffle-flink` | `gb0929eb1` | Flink runs; earlier runs used `g8b00db0f`, identical without the optional `flink.buffer.timeout.ms` and `flink.checkpointing.mode` | `./gradlew :shuffle-flink:jib` |
| `shuffle-kstreams` | `g2026c1b1` | all Kafka Streams runs | `./gradlew :shuffle-kstreams:jib` |
| `shuffle-spark` | `spark4.3.0-v8` | Spark runs; earlier runs used `v7`, identical except for the two-query mode it lacks | `docker build` (below) |
| `load-generator` | `round-robin-v1` | all runs | `./gradlew :load-generator:jib` |
| `latency-exporter` | `latest` | all runs | `./gradlew :latency-exporter:jib` |
| `shuffle-spark-offset-committer` | `latest` | all Spark runs (sidecar publishing Spark's progress as consumer-group offsets) | `./gradlew :shuffle-spark-offset-committer:jib` |

Building:

```sh
# 1. Registry: set imageRepository and flinkBaseImage in gradle.properties
#    (or pass -PimageRepository=... -PimageTag=...).
# 2. Flink base image (Flink 2.0 with Java 21, no job jar): build shuffle-flink/Dockerfile and push it
#    under the name in flinkBaseImage. shuffle-flink/Dockerfile.base-nojar documents how the paper's
#    base image was derived from an older one; you do not need it.
docker build -t <registry>/shufflebench/shuffle-flink:flink2.0.0-java21-nojar shuffle-flink/
docker push <registry>/shufflebench/shuffle-flink:flink2.0.0-java21-nojar
# 3. Flink, Kafka Streams, load generator, latency exporter, offset committer:
./gradlew jib -PimageRepository=<registry>/shufflebench -PimageTag=<tag>
# 4. Spark (Spark 4.3.0, Java 21; the job jar is built first):
./gradlew :shuffle-spark:shadowJar
docker build -t <registry>/shufflebench/shuffle-spark:spark4.3.0-v8 shuffle-spark/
docker push <registry>/shufflebench/shuffle-spark:spark4.3.0-v8
# 5. Replace your.registry.example in kubernetes/ (and the tags, if you chose others):
grep -rl your.registry.example kubernetes/ | xargs sed -i 's#your.registry.example#<registry>#g'
```

## Names in the raw results

The raw results on Zenodo name Spark's Theodolite benchmark `shuffle-spark-tuned` and its manifests
`shuffle-sparkStructuredStreaming-tuned` (internal names). On this branch they are `shuffle-spark`
and `kubernetes/shuffle-sparkStructuredStreaming/`, which replace ShuffleBench's earlier Spark setup.
The executions are otherwise the same: `generate.py` on this branch reproduces every execution of
both studies.

## Versions

Flink 2.0.0, Kafka Streams 4.2.0 (Kafka clients 4.2.0; Flink's Kafka connector 4.0.1-2.0, Spark's
Kafka clients 3.9.2), Spark 4.3.0, Java 21, Theodolite operator v0.9.0 (chart vendored in
`kubernetes/theodolite/`), Strimzi operator 0.36, Kubernetes 1.35 on Amazon EKS.

## License and citation

Code: Apache-2.0, as ShuffleBench. Raw results, logs and per-run plots on Zenodo: CC BY 4.0.
If you use this material, please cite the Zenodo record
(see [`CITATION.cff`](../../CITATION.cff)), and ShuffleBench:

> Sören Henning, Adriano Vogel, Michael Leichtfried, Otmar Ertl, and Rick Rabiser. 2024. ShuffleBench:
> A Benchmark for Large-Scale Data Shuffling Operations with Distributed Stream Processing Frameworks.
> In *Proceedings of the 15th ACM/SPEC International Conference on Performance Engineering (ICPE '24)*.
> DOI: [10.1145/3629526.3645036](https://doi.org/10.1145/3629526.3645036)
