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

import com.altastata.api.CloudFileOperationStatus;
import com.altastata.grpc.proto.FileStatus;

/**
 * Shared protobuf mappers for gRPC gateway services.
 */
public final class GrpcProtoMappers {
    private GrpcProtoMappers() {}

    /**
     * Converts a raw {@link CloudFileOperationStatus} into a protobuf {@link FileStatus}.
     *
     * @param filePath fallback logical path when the status has no version path
     * @param status underlying operation status
     * @return constructed protobuf FileStatus
     */
    public static FileStatus toFileStatus(String filePath, CloudFileOperationStatus status) {
        String resolvedPath = status.getCloudFileVersionPath() == null || status.getCloudFileVersionPath().isEmpty()
                ? filePath : status.getCloudFileVersionPath();
        String error = status.getError() == null ? "" : String.valueOf(status.getError());
        return FileStatus.newBuilder()
                .setFilePath(resolvedPath)
                .setOperationState(String.valueOf(status.getOperationState()))
                .setError(error)
                .build();
    }
}
