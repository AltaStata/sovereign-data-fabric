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

import com.altastata.utils.Account
import org.apache.spark.sql.SparkSession

import java.io.File

/**
 * Apache Iceberg on AltaStata (GCP) via HadoopCatalog + `altastata://`.
 *
 * Uses account `google.rsa.bob123` so table data is stored encrypted in GCS.
 * Hadoop FS front (`altastata://`); same FS wiring as [[ParquetSQLTest]].
 * For S3-speaking stacks (Trino, `s3a://`, boto3) use the gateway — see
 * `altastata-s3-gateway/docs/ICEBERG.md`.
 *
 * Workload (shared with [[IcebergS3GatewayTest]]): [[IcebergBenchWorkload]] —
 * default 100k + 25k rows, 8 data files, 256-byte payload. Override with
 * `-Diceberg.bench.rows=…` etc.
 *
 * Run from repo root:
 * {{{
 * ./gradlew :altastata-examples:runSparkExample \
 *   -PmainClass=com.altastata.spark.hadoop.IcebergHadoopCatalogTest \
 *   -PappArgs='your-password'
 * }}}
 */
object IcebergHadoopCatalogTest extends App {
  // GCP / GCS account (encrypted objects land in the account's Google Cloud bucket)
  val accountDir = Account.ALTASTATA_ACCOUNTS_HOME + File.separator + "google.rsa.bob123"
  val password =
    if (System.console == null) args(0)
    else new String(System.console.readPassword("Enter your secret password: "))

  val warehouse = "altastata:///iceberg-bench-warehouse-v2"

  val spark = SparkSession.builder
    .appName("IcebergHadoopCatalogTest")
    .master("local[*]")
    .config("spark.ui.enabled", "false")
    .config("spark.sql.extensions", "org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions")
    .config("spark.sql.catalog.local", "org.apache.iceberg.spark.SparkCatalog")
    .config("spark.sql.catalog.local.type", "hadoop")
    .config("spark.sql.catalog.local.warehouse", warehouse)
    .config("spark.sql.defaultCatalog", "local")
    // AltaStata Hadoop FS (same keys as ParquetSQLTest / spark-submit)
    .config("spark.hadoop.fs.altastata.impl",
      "org.apache.hadoop.fs.altastata.AltaStataHadoopFileSystem")
    .config("spark.hadoop.fs.hdfs.impl", "org.apache.hadoop.hdfs.DistributedFileSystem")
    .config("spark.hadoop.fs.file.impl", "org.apache.hadoop.fs.LocalFileSystem")
    .config("spark.hadoop.altastata.account.home", accountDir)
    .config("spark.hadoop.altastata.account.password", password)
    .getOrCreate()

  spark.sparkContext.setLogLevel("WARN")

  println(s"\nIceberg warehouse: $warehouse (GCP account google.rsa.bob123)\n")
  IcebergBenchWorkload.run(spark, "demo.events", "altastata://")

  spark.stop()
  // AltaStata account SQS / event threads are non-daemon; exit so Gradle does not hang.
  System.exit(0)
}
