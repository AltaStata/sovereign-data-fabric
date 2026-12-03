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

import java.io.IOException
import java.util.concurrent.{ScheduledExecutorService, ScheduledFuture, TimeUnit}

import org.slf4j.LoggerFactory

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.util.{Failure, Success, Try}

/**
 * Publishes the `size` attribute of a file being written by [[SecureCloudStream.AltaStataChunkedOutputStream]].
 *
 * Invariant: a published size never covers a chunk that is not yet stored. Chunk uploads run
 * in parallel and may finish out of order, so the publishable size is the end offset of the
 * longest prefix of chunk stores (in submission order) that have all completed. After a crash
 * the file therefore reads as a shorter but complete prefix; chunks stored past the published
 * size are simply not visible.
 *
 * Background publishes are coalesced: at most one is in flight, it always writes the latest
 * confirmed size, and a new one starts at least `intervalMs` after the previous one ends. The
 * interval doubles (up to `maxIntervalMs`) after a failed publish, e.g. a cloud rate limit on
 * rewriting the same object, and halves back toward `baseIntervalMs` after a success. A failed
 * background publish is not retried on its own; the next tick writes a newer value.
 *
 * [[publishNow]] (used by sync/close) waits for any in-flight publish, then writes
 * synchronously and fails loudly, because that value must be durable.
 *
 * @param initialSize   size already stored for this file version (0 for a new file)
 * @param publish       writes the size attribute to the cloud
 * @param baseIntervalMs minimum delay between background publishes
 * @param maxIntervalMs  cap for the back-off interval
 */
private[securecloud] final class SizePublisher(
    initialSize: Long,
    publish: Long => Try[Unit],
    baseIntervalMs: Long,
    maxIntervalMs: Long,
    scheduler: ScheduledExecutorService,
    publishEc: ExecutionContext,
    name: String) {

  private val logger = LoggerFactory.getLogger(getClass)

  private val lock = new Object

  private var nextSeq = 0L
  private val endOffsets = mutable.LongMap.empty[Long]
  private val storedAhead = mutable.Set.empty[Long]
  private var confirmedSeq = -1L

  private var confirmed = initialSize
  private var published = initialSize
  private var publishing = false
  private var interval = math.max(0L, baseIntervalMs)
  private var tick: ScheduledFuture[_] = null
  private var closed = false

  /** Registers a chunk store that makes the file `endOffset` bytes long once stored. Returns its sequence number. */
  def register(endOffset: Long): Long = lock.synchronized {
    val seq = nextSeq
    nextSeq += 1
    endOffsets.update(seq, endOffset)
    seq
  }

  /** Marks the chunk store `seq` as durable. */
  def stored(seq: Long): Unit = lock.synchronized {
    storedAhead += seq
    while (storedAhead.remove(confirmedSeq + 1)) {
      confirmedSeq += 1
      endOffsets.remove(confirmedSeq).foreach(end => confirmed = math.max(confirmed, end))
    }
    scheduleTickIfNeeded()
  }

  /**
   * Synchronously publishes `size`, which the caller guarantees is fully stored. Waits for an
   * in-flight background publish first so an older value can never overwrite this one. A size
   * not larger than the published one is a no-op: within one stream the file only grows.
   */
  def publishNow(size: Long): Unit = {
    val needed = lock.synchronized {
      while (publishing) lock.wait()
      confirmed = math.max(confirmed, size)
      val changed = size > published
      if (changed) {
        cancelTick()
        publishing = true
      }
      changed
    }
    if (needed) {
      val result = try publish(size) catch { case t: Throwable => Failure(t) }
      lock.synchronized {
        publishing = false
        if (result.isSuccess) published = size
        lock.notifyAll()
        scheduleTickIfNeeded()
      }
      result match {
        case Failure(e) => throw new IOException(s"failed to store size=$size for $name", e)
        case _ =>
      }
    }
  }

  /** Stops background publishing and waits for an in-flight publish to finish. */
  def close(): Unit = lock.synchronized {
    closed = true
    cancelTick()
    while (publishing) lock.wait()
  }

  private[securecloud] def publishedSize: Long = lock.synchronized(published)
  private[securecloud] def confirmedSize: Long = lock.synchronized(confirmed)
  private[securecloud] def currentIntervalMs: Long = lock.synchronized(interval)

  private def scheduleTickIfNeeded(): Unit = {
    if (!closed && !publishing && tick == null && confirmed > published) {
      tick = scheduler.schedule(new Runnable { def run(): Unit = onTick() }, interval, TimeUnit.MILLISECONDS)
    }
  }

  private def cancelTick(): Unit = {
    if (tick != null) {
      tick.cancel(false)
      tick = null
    }
  }

  private def onTick(): Unit = {
    val next = lock.synchronized {
      tick = null
      if (closed || publishing || confirmed <= published) None
      else {
        publishing = true
        Some(confirmed)
      }
    }
    next.foreach(publishInBackground)
  }

  private def publishInBackground(value: Long): Unit = {
    try {
      publishEc.execute(new Runnable {
        def run(): Unit = {
          val result = try publish(value) catch { case t: Throwable => Failure(t) }
          finishBackgroundPublish(value, result)
        }
      })
    } catch {
      case t: Throwable => finishBackgroundPublish(value, Failure(t))
    }
  }

  private def finishBackgroundPublish(value: Long, result: Try[Unit]): Unit = lock.synchronized {
    publishing = false
    result match {
      case Success(_) =>
        published = math.max(published, value)
        interval = math.max(baseIntervalMs, interval / 2)
      case Failure(e) =>
        interval = math.min(maxIntervalMs, math.max(1L, interval) * 2)
        logger.warn(s"background size publish failed for $name (size=$value), next attempt in ${interval}ms: ${e.getMessage}")
    }
    lock.notifyAll()
    scheduleTickIfNeeded()
  }
}
