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

package com.altastata.filesystem.securecloud

import java.io.File
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import scala.collection.JavaConverters._
import scala.collection.mutable

import com.altastata.api.{AccountRegistry, AltaStataFileSystem, CloudFileOperationStatus}
import com.altastata.api.AltaStataFileSystem.OperationState
import com.altastata.utils.{Account, Constants}

import org.junit.runner.RunWith
import org.scalatest.funsuite.AnyFunSuite
import org.scalatestplus.junit.JUnitRunner

/**
 * GCP integration tests for chunk upload/download scheduling, HTTP pool contention,
 * and memory under mixed workloads.
 *
 * Cost guard: skipped unless `RUN_GCP_IT=1`.
 *
 * Env (shared):
 *   RUN_GCP_IT=1
 *   ALTASTATA_IT_ACCOUNT=google.rsa.bob123
 *   ALTASTATA_IT_PASSWORD=123
 *
 * Mixed sequential round-trip (default when only RUN_GCP_IT=1):
 *   ALTASTATA_IT_LARGE_MB=20
 *   ALTASTATA_IT_SMALL_COUNT=30
 *
 * Bidirectional upload+download (heavier; opt-in):
 *   RUN_GCP_BIDIRECTIONAL_IT=1
 *   ALTASTATA_IT_SEED_LARGE_MB=100     files pre-seeded for download during upload
 *   ALTASTATA_IT_SEED_MEDIUM_MB=10
 *   ALTASTATA_IT_SEED_SMALL_MB=1
 *   ALTASTATA_IT_SEED_SMALL_COUNT=10
 *   ALTASTATA_IT_UPLOAD_LARGE_MB=80    files uploaded while download runs
 *   ALTASTATA_IT_UPLOAD_MEDIUM_MB=10
 *   ALTASTATA_IT_UPLOAD_SMALL_COUNT=20
 *
 * Complex cases (opt-in via RUN_GCP_COMPLEX_IT=1 or individual flags):
 *   RUN_GCP_CROSS_IT=1               large download in flight + small batch download
 *   RUN_GCP_DUAL_UPLOAD_IT=1         two concurrent store() batches
 *   RUN_GCP_TRIPLE_IT=1              upload + large download + small download (all in flight)
 *   RUN_GCP_STREAMING_IT=1           streaming read (full + mid-chunk offset)
 *   RUN_GCP_BULK_IT=1                1100 small text files upload + round-trip (separate; not in COMPLEX)
 *
 * Run:
 *   RUN_GCP_IT=1 ./gradlew :altastata-core:test \
 *     --tests 'com.altastata.filesystem.securecloud.TransferSchedulingGcpITSpec'
 *   RUN_GCP_IT=1 RUN_GCP_BIDIRECTIONAL_IT=1 RUN_GCP_COMPLEX_IT=1 \
 *     ./gradlew :altastata-core:cleanTest :altastata-core:test \
 *     --tests 'com.altastata.filesystem.securecloud.TransferSchedulingGcpITSpec'
 */
@RunWith(classOf[JUnitRunner])
class TransferSchedulingGcpITSpec extends AnyFunSuite {

  private def env(k: String, default: String): String = sys.env.getOrElse(k, default)

  private def md5(bytes: Array[Byte]): String =
    MessageDigest.getInstance("MD5").digest(bytes).map("%02x".format(_)).mkString

  private def listFilesRecursively(root: Path): Seq[Path] =
    if (!Files.exists(root)) Seq.empty
    else Files.walk(root).iterator().asScala.filter(Files.isRegularFile(_)).toSeq

  private def cleanupLocalDir(dir: Path): Unit = {
    listFilesRecursively(dir).foreach(p => try Files.deleteIfExists(p) catch { case _: Throwable => })
    try Files.walk(dir).iterator().asScala.toSeq.reverse.foreach(Files.deleteIfExists)
    catch { case _: Throwable => }
  }

  private def resolveAccountDir(accountName: String): File = {
    val home = Account.ALTASTATA_ACCOUNTS_HOME
    val primary = new File(home, accountName)
    val other = new File(home + "/others", accountName)
    if (primary.isDirectory) primary
    else if (other.isDirectory) other
    else primary
  }

  private def openFs(accountName: String, password: String): AltaStataFileSystem = {
    val dir = resolveAccountDir(accountName)
    assume(dir.isDirectory, s"account dir not found: ${dir.getAbsolutePath}")
    val fs = AccountRegistry.getOrCreateFromDir(dir.getAbsolutePath)
    fs.getAccount.userProps.setProperty("password-timeout-interval", env("ALTASTATA_IT_PASSWORD_TIMEOUT_SEC", "86400"))
    fs.setPassword(password)
    fs
  }

  private def logHeap(label: String): Unit = {
    val rt = Runtime.getRuntime
    val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
    val maxMb = rt.maxMemory() / (1024 * 1024)
    println(f"GCP_IT heap $label: used=${usedMb}MB max=${maxMb}MB")
  }

