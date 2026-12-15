# Raw results

The raw results are not in git (about 0.6 GB, plus 0.6 GB of Spark logs). They are on Zenodo
(<https://doi.org/10.5281/zenodo.25236916>) as separate archives; unpack them in this folder:

```sh
cd evaluation/latency-cost/data
tar xzf latency-cost-raw-stateful.tar.gz     # raw/stateful/
tar xzf latency-cost-raw-stateless.tar.gz    # raw/stateless/
tar xf  latency-cost-spark-logs.tar          # raw/spark-logs/ (only for spark_progress.py)
cd ../per-run-plots && unzip ../data/latency-cost-per-run-plots.zip   # PDFs for the indexes
```

```
data/raw/
├── stateful/500k/              stateful study, 500k records/s
├── stateful/probes-20261124/   short two-query and Kafka-shuffle probe runs (Sec. 7)
├── stateless/1M/               stateless study, 1M records/s
├── stateless/2M/               stateless study, 2M records/s
└── spark-logs/                 Spark driver, worker and GC logs (.tar.gz; driver logs hold the streaming progress)
```

The analysis scripts read `data/raw/` by default. To keep the data elsewhere, set
`LATENCY_COST_DATA` to the folder that contains `stateful/` and `stateless/`.

## One folder per configuration

`shufflebench-<W>w-<scenario>[-f10m]-sel1000-ss<state size in bytes>/`, as Theodolite wrote it
(`-f10m` marks the stateless study's consumer fetch sizes). `<scenario>` is a key of
`experiments/<study>/scenarios.yaml`. Each folder holds three repetitions (`<rep>` = 1, 2, 3):

| File | Content |
|---|---|
| `exp0-execution-configuration` | the Theodolite execution, as applied (all settings of the run) |
| `exp0-benchmark-configuration` | the Theodolite benchmark, including the SLO definitions |
| `exp0-result`, `exp0_capacity.csv` | Theodolite's SLO-test result for the run (`analysis/capacity.py` recomputes it per repetition) |
| `exp0_<load>_<W>_generic_<metric>_<rep>.csv` | one Prometheus series per metric and repetition (`labels,timestamp,value`) |
| `latency_histogram_buckets.csv` | latency histogram buckets over the run window |
| `results-extra/` | per repetition, one column per node or pod: node CPU, memory and network per node group, worker pod CPU and CPU throttling (for the per-run plots and `resource_summary.py`) |

Main metrics (`<metric>`):

| Metric | Unit | Content |
|---|---|---|
| `latency_p50_total`, `latency_p99_total`, ... | s | end-to-end latency quantile over a rolling 600 s window; its last sample is the steady-state value of the repetition |
| `latency_p50`, `latency_p99`, ... | s | the same over a 10 s window |
| `input_throughput`, `output_throughput` | records/s | records consumed from `input` by the system under test, and written to `output` |
| `consumer_lag`, `lagTrend`, `lagTrend_shuffle` | records | consumer lag of the system under test on `input` (`_shuffle`: on `input-shuffle`, Spark variants of Sec. 7) |
| `node_cpu_<group>_pct` | % per node | node CPU (100 % minus idle) of the node group `sut`, `kafka`, `loadgen`, `manager`, `infra` |
| `node_memory_<group>_bytes`, `node_network_{rx,tx}_<group>_bps` | bytes, bytes/s | node memory and network per node group |

Series are sampled every 5 s; a repetition runs 1200 s, and the analysis uses 600-1200 s.

## Names

The execution configurations name Spark's benchmark `shuffle-spark-tuned` and its manifests
`shuffle-sparkStructuredStreaming-tuned`; on the branch these are `shuffle-spark` and
`kubernetes/shuffle-sparkStructuredStreaming/`. Image references show the tags of the README's
image table; the registry is replaced by `your.registry.example`.
