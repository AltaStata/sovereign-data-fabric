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
import com.altastata.api.CloudFileOperationStatus;
import com.altastata.grpc.proto.AppendBufferToFileRequest;
import com.altastata.grpc.proto.AppendBufferToFileResponse;
import com.altastata.grpc.proto.AbortUploadRequest;
import com.altastata.grpc.proto.AbortUploadResponse;
import com.altastata.grpc.proto.BeginUploadRequest;
import com.altastata.grpc.proto.BeginUploadResponse;
import com.altastata.grpc.proto.CompleteUploadRequest;
import com.altastata.grpc.proto.CompleteUploadResponse;
import com.altastata.grpc.proto.CopyFileRequest;
import com.altastata.grpc.proto.CopyFileResponse;
import com.altastata.grpc.proto.CreateFileRequest;
import com.altastata.grpc.proto.CreateFileResponse;
import com.altastata.grpc.proto.DeleteByPathsRequest;
import com.altastata.grpc.proto.DeleteRequest;
import com.altastata.grpc.proto.DeleteResponse;
import com.altastata.grpc.proto.DownloadDirectoryAsZipChunk;
import com.altastata.grpc.proto.DownloadDirectoryAsZipRequest;
import com.altastata.grpc.proto.FileOpsServiceGrpc;
import com.altastata.grpc.proto.FileStatus;
import com.altastata.grpc.proto.GetBufferRequest;
import com.altastata.grpc.proto.GetBufferResponse;
import com.altastata.grpc.proto.ListVersionsRequest;
import com.altastata.grpc.proto.ReadStreamChunk;
import com.altastata.grpc.proto.ReadStreamRequest;
import com.altastata.grpc.proto.RetrieveRequest;
import com.altastata.grpc.proto.RetrieveResponse;
import com.altastata.grpc.proto.StoreRequest;
import com.altastata.grpc.proto.StoreResponse;
import com.altastata.grpc.proto.UploadChunkRequest;
import com.altastata.grpc.proto.UploadChunkResponse;
import com.altastata.grpc.proto.VersionEntry;
import com.google.protobuf.ByteString;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import jakarta.inject.Singleton;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * gRPC Service handling high-performance, asynchronous file operations for AltaStata.
 *
 * `FileOpsGrpcService` is the primary binary interface for desktop, mobile, and backend 
 * clients to interact with the file system. It supports:
 * - Chunked, streaming file uploads and downloads.
 * - Directory metadata listing and traversal.
 * - Bulk operations (delete, copy, share).
 * - "Zip-on-the-fly" folder downloads.
 *
 * Security: Uses `GrpcGatewayAuthContext` to identify users and `GrpcServiceUtil` to 
 * mitigate path traversal attacks. Backpressure is managed through GRPC stream observers.
 */
@Singleton
public class FileOpsGrpcService extends FileOpsServiceGrpc.FileOpsServiceImplBase {
    private static final Pattern VERSION_TIMESTAMP_PATTERN = Pattern.compile(".*_(\\d+)$");
    private final Map<String, Long> latestSnapshotByPath = new ConcurrentHashMap<>();
    private final UploadRegistry uploadRegistry;

    /**
     * Constructs a FileOpsGrpcService with the specified upload registry.
     *
     * @param uploadRegistry upload registry instance to track active multipart uploads
     */
    public FileOpsGrpcService(UploadRegistry uploadRegistry) {
        this.uploadRegistry = uploadRegistry;
    }

    /**
     * Creates a new cloud file with the provided payload content.
     *
     * @param request the request containing destination path and file bytes
     * @param responseObserver stream observer to send the CreateFileResponse
     */

    @Override
    public void createFile(CreateFileRequest request, StreamObserver<CreateFileResponse> responseObserver) {
        GrpcServiceUtil.validatePath(request.getFilePath());
        GrpcServiceUtil.runWithFileSystem(responseObserver, "Create file failed", fs -> {
            CloudFileOperationStatus status = fs.createFile(request.getFilePath(), request.getContent().toByteArray());
            cacheLatestSnapshot(request.getFilePath(), status.getCloudFileVersionPath());
            return CreateFileResponse.newBuilder().setStatus(GrpcProtoMappers.toFileStatus(request.getFilePath(), status)).build();
        });
    }