  private def isOom(t: Throwable): Boolean = t match {
    case _: OutOfMemoryError => true
    case null                => false
    case other               => isOom(other.getCause)
  }

  private def assertDone(label: String, results: Seq[CloudFileOperationStatus]): Unit = {
    assert(results.nonEmpty, s"$label returned no results")
    val failed = results.filterNot(_.getOperationState == OperationState.DONE)
    assert(
      failed.isEmpty,
      s"$label failures (${failed.size}): " +
        failed.take(10).map(s => s.getCloudFileVersionPath + " -> " + s.getError).mkString("; ") +
        (if (failed.size > 10) s" ... +${failed.size - 10} more" else "")
    )
  }

  private def writeSizedFile(dir: Path, name: String, sizeMb: Int, rnd: scala.util.Random): Unit = {
    val bytes = new Array[Byte](sizeMb * 1024 * 1024)
    rnd.nextBytes(bytes)
    Files.write(dir.resolve(name), bytes)
  }

  private def writeSmallFiles(dir: Path, count: Int, prefix: String, rnd: scala.util.Random): Unit = {
    (0 until count).foreach { i =>
      val bytes = new Array[Byte](512 + rnd.nextInt(4096))
      rnd.nextBytes(bytes)
      Files.write(dir.resolve(f"${prefix}_$i%03d.bin"), bytes)
    }
  }

  /** name -> md5 for every regular file under dir (flat layout). */
  private def expectedChecksums(dir: Path): Map[String, String] =
    listFilesRecursively(dir).map { p =>
      p.getFileName.toString -> md5(Files.readAllBytes(p))
    }.toMap

  private def verifyDownloaded(outDir: Path, expected: Map[String, String], label: String): Unit = {
    val downloaded = listFilesRecursively(outDir).map(p => p.getFileName.toString -> p).toMap
    assert(downloaded.size == expected.size,
      s"$label: expected ${expected.size} files, got ${downloaded.size}")
    expected.foreach { case (name, expectedMd5) =>
      assert(downloaded.contains(name), s"$label: missing file $name")
      val actualMd5 = md5(Files.readAllBytes(downloaded(name)))
      assert(actualMd5 == expectedMd5, s"$label: checksum mismatch for $name")
    }
  }

  private def assumeGcpItEnabled(): Unit =
    assume(sys.env.get("RUN_GCP_IT").contains("1"), "set RUN_GCP_IT=1 to run GCP transfer scheduling ITs")

  private def assumeComplexFlag(flag: String, description: String): Unit = {
    val complex = sys.env.get("RUN_GCP_COMPLEX_IT").contains("1")
    assume(complex || sys.env.get(flag).contains("1"),
      s"set $flag=1 or RUN_GCP_COMPLEX_IT=1 to run: $description")
  }

  private def throwIfOom(label: String, t: Throwable): Unit = {
    assert(!isOom(t), s"$label OOM: $t")
    throw t
  }

  private def joinThread(label: String, thread: Thread, worker: GcpItWorker): Unit = {
    thread.join(env("ALTASTATA_IT_THREAD_TIMEOUT_MS", "1800000").toLong)
    if (worker.error != null) throwIfOom(label, worker.error)
  }

  private val BulkFilePattern = """file-(\d+)\.txt""".r

  private def bulkFileName(i: Int, width: Int): String =
    s"file-${("%0" + width + "d").format(i)}.txt"

  private def bulkFileText(i: Int, bulkCount: Int): String =
    s"Test content for file $i of $bulkCount"

  private def parseBulkFileIndex(pathOrName: String): Option[Int] =
    BulkFilePattern.findFirstMatchIn(pathOrName).map(_.group(1).toInt)

  private def assertFullIndexRange(label: String, present: Set[Int], bulkCount: Int): Unit = {
    val missing = (1 to bulkCount).filterNot(present.contains)
    val extra = present.filter(_ > bulkCount)
    assert(missing.isEmpty && extra.isEmpty,
      s"$label: expected indices 1..$bulkCount, got ${present.size} files; " +
        s"missing=${missing.take(10).mkString(",")}${if (missing.size > 10) s"...+${missing.size - 10}" else ""}")
  }

  private def countCloudFiles(fs: AltaStataFileSystem, cloudPathPrefix: String): Int =
    fs.listCloudFilesVersions(cloudPathPrefix, true, null, null).asScala.size

  /** Named worker avoids Scala anon-class renumbering issues across incremental compiles. */
  private final class GcpItWorker(action: () => Unit) extends Runnable {
    @volatile var error: Throwable = null
    override def run(): Unit =
      try action()
      catch { case t: Throwable => error = t }
  }

  private def startWorker(name: String, action: () => Unit): (Thread, GcpItWorker) = {
    val worker = new GcpItWorker(action)
    (new Thread(worker, name), worker)
  }

