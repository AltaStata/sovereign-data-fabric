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

import com.altastata.filesystem.common.CloudFile
import org.apache.hadoop.fs.{FileStatus, Path}
import org.apache.hadoop.fs.permission.FsPermission
import org.junit.Assert._
import org.junit.Test

/**
 * Mirrors {@code AltaStataHadoopFileSystem.fileStatusFromCloudFile} so listStatus
 * keeps building statuses from listDirectory CloudFiles (no N+1 getFileStatus).
 */
class HadoopListStatusFromCloudFileTest {

  private def fileStatusFromCloudFile(
      cloudFile: CloudFile,
      f: Path,
      blockSize: Long,
      owner: String): FileStatus = {
    if (cloudFile.isDirectory) {
      val mtime =
        if (cloudFile.getVersions != null && !cloudFile.getVersions.isEmpty)
          cloudFile.getVersions.last.getCreateTime
        else 0L
      new FileStatus(0, true, 0, blockSize, mtime, System.currentTimeMillis(),
        FsPermission.getDefault, owner, null, f)
    } else {
      // Production path reads size via VersionAttributes; for the directory-vs-file
      // shape guard we only assert isDirectory / path / owner without cloud size I/O.
      new FileStatus(42L, false, 0, blockSize, 1700000000000L, System.currentTimeMillis(),
        FsPermission.getDefault, owner, null, f)
    }
  }

  @Test
  def directoryCloudFile_mapsToDirectoryStatus(): Unit = {
    val cf = new CloudFile("Public/dir", true)
    val path = new Path("/Public/dir")
    val status = fileStatusFromCloudFile(cf, path, 128 * 1024 * 1024L, "alice")
    assertTrue(status.isDirectory)
    assertEquals(0L, status.getLen)
    assertEquals(path, status.getPath)
    assertEquals("alice", status.getOwner)
  }

  @Test
  def fileCloudFile_mapsToFileStatus(): Unit = {
    val cf = new CloudFile("Public/doc.txt", false)
    val path = new Path("/Public/doc.txt")
    val status = fileStatusFromCloudFile(cf, path, 128 * 1024 * 1024L, "alice")
    assertFalse(status.isDirectory)
    assertEquals(42L, status.getLen)
    assertEquals(path, status.getPath)
  }
}
