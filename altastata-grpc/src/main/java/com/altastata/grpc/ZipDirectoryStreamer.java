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

package com.altastata.grpc;

import com.altastata.api.AltaStataFileSystem;
import com.altastata.grpc.proto.DownloadDirectoryAsZipChunk;
import com.altastata.utils.Constants;
import com.google.protobuf.ByteString;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Package-private zip-on-the-fly streaming helpers used by {@link FileOpsGrpcService}.
 */
final class ZipDirectoryStreamer {
    private ZipDirectoryStreamer() {}

    /**
     * Cloud→pipe pump threads. At most two pumps run (current + read-ahead); extra
     * threads absorb small-file churn and metadata setup without blocking.
     */
    static final int ZIP_DOWNLOAD_PARALLEL_READS = 16;
    /**
     * Chunks fetched per AltaStata read batch inside each file ({@code readChunksTogether}).
     * Global download concurrency is capped at 100 in OpsExecutors; two read-ahead pumps
     * × 32 chunks ≈ 64 in-flight — still under that ceiling. Each batch may allocate up to
     * {@code parallelChunks × PLAIN_CHUNK_MAX_SIZE} (~256 MiB at 32); keep below ~48 on
     * memory-constrained JVMs.
     */
    static final int ZIP_READ_PARALLEL_CHUNKS = 32;
    /** Batch small ZipOutputStream writes before gRPC onNext (ZIP local headers stay tiny). */
    static final int ZIP_GRPC_AGGREGATE_SIZE = 256 * 1024;
    /** First read when {@link InputStream#available()} is 0 (blocking stream). */
    static final int ZIP_STREAM_COPY_BUFFER_DEFAULT = 8192;
    /** Backpressure between cloud pump and ZIP writer (2× max single read). */
    static final int ZIP_DOWNLOAD_PIPE_SIZE = Constants.PLAIN_CHUNK_MAX_SIZE() * 2;


    /**
     * Streams a cloud directory as a ZIP to {@code responseObserver} on a daemon worker thread.
     */
    static void streamDirectoryAsZip(AltaStataFileSystem fs,
                                     String rawCloudPrefix,
                                     StreamObserver<DownloadDirectoryAsZipChunk> responseObserver) {
        String cloudPrefix = rawCloudPrefix == null ? "" : rawCloudPrefix.trim();
        while (cloudPrefix.startsWith("/")) {
            cloudPrefix = cloudPrefix.substring(1);
        }
        while (cloudPrefix.endsWith("/")) {
            cloudPrefix = cloudPrefix.substring(0, cloudPrefix.length() - 1);
        }
        final String basePrefix = cloudPrefix;
        final String prefixWithSlash = basePrefix.isEmpty() ? "" : basePrefix + "/";

        Thread worker = new Thread(() -> {
            StreamingZipChunkOutputStream chunkingOut =
                    new StreamingZipChunkOutputStream(responseObserver);
            int filesWritten = 0;
            try {
                Iterator<String[]> iterator = fs.listCloudFilesVersions(basePrefix, true, null, null);
                List<ZipFileWorkItem> workItems = collectZipWorkItems(iterator, basePrefix, prefixWithSlash);
                if (workItems.isEmpty()) {
                    responseObserver.onError(Status.NOT_FOUND
                            .withDescription("No files found in directory")
                            .asRuntimeException());
                    return;
                }

                int parallelism = Math.min(ZIP_DOWNLOAD_PARALLEL_READS, workItems.size());
                ExecutorService readPool = Executors.newFixedThreadPool(parallelism, r -> {
                    Thread t = new Thread(r, "downloadDirectoryAsZip-read");
                    t.setDaemon(true);
                    return t;
                });
                ZipFilePipePump currentPump = null;
                ZipFilePipePump nextPump = null;
                try {
                    try (ZipOutputStream zos = new ZipOutputStream(chunkingOut)) {
                        // Small text files: skip deflate CPU; bytes still stream out immediately.
                        zos.setLevel(Deflater.NO_COMPRESSION);
                        for (int i = 0; i < workItems.size(); i++) {

                            if (currentPump == null) {
                                currentPump = startZipFilePipePump(fs, readPool, workItems.get(i).versionedPath);
                            }
                            if (i + 1 < workItems.size()) {
                                nextPump = startZipFilePipePump(fs, readPool, workItems.get(i + 1).versionedPath);
                            }
                            ZipFileWorkItem item = workItems.get(i);
                            try (InputStream in = currentPump.input) {
                                zos.putNextEntry(new ZipEntry(item.relativePath));
                                transferStream(in, zos);
                                zos.closeEntry();
                                zos.flush();
                            }
                            currentPump.awaitDone();
                            currentPump = nextPump;
                            nextPump = null;
                            filesWritten++;
                        }
                        zos.finish();
                    }
                    chunkingOut.flush();
                } finally {
                    if (currentPump != null) {
                        currentPump.abort();
                    }
                    if (nextPump != null) {
                        nextPump.abort();
                    }
                    readPool.shutdownNow();
                }
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                responseObserver.onError(Status.INTERNAL
                        .withDescription("Download directory ZIP failed: " + cause.getMessage())
                        .asRuntimeException());
                return;
            } catch (Exception e) {
                responseObserver.onError(Status.INTERNAL
                        .withDescription("Download directory ZIP failed: " + e.getMessage())
                        .asRuntimeException());
                return;
            }

            if (filesWritten == 0) {
                responseObserver.onError(Status.NOT_FOUND
                        .withDescription("No files found in directory")
                        .asRuntimeException());
                return;
            }

            responseObserver.onCompleted();
        }, "downloadDirectoryAsZip-worker");
        worker.setDaemon(true);
        worker.start();
    }