  test("mixed batch round-trips through GCP (upload then download)") {
    assumeGcpItEnabled()

    val accountName = env("ALTASTATA_IT_ACCOUNT", "google.rsa.bob123")
    val password = env("ALTASTATA_IT_PASSWORD", "123")
    val largeMb = env("ALTASTATA_IT_LARGE_MB", "20").toInt
    val smallCount = env("ALTASTATA_IT_SMALL_COUNT", "30").toInt

    val runId = System.currentTimeMillis()
    val cloudPrefix = s"GCPIT/mixed_$runId"
    val srcDir = Files.createTempDirectory(s"gcp-mixed-src-$runId")
    val outDir = Files.createTempDirectory(s"gcp-mixed-out-$runId")
    val rnd = new scala.util.Random(runId)

    writeSmallFiles(srcDir, smallCount, "small", rnd)
    writeSizedFile(srcDir, "large.bin", largeMb, rnd)
    val expected = expectedChecksums(srcDir)

    var fs: AltaStataFileSystem = null
    try {
      logHeap("mixed-start")
      fs = openFs(accountName, password)

      val storeResults = fs.store(
        java.util.Collections.singletonList(srcDir.toFile.getAbsolutePath),
        srcDir.toFile.getAbsolutePath, cloudPrefix, true).asScala
      assertDone("mixed upload", storeResults)

      val snapshot = System.currentTimeMillis()
      val retrieveResults = fs.retrieve(
        outDir.toFile.getAbsolutePath, cloudPrefix, true, snapshot, false, true).asScala
      assertDone("mixed download", retrieveResults)

      verifyDownloaded(outDir, expected, "mixed round-trip")
      logHeap("mixed-done")
      info(s"mixed round-trip: ${expected.size} files (${smallCount} small + 1x${largeMb}MB) via $cloudPrefix")
    } finally {
      if (fs != null) {
        try fs.delete(cloudPrefix, true, null, null)
        catch { case t: Throwable => info(s"cloud cleanup failed for $cloudPrefix: ${t.getMessage}") }
      }
      Seq(srcDir, outDir).foreach(cleanupLocalDir)
    }
  }

  test("bidirectional: concurrent upload and download with mixed file sizes (GCP)") {
    assumeGcpItEnabled()
    assume(
      sys.env.get("RUN_GCP_BIDIRECTIONAL_IT").contains("1"),
      "set RUN_GCP_BIDIRECTIONAL_IT=1 to run concurrent upload+download test")

    val accountName = env("ALTASTATA_IT_ACCOUNT", "google.rsa.bob123")
    val password = env("ALTASTATA_IT_PASSWORD", "123")

    val seedSmallCount = env("ALTASTATA_IT_SEED_SMALL_COUNT", "10").toInt
    val seedSmallMb = env("ALTASTATA_IT_SEED_SMALL_MB", "1").toInt
    val seedMediumMb = env("ALTASTATA_IT_SEED_MEDIUM_MB", "10").toInt
    val seedLargeMb = env("ALTASTATA_IT_SEED_LARGE_MB", "100").toInt

    val uploadSmallCount = env("ALTASTATA_IT_UPLOAD_SMALL_COUNT", "20").toInt
    val uploadMediumMb = env("ALTASTATA_IT_UPLOAD_MEDIUM_MB", "10").toInt
    val uploadLargeMb = env("ALTASTATA_IT_UPLOAD_LARGE_MB", "80").toInt

    val runId = System.currentTimeMillis()
    val seedPrefix = s"GCPIT/bidir_seed_$runId"
    val uploadPrefix = s"GCPIT/bidir_up_$runId"

    val seedSrcDir = Files.createTempDirectory(s"gcp-bidir-seed-$runId")
    val uploadSrcDir = Files.createTempDirectory(s"gcp-bidir-upload-$runId")
    val seedOutDir = Files.createTempDirectory(s"gcp-bidir-seed-out-$runId")
    val uploadOutDir = Files.createTempDirectory(s"gcp-bidir-upload-out-$runId")

    val rnd = new scala.util.Random(runId)
    writeSmallFiles(seedSrcDir, seedSmallCount, "seed_small", rnd)
    writeSizedFile(seedSrcDir, "seed_1mb.bin", seedSmallMb, rnd)
    writeSizedFile(seedSrcDir, "seed_10mb.bin", seedMediumMb, rnd)
    writeSizedFile(seedSrcDir, "seed_100mb.bin", seedLargeMb, rnd)
    val expectedSeed = expectedChecksums(seedSrcDir)

    writeSmallFiles(uploadSrcDir, uploadSmallCount, "up_small", rnd)
    writeSizedFile(uploadSrcDir, "up_10mb.bin", uploadMediumMb, rnd)
    writeSizedFile(uploadSrcDir, "up_80mb.bin", uploadLargeMb, rnd)
    val expectedUpload = expectedChecksums(uploadSrcDir)

    @volatile var uploadStatuses: Seq[CloudFileOperationStatus] = Seq.empty

    var fs: AltaStataFileSystem = null
    try {
      logHeap("bidir-start")
      fs = openFs(accountName, password)

      // Seed cloud objects that the download thread will pull while upload runs.
      val seedStore = fs.store(
        java.util.Collections.singletonList(seedSrcDir.toFile.getAbsolutePath),
        seedSrcDir.toFile.getAbsolutePath, seedPrefix, true).asScala
      assertDone("seed upload", seedStore)
      val snapshot = System.currentTimeMillis()

      val (uploadThread, uploadWorker) = startWorker(s"gcp-bidir-upload-$runId", () => {
        uploadStatuses = fs.store(
          java.util.Collections.singletonList(uploadSrcDir.toFile.getAbsolutePath),
          uploadSrcDir.toFile.getAbsolutePath, uploadPrefix, true).asScala
      })

      val (downloadThread, downloadWorker) = startWorker(s"gcp-bidir-download-$runId", () => {
        val results = fs.retrieve(
          seedOutDir.toFile.getAbsolutePath, seedPrefix, true, snapshot, false, true).asScala
        assertDone("concurrent seed download", results)
      })

      uploadThread.start()
      downloadThread.start()

      uploadThread.join(env("ALTASTATA_IT_UPLOAD_TIMEOUT_MS", "1800000").toLong)
      downloadThread.join(env("ALTASTATA_IT_DOWNLOAD_TIMEOUT_MS", "1800000").toLong)

      if (uploadWorker.error != null) throwIfOom("upload thread", uploadWorker.error)
      if (downloadWorker.error != null) throwIfOom("download thread", downloadWorker.error)

      assertDone("concurrent upload", uploadStatuses)
      verifyDownloaded(seedOutDir, expectedSeed, "seed download during upload")

      // Round-trip the files that were uploaded during the download.
      val uploadRetrieve = fs.retrieve(
        uploadOutDir.toFile.getAbsolutePath, uploadPrefix, true, System.currentTimeMillis(), false, true).asScala
      assertDone("post-concurrent upload download", uploadRetrieve)
      verifyDownloaded(uploadOutDir, expectedUpload, "upload batch round-trip")

      logHeap("bidir-done")
      info(
        s"bidirectional GCP: downloaded seed (${expectedSeed.size} files, up to ${seedLargeMb}MB) " +
          s"while uploading ${expectedUpload.size} files (up to ${uploadLargeMb}MB)")
    } finally {
      if (fs != null) {
        Seq(seedPrefix, uploadPrefix).foreach { prefix =>
          try fs.delete(prefix, true, null, null)
          catch { case t: Throwable => info(s"cloud cleanup failed for $prefix: ${t.getMessage}") }
        }
      }
      Seq(seedSrcDir, uploadSrcDir, seedOutDir, uploadOutDir).foreach(cleanupLocalDir)
    }
  }

