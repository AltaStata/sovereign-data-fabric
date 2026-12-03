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

import com.altastata.filesystem.securecloud.SecureCloudStream.AltaStataChunkedInputStream
import com.altastata.utils.Account
import org.apache.hadoop.fs.Seekable
import org.apache.hadoop.fs.PositionedReadable
import org.apache.hadoop.fs.ByteBufferReadable

import java.io.EOFException
import java.nio.ByteBuffer
import org.slf4j.LoggerFactory

/**
 * Custom Apache Hadoop {@link org.apache.hadoop.fs.FSInputStream} implementation for reading secure AltaStata files.
 * 
 * Mixes in Hadoop's {@link Seekable}, {@link PositionedReadable}, and {@link ByteBufferReadable} traits
 * to support advanced distributed query engines like Apache Spark SQL, Presto, and Hive. Translates
 * random-access seeks, position-based reads, and vector IO operations into standard chunk-based retrievals
 * with background prefetching.
 *
 * @param filePath The absolute cloud path of the secure file.
 * @param skipTo Byte offset to start reading from.
 * @param readChunksTogether Number of contiguous chunks to prefetch concurrently.
 * @param timestamp Version epoch timestamp to resolve.
 */
class AltaStataHadoopInputStream(filePath: String, skipTo: Long, readChunksTogether: Int, timestamp: Long = System.currentTimeMillis)(implicit account: Account)
  extends AltaStataChunkedInputStream(filePath, skipTo, readChunksTogether, timestamp) with Seekable with PositionedReadable with ByteBufferReadable {

  private val logger = LoggerFactory.getLogger(getClass)

  /**
   * Thread-safe positioned read. Saves/restores the stream cursor so concurrent
   * Spark/Parquet readers do not corrupt {@link #getPos()}.
   *
   * Note: underlying {@code mark(readlimit)} ignores {@code readlimit} and only stores
   * the absolute cursor — we use explicit save/restore of {@code getPos()} instead.
   */
  def read(position: Long, buffer: Array[Byte], offset: Int, length: Int): Int = synchronized {
    if (position < 0) {
      throw new EOFException(s"Negative positioned read offset: $position")
    }
    val savedPos = getPos()
    try {
      seek(position)
      read(buffer, offset, length)
    } finally {
      seek(savedPos)
    }
  }

  /**
   * Positioned read-fully per Hadoop contract: loop until {@code length} bytes are read,
   * or throw {@link EOFException} on premature EOF. Does not permanently move the cursor.
   */
  def readFully(position: Long, buffer: Array[Byte], offset: Int, length: Int): Unit = {
    var totalRead = 0
    while (totalRead < length) {
      val n = read(position + totalRead, buffer, offset + totalRead, length - totalRead)
      if (n < 0) {
        throw new EOFException(
          s"End of stream reached after reading $totalRead of $length bytes at position $position")
      }
      if (n == 0) {
        throw new java.io.IOException(
          s"Positioned read returned 0 bytes after reading $totalRead of $length at position $position")
      }
      totalRead += n
    }
  }

  def readFully(position: Long, buffer: Array[Byte]): Unit = {
    readFully(position, buffer, 0, buffer.length)
  }
  
  /**
   * Reads into a {@link ByteBuffer} without double-counting {@code inputStreamPosition}
   * ({@code InputStream.read} already advances the cursor).
   */
  override def read(buf: ByteBuffer): Int = synchronized {
    if (!buf.hasRemaining) return 0
    if (buf.hasArray) {
      val pos = buf.position()
      val n = read(buf.array(), buf.arrayOffset() + pos, buf.remaining())
      if (n > 0) buf.position(pos + n)
      n
    } else {
      val tmp = new Array[Byte](buf.remaining())
      val n = read(tmp, 0, tmp.length)
      if (n > 0) buf.put(tmp, 0, n)
      n
    }
  }
  
  // Sequential InputStream / Seekable entry points share the same monitor as positioned
  // reads so a Spark sequential reader cannot interleave with PositionedReadable on this stream.
  override def read(): Int = synchronized { super.read() }

  override def read(b: Array[Byte], off: Int, len: Int): Int = synchronized {
    super.read(b, off, len)
  }

  override def skip(n: Long): Long = synchronized { super.skip(n) }

  // Members declared in org.apache.hadoop.fs.Seekable

  /**
   * Retrieves the current absolute read position (byte offset) in the stream.
   *
   * @return The current position in bytes from the start of the file.
   */
  def getPos(): Long = inputStreamPosition

  /**
   * Seeks to the specified absolute byte offset position in the stream.
   * Future read operations will resume from this new position.
   *
   * @param n The absolute target byte offset to seek to.
   */
  def seek(n: Long): Unit = { skip(n); () }

  /**
   * Instructs the stream to look for an alternative data source if the current one is
   * unavailable or degraded. Not supported for the AltaStata secure cloud transport layer.
   *
   * @param n The target position on the alternative source.
   * @return Always returns {@code false} to indicate alternative sources are not supported.
   */
  def seekToNewSource(n: Long): Boolean = false
}
