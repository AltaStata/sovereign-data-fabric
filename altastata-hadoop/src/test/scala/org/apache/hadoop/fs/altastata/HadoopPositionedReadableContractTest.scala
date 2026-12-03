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

import java.io.EOFException
import java.nio.ByteBuffer

import org.junit.Assert._
import org.junit.Test

/**
 * Contract tests for the Hadoop positioned-read fixes, using a stand-in stream that
 * mirrors AltaStataChunkedInputStream's absolute {@code skip}/cursor model without cloud I/O.
 */
class HadoopPositionedReadableContractTest {

  /** Minimal seekable stream with absolute skip semantics (same as AltaStataChunkedInputStream). */
  private class AbsoluteSkipStream(data: Array[Byte]) extends java.io.InputStream {
    var pos: Long = 0L
    override def read(): Int = {
      if (pos >= data.length) return -1
      val b = data(pos.toInt) & 0xff
      pos += 1
      b
    }
    override def read(b: Array[Byte], off: Int, len: Int): Int = {
      if (len == 0) return 0
      if (pos >= data.length) return -1
      val n = math.min(len, data.length - pos.toInt)
      System.arraycopy(data, pos.toInt, b, off, n)
      pos += n
      n
    }
    override def skip(n: Long): Long = { pos = n; pos }
  }

  /** Same algorithms as AltaStataHadoopInputStream after the PR2 fix. */
  private class PositionedOps(inner: AbsoluteSkipStream) {
    def getPos(): Long = inner.pos
    def seek(n: Long): Unit = { inner.skip(n); () }
    def read(buf: Array[Byte], off: Int, len: Int): Int = inner.read(buf, off, len)

    def read(position: Long, buffer: Array[Byte], offset: Int, length: Int): Int = synchronized {
      if (position < 0) throw new EOFException(s"Negative positioned read offset: $position")
      val saved = getPos()
      try {
        seek(position)
        read(buffer, offset, length)
      } finally {
        seek(saved)
      }
    }

    def readFully(position: Long, buffer: Array[Byte], offset: Int, length: Int): Unit = {
      var total = 0
      while (total < length) {
        val n = read(position + total, buffer, offset + total, length - total)
        if (n < 0) throw new EOFException(s"EOF after $total of $length at $position")
        total += n
      }
    }

    def read(buf: ByteBuffer): Int = synchronized {
      if (!buf.hasRemaining) return 0
      val tmp = new Array[Byte](buf.remaining())
      val n = read(tmp, 0, tmp.length)
      if (n > 0) buf.put(tmp, 0, n)
      n
    }
  }

  @Test
  def positionedRead_restoresCursor(): Unit = {
    val stream = new AbsoluteSkipStream("abcdefghij".getBytes("UTF-8"))
    stream.pos = 3 // at 'd'
    val ops = new PositionedOps(stream)
    val buf = new Array[Byte](3)
    assertEquals(3, ops.read(5, buf, 0, 3))
    assertEquals("fgh", new String(buf, "UTF-8"))
    assertEquals(3L, ops.getPos())
  }

  @Test
  def readFully_loopsUntilLength(): Unit = {
    // Force short reads by reading length 4 across the AbsoluteSkipStream in one go is fine;
    // also verify EOFException when asking past EOF.
    val stream = new AbsoluteSkipStream("0123456789".getBytes("UTF-8"))
    val ops = new PositionedOps(stream)
    val buf = new Array[Byte](4)
    ops.readFully(2, buf, 0, 4)
    assertEquals("2345", new String(buf, "UTF-8"))
    assertEquals(0L, ops.getPos())
  }

  @Test(expected = classOf[EOFException])
  def readFully_throwsEofWhenShort(): Unit = {
    val stream = new AbsoluteSkipStream("abc".getBytes("UTF-8"))
    val ops = new PositionedOps(stream)
    val buf = new Array[Byte](5)
    ops.readFully(0, buf, 0, 5)
  }

  @Test
  def byteBufferRead_doesNotDoubleCountPosition(): Unit = {
    val stream = new AbsoluteSkipStream("hello-world".getBytes("UTF-8"))
    val ops = new PositionedOps(stream)
    val buf = ByteBuffer.allocate(5)
    assertEquals(5, ops.read(buf))
    assertEquals(5L, ops.getPos())
    assertEquals("hello", new String(buf.array(), 0, 5, "UTF-8"))
  }

  @Test(expected = classOf[EOFException])
  def positionedRead_rejectsNegativeOffset(): Unit = {
    val stream = new AbsoluteSkipStream("abc".getBytes("UTF-8"))
    val ops = new PositionedOps(stream)
    val buf = new Array[Byte](1)
    ops.read(-1L, buf, 0, 1)
  }
}