  test("cross-request: small downloads finish while a large file download is still in flight (GCP)") {
    assumeGcpItEnabled()
    assumeComplexFlag("RUN_GCP_CROSS_IT", "concurrent large+small download")

    val accountName = env("ALTASTATA_IT_ACCOUNT", "google.rsa.bob123")
    val password = env("ALTASTATA_IT_PASSWORD", "123")
    val largeMb = env("ALTASTATA_IT_CROSS_LARGE_MB", "80").toInt
    val smallCount = env("ALTASTATA_IT_CROSS_SMALL_COUNT", "20").toInt

    val runId = System.currentTimeMillis()
    val largePrefix = s"GCPIT/cross_large_$runId"
    val smallPrefix = s"GCPIT/cross_small_$runId"
    val largeSrcDir = Files.createTempDirectory(s"gcp-cross-large-$runId")
    val smallSrcDir = Files.createTempDirectory(s"gcp-cross-small-$runId")
    val outLarge = Files.createTempDirectory(s"gcp-cross-out-large-$runId")
    val outSmall = Files.createTempDirectory(s"gcp-cross-out-small-$runId")
    val rnd = new scala.util.Random(runId)

    writeSizedFile(largeSrcDir, "large.bin", largeMb, rnd)
    val expectedLargeMd5 = md5(Files.readAllBytes(largeSrcDir.resolve("large.bin")))
    writeSmallFiles(smallSrcDir, smallCount, "small", rnd)
    val expectedSmall = expectedChecksums(smallSrcDir)

    var fs: AltaStataFileSystem = null
    try {
      logHeap("cross-start")
      fs = openFs(accountName, password)

      assertDone("cross large upload", fs.store(
        java.util.Collections.singletonList(largeSrcDir.toFile.getAbsolutePath),
        largeSrcDir.toFile.getAbsolutePath, largePrefix, true).asScala)
      assertDone("cross small upload", fs.store(
        java.util.Collections.singletonList(smallSrcDir.toFile.getAbsolutePath),
        smallSrcDir.toFile.getAbsolutePath, smallPrefix, true).asScala)

      val snapshot = System.currentTimeMillis()
      val (largeThread, largeWorker) = startWorker(s"gcp-cross-large-$runId", () => {
        val results = fs.retrieve(
          outLarge.toFile.getAbsolutePath, largePrefix, true, snapshot, false, true).asScala
        assertDone("cross large download", results)
      })

      largeThread.start()
      Thread.sleep(env("ALTASTATA_IT_CROSS_DELAY_MS", "500").toLong)

      val smallStatuses = fs.retrieve(
        outSmall.toFile.getAbsolutePath, smallPrefix, true, snapshot, false, true).asScala
      assertDone("cross small download", smallStatuses)

      assert(largeThread.isAlive,
        s"large download should still be in flight when small batch completes (${largeMb}MB; " +
          s"try ALTASTATA_IT_CROSS_LARGE_MB=500 on very fast links)")

      joinThread("cross large download", largeThread, largeWorker)
      verifyDownloaded(outLarge, Map("large.bin" -> expectedLargeMd5), "cross large")
      verifyDownloaded(outSmall, expectedSmall, "cross small")
      logHeap("cross-done")
      info(s"cross-request GCP: ${smallCount} small files done while ${largeMb}MB large still in flight")
    } finally {
      if (fs != null) {
        Seq(largePrefix, smallPrefix).foreach { prefix =>
          try fs.delete(prefix, true, null, null)
          catch { case t: Throwable => info(s"cloud cleanup failed for $prefix: ${t.getMessage}") }
        }
      }
      Seq(largeSrcDir, smallSrcDir, outLarge, outSmall).foreach(cleanupLocalDir)
    }
  }