    static final class ZipFileWorkItem {
        final String relativePath;
        final String versionedPath;

        ZipFileWorkItem(String relativePath, String versionedPath) {
            this.relativePath = relativePath;
            this.versionedPath = versionedPath;
        }
    }

    static List<ZipFileWorkItem> collectZipWorkItems(Iterator<String[]> iterator,
                                                     String basePrefix,
                                                     String prefixWithSlash) {
        List<ZipFileWorkItem> workItems = new ArrayList<>();
        if (iterator == null) {
            return workItems;
        }
        while (iterator.hasNext()) {
            String[] versions = iterator.next();
            String versionedPath = pickLatestVersionedPath(versions);
            if (versionedPath == null) continue;

            int sepIdx = versionedPath.indexOf('\u2739');
            if (sepIdx < 0) continue;
            String cloudPathBase = versionedPath.substring(0, sepIdx);
            if (!prefixWithSlash.isEmpty() && !cloudPathBase.startsWith(prefixWithSlash)) continue;
            if (cloudPathBase.equals(basePrefix)) continue;

            String relativeRaw = prefixWithSlash.isEmpty()
                    ? cloudPathBase
                    : cloudPathBase.substring(prefixWithSlash.length());
            String relativePath = sanitizeZipRelativePath(relativeRaw);
            if (relativePath == null) continue;

            workItems.add(new ZipFileWorkItem(relativePath, versionedPath));
        }
        return workItems;
    }

    /**
     * Pump cloud file bytes into a bounded pipe on a worker thread so the ZIP writer
     * can consume chunk-by-chunk while the next chunks are still downloading.
     */
    static ZipFilePipePump startZipFilePipePump(AltaStataFileSystem fs,
                                                ExecutorService readPool,
                                                String versionedPath) throws IOException {
        PipedInputStream pin = new PipedInputStream(ZIP_DOWNLOAD_PIPE_SIZE);
        PipedOutputStream pout = new PipedOutputStream(pin);
        Future<Void> pumpFuture = readPool.submit(() -> {
            try (InputStream cloud = fs.getFileInputStream(
                    versionedPath, null, 0L, ZIP_READ_PARALLEL_CHUNKS, true);
                 OutputStream out = pout) {
                transferStream(cloud, out);
            } catch (Exception e) {
                try {
                    pin.close();
                } catch (IOException ignored) {
                    // best-effort
                }
                if (e instanceof RuntimeException re) {
                    throw re;
                }
                throw new RuntimeException(e);
            }
            return null;
        });
        return new ZipFilePipePump(pin, pumpFuture);
    }

    /**
     * Size a copy buffer from what the stream reports as ready: small files get small
     * arrays, large reads cap at {@link Constants#PLAIN_CHUNK_MAX_SIZE()}.
     */
    static int chooseStreamCopyBufferSize(InputStream in) throws IOException {
        int max = Constants.PLAIN_CHUNK_MAX_SIZE();
        int avail = in.available();
        if (avail <= 0) {
            return Math.min(ZIP_STREAM_COPY_BUFFER_DEFAULT, max);
        }
        return Math.min(avail, max);
    }

