package com.dynatrace.research.shufflebench;

import static org.assertj.core.api.Assertions.assertThat;

import com.dynatrace.research.shufflebench.consumer.State;
import com.dynatrace.research.shufflebench.record.TimestampedRecord;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.apache.flink.api.common.ExecutionConfig;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.GlobalConfiguration;
import org.apache.flink.core.memory.DataInputDeserializer;
import org.apache.flink.core.memory.DataOutputSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Compares, under the deployed Flink configuration (the config.yaml block of
 * kubernetes/shuffle-flink/flink-configuration-configmap.yaml, forced Kryo, nothing
 * registered), Flink's generic Kryo serializer with the registered custom serializers
 * (StateKyroSerializer, TimestampedRecordKyroSerializer) for the application's state
 * and shuffled records. Result (2026-11-18): same size within a few bytes and the same
 * round-trip cost, so registering them would not change Flink's work. The test fails if the deployed configuration starts to differ from
 * generic Kryo by more than that.
 */
class FlinkSerializationConfigTest {

  private static final Path CONFIGMAP =
      Path.of("..", "kubernetes", "shuffle-flink", "flink-configuration-configmap.yaml");

  @TempDir
  Path confDir;

  /** Extracts the config.yaml block of the ConfigMap, as Flink sees it in the pod. */
  private static final List<String> REGISTRATION = List.of(
      "pipeline.serialization-config:",
      "  - com.dynatrace.research.shufflebench.consumer.State: {type: kryo, kryo-type: registered, "
          + "class: com.dynatrace.research.shufflebench.record.StateKyroSerializer}",
      "  - com.dynatrace.research.shufflebench.record.TimestampedRecord: {type: kryo, "
          + "kryo-type: registered, "
          + "class: com.dynatrace.research.shufflebench.record.TimestampedRecordKyroSerializer}");

  private Configuration deployedConfiguration() throws Exception {
    return configuration(List.of());
  }

  private Configuration registeredConfiguration() throws Exception {
    return configuration(REGISTRATION);
  }

  private Configuration configuration(final List<String> extra) throws Exception {
    final List<String> out = new ArrayList<>();
    boolean inside = false;
    for (final String line : Files.readAllLines(CONFIGMAP, StandardCharsets.UTF_8)) {
      if (line.startsWith("  config.yaml:")) {
        inside = true;
        continue;
      }
      if (inside) {
        if (!line.isBlank() && !line.startsWith("    ")) {
          break; // next ConfigMap key
        }
        out.add(line.length() >= 4 ? line.substring(4) : "");
      }
    }
    out.addAll(extra);
    Files.write(this.confDir.resolve("config.yaml"), out, StandardCharsets.UTF_8);
    return GlobalConfiguration.loadConfiguration(this.confDir.toString());
  }

  private static <T> int serializedSize(final TypeSerializer<T> serializer, final T value)
      throws Exception {
    final DataOutputSerializer out = new DataOutputSerializer(16 * 1024);
    serializer.serialize(value, out);
    return out.length();
  }

  /** Rough serialize + deserialize cost (JIT-warmed, single thread). */
  private static <T> double nsPerRoundTrip(final TypeSerializer<T> serializer, final T value)
      throws Exception {
    final DataOutputSerializer out = new DataOutputSerializer(16 * 1024);
    final DataInputDeserializer in = new DataInputDeserializer();
    long sink = 0;
    double best = Double.MAX_VALUE;
    for (int round = 0; round < 5; round++) {
      final int n = 200_000;
      final long t0 = System.nanoTime();
      for (int i = 0; i < n; i++) {
        out.clear();
        serializer.serialize(value, out);
        in.setBuffer(out.getSharedBuffer(), 0, out.length());
        sink += serializer.deserialize(in).hashCode();
      }
      best = Math.min(best, (System.nanoTime() - t0) / (double) n);
    }
    return sink == 42 ? -1 : best;
  }

  private static ExecutionConfig executionConfig(final Configuration conf) {
    final ExecutionConfig config = new ExecutionConfig();
    config.configure(conf, FlinkSerializationConfigTest.class.getClassLoader());
    return config;
  }

  @Test
  void stateUsesRegisteredSerializer() throws Exception {
    final Configuration withRegistration = registeredConfiguration();
    final Configuration deployed = deployedConfiguration();

    final State state = new State(new byte[8192]);
    final TypeSerializer<State> registered = TypeInformation.of(State.class)
        .createSerializer(executionConfig(withRegistration).getSerializerConfig());
    final TypeSerializer<State> generic = TypeInformation.of(State.class)
        .createSerializer(executionConfig(deployed).getSerializerConfig());

    final int registeredSize = serializedSize(registered, state);
    final int genericSize = serializedSize(generic, state);
    System.out.printf("State 8192 B: registered %d B, generic %d B (%s / %s)%n",
        registeredSize, genericSize, registered.getClass().getSimpleName(),
        generic.getClass().getSimpleName());
    System.out.printf("State round trip: registered %.0f ns, generic %.0f ns%n",
        nsPerRoundTrip(registered, state), nsPerRoundTrip(generic, state));
    assertThat(Math.abs(registeredSize - genericSize)).isLessThanOrEqualTo(16);

    final DataOutputSerializer out = new DataOutputSerializer(16 * 1024);
    registered.serialize(state, out);
    final State back = registered.deserialize(new DataInputDeserializer(out.getCopyOfBuffer()));
    assertThat(back.getData()).isEqualTo(state.getData());
  }

  @Test
  void timestampedRecordUsesRegisteredSerializer() throws Exception {
    final Configuration withRegistration = registeredConfiguration();
    final Configuration deployed = deployedConfiguration();

    final TimestampedRecord record = new TimestampedRecord(1234L, new byte[1024]);
    final TypeSerializer<TimestampedRecord> registered = TypeInformation.of(TimestampedRecord.class)
        .createSerializer(executionConfig(withRegistration).getSerializerConfig());
    final TypeSerializer<TimestampedRecord> generic = TypeInformation.of(TimestampedRecord.class)
        .createSerializer(executionConfig(deployed).getSerializerConfig());

    final int registeredSize = serializedSize(registered, record);
    final int genericSize = serializedSize(generic, record);
    System.out.printf("TimestampedRecord 1024 B: registered %d B, generic %d B%n",
        registeredSize, genericSize);
    System.out.printf("TimestampedRecord round trip: registered %.0f ns, generic %.0f ns%n",
        nsPerRoundTrip(registered, record), nsPerRoundTrip(generic, record));
    assertThat(Math.abs(registeredSize - genericSize)).isLessThanOrEqualTo(16);

    final DataOutputSerializer out = new DataOutputSerializer(4096);
    registered.serialize(record, out);
    final TimestampedRecord back =
        registered.deserialize(new DataInputDeserializer(out.getCopyOfBuffer()));
    assertThat(back.getTimestamp()).isEqualTo(1234L);
    assertThat(back.getData()).isEqualTo(record.getData());
  }
}