  test("dual concurrent uploads: two store() batches in parallel (GCP)") {
    assumeGcpItEnabled()
    assumeComplexFlag("RUN_GCP_DUAL_UPLOAD_IT", "dual concurrent uploads")

    val accountName = env("ALTASTATA_IT_ACCOUNT", "google.rsa.bob123")
    val password = env("ALTASTATA_IT_PASSWORD", "123")
    val batchSmallCount = env("ALTASTATA_IT_DUAL_SMALL_COUNT", "15").toInt
    val batchMediumMb = env("ALTASTATA_IT_DUAL_MEDIUM_MB", "10").toInt

    val runId = System.currentTimeMillis()
    val prefixA = s"GCPIT/dual_a_$runId"
    val prefixB = s"GCPIT/dual_b_$runId"
    val srcA = Files.createTempDirectory(s"gcp-dual-a-$runId")
    val srcB = Files.createTempDirectory(s"gcp-dual-b-$runId")
    val outA = Files.createTempDirectory(s"gcp-dual-out-a-$runId")
    val outB = Files.createTempDirectory(s"gcp-dual-out-b-$runId")
    val rnd = new scala.util.Random(runId)

    writeSmallFiles(srcA, batchSmallCount, "a_small", rnd)
    writeSizedFile(srcA, "a_medium.bin", batchMediumMb, rnd)
    writeSmallFiles(srcB, batchSmallCount, "b_small", rnd)
    writeSizedFile(srcB, "b_medium.bin", batchMediumMb, rnd)
    val expectedA = expectedChecksums(srcA)
    val expectedB = expectedChecksums(srcB)

    @volatile var statusesA: Seq[CloudFileOperationStatus] = Seq.empty
    @volatile var statusesB: Seq[CloudFileOperationStatus] = Seq.empty

    var fs: AltaStataFileSystem = null
    try {
      logHeap("dual-upload-start")
      fs = openFs(accountName, password)

      val (threadA, workerA) = startWorker(s"gcp-dual-upload-a-$runId", () => {
        statusesA = fs.store(
          java.util.Collections.singletonList(srcA.toFile.getAbsolutePath),
          srcA.toFile.getAbsolutePath, prefixA, true).asScala
      })

      val (threadB, workerB) = startWorker(s"gcp-dual-upload-b-$runId", () => {
        statusesB = fs.store(
          java.util.Collections.singletonList(srcB.toFile.getAbsolutePath),
          srcB.toFile.getAbsolutePath, prefixB, true).asScala
      })

      threadA.start()
      threadB.start()
      joinThread("dual upload A", threadA, workerA)
      joinThread("dual upload B", threadB, workerB)

      assertDone("dual upload A", statusesA)
      assertDone("dual upload B", statusesB)

      val snapshot = System.currentTimeMillis()
      assertDone("dual download A", fs.retrieve(
        outA.toFile.getAbsolutePath, prefixA, true, snapshot, false, true).asScala)
      assertDone("dual download B", fs.retrieve(
        outB.toFile.getAbsolutePath, prefixB, true, snapshot, false, true).asScala)

      verifyDownloaded(outA, expectedA, "dual batch A")
      verifyDownloaded(outB, expectedB, "dual batch B")
      logHeap("dual-upload-done")
      info(s"dual concurrent uploads: 2x(${batchSmallCount} small + ${batchMediumMb}MB) via $prefixA and $prefixB")
    } finally {
      if (fs != null) {
        Seq(prefixA, prefixB).foreach { prefix =>
          try fs.delete(prefix, true, null, null)
          catch { case t: Throwable => info(s"cloud cleanup failed for $prefix: ${t.getMessage}") }
        }
      }
      Seq(srcA, srcB, outA, outB).foreach(cleanupLocalDir)
    }
  }