    /**
     * Initializes a new segmented multipart upload transaction on the gateway.
     *
     * @param request the request detailing destination cloud path
     * @param responseObserver stream observer to send the BeginUploadResponse
     */

    @Override
    public void beginUpload(BeginUploadRequest request, StreamObserver<BeginUploadResponse> responseObserver) {
        GrpcServiceUtil.validatePath(request.getCloudPath());
        GrpcServiceUtil.runWithFileSystem(responseObserver, "Begin upload failed", fs -> {
            Session session = GrpcServiceUtil.currentSession();
            UploadRegistry.BeginResult started = uploadRegistry.begin(session.token(), request.getCloudPath(), fs);
            return BeginUploadResponse.newBuilder()
                    .setUploadId(started.uploadId())
                    .setChunkSize(started.chunkSize())
                    .build();
        });
    }


    /**
     * Uploads an individual chunk byte array for an active multipart upload transaction.
     *
     * @param request the request detailing upload ID, offset, and payload
     * @param responseObserver stream observer to send the UploadChunkResponse
     */

    @Override
    public void uploadChunk(UploadChunkRequest request, StreamObserver<UploadChunkResponse> responseObserver) {
        GrpcServiceUtil.runWithSession(responseObserver, "Upload chunk failed", session -> {
            long bytesReceived = uploadRegistry.uploadChunk(
                    session.token(),
                    request.getUploadId(),
                    request.getOffset(),
                    request.getData().toByteArray());
            return UploadChunkResponse.newBuilder()
                    .setBytesReceived(bytesReceived)
                    .build();
        });
    }


    /**
     * Finalizes and merges all uploaded chunks to complete the multipart upload transaction.
     *
     * @param request the request containing upload ID to finalize
     * @param responseObserver stream observer to send the CompleteUploadResponse
     */

    @Override
    public void completeUpload(CompleteUploadRequest request, StreamObserver<CompleteUploadResponse> responseObserver) {
        GrpcServiceUtil.runWithSession(responseObserver, "Complete upload failed", session -> {
            UploadRegistry.CompleteResult completed = uploadRegistry.complete(session.token(), request.getUploadId());
            cacheLatestSnapshot(completed.cloudPath(), completed.status().getCloudFileVersionPath());
            return CompleteUploadResponse.newBuilder()
                    .setStatus(GrpcProtoMappers.toFileStatus(completed.cloudPath(), completed.status()))
                    .build();
        });
    }


    /**
     * Aborts an active multipart upload transaction, deleting any uploaded chunk segments.
     *
     * @param request request containing target upload ID
     * @param responseObserver stream observer to send the AbortUploadResponse
     */

    @Override
    public void abortUpload(AbortUploadRequest request, StreamObserver<AbortUploadResponse> responseObserver) {
        GrpcServiceUtil.runWithSession(responseObserver, "Abort upload failed", session -> {
            boolean aborted = uploadRegistry.abort(session.token(), request.getUploadId());
            return AbortUploadResponse.newBuilder().setAborted(aborted).build();
        });
    }


    /**
     * Reads a specific block/buffer of bytes from a cloud file version.
     *
     * @param request request containing file path, snapshot, offset, and size parameters
     * @param responseObserver stream observer to send the GetBufferResponse
     */

    @Override
    public void getBuffer(GetBufferRequest request, StreamObserver<GetBufferResponse> responseObserver) {
        GrpcServiceUtil.validatePath(request.getFilePath());
        GrpcServiceUtil.runWithFileSystem(responseObserver, "Get buffer failed", fs -> {
            Long snapshot = request.getSnapshotTime() <= 0 ? null : request.getSnapshotTime();
            byte[] data = fs.getBuffer(
                    request.getFilePath(),
                    snapshot,
                    request.getStartPosition(),
                    request.getParallelChunks() <= 0 ? 6 : request.getParallelChunks(),
                    request.getSize(),
                    request.getTrustCachedSize());
            return GetBufferResponse.newBuilder().setData(ByteString.copyFrom(data)).build();
        });
    }


    /**
     * Deletes a cloud file prefix, supporting recursive directory deletions.
     *
     * @param request request detailing prefix path and options
     * @param responseObserver stream observer to send the DeleteResponse
     */

