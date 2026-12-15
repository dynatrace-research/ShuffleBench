package rocks.theodolite.benchmarks.loadgenerator;

import java.time.Duration;
import java.util.Objects;

/**
 * A Theodolite load generator.
 */
public final class LoadGenerator {

  // Default values are now centralized in DefaultValues
  public static final String BOOTSTRAP_SERVER_DEFAULT = DefaultValues.BOOTSTRAP_SERVER_DEFAULT;
  public static final String SENSOR_PREFIX_DEFAULT = DefaultValues.SENSOR_PREFIX_DEFAULT;
  public static final int NUMBER_OF_KEYS_DEFAULT = DefaultValues.NUMBER_OF_KEYS_DEFAULT;
  public static final int PERIOD_MS_DEFAULT = DefaultValues.PERIOD_MS_DEFAULT;
  public static final int VALUE_DEFAULT = DefaultValues.VALUE_DEFAULT;
  public static final int THREADS_DEFAULT = DefaultValues.THREADS_DEFAULT;
  public static final LoadGeneratorTarget TARGET_DEFAULT = DefaultValues.TARGET_DEFAULT;
  // Target: HTTP
  public static final String HTTP_URI_DEFAULT = DefaultValues.HTTP_URI_DEFAULT;
  public static final boolean HTTP_ASYNC_DEFAULT = DefaultValues.HTTP_ASYNC_DEFAULT;
  public static final long HTTP_TIMEOUT_MS_DEFAULT = DefaultValues.HTTP_TIMEOUT_MS_DEFAULT;
  // Target: Kafka
  public static final String SCHEMA_REGISTRY_URL_DEFAULT = DefaultValues.SCHEMA_REGISTRY_URL_DEFAULT;
  public static final String KAFKA_TOPIC_DEFAULT = DefaultValues.KAFKA_TOPIC_DEFAULT;
  public static final String KAFKA_BOOTSTRAP_SERVERS_DEFAULT = DefaultValues.KAFKA_BOOTSTRAP_SERVERS_DEFAULT;
  // Target: Pub/Sub
  public static final String PUBSUB_TOPIC_DEFAULT = DefaultValues.PUBSUB_TOPIC_DEFAULT;

  private ClusterConfig clusterConfig;
  private WorkloadDefinition loadDefinition;
  private LoadGeneratorConfig generatorConfig;
  private boolean isStarted;

  private LoadGenerator() {}

  // Add constructor for creating from environment variables

  public LoadGenerator setClusterConfig(final ClusterConfig clusterConfig) { // NOPMD
    this.clusterConfig = clusterConfig;
    return this;
  }

  public LoadGenerator setLoadDefinition(final WorkloadDefinition loadDefinition) { // NOPMD
    this.loadDefinition = loadDefinition;
    return this;
  }

  public LoadGenerator setGeneratorConfig(final LoadGeneratorConfig generatorConfig) { // NOPMD
    this.generatorConfig = generatorConfig;
    return this;
  }

  public LoadGenerator withKeySpace(final KeySpace keySpace) {
    this.loadDefinition = new WorkloadDefinition(keySpace, this.loadDefinition.getPeriod());
    return this;
  }

  public LoadGenerator withBeforeAction(final BeforeAction beforeAction) {
    this.generatorConfig.setBeforeAction(beforeAction);
    return this;
  }

  public LoadGenerator withThreads(final int threads) {
    this.generatorConfig.setThreads(threads);
    return this;
  }

  /**
   * Run the constructed load generator until cancellation.
   */
  public void run() {
    Objects.requireNonNull(this.clusterConfig, "No cluster config set.");
    Objects.requireNonNull(this.generatorConfig, "No generator config set.");
    Objects.requireNonNull(this.loadDefinition, "No load definition set.");
    if (this.isStarted) {
      throw new IllegalStateException("Load generator can only be started once.");
    }
    this.isStarted = true;
    final HazelcastRunner runner = new HazelcastRunner(
        this.clusterConfig,
        this.generatorConfig,
        this.loadDefinition);
    Runtime.getRuntime().addShutdownHook(new Thread(() -> runner.stop()));
    runner.runBlocking();
  }

  /**
   * Create a basic {@link LoadGenerator} from its default values.
   */
  public static LoadGenerator fromDefaults() {
    return new LoadGenerator()
        .setClusterConfig(ClusterConfig.fromBootstrapServer(BOOTSTRAP_SERVER_DEFAULT))
        .setLoadDefinition(new WorkloadDefinition(
            new KeySpace(SENSOR_PREFIX_DEFAULT, NUMBER_OF_KEYS_DEFAULT),
            Duration.ofMillis(PERIOD_MS_DEFAULT)))
        .setGeneratorConfig(new LoadGeneratorConfig(
            GeneratorAction.from(
                TitanRecordGenerator.forConstantValue(VALUE_DEFAULT),
                TitanKafkaSenderFactory.forKafkaConfig(
                    KAFKA_BOOTSTRAP_SERVERS_DEFAULT,
                    KAFKA_TOPIC_DEFAULT,
                    SCHEMA_REGISTRY_URL_DEFAULT))));
  }

  /**
   * Create a basic {@link LoadGenerator} from environment variables.
   */
  public static LoadGenerator fromEnvironment() {
    return new EnvVarLoadGeneratorFactory().create(new LoadGenerator());
  }

}