  test("triple contention: concurrent upload + large download + small download (GCP)") {
    assumeGcpItEnabled()
    assumeComplexFlag("RUN_GCP_TRIPLE_IT", "triple upload+download contention")

    val accountName = env("ALTASTATA_IT_ACCOUNT", "google.rsa.bob123")
    val password = env("ALTASTATA_IT_PASSWORD", "123")
    val largeMb = env("ALTASTATA_IT_TRIPLE_LARGE_MB", "100").toInt
    val smallDlCount = env("ALTASTATA_IT_TRIPLE_SMALL_DL_COUNT", "15").toInt
    val uploadSmallCount = env("ALTASTATA_IT_TRIPLE_UPLOAD_SMALL_COUNT", "20").toInt
    val uploadMediumMb = env("ALTASTATA_IT_TRIPLE_UPLOAD_MEDIUM_MB", "10").toInt

    val runId = System.currentTimeMillis()
    val largePrefix = s"GCPIT/triple_large_$runId"
    val smallDlPrefix = s"GCPIT/triple_small_dl_$runId"
    val uploadPrefix = s"GCPIT/triple_up_$runId"

    val largeSrc = Files.createTempDirectory(s"gcp-triple-large-$runId")
    val smallDlSrc = Files.createTempDirectory(s"gcp-triple-small-dl-$runId")
    val uploadSrc = Files.createTempDirectory(s"gcp-triple-upload-$runId")
    val outLarge = Files.createTempDirectory(s"gcp-triple-out-large-$runId")
    val outSmallDl = Files.createTempDirectory(s"gcp-triple-out-small-dl-$runId")
    val outUpload = Files.createTempDirectory(s"gcp-triple-out-upload-$runId")
    val rnd = new scala.util.Random(runId)

    writeSizedFile(largeSrc, "large.bin", largeMb, rnd)
    val expectedLargeMd5 = md5(Files.readAllBytes(largeSrc.resolve("large.bin")))
    writeSmallFiles(smallDlSrc, smallDlCount, "dl_small", rnd)
    val expectedSmallDl = expectedChecksums(smallDlSrc)
    writeSmallFiles(uploadSrc, uploadSmallCount, "up_small", rnd)
    writeSizedFile(uploadSrc, "up_medium.bin", uploadMediumMb, rnd)
    val expectedUpload = expectedChecksums(uploadSrc)

    @volatile var uploadStatuses: Seq[CloudFileOperationStatus] = Seq.empty

    var fs: AltaStataFileSystem = null
    try {
      logHeap("triple-start")
      fs = openFs(accountName, password)

      assertDone("triple seed large", fs.store(
        java.util.Collections.singletonList(largeSrc.toFile.getAbsolutePath),
        largeSrc.toFile.getAbsolutePath, largePrefix, true).asScala)
      assertDone("triple seed small download batch", fs.store(
        java.util.Collections.singletonList(smallDlSrc.toFile.getAbsolutePath),
        smallDlSrc.toFile.getAbsolutePath, smallDlPrefix, true).asScala)

      val snapshot = System.currentTimeMillis()

      val (largeThread, largeWorker) = startWorker(s"gcp-triple-large-$runId", () => {
        val results = fs.retrieve(
          outLarge.toFile.getAbsolutePath, largePrefix, true, snapshot, false, true).asScala
        assertDone("triple large download", results)
      })

      val (uploadThread, uploadWorker) = startWorker(s"gcp-triple-upload-$runId", () => {
        uploadStatuses = fs.store(
          java.util.Collections.singletonList(uploadSrc.toFile.getAbsolutePath),
          uploadSrc.toFile.getAbsolutePath, uploadPrefix, true).asScala
      })

      largeThread.start()
      uploadThread.start()
      Thread.sleep(env("ALTASTATA_IT_TRIPLE_DELAY_MS", "500").toLong)

      val smallDlStatuses = fs.retrieve(
        outSmallDl.toFile.getAbsolutePath, smallDlPrefix, true, snapshot, false, true).asScala
      assertDone("triple small download", smallDlStatuses)

      assert(largeThread.isAlive || uploadThread.isAlive,
        s"at least one of large download (${largeMb}MB) or upload should still be in flight " +
          s"when small batch completes (try larger ALTASTATA_IT_TRIPLE_LARGE_MB)")

      joinThread("triple upload", uploadThread, uploadWorker)
      joinThread("triple large download", largeThread, largeWorker)

      assertDone("triple concurrent upload", uploadStatuses)
      verifyDownloaded(outSmallDl, expectedSmallDl, "triple small download")
      verifyDownloaded(outLarge, Map("large.bin" -> expectedLargeMd5), "triple large download")

      assertDone("triple upload round-trip", fs.retrieve(
        outUpload.toFile.getAbsolutePath, uploadPrefix, true, System.currentTimeMillis(), false, true).asScala)
      verifyDownloaded(outUpload, expectedUpload, "triple upload round-trip")

      logHeap("triple-done")
      info(
        s"triple GCP: small download (${smallDlCount} files) during upload (${uploadSmallCount}+${uploadMediumMb}MB) " +
          s"and ${largeMb}MB large download")
    } finally {
      if (fs != null) {
        Seq(largePrefix, smallDlPrefix, uploadPrefix).foreach { prefix =>
          try fs.delete(prefix, true, null, null)
          catch { case t: Throwable => info(s"cloud cleanup failed for $prefix: ${t.getMessage}") }
        }
      }
      Seq(largeSrc, smallDlSrc, uploadSrc, outLarge, outSmallDl, outUpload).foreach(cleanupLocalDir)
    }
  }

