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

import com.altastata.api.AltaStataFileSystem;
import com.altastata.api.AltaStataFileSystem.OperationState;
import com.altastata.api.CloudFileOperationStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * S3 DeleteObject is single-key. Prefix wipe via {@code AltaStataFS.delete(key, true)} breaks
 * Iceberg/S3A: after PUT of {@code …/uuid.metadata.json}, S3A deletes the fake marker
 * {@code …/metadata/} and must not remove the just-written child.
 */
class AltaStataS3ServiceDeleteObjectTest {

    private static final String BUCKET = "altastata-bucket";
    private static final String KEY = "iceberg/demo/events/metadata/uuid.metadata.json";
    private static final String MARKER = "iceberg/demo/events/metadata/";
    private static final long T1 = 1_700_000_000_001L;
    private static final long T2 = 1_700_000_000_002L;

    private AltaStataFileSystem fs;
    private AltaStataS3Service service;

    @BeforeEach
    void setUp() {
        fs = mock(AltaStataFileSystem.class);
        service = new AltaStataS3Service(fs);
    }

    private static String version(String key, long createTime) {
        return key + AltaStataFileSystem.FILE_MARK_SIGN + "bob123_" + createTime;
    }

    private static List<CloudFileOperationStatus> okDelete(String key) {
        return List.of(new CloudFileOperationStatus(key, OperationState.DONE));
    }

    @Test
    void directoryMarkerDeleteDoesNotTouchFilesystem() {
        assertTrue(service.deleteObject(BUCKET, MARKER));

        verify(fs, never()).delete(anyString(), anyBoolean(), any(), any());
        verify(fs, never()).deleteFileVersion(anyString(), anyLong());
        verify(fs, never()).listCloudFilesVersions(anyString(), anyBoolean(), any(), any());
    }

    @Test
    void fileDeleteRemovesOnlyExactKeyVersionsNotPrefixSiblings() {
        String exactOld = version(KEY, T1);
        String exactNew = version(KEY, T2);
        String siblingGz = version(KEY + ".gz", T2 + 1);

        when(fs.listCloudFilesVersions(eq(KEY), eq(true), any(), any())).thenReturn(
                Arrays.asList(
                        new String[] {exactOld, exactNew},
                        new String[] {siblingGz}).iterator());
        when(fs.deleteFileVersion(eq(KEY), eq(T1))).thenReturn(okDelete(KEY));
        when(fs.deleteFileVersion(eq(KEY), eq(T2))).thenReturn(okDelete(KEY));

        assertTrue(service.deleteObject(BUCKET, KEY));

        verify(fs).deleteFileVersion(KEY, T1);
        verify(fs).deleteFileVersion(KEY, T2);
        verify(fs, never()).deleteFileVersion(eq(KEY + ".gz"), anyLong());
        verify(fs, never()).delete(anyString(), anyBoolean(), any(), any());
    }

    @Test
    void absentKeyIsIdempotentSuccess() {
        when(fs.listCloudFilesVersions(eq(KEY), eq(true), any(), any()))
                .thenReturn(Collections.emptyIterator());

        assertTrue(service.deleteObject(BUCKET, KEY));

        verify(fs, never()).deleteFileVersion(anyString(), anyLong());
        verify(fs, never()).delete(anyString(), anyBoolean(), any(), any());
    }
}