    @Override
    public void delete(DeleteRequest request, StreamObserver<DeleteResponse> responseObserver) {
        GrpcServiceUtil.validatePath(request.getCloudPathPrefix());
        GrpcServiceUtil.runWithFileSystem(responseObserver, "Delete failed", fs -> {
            List<CloudFileOperationStatus> statuses = fs.delete(
                    request.getCloudPathPrefix(),
                    request.getIncludingSubdirectories(),
                    request.getTimeIntervalStart().isEmpty() ? null : request.getTimeIntervalStart(),
                    request.getTimeIntervalEnd().isEmpty() ? null : request.getTimeIntervalEnd());
            List<FileStatus> out = new ArrayList<>();
            for (CloudFileOperationStatus status : statuses) {
                out.add(GrpcProtoMappers.toFileStatus(request.getCloudPathPrefix(), status));
            }
            return DeleteResponse.newBuilder().addAllStatuses(out).build();
        });
    }


    /**
     * Deletes an explicit list of cloud file paths.
     *
     * @param request request with file paths and optional time filters
     * @param responseObserver stream observer to send the DeleteResponse
     */

    @Override
    public void deleteByPaths(DeleteByPathsRequest request, StreamObserver<DeleteResponse> responseObserver) {
        request.getFilePathsList().forEach(GrpcServiceUtil::validatePath);

        if (request.getFilePathsCount() == 0) {
            responseObserver.onError(Status.INVALID_ARGUMENT
                    .withDescription("file_paths cannot be empty")
                    .asRuntimeException());
            return;
        }

        GrpcServiceUtil.runWithFileSystem(responseObserver, "Delete by paths failed", fs -> {
            String timeStart = request.getTimeIntervalStart().isEmpty() ? null : request.getTimeIntervalStart();
            String timeEnd = request.getTimeIntervalEnd().isEmpty() ? null : request.getTimeIntervalEnd();
            List<CloudFileOperationStatus> statuses = fs.deletePaths(
                    request.getFilePathsList().toArray(new String[0]),
                    timeStart,
                    timeEnd);
            List<FileStatus> out = new ArrayList<>();
            for (int i = 0; i < statuses.size(); i++) {
                String path = i < request.getFilePathsCount()
                        ? request.getFilePaths(i)
                        : request.getFilePaths(request.getFilePathsCount() - 1);
                out.add(GrpcProtoMappers.toFileStatus(path, statuses.get(i)));
            }
            return DeleteResponse.newBuilder().addAllStatuses(out).build();
        });
    }


    /**
     * Lists version historical entries for a specified cloud file path.
     *
     * @param request request containing target prefix and filters
     * @param responseObserver stream observer to send the list of VersionEntry
     */
    @Override
    public void listVersions(ListVersionsRequest request, StreamObserver<VersionEntry> responseObserver) {
        GrpcServiceUtil.validatePath(request.getCloudPathPrefix());
        AltaStataFileSystem fs;
        try {
            fs = GrpcServiceUtil.currentFileSystem();
        } catch (Exception e) {
            responseObserver.onError(e);
            return;
        }

        try {
            Integer maxFiles = request.getMaxFiles() > 0 ? request.getMaxFiles() : null;
            Iterator<String[]> iterator = fs.listCloudFilesVersions(
                    request.getCloudPathPrefix(),
                    request.getIncludingSubdirectories(),
                    request.getTimeIntervalStart().isEmpty() ? null : request.getTimeIntervalStart(),
                    request.getTimeIntervalEnd().isEmpty() ? null : request.getTimeIntervalEnd(),
                    maxFiles);
            while (iterator.hasNext()) {
                String[] versions = iterator.next();
                responseObserver.onNext(VersionEntry.newBuilder().addAllVersions(java.util.Arrays.asList(versions)).build());
            }
            responseObserver.onCompleted();
        } catch (Exception e) {
            responseObserver.onError(Status.INTERNAL
                    .withDescription("List versions failed: " + e.getMessage())
                    .asRuntimeException());
        }
    }

    /**
     * Appends a buffer of bytes directly onto an existing cloud file version.
     *
     * @param request request containing target file path, snapshot, and bytes to append
     * @param responseObserver stream observer to send the AppendBufferToFileResponse
     */