  test("streaming download: multi-chunk file streams back byte-for-byte (GCP)") {
    assumeGcpItEnabled()
    assumeComplexFlag("RUN_GCP_STREAMING_IT", "streaming download")

    val accountName = env("ALTASTATA_IT_ACCOUNT", "google.rsa.bob123")
    val password = env("ALTASTATA_IT_PASSWORD", "123")
    val runId = System.currentTimeMillis()
    val cloudPrefix = s"GCPIT/stream_multi_sizes_$runId"
    val srcDir = Files.createTempDirectory(s"gcp-stream-sizes-$runId")
    val rnd = new scala.util.Random(runId)

    var fs: AltaStataFileSystem = null
    def drain(in: java.io.InputStream): Array[Byte] =
      try fs.readBufferFromInputStream(in, -1) finally in.close()

    try {
      logHeap("stream-multi-sizes-start")
      fs = openFs(accountName, password)

      // Test multiple files with edge sizes:
      // 1. 0 bytes (empty file)
      // 2. 512 bytes (small single chunk)
      // 3. 8 MiB - 1 byte (near boundary)
      // 4. exactly 8 MiB (exact single chunk)
      // 5. 8 MiB + 100 bytes (spans 2 chunks)
      // 6. 25 MiB (spans 4 chunks, partial last chunk)
      // 7. 55 MiB (spans 7 chunks, crosses the 6-chunk look-ahead window)
      val testSizes = Seq(
        ("empty.bin", 0),
        ("small_512b.bin", 512),
        ("near_boundary_8mb_minus_1.bin", Constants.PLAIN_CHUNK_MAX_SIZE - 1),
        ("exact_8mb.bin", Constants.PLAIN_CHUNK_MAX_SIZE),
        ("cross_chunk_8mb_plus_100.bin", Constants.PLAIN_CHUNK_MAX_SIZE + 100),
        ("medium_25mb.bin", 25 * 1024 * 1024),
        ("large_window_55mb.bin", 55 * 1024 * 1024)
      )

      val filesToStore = new java.util.ArrayList[String]()
      val originalBytesMap = mutable.Map[String, Array[Byte]]()

      for ((name, size) <- testSizes) {
        val bytes = new Array[Byte](size)
        if (size > 0) rnd.nextBytes(bytes)
        val p = srcDir.resolve(name)
        Files.write(p, bytes)
        filesToStore.add(p.toFile.getAbsolutePath)
        originalBytesMap(name) = bytes
      }

      assertDone("multi-size upload", fs.store(filesToStore, srcDir.toFile.getAbsolutePath, cloudPrefix, true).asScala)
      val snapshot = System.currentTimeMillis()

      for ((name, expectedBytes) <- originalBytesMap) {
        val cloudFilePath = cloudPrefix + "/" + name
        info(s"testing streaming read for $name (${expectedBytes.length} bytes)...")

        // 1. Full streaming read
        val in = fs.getFileInputStream(cloudFilePath, snapshot, 0L, 6)
        val streamed = drain(in)
        assert(streamed.length == expectedBytes.length, s"Length mismatch for $name: ${streamed.length} != ${expectedBytes.length}")
        assert(md5(streamed) == md5(expectedBytes), s"MD5 mismatch for full stream: $name")

        // 2. Partial offset read if file has enough bytes (> 100 bytes)
        if (expectedBytes.length > 100) {
          val offset = if (expectedBytes.length >= Constants.PLAIN_CHUNK_MAX_SIZE + 20000) {
            Constants.PLAIN_CHUNK_MAX_SIZE.toLong + 12345L
          } else {
            50L
          }
          val partialIn = fs.getFileInputStream(cloudFilePath, snapshot, offset, 6)
          val partialStreamed = drain(partialIn)
          val expectedTail = java.util.Arrays.copyOfRange(expectedBytes, offset.toInt, expectedBytes.length)
          assert(partialStreamed.length == expectedTail.length, s"Partial length mismatch for $name at offset $offset")
          assert(md5(partialStreamed) == md5(expectedTail), s"Partial MD5 mismatch for $name at offset $offset")
        }
      }

      logHeap("stream-multi-sizes-done")
      info(s"streaming GCP: successfully verified 7 files with edge sizes up to 55MB via $cloudPrefix")
    } finally {
      if (fs != null) {
        try fs.delete(cloudPrefix, true, null, null)
        catch { case t: Throwable => info(s"cloud cleanup failed for $cloudPrefix: ${t.getMessage}") }
      }
      cleanupLocalDir(srcDir)
    }
  }

