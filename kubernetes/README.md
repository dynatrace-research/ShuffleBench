# Running ShuffleBench in Kubernetes

***The manifests refer to images under `your.registry.example`. Build and publish the images to
your registry first and replace that name everywhere in this folder (see
[`evaluation/latency-cost/README.md`](../evaluation/latency-cost/README.md#images)).***

This document describes how to set up a Kubernetes cluster in AWS and run the ShuffleBench
implementations as in the latency-cost study. The study's experiment definitions are in
[`evaluation/latency-cost/experiments`](../evaluation/latency-cost/experiments).

## Set up the Kubernetes cluster in AWS

`cluster.yaml` defines an [Amazon EKS](https://aws.amazon.com/eks/) cluster with the node groups
and instance types of the study (one node per worker pod):

| Node group | Instance type | Used for |
|---|---|---|
| `sut` | m6in.large | workers of the system under test (W nodes) |
| `kafka` | m6in.2xlarge | Kafka brokers (3; 6 for the 2M records/s runs) |
| `loadgen` | m6in.xlarge | load generators (2 at 500k, 4 at 1M, 8 at 2M records/s) |
| `manager` | m6i.large | Flink JobManager, Spark master and driver |
| `infra` | m6i.xlarge | Theodolite, Prometheus, Grafana, Strimzi |

**Adjust the cluster name, region and node counts in the file**, then run:

```sh
eksctl create cluster -f cluster.yaml
```

The node counts in `cluster.yaml` are a starting point. Scale the node groups to the configuration
you want to run, for example with `eksctl scale nodegroup` or:

```sh
scripts/scale-cluster.sh sut 7        # 7 worker nodes
scripts/scale-cluster.sh kafka 3
scripts/scale-cluster.sh loadgen 2
```

EKS does not install the Kubernetes metrics server, so `kubectl top` does not work by default:

```sh
kubectl apply -f metrics-server.yaml
```

Kafka needs the `kafka` storage class (gp3 [Amazon EBS](https://aws.amazon.com/ebs/) volumes):

```sh
kubectl apply -f aws/kafka-storage-class.yaml
```

Flink and Spark write their checkpoints to a shared [Amazon EFS](https://aws.amazon.com/efs/) file
system. Create it and its storage class and volume claims as described in
[`aws/EFS-README.md`](aws/EFS-README.md) (`aws/efs-setup.sh`).

**Hint: the EKS cluster, the Kafka volumes (2500 GiB per broker) and EFS cause high costs when they
run for a long time.**

## Install Theodolite and the benchmarks

[Theodolite](https://www.theodolite.rocks/) sets up the benchmark infrastructure (Kafka with
Strimzi, Prometheus, Grafana) and runs the experiments from `Benchmark` and `Execution` resources.
The study used the Theodolite Helm chart vendored in [`theodolite/`](theodolite), with the
operator pinned to v0.9.0 in `values.yaml`. Fetch the chart's dependencies once, then install
Theodolite, the benchmark ConfigMaps and the three benchmarks with one script:

```sh
helm repo add grafana https://grafana.github.io/helm-charts
helm repo add prometheus-community https://prometheus-community.github.io/helm-charts
helm repo add strimzi https://strimzi.io/charts/
helm dependency update theodolite/helm
./scripts/install-theodolite.sh
```

The script waits for the operator, recreates the ConfigMaps `shufflebench-resources-*` from the
folders `shuffle-*`, and applies `theodolite-benchmark-{flink,kstreams,spark}.yaml`. Run it again
after changing a manifest, so that the ConfigMaps match.

## Run the experiments

Generate the executions of a study and run those of one worker count, one at a time (the cluster
must have that many `sut` nodes):

```sh
cd ../evaluation/latency-cost/experiments
./generate.py
./run-executions.sh stateful/7w spark-rtm-tws-sel1000-ss08192
```

Collect the results before the operator or Prometheus pods restart (both keep data in `emptyDir`
volumes):

```sh
scripts/unattended/fetch-queue-results.sh --dest ../evaluation/latency-cost/data/raw/stateful/500k
```

Further helpers in [`scripts/`](scripts): `dump-per-series-metrics.sh` (node and pod metrics per
series), `reset-spark-bench.sh` and `teardown-flink.sh` (clean up after an aborted execution).

## Run the implementations manually

The `shuffle-*` folders contain the Kubernetes manifests of each component. For example, to deploy
the Kafka Streams implementation with the load generator:

```sh
kubectl apply -f shuffle-latency-exporter # Only required if latency should be measured
kubectl apply -f shuffle-kstreams
# Maybe wait some time
kubectl apply -f shuffle-load-generator
```

To remove the components, run:

```sh
kubectl delete -f shuffle-load-generator
# Maybe wait some time
kubectl delete -f shuffle-kstreams
kubectl delete -f shuffle-latency-exporter
```

## Uninstall

```sh
helm uninstall theodolite                      # also deletes the Kafka volumes
(cd aws && ./efs-teardown.sh <cluster-name> [region])   # before deleting the cluster
eksctl delete cluster -f cluster.yaml --disable-nodegroup-eviction
```