    @Override
    public void appendBufferToFile(AppendBufferToFileRequest request, StreamObserver<AppendBufferToFileResponse> responseObserver) {
        GrpcServiceUtil.validatePath(request.getFilePath());
        GrpcServiceUtil.runWithFileSystem(responseObserver, "Append buffer failed", fs -> {
            Long snapshot;
            if (request.getSnapshotTime() <= 0) {
                snapshot = latestSnapshotByPath.get(request.getFilePath());
                if (snapshot == null) {
                    snapshot = resolveLatestSnapshotTime(fs, request.getFilePath());
                }
            } else {
                snapshot = request.getSnapshotTime();
            }
            if (snapshot == null) {
                throw Status.NOT_FOUND
                        .withDescription("Append target file has no existing versions: " + request.getFilePath())
                        .asRuntimeException();
            }
            fs.appendBufferToFile(request.getFilePath(), snapshot, request.getContent().toByteArray());
            latestSnapshotByPath.put(request.getFilePath(), snapshot);
            return AppendBufferToFileResponse.newBuilder().setSuccess(true).build();
        });
    }


    /**
     * Extracts and caches the timestamp suffix from a newly created file version path.
     *
     * @param logicalPath logical cloud file path
     * @param versionPath concrete physical version path
     */
    private void cacheLatestSnapshot(String logicalPath, String versionPath) {
        if (logicalPath == null || logicalPath.isBlank()) return;
        if (versionPath == null || versionPath.isBlank()) return;
        Matcher matcher = VERSION_TIMESTAMP_PATTERN.matcher(versionPath);
        if (!matcher.matches()) return;
        long ts = Long.parseLong(matcher.group(1));
        latestSnapshotByPath.put(logicalPath, ts);
    }

    /**
     * Resolves the latest snapshot creation timestamp suffix for the specified file.
     *
     * @param fs filesystem instance
     * @param filePath cloud path to list versions for
     * @return resolved timestamp Long, or null if none
     */
    private Long resolveLatestSnapshotTime(AltaStataFileSystem fs, String filePath) {
        Iterator<String[]> iterator = fs.listCloudFilesVersions(filePath, false, null, null);
        Long latest = null;
        while (iterator != null && iterator.hasNext()) {
            String[] versions = iterator.next();
            if (versions == null) continue;
            for (String versionPath : versions) {
                if (versionPath == null || versionPath.isBlank()) continue;
                Matcher matcher = VERSION_TIMESTAMP_PATTERN.matcher(versionPath);
                if (!matcher.matches()) continue;
                long ts = Long.parseLong(matcher.group(1));
                if (latest == null || ts > latest) latest = ts;
            }
        }
        return latest;
    }

    /**
     * Uploads local files or folders directly into a target cloud directory prefix.
     *
     * @param request request containing local paths and target cloud destination
     * @param responseObserver stream observer to send the StoreResponse
     */

    @Override
    public void store(StoreRequest request, StreamObserver<StoreResponse> responseObserver) {
        GrpcServiceUtil.validatePath(request.getCloudPathPrefix());
        request.getLocalFilesOrDirectoriesList().forEach(GrpcServiceUtil::validatePath);
        GrpcServiceUtil.runWithFileSystem(responseObserver, "Store failed", fs -> {
            List<CloudFileOperationStatus> statuses = fs.store(
                    request.getLocalFilesOrDirectoriesList(),
                    request.getLocalFsPrefix(),
                    request.getCloudPathPrefix(),
                    request.getWaitUntilDone());
            List<FileStatus> out = new ArrayList<>();
            for (CloudFileOperationStatus status : statuses) {
                out.add(GrpcProtoMappers.toFileStatus(request.getCloudPathPrefix(), status));
            }
            return StoreResponse.newBuilder().addAllStatuses(out).build();
        });
    }


    /**
     * Downloads/retrieves a cloud prefix recursively into a local target directory.
     *
     * @param request request containing output directory, cloud prefix, snapshot, and flags
     * @param responseObserver stream observer to send the RetrieveResponse
     */

