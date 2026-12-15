# ShuffleBench

A benchmark for generic, large-scale shuffle operations on continuous stream of data, implemented with state-of-the-art stream processing frameworks.

This branch holds the code and experiment material of our latency-cost study of the following frameworks:

* [Apache Flink](https://flink.apache.org/) 2.0
* [Apache Spark (Structured Streaming)](https://spark.apache.org/) 4.3, with micro-batch and Real-Time Mode
* [Apache Kafka Streams](https://kafka.apache.org/documentation/streams/) 4.2

The study runs ShuffleBench's stateful shuffle workload (matching, shuffle by rule, and an aggregation with keyed state per rule) and, added on this branch, a stateless filter workload without shuffle or state.

Additionally, a load generator and a tool for measuring and exporting the latency are provided.

## Usage

The most straightforward way to run experiments with ShuffleBench is to use the [Theodolite](https://www.theodolite.rocks/) benchmarking framework.
This allows you to run experiments on Kubernetes clusters in a fully automated, reproducible way including setting up stream processing application, starting the load generator, measuring performance metrics, and collecting the results.

Theodolite benchmark specifications for ShuffleBench can be found in [`kubernetes`](kubernetes). There, you can also find detailed instructions on how to run the benchmarks.

To engage at a lower level, you can also run the benchmark implementations and the load generator manually using the Kubernetes manifests in [`kubernetes`](kubernetes) or run the provided container images or the Java applications directly.

The experiment definitions, analysis scripts, and figures of the latency-cost study are in [`evaluation/latency-cost`](evaluation/latency-cost), together with instructions to reproduce the paper's figures and tables from the raw results (archived on Zenodo: <https://doi.org/10.5281/zenodo.25236916>).

## Build and Package Project

Gradle is used to build, test, and package the benchmark implementations, the load generator, and the latency exporter tool.
To build all subprojects, run:

```sh
./gradlew build
```

## Build and Publish Images

Except the ShuffleBench implementations for Spark, all implementations can be packaged as container images and pushed to a registry using Jib by running:

```sh
ORG_GRADLE_PROJECT_imageRepository=<your.registry.com>/shufflebench ./gradlew jib
```

The Flink image builds on a Flink 2.0 base image with Java 21 (`flinkBaseImage` in `gradle.properties`, built from `shuffle-flink/Dockerfile`).

For Spark, we have to build and push the image manually (e.g., using the Docker daemon):

```sh
./gradlew :shuffle-spark:shadowJar
docker build -t <your.registry.com>/shufflebench/shuffle-spark:<tag> shuffle-spark/
docker push <your.registry.com>/shufflebench/shuffle-spark:<tag>
```

The Kubernetes manifests refer to `your.registry.example/shufflebench/...`; replace it with your registry (see [`evaluation/latency-cost/README.md`](evaluation/latency-cost/README.md#images) for the image tags of the study).

## How to Cite

If you use this latency-cost study or its material in your research, please cite:

> Adriano Marques Garcia, Adriano Vogel, Sören Henning, Otmar Ertl, and Rick Rabiser. 2026. Latency–Cost Benchmarking Analysis of Stream Processing Frameworks: Code and Raw Results. Zenodo. DOI: [10.5281/zenodo.25236916](https://doi.org/10.5281/zenodo.25236916)

A reference to the paper will be added here once it is public.

If you use ShuffleBench in your research, please cite:

> Sören Henning, Adriano Vogel, Michael Leichtfried, Otmar Ertl, and Rick Rabiser. 2024. ShuffleBench: A Benchmark for Large-Scale Data Shuffling Operations with Distributed Stream Processing Frameworks. In *Proceedings of the 15th ACM/SPEC International Conference on Performance Engineering (ICPE '24)*. Association for Computing Machinery, New York, NY, USA, 2–13. DOI: [10.1145/3629526.3645036](https://doi.org/10.1145/3629526.3645036)
