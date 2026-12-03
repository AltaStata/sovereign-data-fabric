/*
 * Copyright (c) 2026 AltaStata Inc. All rights reserved.
 *
 * This software is dual-licensed. It is licensed under the Business Source License 1.1
 * (BSL) for open use and evaluation, with an eventual transition to the Apache 2.0
 * license on the Change Date.
 *
 * PATENT NOTICE: Protected by US Patent No. 10,693,660.
 *
 * For the full license text, see the LICENSE.md file in the root of the repository,
 * or https://github.com/AltaStata/sovereign-data-fabric/blob/main/LICENSE.md
 */

package com.altastata.spark.hadoop

import org.apache.spark.sql.{DataFrame, SparkSession}
import org.apache.spark.sql.functions._

/**
 * Shared heavier Iceberg workload for [[IcebergHadoopCatalogTest]] and
 * [[IcebergS3GatewayTest]] so both interfaces run the same steps and print timings.
 *
 * Tunables (JVM / Gradle `-D`):
 *   - `iceberg.bench.rows`          first append row count (default 100000)
 *   - `iceberg.bench.files`         target data files / partitions (default 8)
 *   - `iceberg.bench.payloadBytes`  extra string bytes per row (default 256)
 *   - `iceberg.bench.append2Rows`   second append rows (default rows/4)
 */
object IcebergBenchWorkload {

  private def intProp(name: String, default: Int): Int =
    sys.props.get(name).map(_.toInt).getOrElse(default)

  def rows: Int = math.max(1, intProp("iceberg.bench.rows", 100000))
  def files: Int = math.max(1, intProp("iceberg.bench.files", 8))
  def payloadBytes: Int = math.max(0, intProp("iceberg.bench.payloadBytes", 256))
  def append2Rows: Int = math.max(1, intProp("iceberg.bench.append2Rows", math.max(1, rows / 4)))

  private def timed[T](label: String)(body: => T): (T, Long) = {
    val t0 = System.nanoTime()
    val result = body
    val ms = (System.nanoTime() - t0) / 1000000L
    println(f"[bench] $label%-28s ${ms}%8d ms")
    (result, ms)
  }

  private def eventsDf(spark: SparkSession, startId: Long, n: Int, event: String): DataFrame = {
    val payload =
      if (payloadBytes <= 0) lit("")
      else lit("x" * payloadBytes)
    spark.range(startId, startId + n)
      .repartition(files)
      .select(
        col("id"),
        lit(event).as("event"),
        (lit(1733040000000000L) + col("id") * 1000L).cast("timestamp").as("ts"),
        payload.as("payload"))
  }

