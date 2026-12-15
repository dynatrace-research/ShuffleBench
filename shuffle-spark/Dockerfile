# syntax=docker/dockerfile:1.6
# Use AWS public ECR mirror to avoid Docker Hub anonymous pull rate limits
# (mirror of docker.io/library/ubuntu, no auth required).
FROM public.ecr.aws/ubuntu/ubuntu:22.04

# Set environment variables for Spark version
ENV SPARK_VERSION=4.3.0

# Set environment variables for non-interactive installation
ENV DEBIAN_FRONTEND=noninteractive

# Update and install required packages
RUN apt-get update && apt-get install -y --no-install-recommends \
    curl \
    tar \
    bash \
    zip \
    openjdk-21-jre-headless \
    && apt-get clean && rm -rf /var/lib/apt/lists/*

# Verify Java installation
RUN java --version

# Set JAVA_HOME environment variable
ENV JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
ENV PATH=$JAVA_HOME/bin:$PATH

# Helper: try a list of mirrors in order and stop at the first that succeeds.
# Apache's dlcdn is frequently throttled; regional CDN mirrors are usually
# 10-50x faster. We try them first and fall back to dlcdn / archive.
#
# Mirrors used (path layout under each base must match Apache's):
#   https://mirror.cogentco.com/pub/apache              (US, Cogent backbone)
#   https://mirrors.ocf.berkeley.edu/apache             (US west coast)
#   https://ftp.halifax.rwth-aachen.de/apache           (EU, RWTH Aachen)
#   https://dlcdn.apache.org                            (Apache CDN, current only)
#   https://archive.apache.org/dist                     (permanent archive, last resort)
#
# `curl --speed-limit 100000 --speed-time 30` aborts a stuck mirror after 30s
# of <100 KB/s so we move on instead of crawling to completion.

# NOTE: We intentionally do NOT install a standalone Apache Hadoop tarball.
# The Spark distribution we use below (`spark-${SPARK_VERSION}-bin-hadoop3.tgz`)
# already bundles the Hadoop client libraries that Spark needs (HDFS / S3A /
# checkpoint FS clients). Skipping the ~1 GB Hadoop download cuts the image
# build time roughly in half. Re-add it only if you start running HDFS
# daemons in this image, or need native codecs from libhadoop.so.

# Install Spark.
# NOTE: Spark 4.3.0 is the current release, so dlcdn carries it and is much
# faster than archive.apache.org (bandwidth-throttled). Try dlcdn first; the
# archive stays as the fallback for when 4.3.0 rotates off the CDN.
#
# Cache mount: persist the downloaded tarball under /var/cache/spark across
# builds so we only pay the slow archive.apache.org download once. The cache
# is keyed on SPARK_VERSION (via the `id`) so bumping the version
# automatically refreshes it.
RUN --mount=type=cache,id=spark-dist-${SPARK_VERSION},target=/var/cache/spark,sharing=locked \
    set -eu && \
    mkdir -p /opt && \
    TARBALL="/var/cache/spark/spark-${SPARK_VERSION}-bin-hadoop3.tgz" && \
    if [ ! -s "$TARBALL" ]; then \
      for base in \
          https://dlcdn.apache.org \
          https://archive.apache.org/dist \
          https://mirror.cogentco.com/pub/apache \
          https://mirrors.ocf.berkeley.edu/apache \
          https://ftp.halifax.rwth-aachen.de/apache ; do \
        echo ">>> trying $base for spark-${SPARK_VERSION}" && \
        curl -fSL --retry 3 --retry-delay 5 --retry-all-errors --connect-timeout 15 \
             "$base/spark/spark-${SPARK_VERSION}/spark-${SPARK_VERSION}-bin-hadoop3.tgz" \
             -o "$TARBALL" && break ; \
        rm -f "$TARBALL" ; \
      done ; \
    else \
      echo ">>> using cached spark-${SPARK_VERSION} tarball" ; \
    fi && \
    test -s "$TARBALL" && \
    tar -xzf "$TARBALL" -C /opt && \
    ln -s /opt/spark-${SPARK_VERSION}-bin-hadoop3 /opt/spark && \
    echo "Spark ${SPARK_VERSION} installed in /opt"

# ---------------------------------------------------------------------------
# No Spark-side patch on 4.3.0. The 4.1.1 image recompiled a patched
# OperatorStateMetadataV2Reader (RTM + transformWithState first-batch bug);
# 4.3.0 fixes that upstream (RTM reads operator metadata at batchId - 1), and
# the 4.1.1 copy would shadow the changed 4.3.0 class.
# ---------------------------------------------------------------------------


# Copy application JAR and scripts (--chmod=0755 already sets the executable bit)
COPY build/libs/shuffle-spark-1.0-SNAPSHOT-all.jar /
COPY --chmod=0755 common.sh /common.sh
COPY --chmod=0755 spark-master /spark-master
COPY --chmod=0755 spark-worker /spark-worker

# Add Spark configuration
ADD spark-defaults.conf /opt/spark/conf/spark-defaults.conf

# Update PATH to include Spark binaries
ENV PATH=$PATH:/opt/spark/bin

# Set the working directory
WORKDIR /

# Default command (optional)
CMD ["/spark-master"]

# Default to env-var config unless explicitly enabled.
# Set USE_MICROPROFILE_CONFIG=true only when a ConfigProviderResolver is on the classpath.
ENV USE_MICROPROFILE_CONFIG=false

# App config: set USE_MICROPROFILE_CONFIG=true only when a ConfigProviderResolver is available.

# Optional env overrides:
# -e SPARK_MASTER_HOST=0.0.0.0 -e SPARK_MASTER_PORT=7077 -e SPARK_MASTER_WEBUI_PORT=8080

# Terminal commands:
# docker build -t your.registry.example/spark-eks:spark-4.1.1-java21 .
# docker run --rm --name spark-master -p 7077:7077 -p 8080:8080 your.registry.example/spark-eks:spark-4.1.1-java21
# docker logs -f spark-master
# Worker run (connect to master):
# docker run --rm --name spark-worker -p 8081:8081 your.registry.example/spark-eks:spark-4.1.1-java21 /spark-worker spark://host.docker.internal:7077

#docker push your.registry.example/spark-eks:spark-4.1.1-java21
# Note: `docker run --rm` removes the container after it exits, so `docker logs` will fail if it already stopped.

# Build marker to verify deployed image (override at build time, e.g. --build-arg IMAGE_BUILD_ID=...)
ARG IMAGE_BUILD_ID=local-dev
ENV IMAGE_BUILD_ID=${IMAGE_BUILD_ID}
