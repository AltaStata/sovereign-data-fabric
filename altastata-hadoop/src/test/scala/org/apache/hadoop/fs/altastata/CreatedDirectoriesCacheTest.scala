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

package org.apache.hadoop.fs.altastata

import java.util.concurrent.ConcurrentHashMap

import org.junit.Assert._
import org.junit.Test

/**
 * Mirrors {@code AltaStataHadoopFileSystem.clearCreatedDirectoriesUnder} logic so the
 * prefix/child cleanup contract stays locked without standing up a live FileSystem.
 */
class CreatedDirectoriesCacheTest {

  private def clearCreatedDirectoriesUnder(
      createdDirectories: ConcurrentHashMap[String, java.lang.Long],
      absolutePath: String): Unit = {
    if (absolutePath == null || absolutePath.isEmpty) return
    createdDirectories.remove(absolutePath)
    val prefix = if (absolutePath.endsWith("/")) absolutePath else absolutePath + "/"
    val it = createdDirectories.keySet().iterator()
    while (it.hasNext) {
      val key = it.next()
      if (key != null && key.startsWith(prefix)) {
        it.remove()
      }
    }
  }

  @Test
  def clearsExactAndNestedButNotSiblingPrefixExtension(): Unit = {
    val map = new ConcurrentHashMap[String, java.lang.Long]()
    map.put("Public/dir", 1L)
    map.put("Public/dir/child", 2L)
    map.put("Public/dir2", 3L)
    map.put("Public/dir/nested/x", 4L)

    clearCreatedDirectoriesUnder(map, "Public/dir")

    assertFalse(map.containsKey("Public/dir"))
    assertFalse(map.containsKey("Public/dir/child"))
    assertFalse(map.containsKey("Public/dir/nested/x"))
    assertTrue("sibling whose name only shares a string prefix must remain", map.containsKey("Public/dir2"))
  }

  @Test
  def trailingSlashPrefixStillClearsChildren(): Unit = {
    val map = new ConcurrentHashMap[String, java.lang.Long]()
    map.put("Public/dir/", 1L)
    map.put("Public/dir/child", 2L)

    clearCreatedDirectoriesUnder(map, "Public/dir/")

    assertTrue(map.isEmpty)
  }

  private def hasCreatedDirectoryUnder(
      createdDirectories: ConcurrentHashMap[String, java.lang.Long],
      absolutePath: String): Boolean = {
    if (absolutePath == null || absolutePath.isEmpty) return false
    if (createdDirectories.containsKey(absolutePath)) return true
    val prefix = if (absolutePath.endsWith("/")) absolutePath else absolutePath + "/"
    val it = createdDirectories.keySet().iterator()
    while (it.hasNext) {
      val key = it.next()
      if (key != null && key.startsWith(prefix)) return true
    }
    false
  }

  @Test
  def hasCreatedDirectoryUnder_requiresExactOrNestedEntry(): Unit = {
    val map = new ConcurrentHashMap[String, java.lang.Long]()
    map.put("Public/dir/child", 1L)
    assertTrue(hasCreatedDirectoryUnder(map, "Public/dir"))
    assertFalse("sibling prefix must not count", hasCreatedDirectoryUnder(map, "Public/di"))
    assertFalse(hasCreatedDirectoryUnder(map, "Public/missing"))
  }

  @Test
  def virtualRenameRekeysOnlyWhenSourceWasCached(): Unit = {
    val map = new ConcurrentHashMap[String, java.lang.Long]()
    // Missing src: must not invent dst (Opus #290 medium).
    assertFalse(hasCreatedDirectoryUnder(map, "Public/ghost"))
    // Cached src → clear + put dst.
    map.put("Public/old", 1L)
    assertTrue(hasCreatedDirectoryUnder(map, "Public/old"))
    clearCreatedDirectoriesUnder(map, "Public/old")
    map.put("Public/new", System.currentTimeMillis())
    assertFalse(map.containsKey("Public/old"))
    assertTrue(map.containsKey("Public/new"))
  }
}
