/*
 * Copyright (c) 2026 AltaStata Inc. All rights reserved.
 *
 * This software is dual-licensed. It is licensed under the Business Source License 1.1
 * (BSL) for open use and evaluation, with an eventual transition to the Apache 2.0
 * license on the Change Date.
 *
 * PATENT NOTICE: Protected by US Patent No. 10,693,660.
 */

package com.altastata.filesystem

import java.util.ArrayList

import com.altastata.filesystem.common.{CloudFile, VersionAttributes}
import com.altastata.utils.Account

import org.junit.runner.RunWith
import org.mockito.Mockito.{RETURNS_DEEP_STUBS, mock, when}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatestplus.junit.JUnitRunner

import scala.collection.JavaConverters._

/**
 * Early-stop for listCloudFiles(maxFiles): N files without draining the rest of a lazy
 * catalog. With merge, keys are consumed until the next key has a different path (or EOF).
 */
@RunWith(classOf[JUnitRunner])
class ListCloudFilesMaxFilesSpec extends AnyFunSuite {

  private implicit val account: Account = {
    val a = mock(classOf[Account], RETURNS_DEEP_STUBS)
    when(a.MY_USER).thenReturn("bob")
    a
  }

  private def versioned(path: String, createTime: Long): CloudFile = {
    val file = new CloudFile(path, false)
    file.addVersion(new VersionAttributes(file, createTime, account))
    file
  }

  private def countingIterator(files: Seq[CloudFile]): (Iterator[CloudFile], () => Int) = {
    var nextCalls = 0
    val base = files.iterator.map { f =>
      nextCalls += 1
      f
    }
    (base, () => nextCalls)
  }

  /**
   * Models cloud LIST pagination: the next page is fetched only when the current page is drained
   * (same shape as AmazonS3Manager.getAmazonListWithoutDetails).
   */
  private def pagedCatalog(files: Seq[CloudFile], pageSize: Int): (Iterator[CloudFile], () => Int) = {
    require(pageSize > 0)
    var pageFetches = 0
    var index = 0
    var pageBuffer: List[CloudFile] = Nil

    def fetchPage(): Unit = {
      if (index < files.length) {
        pageFetches += 1
        val end = math.min(index + pageSize, files.length)
        pageBuffer = files.slice(index, end).toList
        index = end
      } else {
        pageBuffer = Nil
      }
    }

    val it = new Iterator[CloudFile] {
      override def hasNext: Boolean = {
        if (pageBuffer.isEmpty && index < files.length) {
          fetchPage()
        }
        pageBuffer.nonEmpty
      }

      override def next(): CloudFile = {
        if (!hasNext) {
          throw new java.util.NoSuchElementException
        }
        val head = pageBuffer.head
        pageBuffer = pageBuffer.tail
        head
      }
    }
    (it, () => pageFetches)
  }

  private def drain(it: java.util.Iterator[CloudFile]): java.util.List[CloudFile] = {
    val got = new ArrayList[CloudFile]()
    while (it.hasNext) {
      got.add(it.next())
    }
    got
  }

  test("maxFiles null or non-positive leaves the iterator unlimited") {
    val files = (1 to 5).map(i => versioned(s"f$i", i))
    val (it1, _) = countingIterator(files)
    val java1 = it1.asJava
    assert(FileSystemModel.limitCloudFiles(java1, null).asInstanceOf[AnyRef] eq java1)

    val (it2, nextCalls) = countingIterator(files)
    val limited = FileSystemModel.limitCloudFiles(it2.asJava, Integer.valueOf(0))
    assert(drain(limited).size === 5)
    assert(nextCalls() === 5)
  }

  test("maxFiles without merge stops after N catalog entries") {
    val files = (1 to 100).map(i => versioned(f"file-$i%03d", i))
    val (it, nextCalls) = countingIterator(files)
    val limited = FileSystemModel.limitCloudFiles(it.asJava, Integer.valueOf(3))
    val got = drain(limited)

    assert(got.asScala.map(_.getPath) === Seq("file-001", "file-002", "file-003"))
    assert(nextCalls() === 3)
    assert(!limited.hasNext)
  }

  test("merge emits one CloudFile when the next key has a different path") {
    val catalog = Seq(
      versioned("a.txt", 1),
      versioned("a.txt", 2),
      versioned("a.txt", 3),
      versioned("b.txt", 4),
      versioned("c.txt", 5))
    val (it, nextCalls) = countingIterator(catalog)
    val merged = FileSystemModel.mergeCloudFileVersions(it).toList

    assert(merged.map(_.getPath) === List("a.txt", "b.txt", "c.txt"))
    assert(merged.head.getVersions.size === 3)
    assert(merged(1).getVersions.size === 1)
    assert(merged(2).getVersions.size === 1)
    assert(nextCalls() === 5)
  }