    @Override
    public void retrieve(RetrieveRequest request, StreamObserver<RetrieveResponse> responseObserver) {
        GrpcServiceUtil.validatePath(request.getCloudPathPrefix());
        GrpcServiceUtil.validatePath(request.getOutputDir());
        GrpcServiceUtil.runWithFileSystem(responseObserver, "Retrieve failed", fs -> {
            Long snapshot = request.getSnapshotTime() <= 0 ? null : request.getSnapshotTime();
            List<CloudFileOperationStatus> statuses = fs.retrieve(
                    request.getOutputDir(),
                    request.getCloudPathPrefix(),
                    request.getIncludingSubdirectories(),
                    snapshot,
                    request.getIsStreaming(),
                    request.getWaitUntilDone());
            List<FileStatus> out = new ArrayList<>();
            for (CloudFileOperationStatus status : statuses) {
                out.add(GrpcProtoMappers.toFileStatus(request.getCloudPathPrefix(), status));
            }
            return RetrieveResponse.newBuilder().addAllStatuses(out).build();
        });
    }


    /**
     * Copies a secure cloud file from a source location to a destination.
     *
     * @param request request specifying source and destination paths
     * @param responseObserver stream observer to send the CopyFileResponse
     */

    @Override
    public void copyFile(CopyFileRequest request, StreamObserver<CopyFileResponse> responseObserver) {
        GrpcServiceUtil.validatePath(request.getFromCloudFilePath());
        GrpcServiceUtil.validatePath(request.getToCloudFilePath());
        GrpcServiceUtil.runWithFileSystem(responseObserver, "Copy file failed", fs -> {
            CloudFileOperationStatus status = fs.copyFile(
                    request.getFromCloudFilePath(),
                    request.getToCloudFilePath());
            return CopyFileResponse.newBuilder()
                    .setStatus(GrpcProtoMappers.toFileStatus(request.getToCloudFilePath(), status))
                    .build();
        });
    }


    /**
     * Reads a cloud file securely as a chunked data stream, returning parts through the observer.
     *
     * @param request request defining the file path and streaming settings
     * @param responseObserver stream observer to send the ReadStreamChunk objects
     */
    @Override
    public void readStream(ReadStreamRequest request, StreamObserver<ReadStreamChunk> responseObserver) {
        GrpcServiceUtil.validatePath(request.getFilePath());
        final AltaStataFileSystem fs;
        try {
            fs = GrpcServiceUtil.currentFileSystem();
        } catch (Exception e) {
            responseObserver.onError(e);
            return;
        }
        final int chunkSize = request.getChunkSize() > 0 ? request.getChunkSize() : 8 * 1024 * 1024;
        final String filePath = request.getFilePath();
        final Long snapshotTime = request.getSnapshotTime() <= 0 ? null : request.getSnapshotTime();
        final long startPosition = request.getStartPosition();
        final int parallelChunks = request.getParallelChunks() <= 0 ? 6 : request.getParallelChunks();
        final boolean trustCachedSize = request.getTrustCachedSize();

        // Blocking cloud decrypt/read must not run on the Armeria worker: the HTTP/gRPC
        // response would not flush until the first in.read() returns, stalling the
        // browser at 0 bytes and risking HTTP/2 backpressure deadlocks.
        Thread worker = new Thread(() -> {
            try (InputStream in = fs.getFileInputStream(
                    filePath,
                    snapshotTime,
                    startPosition,
                    parallelChunks,
                    trustCachedSize)) {
                byte[] buf = new byte[chunkSize];
                int n;
                while ((n = in.read(buf)) != -1) {
                    responseObserver.onNext(ReadStreamChunk.newBuilder()
                            .setData(ByteString.copyFrom(buf, 0, n))
                            .build());
                }
                responseObserver.onCompleted();
            } catch (Exception e) {
                responseObserver.onError(Status.INTERNAL
                        .withDescription("Read stream failed: " + e.getMessage())
                        .asRuntimeException());
            }
        }, "readStream-worker");
        worker.setDaemon(true);
        worker.start();
    }

    @Override
    public void downloadDirectoryAsZip(DownloadDirectoryAsZipRequest request,
                                       StreamObserver<DownloadDirectoryAsZipChunk> responseObserver) {
        GrpcServiceUtil.validatePath(request.getCloudPathPrefix());
        final AltaStataFileSystem fs;
        try {
            fs = GrpcServiceUtil.currentFileSystem();
        } catch (Exception e) {
            responseObserver.onError(e);
            return;
        }
        ZipDirectoryStreamer.streamDirectoryAsZip(fs, request.getCloudPathPrefix(), responseObserver);
    }

}
