FROM flink:2.0.0

USER root

RUN apt-get update && \
    apt-get install -y --no-install-recommends openjdk-21-jre-headless && \
    apt-get clean && rm -rf /var/lib/apt/lists/*

# Verify Java installation
RUN java --version

ENV JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
ENV PATH=$JAVA_HOME/bin:$PATH

USER flink

# This image is the Flink base for jib (flinkBaseImage in gradle.properties).
# Do NOT bake the job jar in: jib adds it, and two copies in usrlib load in undefined
# order. Dockerfile.base-nojar only documents how the paper's base image was derived.
# COPY build/libs/shuffle-flink-1.0-SNAPSHOT-all.jar /opt/flink/usrlib/shuffle-flink-1.0-SNAPSHOT-all.jar
