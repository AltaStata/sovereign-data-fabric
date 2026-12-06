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
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * After a PUT the user metadata and the ETag are written as two attributes, in parallel.
 * The create declares which extras will be stored.
 */
@Timeout(30)
class AltaStataS3ServicePutAttributesTest {

    private static final String BUCKET = "altastata-bucket";
    private static final String KEY = "data/file.txt";
    private static final byte[] CONTENT = "hello".getBytes(StandardCharsets.UTF_8);
    private static final String CONTENT_MD5 = "5d41402abc4b2a76b9719d911017c592";

    private AltaStataFileSystem fs;
    private AltaStataS3Service service;

    @BeforeEach
    void setUp() {
        fs = mock(AltaStataFileSystem.class);
        service = new AltaStataS3Service(fs);
        when(fs.createFile(eq(KEY), any(byte[].class), anyList())).thenReturn(new CloudFileOperationStatus(
                KEY + AltaStataFileSystem.FILE_MARK_SIGN + "tag_123", OperationState.UPLOADED));
        when(fs.getFileOutputStream(eq(KEY), anyLong(), eq(true))).thenReturn(new ByteArrayOutputStream());
    }

    @Test
    void metadataAndETagAreWrittenAtTheSameTime() {
        CountDownLatch bothStarted = new CountDownLatch(2);
        AtomicBoolean overlapped = new AtomicBoolean(true);
        doAnswer(call -> {
            bothStarted.countDown();
            if (!bothStarted.await(5, TimeUnit.SECONDS)) {
                overlapped.set(false);
            }
            return null;
        }).when(fs).setFileAttribute(eq(KEY), isNull(), anyString(), anyString());

        assertTrue(service.putObjectStream(BUCKET, KEY, new ByteArrayInputStream(CONTENT), CONTENT.length,
                Map.of("owner", "spark")));

        assertTrue(overlapped.get(), "s3metadata and eTag writes must overlap");
        verify(fs).setFileAttribute(KEY, null, "s3metadata", "{\"owner\":\"spark\"}");
        verify(fs).setFileAttribute(KEY, null, "eTag", CONTENT_MD5);
        verify(fs).createFile(eq(KEY), eq(new byte[0]), eq(List.of("eTag", "s3metadata")));
    }

    @Test
    void withoutUserMetadataOnlyTheETagIsDeclaredAndWritten() {
        assertTrue(service.putObjectStream(BUCKET, KEY, new ByteArrayInputStream(CONTENT), CONTENT.length,
                Collections.emptyMap()));

        verify(fs).createFile(eq(KEY), eq(new byte[0]), eq(List.of("eTag")));
        verify(fs).setFileAttribute(KEY, null, "eTag", CONTENT_MD5);
        verify(fs, never()).setFileAttribute(eq(KEY), isNull(), eq("s3metadata"), anyString());
    }

    @Test
    void aFailedMetadataWriteDoesNotFailThePut() {
        doAnswer(call -> {
            throw new IllegalStateException("cloud write failed");
        }).when(fs).setFileAttribute(eq(KEY), isNull(), eq("s3metadata"), anyString());

        assertTrue(service.putObjectStream(BUCKET, KEY, new ByteArrayInputStream(CONTENT), CONTENT.length,
                Map.of("owner", "spark")));

        verify(fs).setFileAttribute(KEY, null, "eTag", CONTENT_MD5);
    }
}
