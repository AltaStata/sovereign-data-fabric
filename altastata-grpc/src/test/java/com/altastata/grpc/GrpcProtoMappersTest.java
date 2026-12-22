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
import com.altastata.grpc.proto.FileStatus;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GrpcProtoMappersTest {

    @Test
    void toFileStatusUsesVersionPathWhenPresent() {
        CloudFileOperationStatus status = mock(CloudFileOperationStatus.class);
        when(status.getCloudFileVersionPath()).thenReturn("/v/path");
        when(status.getOperationState()).thenReturn(AltaStataFileSystem.OperationState.DONE);
        when(status.getError()).thenReturn(null);

        FileStatus mapped = GrpcProtoMappers.toFileStatus("/fallback", status);
        assertEquals("/v/path", mapped.getFilePath());
        assertEquals("DONE", mapped.getOperationState());
        assertEquals("", mapped.getError());
    }

    @Test
    void toFileStatusFallsBackToFilePathAndStringifiesError() {
        CloudFileOperationStatus status = mock(CloudFileOperationStatus.class);
        when(status.getCloudFileVersionPath()).thenReturn("");
        when(status.getOperationState()).thenReturn(AltaStataFileSystem.OperationState.ERROR);
        when(status.getError()).thenReturn("boom");

        FileStatus mapped = GrpcProtoMappers.toFileStatus("/fallback", status);
        assertEquals("/fallback", mapped.getFilePath());
        assertEquals("ERROR", mapped.getOperationState());
        assertEquals("boom", mapped.getError());
    }
}