  test("bulk many small files: 1100 text files upload, index range 1..N, round-trip (GCP)") {
    assumeGcpItEnabled()
    assume(
      sys.env.get("RUN_GCP_BULK_IT").contains("1"),
      "set RUN_GCP_BULK_IT=1 to run the bulk soak test")

    val accountName = env("ALTASTATA_IT_ACCOUNT", "google.rsa.bob123")
    val password = env("ALTASTATA_IT_PASSWORD", "123")
    val bulkCount = env("ALTASTATA_IT_BULK_SMALL_COUNT", "1100").toInt
    assume(bulkCount >= 1000, s"bulk soak requires at least 1000 files (got $bulkCount)")

    val runId = System.currentTimeMillis()
    val cloudPrefix = s"GCPIT/bulk_$runId"
    val srcDir = Files.createTempDirectory(s"gcp-bulk-src-$runId")
    val outDir = Files.createTempDirectory(s"gcp-bulk-out-$runId")
    val nameWidth = math.max(4, bulkCount.toString.length)
    val expected = mutable.LinkedHashMap[String, String]()

    (1 to bulkCount).foreach { i =>
      val name = bulkFileName(i, nameWidth)
      val text = bulkFileText(i, bulkCount)
      Files.write(srcDir.resolve(name), text.getBytes("UTF-8"))
      expected(name) = text
    }

    var fs: AltaStataFileSystem = null
    try {
      logHeap("bulk-start")
      fs = openFs(accountName, password)

      val uploadStartNs = System.nanoTime()
      val storeResults = fs.store(
        java.util.Collections.singletonList(srcDir.toFile.getAbsolutePath),
        srcDir.toFile.getAbsolutePath, cloudPrefix, true).asScala
      val uploadElapsedSec = (System.nanoTime() - uploadStartNs) / 1e9
      val snapshot = System.currentTimeMillis()

      assert(storeResults.size == bulkCount,
        s"store returned ${storeResults.size} results, expected $bulkCount")
      assertDone("bulk upload", storeResults)

      val uploadedIndices = storeResults.flatMap(r => parseBulkFileIndex(r.getCloudFileVersionPath)).toSet
      assertFullIndexRange("after upload", uploadedIndices, bulkCount)

      val listCount = countCloudFiles(fs, cloudPrefix)
      assert(listCount >= bulkCount,
        s"cloud list saw $listCount files under $cloudPrefix, expected >= $bulkCount")

      if (!sys.env.get("RUN_GCP_BULK_UPLOAD_ONLY").contains("1")) {
        val dlStartNs = System.nanoTime()
        val retrieveResults = fs.retrieve(
          outDir.toFile.getAbsolutePath, cloudPrefix, true, snapshot, false, true).asScala
        val dlElapsedSec = (System.nanoTime() - dlStartNs) / 1e9

        assert(retrieveResults.size == bulkCount,
          s"retrieve returned ${retrieveResults.size} results, expected $bulkCount")
        assertDone("bulk download", retrieveResults)

        val downloaded = listFilesRecursively(outDir).map(p => p.getFileName.toString -> p).toMap
        assert(downloaded.size == bulkCount,
          s"downloaded ${downloaded.size} local files, expected $bulkCount")

        val downloadedIndices = downloaded.keys.flatMap(parseBulkFileIndex).toSet
        assertFullIndexRange("after download", downloadedIndices, bulkCount)

        expected.foreach { case (name, expectedText) =>
          assert(downloaded.contains(name), s"missing downloaded file: $name")
          val actualText = new String(Files.readAllBytes(downloaded(name)), "UTF-8")
          assert(actualText == expectedText, s"content mismatch for $name")
        }

        info(f"bulk GCP: $bulkCount files upload=${uploadElapsedSec}%.2fs download=${dlElapsedSec}%.2fs")
      } else {
        info(s"bulk GCP upload-only: $bulkCount files uploaded and listed ($listCount)")
      }

      logHeap("bulk-done")
    } finally {
      if (fs != null && !sys.env.get("RUN_GCP_BULK_KEEP").contains("1")) {
        try fs.delete(cloudPrefix, true, null, null)
        catch { case t: Throwable => info(s"cloud cleanup failed for $cloudPrefix: ${t.getMessage}") }
      }
      Seq(srcDir, outDir).foreach(cleanupLocalDir)
    }
  }
}
