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

package com.altastata.s3gateway.service;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.altastata.api.AltaStataFileSystem;
import com.altastata.api.AltaStataFileSystem.OperationState;
import com.altastata.api.CloudFileOperationStatus;
import com.altastata.utils.Constants;

/**
 * Manages the lifecycle of S3 Multipart Uploads.
 * 
 * Maps S3's multi-step upload protocol (Create, Upload Part, Complete/Abort) to AltaStata's
 * append-only file operations.
 * 
 * Features:
 * - Thread-safe state tracking for active uploads via ConcurrentHashMap.
 * - Buffers concurrent out-of-order parts and appends them through one sequential writer.
 * - Rejects replacement and subset semantics that cannot be represented by the append-only stream.
 */
public class MultipartUploadManager {
    
    private static final Logger logger = LoggerFactory.getLogger(MultipartUploadManager.class);

    // Parts that arrive ahead of the next expected one are held in memory up to this budget per upload
    // (plaintext must not be spilled to local disk). boto3 / AWS CLI defaults need ~10 × 8 MiB.
    private static final long MAX_BUFFERED_BYTES_PER_UPLOAD = 256L * 1024 * 1024;
    // Process-wide cap on part bytes buffered (reserved or queued) across every upload of every account,
    // so many concurrent uploads cannot exhaust the heap even though each is within its own budget.
    static volatile long maxBufferedBytesProcess =
            Long.getLong("altastata.s3.multipart-max-buffered-bytes-total", 512L * 1024 * 1024);
    // Concurrent in-progress multipart uploads allowed per account (one manager serves one account).
    static final int MAX_CONCURRENT_UPLOADS_PER_ACCOUNT =
            Integer.getInteger("altastata.s3.multipart-max-uploads-per-account", 100);
    private static final AtomicLong PROCESS_BUFFERED_BYTES = new AtomicLong();
    private static final long BUFFER_WAIT_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(10);
    private static final long COMPLETE_WAIT_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(30);
    private static final long ABORT_WAIT_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(60);

