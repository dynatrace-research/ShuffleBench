/*
 * Verbatim mirror of the OSS Apache Spark 4.3.0 Real-Time Mode allowlist,
 * extracted from
 *   sql/core/src/main/scala/org/apache/spark/sql/execution/streaming/runtime/
 *     RealTimeModeAllowlist.scala
 *
 * Source of truth: that file in the apache/spark repo at tag v4.3.0. We keep
 * a Java-side copy here for two reasons:
 *
 *   1. Documentation. When someone changes the SUT and the engine starts
 *      throwing STREAMING_REAL_TIME_MODE.OPERATOR_OR_SINK_NOT_IN_ALLOWLIST,
 *      this file is the single place to look up which operators are legal.
 *   2. Future structural pre-flight. The engine only checks the allowlist
 *      *after* the first batch is planned; we can use this set to give a
 *      faster, clearer error message in the driver before .start().
 *
 * If you upgrade Spark, re-extract these sets from the new
 * RealTimeModeAllowlist.scala. They are tiny on purpose.
 *
 * 4.3.0 adds stateful operators: the pipelined ShuffleExchangeExec (any
 * partitioning except RangePartitioning, which the engine rejects separately),
 * streaming aggregation, deduplication and TransformWithStateExec. The
 * transform-with-state mode therefore runs as genuine RTM under
 * Trigger.RealTime on 4.3.0.
 */
package com.dynatrace.research.shufflebench;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

public final class RtmAllowlist {

    private RtmAllowlist() { /* static-only */ }

    /** Sinks accepted by RealTimeModeAllowlist#checkAllowedSink. */
    public static final Set<String> ALLOWED_SINKS;

    /** Operators accepted by RealTimeModeAllowlist#checkAllowedPhysicalOperator. */
    public static final Set<String> ALLOWED_OPERATORS;

    static {
        LinkedHashSet<String> sinks = new LinkedHashSet<>();
        sinks.add("org.apache.spark.sql.execution.streaming.ConsoleTable$");
        sinks.add("org.apache.spark.sql.execution.streaming.sources.ContinuousMemorySink");
        sinks.add("org.apache.spark.sql.execution.streaming.sources.ForeachWriterTable");
        sinks.add("org.apache.spark.sql.kafka010.KafkaSourceProvider$KafkaTable");
        ALLOWED_SINKS = Collections.unmodifiableSet(sinks);

        LinkedHashSet<String> ops = new LinkedHashSet<>();
        ops.add("org.apache.spark.sql.execution.AppendColumnsExec");
        ops.add("org.apache.spark.sql.execution.CollectMetricsExec");
        ops.add("org.apache.spark.sql.execution.ColumnarToRowExec");
        ops.add("org.apache.spark.sql.execution.DeserializeToObjectExec");
        ops.add("org.apache.spark.sql.execution.ExpandExec");
        ops.add("org.apache.spark.sql.execution.FileSourceScanExec");
        ops.add("org.apache.spark.sql.execution.FilterExec");
        ops.add("org.apache.spark.sql.execution.GenerateExec");
        ops.add("org.apache.spark.sql.execution.InputAdapter");
        ops.add("org.apache.spark.sql.execution.LocalTableScanExec");
        ops.add("org.apache.spark.sql.execution.MapElementsExec");
        ops.add("org.apache.spark.sql.execution.MapPartitionsExec");
        ops.add("org.apache.spark.sql.execution.PlanLater");
        ops.add("org.apache.spark.sql.execution.ProjectExec");
        ops.add("org.apache.spark.sql.execution.RangeExec");
        ops.add("org.apache.spark.sql.execution.SerializeFromObjectExec");
        ops.add("org.apache.spark.sql.execution.UnionExec");
        ops.add("org.apache.spark.sql.execution.WholeStageCodegenExec");
        ops.add("org.apache.spark.sql.execution.datasources.v2.RealTimeStreamScanExec");
        ops.add("org.apache.spark.sql.execution.datasources.v2.WriteToDataSourceV2Exec");
        ops.add("org.apache.spark.sql.execution.exchange.BroadcastExchangeExec");
        ops.add("org.apache.spark.sql.execution.exchange.ReusedExchangeExec");
        ops.add("org.apache.spark.sql.execution.exchange.ShuffleExchangeExec");
        ops.add("org.apache.spark.sql.execution.joins.BroadcastHashJoinExec");
        ops.add("org.apache.spark.sql.execution.streaming.ProjectAggregationBufferExec");
        ops.add("org.apache.spark.sql.execution.streaming.StatefulStreamlineAggregateExec");
        ops.add("org.apache.spark.sql.execution.streaming.operators.stateful.StateStoreRestoreExec");
        ops.add("org.apache.spark.sql.execution.streaming.operators.stateful.StateStoreSaveExec");
        ops.add("org.apache.spark.sql.execution.streaming.operators.stateful.StreamingDeduplicateExec");
        ops.add("org.apache.spark.sql.execution.streaming.operators.stateful.EventTimeWatermarkExec");
        ops.add("org.apache.spark.sql.execution.streaming.operators.stateful.transformwithstate.TransformWithStateExec");
        ops.add("org.apache.spark.sql.execution.streaming.operators.stateful.UpdateEventTimeColumnExec");
        ALLOWED_OPERATORS = Collections.unmodifiableSet(ops);
    }
}