  /**
   * @param tableFqn fully-qualified table, e.g. {@code demo.events}
   * @param pathLabel short label for the summary line ({@code altastata://} / {@code s3a://})
   */
  def run(spark: SparkSession, tableFqn: String, pathLabel: String): Unit = {
    val tAll = System.nanoTime()
    println(
      s"""
         |Iceberg bench on $pathLabel
         |  table=$tableFqn
         |  rows=$rows files=$files payloadBytes=$payloadBytes append2Rows=$append2Rows
         |""".stripMargin)

    spark.sql("CREATE NAMESPACE IF NOT EXISTS demo")
    timed("create_or_replace_table") {
      spark.sql(
        s"""
           |CREATE OR REPLACE TABLE $tableFqn (
           |  id BIGINT,
           |  event STRING,
           |  ts TIMESTAMP,
           |  payload STRING
           |) USING iceberg
           |""".stripMargin)
    }

    val (_, append1Ms) = timed("append1_write") {
      eventsDf(spark, 1L, rows, "login").writeTo(tableFqn).append()
    }

    val (count1, scan1Ms) = timed("scan1_count") {
      spark.table(tableFqn).count()
    }
    require(count1 == rows, s"after append1 expected $rows rows, got $count1")

    // Capture the snapshot produced by this run's first append (not ASC-oldest in the
    // warehouse — CREATE OR REPLACE can leave prior snapshot history on reused paths).
    val append1Snapshot = spark.sql(
      s"SELECT snapshot_id FROM $tableFqn.snapshots ORDER BY committed_at DESC LIMIT 1"
    ).collect()(0).getLong(0)

    val (_, append2Ms) = timed("append2_write") {
      eventsDf(spark, rows + 1L, append2Rows, "purchase").writeTo(tableFqn).append()
    }

    val expectedTotal = rows.toLong + append2Rows
    val (count2, scan2Ms) = timed("scan2_count") {
      spark.table(tableFqn).count()
    }
    require(count2 == expectedTotal, s"after append2 expected $expectedTotal rows, got $count2")

    val (_, aggMs) = timed("scan_full_agg") {
      spark.table(tableFqn)
        .groupBy("event")
        .agg(count(lit(1)).as("n"), min("id").as("min_id"), max("id").as("max_id"))
        .orderBy("event")
        .show(false)
    }

    val (ttCount, ttMs) = timed("timetravel_count") {
      spark.sql(s"SELECT COUNT(*) FROM $tableFqn VERSION AS OF $append1Snapshot")
        .collect()(0).getLong(0)
    }
    require(ttCount == rows, s"time travel expected $rows rows, got $ttCount")

    // DELETE / OVERWRITE exercise Iceberg commit + S3A rename/delete beyond append-only.
    val deleteCutoff = math.max(1L, rows / 2L)
    val (_, deleteMs) = timed("delete_half") {
      spark.sql(s"DELETE FROM $tableFqn WHERE id <= $deleteCutoff")
    }
    val expectedAfterDelete = expectedTotal - deleteCutoff
    val (countAfterDelete, deleteScanMs) = timed("scan_after_delete") {
      spark.table(tableFqn).count()
    }
    require(
      countAfterDelete == expectedAfterDelete,
      s"after delete expected $expectedAfterDelete rows, got $countAfterDelete")

    val overwriteRows = math.max(1, rows / 5)
    val (_, overwriteMs) = timed("overwrite_write") {
      eventsDf(spark, 1L, overwriteRows, "overwrite")
        .writeTo(tableFqn)
        .overwritePartitions()
    }
    // Unpartitioned table: overwritePartitions replaces all data files.
    val (countAfterOw, owScanMs) = timed("scan_after_overwrite") {
      spark.table(tableFqn).count()
    }
    require(
      countAfterOw == overwriteRows,
      s"after overwrite expected $overwriteRows rows, got $countAfterOw")

    val (_, append3Ms) = timed("append3_after_overwrite") {
      eventsDf(spark, overwriteRows + 1L, overwriteRows, "login").writeTo(tableFqn).append()
    }
    val expectedFinal = overwriteRows.toLong * 2
    val (countFinal, finalScanMs) = timed("scan_final") {
      spark.table(tableFqn).count()
    }
    require(countFinal == expectedFinal, s"final expected $expectedFinal rows, got $countFinal")

    val totalMs = (System.nanoTime() - tAll) / 1000000L
    println(
      s"""
         |=== BENCH SUMMARY ($pathLabel) ===
         |rows=$rows files=$files payloadBytes=$payloadBytes append2Rows=$append2Rows
         |append1_write_ms=$append1Ms
         |scan1_count_ms=$scan1Ms
         |append2_write_ms=$append2Ms
         |scan2_count_ms=$scan2Ms
         |scan_full_agg_ms=$aggMs
         |timetravel_count_ms=$ttMs
         |delete_half_ms=$deleteMs
         |scan_after_delete_ms=$deleteScanMs
         |overwrite_write_ms=$overwriteMs
         |scan_after_overwrite_ms=$owScanMs
         |append3_after_overwrite_ms=$append3Ms
         |scan_final_ms=$finalScanMs
         |total_bench_ms=$totalMs
         |""".stripMargin)
  }
}