    // An upload with no part activity for this long is aborted (buffered parts and the partial file are
    // dropped), since a client that went away never sends complete or abort. 0 or less disables expiry.
    // The default matches the s3a purge age: Spark committers complete uploads only at job commit.
    private static final long IDLE_TIMEOUT_MS =
            Long.getLong("altastata.s3.multipart-idle-timeout-ms", TimeUnit.HOURS.toMillis(24));
    // An idle upload that still holds buffered parts is waiting for a part that never came; it pins
    // up to MAX_BUFFERED_BYTES_PER_UPLOAD of heap, so it is expired sooner.
    private static final long BUFFERED_IDLE_TIMEOUT_MS = Math.min(IDLE_TIMEOUT_MS, TimeUnit.HOURS.toMillis(1));
    private static final long EXPIRY_SWEEP_INTERVAL_MS = TimeUnit.MINUTES.toMillis(1);
    private static final ScheduledExecutorService EXPIRY_SWEEPER = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "altastata-s3-multipart-expiry");
        thread.setDaemon(true);
        return thread;
    });
    
    // In-memory storage for multipart upload metadata
    private final Map<String, MultipartUploadInfo> multipartUploads = new ConcurrentHashMap<>();
    private final AltaStataFileSystem altaStataFS;
    
    /**
     * Constructs MultipartUploadManager with the given filesystem context.
     *
     * @param altaStataFS backing AltaStata filesystem
     */
    public MultipartUploadManager(AltaStataFileSystem altaStataFS) {
        this.altaStataFS = altaStataFS;
        if (IDLE_TIMEOUT_MS > 0) {
            scheduleExpirySweep(this);
        }
    }

    /**
     * Sweeps the manager periodically. The sweeper holds it weakly, so a manager whose session
     * is gone can be collected, and its sweep then cancels itself.
     */
    private static void scheduleExpirySweep(MultipartUploadManager manager) {
        WeakReference<MultipartUploadManager> reference = new WeakReference<>(manager);
        AtomicReference<ScheduledFuture<?>> sweep = new AtomicReference<>();
        sweep.set(EXPIRY_SWEEPER.scheduleWithFixedDelay(() -> {
            MultipartUploadManager live = reference.get();
            if (live == null) {
                sweep.get().cancel(false);
                return;
            }
            try {
                live.expireIdleUploads(IDLE_TIMEOUT_MS, BUFFERED_IDLE_TIMEOUT_MS);
            } catch (RuntimeException e) {
                logger.warn("Multipart expiry sweep failed: {}", e.getMessage(), e);
            }
        }, EXPIRY_SWEEP_INTERVAL_MS, EXPIRY_SWEEP_INTERVAL_MS, TimeUnit.MILLISECONDS));
    }

    /**
     * Aborts every upload that has seen no part activity for {@code idleTimeoutMs}, or for
     * {@code bufferedIdleTimeoutMs} when it holds buffered parts: one that is not completing and
     * has no part being written. Aborting drops its buffered parts, closes the stream and deletes
     * the partial file version, exactly like AbortMultipartUpload.
     *
     * @return the number of uploads expired
     */
    int expireIdleUploads(long idleTimeoutMs, long bufferedIdleTimeoutMs) {
        long now = System.currentTimeMillis();
        int expired = 0;
        for (MultipartUploadInfo upload : multipartUploads.values()) {
            boolean idle;
            upload.getPartLock().lock();
            try {
                idle = !upload.writerActive
                        && upload.state != UploadState.COMPLETING && upload.state != UploadState.COMPLETED
                        && now - upload.lastActivity >= (upload.bufferedBytes > 0 ? bufferedIdleTimeoutMs : idleTimeoutMs);
            } finally {
                upload.getPartLock().unlock();
            }
            if (!idle) {
                continue;
            }
            try {
                abortMultipartUpload(upload.getBucket(), upload.getKey(), upload.getUploadId());
                expired++;
                logger.warn("Expired idle multipart upload: bucket={}, key={}, uploadId={}, idleMs={}",
                        upload.getBucket(), upload.getKey(), upload.getUploadId(), now - upload.lastActivity);
            } catch (RuntimeException e) {
                // Left in place and retried by the next sweep.
                logger.warn("Failed to expire idle multipart upload {}: {}", upload.getUploadId(), e.getMessage());
            }
        }
        return expired;
    }
    
    /**
     * Initiates a new multipart upload
     */
    public String initiateMultipartUpload(String bucketName, String key, Map<String, String> metadata) {
        String uploadId = java.util.UUID.randomUUID().toString();
        MultipartUploadInfo upload = new MultipartUploadInfo(bucketName, key, uploadId);
        synchronized (multipartUploads) {
            if (multipartUploads.size() >= MAX_CONCURRENT_UPLOADS_PER_ACCOUNT) {
                throw new IllegalStateException("Too many concurrent multipart uploads for this account (limit "
                        + MAX_CONCURRENT_UPLOADS_PER_ACCOUNT + "); complete or abort existing uploads");
            }
            multipartUploads.put(uploadId, upload);
        }
        
        logger.info("Initiated multipart upload: bucket={}, key={}, uploadId={}", bucketName, key, uploadId);
        return uploadId;
    }
    
    /**
     * Uploads a part. Parts are appended to the file strictly in part-number order, but a part
     * that arrives early is buffered and acknowledged immediately instead of blocking its request
     * until the preceding parts arrive. Whichever request delivers the next expected part writes
     * it and then drains any consecutive buffered parts.
     */
    public String putMultipartPart(String bucketName, String key, String uploadId, 
                                  int partNumber, InputStream content, long contentLength) {
        MultipartUploadInfo upload = getAndValidateUpload(uploadId, bucketName, key);
        upload.lastActivity = System.currentTimeMillis();
        if (partNumber < 1 || partNumber > 10000) {
            throw new IllegalArgumentException("Invalid part number: " + partNumber + ". Must be between 1 and 10000.");
        }
        if (contentLength < 0 || contentLength > MAX_BUFFERED_BYTES_PER_UPLOAD) {
            throw new IllegalArgumentException("Part " + partNumber + " has unsupported content length "
                    + contentLength + "; a known length up to " + MAX_BUFFERED_BYTES_PER_UPLOAD + " bytes is required");
        }

        // Admit before reading the body: an unread body stays in the TCP window instead of the heap.
        reserveBufferSpace(upload, partNumber, contentLength);
        long reserved = contentLength;

        byte[] partContent;
        try {
            partContent = readPartContent(content, partNumber, contentLength);
        } catch (RuntimeException e) {
            releaseReservation(upload, reserved);
            throw e;
        }

        upload.lastActivity = System.currentTimeMillis();
        byte[] digest = md5(partContent);
        String etag = "\"" + toHex(digest) + "\"";

        String existingEtag = enqueuePart(upload, partNumber, partContent, digest, etag, reserved);
        if (existingEtag != null) {
            return existingEtag;
        }

        drainInOrder(upload);

        logger.info("Successfully processed multipart part: uploadId={}, partNumber={}, size={}", 
                   uploadId, partNumber, partContent.length);
        return etag;
    }
    
    /**
     * Completes a multipart upload
     */
    public String completeMultipartUpload(String bucketName, String key, String uploadId,
                                        List<S3Service.CompletedPartInfo> parts) {
        MultipartUploadInfo upload = getAndValidateUpload(uploadId, bucketName, key);

        upload.getPartLock().lock();
        try {
            requireState(upload, UploadState.ACTIVE, "complete");
            validateCompletedParts(upload, parts);
            upload.state = UploadState.COMPLETING;
            upload.getPartCondition().signalAll();
        } finally {
            upload.getPartLock().unlock();
        }

        boolean finalizationStarted = false;
        try {
            awaitPartsWritten(upload, parts);
            long totalSize = calculateTotalSize(upload, parts);

            finalizationStarted = true;
            finalizeUpload(upload, key, totalSize);

            String finalEtag = calculateMultipartETag(upload, parts.size());
            storeCalculatedETag(key, upload.getTimestamp(), finalEtag);

            upload.getPartLock().lock();
            try {
                upload.state = UploadState.COMPLETED;
                upload.getPartCondition().signalAll();
            } finally {
                upload.getPartLock().unlock();
            }
            multipartUploads.remove(uploadId, upload);

            logger.info("Successfully completed multipart upload: bucket={}, key={}, uploadId={}, finalSize={}",
                       bucketName, key, uploadId, totalSize);
            return finalEtag;
        } catch (RuntimeException e) {
            upload.getPartLock().lock();
            try {
                if (upload.state == UploadState.COMPLETING) {
                    upload.state = finalizationStarted || upload.writeFailure != null
                            ? UploadState.FAILED : UploadState.ACTIVE;
                }
                upload.getPartCondition().signalAll();
            } finally {
                upload.getPartLock().unlock();
            }
            throw e;
        }
    }
    
    /**
     * Aborts a multipart upload
     */
    public void abortMultipartUpload(String bucketName, String key, String uploadId) {
        MultipartUploadInfo upload = getAndValidateUpload(uploadId, bucketName, key);

        markAbortedAndAwaitWriter(upload);
        cleanupUpload(upload, key);

        upload.getPartLock().lock();
        try {
            upload.state = UploadState.ABORTED;
            upload.getPartCondition().signalAll();
        } finally {
            upload.getPartLock().unlock();
        }
        multipartUploads.remove(uploadId, upload);

        logger.info("Successfully aborted multipart upload: bucket={}, key={}, uploadId={}", 
                   bucketName, key, uploadId);
    }
    
    /**
     * Aborts every in-progress upload held by this manager (e.g. when the owning session is evicted).
     * Best effort: an upload that cannot be aborted (for example one that is completing) is logged
     * and skipped so the remaining uploads are still released.
     *
     * @return number of uploads aborted
     */
    public int abortAll() {
        int aborted = 0;
        for (MultipartUploadInfo upload : new ArrayList<>(multipartUploads.values())) {
            try {
                abortMultipartUpload(upload.getBucket(), upload.getKey(), upload.getUploadId());
                aborted++;
            } catch (RuntimeException e) {
                logger.warn("abortAll: failed to abort multipart upload {}: {}", upload.getUploadId(), e.getMessage());
            }
        }
        return aborted;
    }

    /**
     * Lists parts for a multipart upload
     */
    public List<S3Service.PartInfo> listMultipartParts(String bucketName, String key, String uploadId) {
        MultipartUploadInfo upload = multipartUploads.get(uploadId);
        if (upload == null || !upload.matches(bucketName, key)) {
            return new ArrayList<>();
        }
        
        List<S3Service.PartInfo> parts = new ArrayList<>();
        for (AltaStataPartInfo partInfo : upload.getParts().values()) {
            parts.add(new S3Service.PartInfo(partInfo.getPartNumber(), partInfo.getEtag(), 
                                           partInfo.getSize(), upload.getInitiated()));
        }
        
        parts.sort((a, b) -> Integer.compare(a.getPartNumber(), b.getPartNumber()));
        return parts;
    }
    
    /**
     * Gets a specific part
     */
    public S3Service.PartInfo getMultipartPart(String bucketName, String key, String uploadId, int partNumber) {
        MultipartUploadInfo upload = multipartUploads.get(uploadId);
        if (upload == null || !upload.matches(bucketName, key)) {
            return null;
        }
        
        AltaStataPartInfo partInfo = upload.getParts().get(partNumber);
        if (partInfo == null) {
            return null;
        }
        
        return new S3Service.PartInfo(partInfo.getPartNumber(), partInfo.getEtag(), 
                                    partInfo.getSize(), upload.getInitiated());
    }
    
    /**
     * Checks if multipart upload exists
     */
    public boolean multipartUploadExists(String bucketName, String key, String uploadId) {
        MultipartUploadInfo upload = multipartUploads.get(uploadId);
        return upload != null && upload.matches(bucketName, key);
    }

    /**
     * List active multipart uploads for a bucket, optionally filtered by prefix
     */
    public List<S3Service.MultipartUploadSummary> listMultipartUploads(String bucketName, String prefix) {
        List<S3Service.MultipartUploadSummary> summaries = new ArrayList<>();
        for (MultipartUploadInfo upload : multipartUploads.values()) {
            if (!upload.getBucket().equals(bucketName)) {
                continue;
            }
            if (prefix != null && !prefix.isEmpty() && !upload.getKey().startsWith(prefix)) {
                continue;
            }
            summaries.add(new S3Service.MultipartUploadSummary(upload.getKey(), upload.getUploadId(), upload.getInitiated()));
        }
        // Sort by key then initiation time for stable output
        summaries.sort((a, b) -> {
            int cmp = a.getKey().compareTo(b.getKey());
            if (cmp != 0) return cmp;
            return Long.compare(a.getInitiated(), b.getInitiated());
        });
        return summaries;
    }
    
    // ==================== PRIVATE HELPER METHODS ====================
    
    /**
      * Gets and validates an upload.
      * @param uploadId upload identifier
      * @param bucketName bucket name
      * @param key object key
      * @return upload info
      */
    private MultipartUploadInfo getAndValidateUpload(String uploadId, String bucketName, String key) {
        MultipartUploadInfo upload = multipartUploads.get(uploadId);
        if (upload == null) {
            throw new IllegalArgumentException("Multipart upload not found: " + uploadId);
        }
        if (!upload.matches(bucketName, key)) {
            throw new IllegalArgumentException("Bucket or key mismatch for upload: " + uploadId);
        }
        return upload;
    }
    
    /**
     * Reads part content payload from an input stream.
     *
     * @param content part payload stream source
     * @param partNumber part sequence number
     * @param contentLength total expected content length in bytes
     * @return fully read part bytes
     */
    private byte[] readPartContent(InputStream content, int partNumber, long contentLength) {
        try {
            // Do not pre-size from the client-declared length: a bogus Content-Length must not allocate heap
            // up front; the buffer grows only with bytes actually received (bounded by contentLength below).
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[Constants.PLAIN_CHUNK_MAX_SIZE()];
            int bytesRead;
            long total = 0;
            while ((bytesRead = content.read(buffer)) != -1) {
                total += bytesRead;
                if (total > contentLength) {
                    throw new IllegalArgumentException("Part " + partNumber + " body exceeds Content-Length "
                            + contentLength);
                }
                baos.write(buffer, 0, bytesRead);
            }
            if (total != contentLength) {
                throw new IllegalArgumentException("Part " + partNumber + " body length " + total
                        + " does not match Content-Length " + contentLength);
            }
            byte[] partContent = baos.toByteArray();
            logger.debug("Part {} content read successfully ({} bytes)", partNumber, partContent.length);
            return partContent;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to read part content", e);
        }
    }
    
    /**
     * Blocks an out-of-order part until the upload's buffer has room for it. The next expected
     * part is always admitted so the writer can make progress.
     */
    private void reserveBufferSpace(MultipartUploadInfo upload, int partNumber, long contentLength) {
        if (contentLength <= 0) {
            return;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(BUFFER_WAIT_TIMEOUT_MS);
        upload.getPartLock().lock();
        try {
            requireState(upload, UploadState.ACTIVE, "upload a part");
            while (partNumber != upload.getNextExpectedPart()
                    && upload.bufferedBytes > 0
                    && upload.bufferedBytes + contentLength > MAX_BUFFERED_BYTES_PER_UPLOAD) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new IllegalStateException("Timed out waiting for buffer space for part " + partNumber
                            + " of upload " + upload.getUploadId() + " (waiting for part " + upload.getNextExpectedPart() + ")");
                }
                upload.getPartCondition().awaitNanos(remaining);
                requireState(upload, UploadState.ACTIVE, "upload a part");
            }
            adjustBuffered(upload, contentLength);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Part upload interrupted", e);
        } finally {
            upload.getPartLock().unlock();
        }
    }

    /**
     * Changes the upload's buffered byte count and the process-wide budget together. Must hold the
     * upload's part lock. A positive delta that would exceed the process budget is rejected.
     */
    private void adjustBuffered(MultipartUploadInfo upload, long delta) {
        if (delta == 0) {
            return;
        }
        if (delta > 0) {
            if (!tryReserveProcessBytes(delta)) {
                throw new IllegalStateException("Multipart buffer budget exhausted: " + PROCESS_BUFFERED_BYTES.get()
                        + " of " + maxBufferedBytesProcess + " bytes already buffered across uploads; retry later");
            }
        } else {
            PROCESS_BUFFERED_BYTES.addAndGet(delta);
        }
        upload.bufferedBytes += delta;
    }

    private static boolean tryReserveProcessBytes(long bytes) {
        while (true) {
            long current = PROCESS_BUFFERED_BYTES.get();
            if (current + bytes > maxBufferedBytesProcess) {
                return false;
            }
            if (PROCESS_BUFFERED_BYTES.compareAndSet(current, current + bytes)) {
                return true;
            }
        }
    }

    /** Bytes currently buffered by multipart uploads in this process (for tests and diagnostics). */
    static long processBufferedBytes() {
        return PROCESS_BUFFERED_BYTES.get();
    }

    private void releaseReservation(MultipartUploadInfo upload, long reserved) {
        if (reserved <= 0) {
            return;
        }
        upload.getPartLock().lock();
        try {
            adjustBuffered(upload, -reserved);
            upload.getPartCondition().signalAll();
        } finally {
            upload.getPartLock().unlock();
        }
    }

    /**
     * Registers a received part in the pending buffer.
     *
     * @return the ETag of an identical already-accepted part (client retry), or null when queued
     */
    private String enqueuePart(MultipartUploadInfo upload, int partNumber, byte[] partContent, byte[] digest,
                               String etag, long reserved) {
        upload.getPartLock().lock();
        try {
            adjustBuffered(upload, partContent.length - reserved);
            if (upload.state != UploadState.ACTIVE || upload.writeFailure != null) {
                adjustBuffered(upload, -partContent.length);
                upload.getPartCondition().signalAll();
                requireState(upload, UploadState.ACTIVE, "upload a part");
            }

            AltaStataPartInfo existing = upload.getParts().get(partNumber);
            if (existing != null) {
                adjustBuffered(upload, -partContent.length);
                upload.getPartCondition().signalAll();
                if (MessageDigest.isEqual(existing.getDigest(), digest)) {
                    logger.info("Part {} of upload {} was already accepted; treating identical content as a retry",
                            partNumber, upload.getUploadId());
                    return existing.getEtag();
                }
                throw new IllegalStateException("Part " + partNumber + " of upload " + upload.getUploadId()
                        + " was already accepted with different content; replacing a part is not supported");
            }

            upload.pendingParts.put(partNumber, partContent);
            upload.addPart(partNumber, etag, digest, partContent.length);
            return null;
        } finally {
            upload.getPartLock().unlock();
        }
    }

    /**
     * Writes buffered parts in order, starting from the next expected part, unless another request
     * is already doing so (that writer will pick up anything queued meanwhile). Only one thread
     * appends to the output stream at a time; the stream write itself happens outside the lock.
     */
    private void drainInOrder(MultipartUploadInfo upload) {
        int partNumber;
        byte[] data;

        upload.getPartLock().lock();
        try {
            if (upload.writerActive
                    || (upload.state != UploadState.ACTIVE && upload.state != UploadState.COMPLETING)) {
                return;
            }
            partNumber = upload.getNextExpectedPart();
            data = upload.pendingParts.remove(partNumber);
            if (data == null) {
                return;
            }
            upload.writerActive = true;
            upload.writingPartNumber = partNumber;
            upload.getParts().get(partNumber).setState(PartState.WRITING);
        } finally {
            upload.getPartLock().unlock();
        }

        try {
            while (true) {
                if (partNumber == 1) {
                    initializeAndWriteFirstPart(upload, data);
                } else {
                    writeSubsequentPart(upload, data);
                }

                upload.getPartLock().lock();
                try {
                    adjustBuffered(upload, -data.length);
                    upload.lastActivity = System.currentTimeMillis();
                    upload.getParts().get(partNumber).setState(PartState.WRITTEN);
                    upload.setNextExpectedPart(partNumber + 1);
                    upload.getPartCondition().signalAll();

                    partNumber = upload.getNextExpectedPart();
                    data = upload.state == UploadState.ACTIVE || upload.state == UploadState.COMPLETING
                            ? upload.pendingParts.remove(partNumber) : null;
                    if (data == null) {
                        upload.writerActive = false;
                        upload.writingPartNumber = 0;
                        upload.getPartCondition().signalAll();
                        return;
                    }
                    upload.writingPartNumber = partNumber;
                    upload.getParts().get(partNumber).setState(PartState.WRITING);
                } finally {
                    upload.getPartLock().unlock();
                }
            }
        } catch (Throwable e) {
            RuntimeException failure = e instanceof RuntimeException runtime
                    ? runtime : new RuntimeException("Multipart part write failed", e);
            upload.getPartLock().lock();
            try {
                upload.writeFailure = failure;
                upload.state = UploadState.FAILED;
                upload.writerActive = false;
                upload.writingPartNumber = 0;
                // Release the part that failed to write and every queued part; in-flight reservations of
                // requests still reading a body are released by their own request.
                long dropped = data != null ? data.length : 0;
                for (byte[] pending : upload.pendingParts.values()) {
                    dropped += pending.length;
                }
                adjustBuffered(upload, -dropped);
                upload.pendingParts.clear();
                upload.getPartCondition().signalAll();
            } finally {
                upload.getPartLock().unlock();
            }
            if (e instanceof Error error) {
                throw error;
            }
            throw failure;
        }
    }

    /**
     * Waits until every part up to the highest listed part has been appended to the file.
     */
    private void awaitPartsWritten(MultipartUploadInfo upload, List<S3Service.CompletedPartInfo> parts) {
        int lastPart = 0;
        for (S3Service.CompletedPartInfo part : parts) {
            lastPart = Math.max(lastPart, part.getPartNumber());
        }

        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(COMPLETE_WAIT_TIMEOUT_MS);
        upload.getPartLock().lock();
        try {
            while (true) {
                checkWritable(upload);
                int next = upload.getNextExpectedPart();
                if (next > lastPart) {
                    return;
                }
                if (!upload.writerActive && !upload.pendingParts.containsKey(next)) {
                    // The append-only file cannot skip a part number, so gaps are rejected rather than waited on.
                    throw new IllegalArgumentException("Part " + next + " of upload " + upload.getUploadId()
                            + " was never uploaded; part numbers must be contiguous starting at 1");
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new IllegalStateException("Timed out waiting for parts of upload " + upload.getUploadId()
                            + " to be written (next part: " + next + ")");
                }
                upload.getPartCondition().awaitNanos(remaining);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Complete multipart upload interrupted", e);
        } finally {
            upload.getPartLock().unlock();
        }
    }

    /**
     * Marks the upload aborted, drops buffered parts, wakes every waiting request and waits
     * briefly for an in-progress write to finish before the stream is closed.
     */
    private void markAbortedAndAwaitWriter(MultipartUploadInfo upload) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ABORT_WAIT_TIMEOUT_MS);
        upload.getPartLock().lock();
        try {
            if (upload.state == UploadState.COMPLETING || upload.state == UploadState.COMPLETED) {
                throw new IllegalStateException("Multipart upload " + upload.getUploadId()
                        + " cannot be aborted while it is " + upload.state);
            }
            if (upload.state != UploadState.ABORTING) {
                upload.state = UploadState.ABORTING;
            }
            for (byte[] pending : upload.pendingParts.values()) {
                adjustBuffered(upload, -pending.length);
            }
            upload.pendingParts.clear();
            upload.getPartCondition().signalAll();

            while (upload.writerActive) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new IllegalStateException("Timed out aborting upload " + upload.getUploadId()
                            + " while part " + upload.writingPartNumber + " is still being written");
                }
                upload.getPartCondition().awaitNanos(remaining);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Abort multipart upload interrupted", e);
        } finally {
            upload.getPartLock().unlock();
        }
    }

    private void checkWritable(MultipartUploadInfo upload) {
        if (upload.writeFailure != null) {
            throw new IllegalStateException("Multipart upload " + upload.getUploadId() + " failed while writing a part",
                    upload.writeFailure);
        }
        if (upload.state != UploadState.ACTIVE && upload.state != UploadState.COMPLETING) {
            throw new IllegalStateException("Multipart upload " + upload.getUploadId() + " is " + upload.state);
        }
    }

    private void requireState(MultipartUploadInfo upload, UploadState required, String operation) {
        if (upload.writeFailure != null) {
            throw new IllegalStateException("Multipart upload " + upload.getUploadId() + " failed while writing a part",
                    upload.writeFailure);
        }
        if (upload.state != required) {
            throw new IllegalStateException("Cannot " + operation + " for multipart upload "
                    + upload.getUploadId() + " while it is " + upload.state);
        }
    }
    
    /**
     * Initializes the target file and writes the first sequential part.
     *
     * @param upload active multipart session info
     * @param partContent first part payload bytes
     */
    private void initializeAndWriteFirstPart(MultipartUploadInfo upload, byte[] partContent) {
        try {
            // The ETag is the only extra attribute of a multipart object; it is written on completion.
            CloudFileOperationStatus status = altaStataFS.createFile(upload.getKey(), new byte[0], List.of("eTag"));
            if (status.getOperationState().equals(OperationState.ERROR)) {
                throw new RuntimeException("AltaStata createFile operation failed: " + status.getError());
            }
            long timestamp = Long.parseLong(status.getCloudFileCreateTime());
            upload.setTimestamp(timestamp);

            OutputStream finalOutputStream = altaStataFS.getFileOutputStream(upload.getKey(), timestamp, true);
            upload.setFinalOutputStream(finalOutputStream);
            finalOutputStream.write(partContent);
        } catch (Exception e) {
            throw new RuntimeException("Error initializing and writing first part", e);
        }
    }
    
    /**
     * Writes any subsequent sequence part payload to the stream.
     *
     * @param upload active multipart session info
     * @param partContent part payload bytes
     */
    private void writeSubsequentPart(MultipartUploadInfo upload, byte[] partContent) {
        try {
            OutputStream finalOutputStream = upload.getFinalOutputStream();
            if (finalOutputStream == null) {
                throw new RuntimeException("Final output stream not initialized");
            }
            
            finalOutputStream.write(partContent);
        } catch (Exception e) {
            throw new RuntimeException("Error writing subsequent part", e);
        }
    }
    
    /**
     * Validates that all parts requested to be completed have indeed been fully uploaded with correct ETags.
     *
     * @param upload active multipart session info
     * @param parts completed parts summaries list
     */
    private void validateCompletedParts(MultipartUploadInfo upload, List<S3Service.CompletedPartInfo> parts) {
        Map<Integer, AltaStataPartInfo> storedParts = upload.getParts();
        if (parts == null || parts.isEmpty() || storedParts.isEmpty()) {
            throw new IllegalArgumentException("No parts uploaded for multipart upload: " + upload.getUploadId());
        }

        if (storedParts.size() != parts.size()) {
            throw new IllegalArgumentException("Complete request must include every uploaded part exactly once; uploaded="
                    + storedParts.size() + ", requested=" + parts.size());
        }

        for (int i = 0; i < parts.size(); i++) {
            S3Service.CompletedPartInfo completedPart = parts.get(i);
            int expectedPartNumber = i + 1;
            if (completedPart.getPartNumber() != expectedPartNumber) {
                throw new IllegalArgumentException("Part numbers must be unique and contiguous starting at 1; expected "
                        + expectedPartNumber + " but got " + completedPart.getPartNumber());
            }
            AltaStataPartInfo storedPart = storedParts.get(completedPart.getPartNumber());
            if (storedPart == null) {
                throw new IllegalArgumentException("Part not found: " + completedPart.getPartNumber());
            }
            if (!normalizeETag(storedPart.getEtag()).equals(normalizeETag(completedPart.getEtag()))) {
                throw new IllegalArgumentException("ETag mismatch for part: " + completedPart.getPartNumber());
            }
        }
    }
    
    /**
     * Calculates total aggregated size across all completed parts.
     *
     * @param upload active multipart session info
     * @param parts completed parts list
     * @return aggregate size in bytes
     */
    private long calculateTotalSize(MultipartUploadInfo upload, List<S3Service.CompletedPartInfo> parts) {
        long totalSize = 0;
        for (S3Service.CompletedPartInfo completedPart : parts) {
            AltaStataPartInfo storedPart = upload.getParts().get(completedPart.getPartNumber());
            totalSize += storedPart.getSize();
        }
        return totalSize;
    }
    
    /**
     * Finalizes and closes the active file stream.
     *
     * @param upload active multipart session info
     * @param key target file key path
     * @param totalSize total aggregated file size in bytes
     */
    private void finalizeUpload(MultipartUploadInfo upload, String key, long totalSize) {
        OutputStream finalOutputStream = upload.getFinalOutputStream();
        if (finalOutputStream != null) {
            try {
                finalOutputStream.flush();
                finalOutputStream.close();
                logger.info("Finalized multipart upload file: key={}, totalSize={}", key, totalSize);
            } catch (Exception e) {
                throw new RuntimeException("Error closing final output stream", e);
            }
        }
    }
    
    /**
     * Cleans up temporary resources and active streams during an abort operation.
     *
     * @param upload active multipart session info
     * @param key target key path
     */
    private void cleanupUpload(MultipartUploadInfo upload, String key) {
        OutputStream finalOutputStream = upload.getFinalOutputStream();
        if (finalOutputStream != null) {
            try {
                finalOutputStream.close();
            } catch (Exception e) {
                logger.warn("Error closing final output stream during abort: {}", e.getMessage());
            }
        }

        if (upload.getTimestamp() != null) {
            List<CloudFileOperationStatus> results = altaStataFS.deleteFileVersion(key, upload.getTimestamp());
            boolean failed = results == null || results.isEmpty()
                    || results.stream().anyMatch(result -> result.getOperationState() == OperationState.ERROR);
            if (failed) {
                throw new IllegalStateException("Failed to delete multipart file version during abort: " + key);
            }
            logger.info("Deleted multipart file version during abort: key={}, version={}", key, upload.getTimestamp());
        }
    }
    
    /**
     * Store calculated ETag using AltaStata's attribute system
     */
    private void storeCalculatedETag(String key, Long timestamp, String etag) {
        try {
            altaStataFS.setFileVersionAttribute(key, timestamp, "eTag", etag);
            logger.debug("Stored ETag {} for {}", etag, key);
        } catch (Exception e) {
            throw new RuntimeException("Failed to store ETag for " + key, e);
        }
    }

    private String calculateMultipartETag(MultipartUploadInfo upload, int partCount) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            for (int partNumber = 1; partNumber <= partCount; partNumber++) {
                digest.update(upload.getParts().get(partNumber).getDigest());
            }
            return toHex(digest.digest()) + "-" + partCount;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 is unavailable", e);
        }
    }

    private static byte[] md5(byte[] content) {
        try {
            return MessageDigest.getInstance("MD5").digest(content);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 is unavailable", e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(String.format("%02x", value & 0xff));
        }
        return result.toString();
    }

    private static String normalizeETag(String etag) {
        if (etag == null) {
            return "";
        }
        String normalized = etag.trim();
        while (normalized.length() >= 2 && normalized.startsWith("\"") && normalized.endsWith("\"")) {
            normalized = normalized.substring(1, normalized.length() - 1).trim();
        }
        return normalized;
    }
    
    // ==================== INNER CLASSES ====================
    
    /**
     * Information about a multipart upload
     */
    private static class MultipartUploadInfo {
        private final String bucket;
        private final String key;
        private final String uploadId;
        private final Map<Integer, AltaStataPartInfo> parts;
        private final long initiated;
        private OutputStream finalOutputStream;
        private Long timestamp;
        private volatile int nextExpectedPart = 1;
        private final ReentrantLock partLock = new ReentrantLock();
        private final Condition partCondition = partLock.newCondition();

        // Guarded by partLock.
        private final TreeMap<Integer, byte[]> pendingParts = new TreeMap<>();
        private long bufferedBytes;
        private boolean writerActive;
        private int writingPartNumber;
        private UploadState state = UploadState.ACTIVE;
        private RuntimeException writeFailure;
        // Time of the last part request or part write; idle uploads are expired.
        private volatile long lastActivity = System.currentTimeMillis();
        
        /**
          * Constructs a new MultipartUploadInfo instance.
          * @param bucket bucket name
          * @param key object key
          * @param uploadId upload identifier
          */
        public MultipartUploadInfo(String bucket, String key, String uploadId) {
            this.bucket = bucket;
            this.key = key;
            this.uploadId = uploadId;
            this.parts = new ConcurrentHashMap<>();
            this.initiated = System.currentTimeMillis();
        }
        
        /**
          * Checks if the upload matches the bucket and key.
          * @param bucket bucket name
          * @param key object key
          * @return true if matches
          */
        public boolean matches(String bucket, String key) {
            return this.bucket.equals(bucket) && this.key.equals(key);
        }
        
        /**
          * Adds a part to the upload.
          * @param partNumber part number
          * @param etag part etag
          * @param size part size
          */
        public void addPart(int partNumber, String etag, byte[] digest, long size) {
            parts.put(partNumber, new AltaStataPartInfo(partNumber, etag, digest, size));
        }
        
        // Getters and setters
        /**
          * getBucket operation.
          */
        public String getBucket() { return bucket; }
        /**
          * getKey operation.
          */
        public String getKey() { return key; }
        /**
          * getUploadId operation.
          */
        public String getUploadId() { return uploadId; }
        /**
          * getParts operation.
          */
        public Map<Integer, AltaStataPartInfo> getParts() { return parts; }
        /**
          * getInitiated operation.
          */
        public long getInitiated() { return initiated; }
        /**
          * getFinalOutputStream operation.
          */
        public OutputStream getFinalOutputStream() { return finalOutputStream; }
        public void setFinalOutputStream(OutputStream finalOutputStream) { this.finalOutputStream = finalOutputStream; }
        /**
          * getTimestamp operation.
          */
        public Long getTimestamp() { return timestamp; }
        public void setTimestamp(long timestamp) { this.timestamp = timestamp; }
        /**
          * getNextExpectedPart operation.
          */
        public int getNextExpectedPart() { return nextExpectedPart; }
        public void setNextExpectedPart(int nextExpectedPart) { this.nextExpectedPart = nextExpectedPart; }
        /**
          * getPartLock operation.
          */
        public ReentrantLock getPartLock() { return partLock; }
        /**
          * getPartCondition operation.
          */
        public Condition getPartCondition() { return partCondition; }
    }
    
    /**
     * Information about a part
     */
    private static class AltaStataPartInfo {
        private final int partNumber;
        private final String etag;
        private final byte[] digest;
        private final long size;
        private PartState state;
        
        /**
          * Constructs a new AltaStataPartInfo instance.
          * @param partNumber part number
          * @param etag part etag
          * @param size part size
          */
        public AltaStataPartInfo(int partNumber, String etag, byte[] digest, long size) {
            this.partNumber = partNumber;
            this.etag = etag;
            this.digest = Arrays.copyOf(digest, digest.length);
            this.size = size;
            this.state = PartState.PENDING;
        }
        
        /**
          * getPartNumber operation.
          */
        public int getPartNumber() { return partNumber; }
        /**
          * getEtag operation.
          */
        public String getEtag() { return etag; }
        public byte[] getDigest() { return digest; }
        /**
          * getSize operation.
          */
        public long getSize() { return size; }
        public void setState(PartState state) { this.state = state; }
    }

    private enum UploadState {
        ACTIVE,
        COMPLETING,
        ABORTING,
        COMPLETED,
        ABORTED,
        FAILED
    }

    private enum PartState {
        PENDING,
        WRITING,
        WRITTEN
    }
}
