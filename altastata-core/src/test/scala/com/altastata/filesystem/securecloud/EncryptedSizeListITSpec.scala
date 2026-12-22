/*
 * Copyright (c) 2026 AltaStata Inc. All rights reserved.
 *
 * This software is dual-licensed. It is licensed under the Business Source License 1.1
 * (BSL) for open use and evaluation, with an eventual transition to the Apache 2.0
 * license on the Change Date.
 *
 * PATENT NOTICE: Protected by US Patent No. 10,693,660.
 */

package com.altastata.filesystem.securecloud

import java.io.File
import java.util.concurrent.atomic.AtomicInteger

import com.altastata.api.{AccountRegistry, AltaStataFileSystem}
import com.altastata.utils.Account

import org.junit.runner.RunWith
import org.scalatest.funsuite.AnyFunSuite
import org.scalatestplus.junit.JUnitRunner

import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future}

/**
 * Real-cloud: encrypted size attr reads for N files (default LIST path).
 * Also deletes leftover PLAINTEXT_SIZE_BENCH/ prefixes from earlier A/B runs.
 *
 *   RUN_AZURE_IT=1 ALTASTATA_IT_ACCOUNT=google.rsa.bob123 \
 *     ALTASTATA_IT_LIST_N=1000 \
 *     ./gradlew :altastata-core:test --tests '*EncryptedSizeListITSpec'
 */
@RunWith(classOf[JUnitRunner])
class EncryptedSizeListITSpec extends AnyFunSuite {

  private def env(k: String, default: String): String = sys.env.getOrElse(k, default)

  test("cleanup leftover PLAINTEXT_SIZE_BENCH then LIST size for N encrypted-size files") {
    assume(sys.env.get("RUN_AZURE_IT").contains("1"), "set RUN_AZURE_IT=1")
    val accountName = env("ALTASTATA_IT_ACCOUNT", "google.rsa.bob123")
    val password = env("ALTASTATA_IT_PASSWORD", "123")
    val n = env("ALTASTATA_IT_LIST_N", "1000").toInt
    val accountDir = Account.ALTASTATA_ACCOUNTS_HOME + File.separator + accountName
    assume(new File(accountDir).isDirectory, s"missing account $accountDir")

    val runId = System.currentTimeMillis()
    val prefix = s"ENC_SIZE_BENCH/$runId"
    val body = "benchmark-size-body".getBytes("UTF-8")

    val fs = AccountRegistry.getOrCreateFromDir(accountDir)
    fs.setPassword(password)
    val account = fs.getAccount
    account.userProps.setProperty("altastata.s3.list.size-cache-max-entries", "0")
    // Same fan-out as gateway LIST: altastata.s3.list.metadata-fetch-threads (default 100).
    sys.env.get("ALTASTATA_IT_LIST_PARALLEL").foreach { p =>
      account.userProps.setProperty("altastata.s3.list.metadata-fetch-threads", p)
    }
    val parallel = account.s3ListMetadataFetchThreads

    implicit val ec: ExecutionContext = OpsExecutors.ecFastFileOps

    // Drop leftovers from the reverted plaintext A/B uploads.
    try {
      info("Deleting leftover PLAINTEXT_SIZE_BENCH/ ...")
      fs.delete("PLAINTEXT_SIZE_BENCH", true, null, null)
      info("PLAINTEXT_SIZE_BENCH cleanup done (or was empty)")
    } catch {
      case t: Throwable => info(s"PLAINTEXT_SIZE_BENCH cleanup: ${t.getMessage}")
    }

    def createBatch(): Seq[String] = {
      val done = new AtomicInteger(0)
      (0 until n).grouped(parallel).flatMap { idxs =>
        val group = idxs.map { i =>
          Future {
            val key = f"$prefix/obj-$i%04d.bin"
            val st = fs.createFile(key, body, null)
            require(
              st.getOperationState == AltaStataFileSystem.OperationState.DONE,
              s"create failed $key: state=${st.getOperationState} err=${st.getError}")
            val c = done.incrementAndGet()
            if (c % 100 == 0 || c == n) info(s"created $c/$n under $prefix")
            key
          }
        }
        Await.result(Future.sequence(group), Duration.Inf)
      }.toList // Scala 2.12 Iterator.toSeq is a lazy Stream — would interleave creates with later reads
    }

    def timeSizeReads(keys: Seq[String]): Long = {
      val t0 = System.nanoTime()
      keys.grouped(parallel).foreach { batch =>
        val futs = batch.map { key =>
          Future {
            val size = fs.getFileAttribute(key, null, "size")
            require(size != null && size.toLong == body.length,
              s"bad size for $key: $size (want ${body.length})")
          }
        }
        Await.result(Future.sequence(futs), Duration.Inf)
      }
      val ms = (System.nanoTime() - t0) / 1000000L
      val amortized = ms.toDouble / n
      val estLatency = ms.toDouble * parallel / n
      println(s"BENCH encrypt-size(default): n=$n parallel=$parallel total_ms=$ms " +
        s"amortized_ms/file=${"%.2f".format(amortized)} est_batch_latency_ms=${"%.0f".format(estLatency)} " +
        s"(total/estLatency≈${"%.1f".format(ms / math.max(estLatency, 1.0))} ≈ n/parallel=${n.toDouble / parallel})")
      ms
    }

    try {
      info(s"Creating $n encrypted-size files under $prefix ...")
      val keys = createBatch()
      val ms = timeSizeReads(keys)
      assert(ms > 0L)
      info(s"encrypted size reads: ${ms}ms for $n files")
    } finally {
      try fs.delete(s"ENC_SIZE_BENCH/$runId", true, null, null)
      catch { case t: Throwable => info(s"cleanup failed: ${t.getMessage}") }
    }
  }
}
