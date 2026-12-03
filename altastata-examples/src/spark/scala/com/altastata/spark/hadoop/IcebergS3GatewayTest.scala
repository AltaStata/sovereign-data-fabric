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

import com.altastata.grpc.proto.AuthServiceGrpc
import com.altastata.grpc.proto.IssueCredentialsRequest
import com.altastata.grpc.proto.LoginV2Request
import com.altastata.grpc.proto.S3CredentialsServiceGrpc
import com.altastata.utils.Account
import io.grpc.ManagedChannelBuilder
import io.grpc.Metadata
import io.grpc.stub.MetadataUtils
import org.apache.spark.sql.SparkSession

import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** gRPC LoginV2 → IssueCredentials against a running Services JVM. */
object IcebergS3GatewayCreds {
  def requireGateway(endpoint: String): Unit = {
    try {
      val conn = new URL(endpoint).openConnection().asInstanceOf[HttpURLConnection]
      conn.setConnectTimeout(2000)
      conn.setReadTimeout(2000)
      conn.setRequestMethod("GET")
      conn.connect()
      conn.getResponseCode
      conn.disconnect()
    } catch {
      case e: Exception =>
        throw new IllegalStateException(
          s"""S3 gateway not reachable at $endpoint (${e.getMessage}).
             |
             |Start Services first:
             |  ./gradlew :altastata-services:run \\
             |    -Daltastata.services.s3gateway.enabled=true \\
             |    -Daltastata.services.grpc.enabled=true
             |""".stripMargin,
          e)
    }
  }

  def issueS3Credentials(
      host: String,
      port: Int,
      accountDirectory: String,
      pass: String): (String, String) = {
    val channel = ManagedChannelBuilder.forAddress(host, port).usePlaintext().build()
    try {
      val login = AuthServiceGrpc.newBlockingStub(channel).loginV2(
        LoginV2Request.newBuilder()
          .setClientHint("IcebergS3GatewayTest")
          .setPassword(pass)
          .setUserAccountDirectory(accountDirectory)
          .build())

      val headers = new Metadata()
      headers.put(
        Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
        "Bearer " + login.getSessionToken)

      val creds = S3CredentialsServiceGrpc.newBlockingStub(channel)
        .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
        .issueCredentials(
          IssueCredentialsRequest.newBuilder().setLabel("iceberg-s3a").build())

      (creds.getAccessKeyId, creds.getSecretAccessKey)
    } finally {
      channel.shutdownNow()
    }
  }
}

/**
 * Apache Iceberg on AltaStata (GCP) via the S3 gateway (`s3a://`).
 *
 * Requires `altastata-services` with S3 + gRPC already running:
 * {{{
 * ./gradlew :altastata-services:run \
 *   -Daltastata.services.s3gateway.enabled=true \
 *   -Daltastata.services.grpc.enabled=true
 * }}}
 *
 * Then, from repo root (account `google.rsa.bob123`):
 * {{{
 * ./gradlew :altastata-examples:runSparkExample \
 *   -PmainClass=com.altastata.spark.hadoop.IcebergS3GatewayTest \
 *   -PappArgs='your-password'
 * }}}
 *
 * Flow: gRPC LoginV2 → IssueCredentials → Spark Iceberg HadoopCatalog on
 * `s3a://…`. Same [[IcebergBenchWorkload]] as [[IcebergHadoopCatalogTest]].
 * See `altastata-s3-gateway/docs/ICEBERG.md`.
 */
object IcebergS3GatewayTest extends App {
  val accountDir = Account.ALTASTATA_ACCOUNTS_HOME + File.separator + "google.rsa.bob123"
  val password =
    if (System.console == null) {
      if (args.isEmpty) {
        System.err.println("Usage: IcebergS3GatewayTest <account-password>")
        System.exit(2)
      }
      args(0)
    } else new String(System.console.readPassword("Enter your secret password: "))

  val grpcHost = sys.props.getOrElse("altastata.grpc.host", "127.0.0.1")
  val grpcPort = sys.props.getOrElse("altastata.grpc.port", "9877").toInt
  val s3Endpoint = sys.props.getOrElse("altastata.s3.endpoint", "http://127.0.0.1:9876")
  val bucket = "altastata-bucket"
  val warehouse = s"s3a://$bucket/iceberg-s3-bench-warehouse-v2/"

  IcebergS3GatewayCreds.requireGateway(s3Endpoint)
  val (accessKey, secretKey) =
    IcebergS3GatewayCreds.issueS3Credentials(grpcHost, grpcPort, accountDir, password)
  println(s"Issued S3 credentials for $accountDir (accessKey=${accessKey.take(4)}…)")

  val spark = SparkSession.builder
    .appName("IcebergS3GatewayTest")
    .master("local[*]")
    .config("spark.ui.enabled", "false")
    .config("spark.sql.extensions", "org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions")
    .config("spark.sql.catalog.lake", "org.apache.iceberg.spark.SparkCatalog")
    .config("spark.sql.catalog.lake.type", "hadoop")
    .config("spark.sql.catalog.lake.warehouse", warehouse)
    .config("spark.sql.defaultCatalog", "lake")
    .config("spark.hadoop.fs.s3a.impl", "org.apache.hadoop.fs.s3a.S3AFileSystem")
    .config("spark.hadoop.fs.s3a.endpoint", s3Endpoint)
    .config("spark.hadoop.fs.s3a.path.style.access", "true")
    .config("spark.hadoop.fs.s3a.access.key", accessKey)
    .config("spark.hadoop.fs.s3a.secret.key", secretKey)
    .config("spark.hadoop.fs.s3a.aws.credentials.provider",
      "org.apache.hadoop.fs.s3a.SimpleAWSCredentialsProvider")
    .config("spark.hadoop.fs.s3a.connection.ssl.enabled", "false")
    .config("spark.hadoop.fs.s3a.change.detection.mode", "none")
    .config("spark.hadoop.fs.s3a.experimental.input.fadvise", "random")
    .config("spark.hadoop.fs.s3a.endpoint.region", "us-east-1")
    .getOrCreate()

  spark.sparkContext.setLogLevel("WARN")

  println(s"\nIceberg warehouse: $warehouse via $s3Endpoint (GCP account google.rsa.bob123)\n")
  IcebergBenchWorkload.run(spark, "demo.events", "s3a://")

  spark.stop()
  System.exit(0)
}