    /**
     * Copies all bytes from an InputStream to an OutputStream using an automatically sized transfer buffer.
     *
     * @param in source stream
     * @param out destination stream
     * @throws IOException if read or write operations fail
     */
    static void transferStream(InputStream in, OutputStream out) throws IOException {
        int max = Constants.PLAIN_CHUNK_MAX_SIZE();
        byte[] buf = new byte[chooseStreamCopyBufferSize(in)];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
            if (n == buf.length && buf.length < max) {
                int nextSize = chooseStreamCopyBufferSize(in);
                if (nextSize > buf.length) {
                    buf = new byte[nextSize];
                }
            }
        }
    }

    static final class ZipFilePipePump {
        final PipedInputStream input;
        private final Future<Void> pumpFuture;

        ZipFilePipePump(PipedInputStream input, Future<Void> pumpFuture) {
            this.input = input;
            this.pumpFuture = pumpFuture;
        }

        /**
         * Waits for the pump operation to complete.
         *
         * @throws ExecutionException If the operation fails
         * @throws InterruptedException If the thread is interrupted
         */
        void awaitDone() throws ExecutionException, InterruptedException {
            pumpFuture.get();
        }

        /**
         * Aborts the pump operation and closes the input stream.
         */
        void abort() {
            pumpFuture.cancel(true);
            try {
                input.close();
            } catch (IOException ignored) {
                // best-effort
            }
        }
    }

    /**
     * Sanitizes a relative path inside a ZIP archive to prevent path traversals and normalize separators.
     *
     * @param relative raw entry relative path
     * @return sanitized relative path, or null if invalid
     */
    static String sanitizeZipRelativePath(String relative) {
        if (relative == null) return null;
        String stripped = relative.trim();
        while (stripped.startsWith("/")) {
            stripped = stripped.substring(1);
        }
        if (stripped.isEmpty()) return null;
        String[] parts = stripped.split("/");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) return null;
            if (sb.length() > 0) sb.append('/');
            sb.append(part);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /**
     * Resolves the latest versioned path from an array of versioned cloud paths based on sequence token comparison.
     *
     * @param versions array of versioned paths
     * @return the resolved latest version path
     */
    static String pickLatestVersionedPath(String[] versions) {
        if (versions == null) return null;
        String bestPath = null;
        String bestToken = null;
        for (String versionedPath : versions) {
            if (versionedPath == null || versionedPath.isEmpty()) continue;
            int sepIdx = versionedPath.indexOf('\u2739');
            if (sepIdx < 0) continue;
            String versionToken = versionedPath.substring(sepIdx + 1);
            if (versionToken.isEmpty()) continue;
            if (bestToken == null || versionToken.compareTo(bestToken) > 0) {
                bestToken = versionToken;
                bestPath = versionedPath;
            }
        }
        return bestPath;
    }

    /**
     * Stream ZIP bytes to gRPC. Aggregates sub-chunk writes to cut protobuf overhead;
     * {@link #flush()} after each ZIP entry keeps first-byte latency acceptable.
     */
    static final class StreamingZipChunkOutputStream extends OutputStream {
        private final StreamObserver<DownloadDirectoryAsZipChunk> observer;
        private final byte[] aggregate = new byte[ZIP_GRPC_AGGREGATE_SIZE];
        private int aggregateLen = 0;

        StreamingZipChunkOutputStream(StreamObserver<DownloadDirectoryAsZipChunk> observer) {
            this.observer = observer;
        }

        /**
         * Writes a single byte to the output stream.
         *
         * @param b The byte to write
         * @throws IOException If an I/O error occurs
         */
        @Override
        public void write(int b) throws IOException {
            if (aggregateLen >= aggregate.length) {
                flushAggregate();
            }
            aggregate[aggregateLen++] = (byte) b;
        }

        /**
         * Writes a portion of an array of bytes to the output stream.
         *
         * @param data The data to write
         * @param off The start offset in the data
         * @param len The number of bytes to write
         * @throws IOException If an I/O error occurs
         */
        @Override
        public void write(byte[] data, int off, int len) throws IOException {
            if (len <= 0) return;
            while (len > 0) {
                if (aggregateLen >= aggregate.length) {
                    flushAggregate();
                }
                int n = Math.min(len, aggregate.length - aggregateLen);
                System.arraycopy(data, off, aggregate, aggregateLen, n);
                aggregateLen += n;
                off += n;
                len -= n;
            }
        }

        /**
         * Flushes the output stream, forcing any buffered bytes to be written out.
         *
         * @throws IOException If an I/O error occurs
         */
        @Override
        public void flush() throws IOException {
            flushAggregate();
        }

        /**
         * Flushes the aggregate buffer to the observer.
         */
        private void flushAggregate() {
            if (aggregateLen <= 0) return;
            observer.onNext(DownloadDirectoryAsZipChunk.newBuilder()
                    .setData(ByteString.copyFrom(aggregate, 0, aggregateLen))
                    .build());
            aggregateLen = 0;
        }
    }
}
