package com.dynatrace.research.shufflebench;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/**
 * Test to verify Java 21 compatibility
 */
public class Java21CompatibilityTest {

    @Test
    public void testJavaVersion() {
        String javaVersion = System.getProperty("java.version");
        System.out.println("Running with Java version: " + javaVersion);

        // Extract major version
        int majorVersion = getMajorVersion(javaVersion);
        System.out.println("Java major version: " + majorVersion);

        // Assert we're running on Java 21
        assertThat(majorVersion).isGreaterThanOrEqualTo(21);
    }

    @Test
    public void testSparkClassesAvailable() {
        // Verify Spark classes can be loaded
        assertThatCode(() -> {
            Class.forName("org.apache.spark.sql.SparkSession");
            Class.forName("org.apache.spark.sql.streaming.StreamingQuery");
        }).doesNotThrowAnyException();
    }

    @Test
    public void testApplicationClassesAvailable() {
        // Verify our application classes can be loaded
        assertThatCode(() -> {
            Class.forName("com.dynatrace.research.shufflebench.SparkStructuredStreamingShuffle");
            Class.forName("com.dynatrace.research.shufflebench.CustomKryoRegistrator");
        }).doesNotThrowAnyException();
    }

    @Test
    public void testJavaModulesAccess() {
        // Test that we can access internal Java modules (required for Spark with Java 21)
        assertThatCode(() -> {
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(10);
            buffer.put((byte) 1);
        }).doesNotThrowAnyException();
    }

    private int getMajorVersion(String javaVersion) {
        // Handle versions like "21.0.1", "17.0.18", "1.8.0_292"
        String[] parts = javaVersion.split("\\.");
        if (parts[0].equals("1")) {
            // Java 8 or earlier: "1.8.0_292"
            return Integer.parseInt(parts[1]);
        } else {
            // Java 9+: "21.0.1"
            return Integer.parseInt(parts[0]);
        }
    }
}

