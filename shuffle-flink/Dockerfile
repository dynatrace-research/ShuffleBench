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

# Copy the shadow jar into Flink's usrlib directory
# Do NOT bake the job jar in: jib adds it, and two copies in usrlib load in undefined
# order. Use Dockerfile.base-nojar for the current base.
# COPY build/libs/shuffle-flink-1.0-SNAPSHOT-all.jar /opt/flink/usrlib/shuffle-flink-1.0-SNAPSHOT-all.jar
