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
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, Executor, Executors, RejectedExecutionException, ScheduledThreadPoolExecutor, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import org.junit.runner.RunWith
import org.scalatest.funsuite.AnyFunSuite
import org.scalatestplus.junit.JUnitRunner

import scala.collection.JavaConverters._
import scala.concurrent.ExecutionContext
import scala.util.{Failure, Success, Try}

@RunWith(classOf[JUnitRunner])
class SizePublisherSpec extends AnyFunSuite {

  private val scheduler = new ScheduledThreadPoolExecutor(1)
  private val publishEc = ExecutionContext.fromExecutor(Executors.newFixedThreadPool(4))

  private class Recorder(delayMs: Long = 0) {
    val values = new ConcurrentLinkedQueue[Long]()
    val concurrent = new AtomicInteger(0)
    val maxConcurrent = new AtomicInteger(0)
    val failNext = new AtomicBoolean(false)

    def publish(size: Long): Try[Unit] = {
      val now = concurrent.incrementAndGet()
      maxConcurrent.accumulateAndGet(now, math.max)
      try {
        if (delayMs > 0) Thread.sleep(delayMs)
        if (failNext.getAndSet(false)) Failure(new IOException("429 rate limit"))
        else { values.add(size); Success(()) }
      } finally concurrent.decrementAndGet()
    }

    def list: List[Long] = values.asScala.toList
  }

  private def publisher(rec: Recorder, initial: Long = 0, baseMs: Long = 20, maxMs: Long = 200) =
    new SizePublisher(initial, rec.publish, baseMs, maxMs, scheduler, publishEc, "test")

  private def eventually(timeoutMs: Long = 3000)(cond: => Boolean): Unit = {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!cond && System.currentTimeMillis() < deadline) Thread.sleep(5)
    assert(cond, "condition not met in time")
  }

  test("published size only covers the contiguous prefix of stored chunks") {
    val rec = new Recorder()
    val p = publisher(rec)
    val s0 = p.register(10)
    val s1 = p.register(20)
    val s2 = p.register(30)

    p.stored(s2)
    p.stored(s1)
    Thread.sleep(100)
    assert(p.confirmedSize == 0)
    assert(rec.list.isEmpty, "nothing may be published while chunk 0 is still in flight")

    p.stored(s0)
    eventually()(p.publishedSize == 30)
    assert(rec.list.forall(_ <= 30))
    p.close()
  }

  test("many stored chunks are coalesced into few publishes of the latest value") {
    val rec = new Recorder(delayMs = 30)
    val p = publisher(rec, baseMs = 20)
    val seqs = (1 to 50).map(i => p.register(i * 8L))
    seqs.foreach { s => p.stored(s); Thread.sleep(2) }

    eventually()(p.publishedSize == 400)
    val published = rec.list
    assert(published.size < 20, s"expected coalescing, got ${published.size} publishes")
    assert(published == published.sorted, "published sizes must never go backwards")
    assert(rec.maxConcurrent.get() == 1, "at most one publish may be in flight")
    p.close()
  }

  test("publishNow waits for an in-flight background publish and wins") {
    val rec = new Recorder(delayMs = 150)
    val p = publisher(rec, baseMs = 0)
    p.stored(p.register(100))
    eventually()(rec.concurrent.get() == 1)

    p.publishNow(250)
    assert(rec.list.last == 250)
    assert(rec.maxConcurrent.get() == 1)
    p.close()
    Thread.sleep(50)
    assert(rec.list.last == 250, "no background publish may follow the final one")
  }

  test("publishNow does not move the size backwards and skips unchanged values") {
    val rec = new Recorder()
    val p = publisher(rec, initial = 500)
    p.publishNow(500)
    p.publishNow(300)
    assert(rec.list.isEmpty)
    p.publishNow(600)
    assert(rec.list == List(600L))
    p.close()
  }

  test("a failed background publish backs off and a later tick publishes the newer value") {
    val rec = new Recorder()
    val p = publisher(rec, baseMs = 20, maxMs = 200)
    rec.failNext.set(true)
    val start = System.nanoTime()
    p.stored(p.register(10))
    eventually()(p.publishedSize == 10)
    val elapsedMs = (System.nanoTime() - start) / 1000000
    assert(elapsedMs >= 55, s"retry after a failure must wait the doubled interval (first tick 20ms + 40ms), took ${elapsedMs}ms")
    p.stored(p.register(20))
    eventually()(p.publishedSize == 20)
    eventually()(p.currentIntervalMs == 20)
    p.close()
  }

  test("publishNow surfaces a failure because the final size must be durable") {
    val rec = new Recorder()
    val p = publisher(rec)
    rec.failNext.set(true)
    assertThrows[IOException](p.publishNow(42))
    assert(p.publishedSize == 0)
    p.close()
  }

  test("close stops background publishing") {
    val rec = new Recorder()
    val p = publisher(rec, baseMs = 100)
    p.stored(p.register(10))
    p.close()
    Thread.sleep(200)
    assert(rec.list.isEmpty)
  }

  test("a rejected background dispatch does not leave the publisher stuck") {
    val rec = new Recorder()
    val rejected = new AtomicInteger(0)
    val rejectingEc = ExecutionContext.fromExecutor(new Executor {
      override def execute(command: Runnable): Unit = {
        rejected.incrementAndGet()
        throw new RejectedExecutionException("executor stopped")
      }
    })
    val p = new SizePublisher(0, rec.publish, 20, 200, scheduler, rejectingEc, "test")

    p.stored(p.register(10))
    eventually()(rejected.get() > 0)
    p.publishNow(10)

    assert(p.publishedSize == 10)
    assert(rec.list == List(10L))
    p.close()
  }

  test("concurrent completions from many threads converge on the final size") {
    val rec = new Recorder(delayMs = 5)
    val p = publisher(rec, baseMs = 5)
    val seqs = (1 to 200).map(i => (p.register(i.toLong), i))
    val pool = Executors.newFixedThreadPool(8)
    val done = new CountDownLatch(seqs.size)
    scala.util.Random.shuffle(seqs).foreach { case (s, _) =>
      pool.execute(new Runnable { def run(): Unit = { p.stored(s); done.countDown() } })
    }
    assert(done.await(5, TimeUnit.SECONDS))
    eventually()(p.publishedSize == 200)
    assert(rec.list == rec.list.sorted)
    pool.shutdown()
    p.close()
  }
}
