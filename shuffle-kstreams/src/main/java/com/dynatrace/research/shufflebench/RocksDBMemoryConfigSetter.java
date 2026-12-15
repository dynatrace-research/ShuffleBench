package com.dynatrace.research.shufflebench;

import org.apache.kafka.streams.state.RocksDBConfigSetter;
import org.rocksdb.BlockBasedTableConfig;
import org.rocksdb.Cache;
import org.rocksdb.LRUCache;
import org.rocksdb.Options;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * Optionally gives each Kafka Streams RocksDB store the same memory settings as Spark's
 * RocksDB state store in this benchmark.
 *
 * <p>Kafka Streams 4.2.0 defaults (RocksDBStore): 50 MiB block cache, 3 x 16 MiB write
 * buffers per store. Spark runs with SPARK_ROCKSDB_BLOCK_CACHE_MB=128,
 * SPARK_ROCKSDB_WRITE_BUFFER_MB=128, SPARK_ROCKSDB_MAX_WRITE_BUFFERS=4, also per store
 * instance (bounded memory is off on both). Both systems give the JVM a 3 GiB heap, so
 * with this setter enabled the two have identical heap and RocksDB memory.
 *
 * <p>Always registered as {@code rocksdb.config.setter}; it is a no-op unless
 * {@code KS_ROCKSDB_MEMORY_PARITY=true}, so the default deployment keeps Kafka Streams'
 * own defaults and remains comparable with the earlier runs. Only memory is changed:
 * compaction style (universal) and compression (none) stay at Kafka Streams' defaults.
 */
public class RocksDBMemoryConfigSetter implements RocksDBConfigSetter {

    private static final Logger LOGGER = LoggerFactory.getLogger(RocksDBMemoryConfigSetter.class);

    private static final long MIB = 1024L * 1024L;

    // One cache per store, matching Spark's per-instance block cache.
    private Cache cache;

    @Override
    public void setConfig(final String storeName, final Options options, final Map<String, Object> configs) {
        if (!Boolean.parseBoolean(env("KS_ROCKSDB_MEMORY_PARITY", "false"))) {
            LOGGER.info("RocksDB memory parity OFF for store '{}': Kafka Streams defaults.", storeName);
            return;
        }
        final long blockCacheMb = Long.parseLong(env("KS_ROCKSDB_BLOCK_CACHE_MB", "128"));
        final long writeBufferMb = Long.parseLong(env("KS_ROCKSDB_WRITE_BUFFER_MB", "128"));
        final int maxWriteBuffers = Integer.parseInt(env("KS_ROCKSDB_MAX_WRITE_BUFFERS", "4"));

        final BlockBasedTableConfig tableConfig = (BlockBasedTableConfig) options.tableFormatConfig();
        this.cache = new LRUCache(blockCacheMb * MIB);
        tableConfig.setBlockCache(this.cache);
        options.setTableFormatConfig(tableConfig);
        options.setWriteBufferSize(writeBufferMb * MIB);
        options.setMaxWriteBufferNumber(maxWriteBuffers);

        LOGGER.info("RocksDB memory parity ON for store '{}': block cache {} MiB, write buffers {} x {} MiB.",
                storeName, blockCacheMb, maxWriteBuffers, writeBufferMb);
    }

    @Override
    public void close(final String storeName, final Options options) {
        if (this.cache != null) {
            this.cache.close();
            this.cache = null;
        }
    }

    private static String env(final String name, final String defaultValue) {
        final String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}