  test("merge + maxFiles pulls versions until N files, then one lookahead key of the next name") {
    // a has 3 versions, b has 2, then c/d continue — maxFiles=2 should stop after seeing first c
    val catalog = Seq(
      versioned("a.txt", 1),
      versioned("a.txt", 2),
      versioned("a.txt", 3),
      versioned("b.txt", 4),
      versioned("b.txt", 5),
      versioned("c.txt", 6),
      versioned("c.txt", 7),
      versioned("d.txt", 8))
    val (it, nextCalls) = countingIterator(catalog)
    val limited = FileSystemModel.limitCloudFiles(
      FileSystemModel.mergeCloudFileVersions(it).asJava,
      Integer.valueOf(2))
    val got = drain(limited)

    assert(got.asScala.map(_.getPath) === Seq("a.txt", "b.txt"))
    assert(got.get(0).getVersions.size === 3)
    assert(got.get(1).getVersions.size === 2)
    // 3a + 2b + 1 lookahead (first key of c) — not c's 2nd version or d
    assert(nextCalls() === 6)
    assert(!limited.hasNext)
  }

  test("merge + maxFiles=1 with only one file reads all its versions at EOF") {
    val catalog = Seq(
      versioned("solo.txt", 1),
      versioned("solo.txt", 2),
      versioned("solo.txt", 3))
    val (it, nextCalls) = countingIterator(catalog)
    val limited = FileSystemModel.limitCloudFiles(
      FileSystemModel.mergeCloudFileVersions(it).asJava,
      Integer.valueOf(1))
    val got = drain(limited)

    assert(got.asScala.map(_.getPath) === Seq("solo.txt"))
    assert(got.get(0).getVersions.size === 3)
    assert(nextCalls() === 3)
  }

  test("whole-page equivalents: many versions of one file still count as one toward maxFiles") {
    val catalog = (1 to 50).map(t => versioned("big.txt", t)) ++
      Seq(versioned("next.txt", 100), versioned("next.txt", 101), versioned("other.txt", 200))
    val (it, nextCalls) = countingIterator(catalog)
    val limited = FileSystemModel.limitCloudFiles(
      FileSystemModel.mergeCloudFileVersions(it).asJava,
      Integer.valueOf(1))
    val got = drain(limited)

    assert(got.size === 1)
    assert(got.get(0).getPath === "big.txt")
    assert(got.get(0).getVersions.size === 50)
    // all 50 versions of big + 1 lookahead (first next.txt)
    assert(nextCalls() === 51)
  }

  test("merge crosses cloud LIST pages when versions of one file span a page boundary") {
    // pageSize=3: [a1,a2,a3] | [a4,a5,b1] | [c1,...] — a.txt versions live on page1 and page2
    val catalog = Seq(
      versioned("a.txt", 1),
      versioned("a.txt", 2),
      versioned("a.txt", 3),
      versioned("a.txt", 4),
      versioned("a.txt", 5),
      versioned("b.txt", 6),
      versioned("c.txt", 7),
      versioned("c.txt", 8),
      versioned("d.txt", 9))
    val (it, pageFetches) = pagedCatalog(catalog, pageSize = 3)
    val limited = FileSystemModel.limitCloudFiles(
      FileSystemModel.mergeCloudFileVersions(it).asJava,
      Integer.valueOf(1))
    val got = drain(limited)

    assert(got.asScala.map(_.getPath) === Seq("a.txt"))
    assert(got.get(0).getVersions.size === 5)
    // page1 for a1..a3, page2 for a4,a5 + lookahead b1 — page3 (c/d) must not be fetched
    assert(pageFetches() === 2)
  }

  test("merge + maxFiles=2 fetches a third page only for the second file's boundary") {
    // pageSize=3: [a1,a2,a3] | [a4,b1,b2] | [b3,c1,c2] | [d1]
    val catalog = Seq(
      versioned("a.txt", 1),
      versioned("a.txt", 2),
      versioned("a.txt", 3),
      versioned("a.txt", 4),
      versioned("b.txt", 5),
      versioned("b.txt", 6),
      versioned("b.txt", 7),
      versioned("c.txt", 8),
      versioned("c.txt", 9),
      versioned("d.txt", 10))
    val (it, pageFetches) = pagedCatalog(catalog, pageSize = 3)
    val limited = FileSystemModel.limitCloudFiles(
      FileSystemModel.mergeCloudFileVersions(it).asJava,
      Integer.valueOf(2))
    val got = drain(limited)

    assert(got.asScala.map(_.getPath) === Seq("a.txt", "b.txt"))
    assert(got.get(0).getVersions.size === 4)
    assert(got.get(1).getVersions.size === 3)
    // pages 1–3 needed to finish b and peek c1; page4 (d) stays unfetched
    assert(pageFetches() === 3)
  }
}
