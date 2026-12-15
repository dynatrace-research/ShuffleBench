package rocks.theodolite.benchmarks.loadgenerator;

/**
 * Centralized default values for load generator configuration.
 */
public final class DefaultValues {

  // Cluster configuration defaults
  public static final int CLUSTER_PORT_DEFAULT = 5701;
  public static final String CLUSTER_NAME_PREFIX_DEFAULT = "theodolite-load-generation";
  public static final String BOOTSTRAP_SERVER_DEFAULT = "localhost:5701";

  // Load generator defaults
  public static final String SENSOR_PREFIX_DEFAULT = "s_";
  public static final int NUMBER_OF_KEYS_DEFAULT = 10;
  public static final int PERIOD_MS_DEFAULT = 1000;
  public static final int VALUE_DEFAULT = 10;
  public static final int THREADS_DEFAULT = 4;
  public static final LoadGeneratorTarget TARGET_DEFAULT = LoadGeneratorTarget.KAFKA;

  // HTTP target defaults
  public static final String HTTP_URI_DEFAULT = "http://localhost:8080";
  public static final boolean HTTP_ASYNC_DEFAULT = false;
  public static final long HTTP_TIMEOUT_MS_DEFAULT = 1_000;
  public static final String HTTP_HOST_DEFAULT = "0.0.0.0"; // NOPMD
  public static final int HTTP_PORT_DEFAULT = 8080;

  // Kafka target defaults
  public static final String SCHEMA_REGISTRY_URL_DEFAULT = "http://localhost:8081";
  public static final String KAFKA_TOPIC_DEFAULT = "input"; // NOCS
  public static final String KAFKA_BOOTSTRAP_SERVERS_DEFAULT = "localhost:9092"; // NOPMD

  // Pub/Sub target defaults
  public static final String PUBSUB_TOPIC_DEFAULT = "input"; // NOCS

  private DefaultValues() {}

}

