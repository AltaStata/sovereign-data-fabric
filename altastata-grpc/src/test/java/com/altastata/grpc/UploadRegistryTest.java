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
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UploadRegistryTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final String OWNER = "sess-owner";
    private static final String PATH = "/data/big.bin";

    private MutableClock clock;
    private AltaStataFileSystem fs;
    private CloudFileOperationStatus created;
    private ByteArrayOutputStream out;
    private UploadRegistry registry;

    @BeforeEach
    void setUp() throws Exception {
        clock = new MutableClock(T0);
        fs = mock(AltaStataFileSystem.class);
        created = mock(CloudFileOperationStatus.class);
        when(created.getCloudFileCreateTime()).thenReturn(String.valueOf(T0.toEpochMilli()));
        when(created.getCloudFileVersionPath()).thenReturn(PATH + "✹v1");
        when(fs.createFile(eq(PATH), any(byte[].class))).thenReturn(created);
        out = new ByteArrayOutputStream();
        when(fs.getFileOutputStream(eq(PATH), anyLong(), eq(true))).thenReturn(out);
        registry = new UploadRegistry(Duration.ofMinutes(10), clock, false);
    }

    @AfterEach
    void tearDown() {
        registry.shutdown();
    }

    @Test
    void beginChunkCompleteWritesBytesInOrder() throws Exception {
        UploadRegistry.BeginResult begin = registry.begin(OWNER, PATH, fs);
        assertTrue(begin.uploadId().startsWith("upl-"));
        assertEquals(UploadRegistry.DEFAULT_CHUNK_SIZE_BYTES, begin.chunkSize());

        assertEquals(3, registry.uploadChunk(OWNER, begin.uploadId(), 0, new byte[]{1, 2, 3}));
        assertEquals(5, registry.uploadChunk(OWNER, begin.uploadId(), 3, new byte[]{4, 5}));

        UploadRegistry.CompleteResult done = registry.complete(OWNER, begin.uploadId());
        assertEquals(PATH, done.cloudPath());
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5}, out.toByteArray());
        assertEquals(0, registry.size());
    }

    @Test
    void offsetMismatchIsFailedPreconditionWithBytesReceived() throws Exception {
        UploadRegistry.BeginResult begin = registry.begin(OWNER, PATH, fs);
        registry.uploadChunk(OWNER, begin.uploadId(), 0, new byte[]{9});

        StatusRuntimeException ex = assertThrows(StatusRuntimeException.class,
                () -> registry.uploadChunk(OWNER, begin.uploadId(), 0, new byte[]{8}));
        assertEquals(Status.Code.FAILED_PRECONDITION, ex.getStatus().getCode());
        assertTrue(ex.getStatus().getDescription().contains("bytes_received=1"),
                ex.getStatus().getDescription());
        assertEquals(1, registry.size());
    }

    @Test
    void otherSessionIsPermissionDenied() throws Exception {
        UploadRegistry.BeginResult begin = registry.begin(OWNER, PATH, fs);

        StatusRuntimeException ex = assertThrows(StatusRuntimeException.class,
                () -> registry.uploadChunk("sess-other", begin.uploadId(), 0, new byte[]{1}));
        assertEquals(Status.Code.PERMISSION_DENIED, ex.getStatus().getCode());
    }

    @Test
    void abortDeletesPartialVersionAndEvicts() throws Exception {
        UploadRegistry.BeginResult begin = registry.begin(OWNER, PATH, fs);
        registry.uploadChunk(OWNER, begin.uploadId(), 0, new byte[]{1, 2});

        assertTrue(registry.abort(OWNER, begin.uploadId()));
        assertEquals(0, registry.size());
        verify(fs).delete(eq(PATH + "✹v1"), eq(false), isNull(), isNull());
    }

    @Test
    void sweepAbortsIdleUploads() throws Exception {
        UploadRegistry.BeginResult begin = registry.begin(OWNER, PATH, fs);
        registry.uploadChunk(OWNER, begin.uploadId(), 0, new byte[]{1});
        assertEquals(1, registry.size());

        clock.advance(Duration.ofMinutes(11));
        registry.sweep();

        assertEquals(0, registry.size());
        StatusRuntimeException ex = assertThrows(StatusRuntimeException.class,
                () -> registry.uploadChunk(OWNER, begin.uploadId(), 1, new byte[]{2}));
        assertEquals(Status.Code.FAILED_PRECONDITION, ex.getStatus().getCode());
    }

    @Test
    void blankCloudPathIsFailedPrecondition() {
        StatusRuntimeException ex = assertThrows(StatusRuntimeException.class,
                () -> registry.begin(OWNER, "  ", fs));
        assertEquals(Status.Code.FAILED_PRECONDITION, ex.getStatus().getCode());
    }

    /** Mutable UTC clock for TTL tests without Thread.sleep. */
    private static final class MutableClock extends Clock {
        private Instant now;
        private final ZoneOffset zone = ZoneOffset.UTC;

        private MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration delta) {
            now = now.plus(delta);
        }

        @Override
        public ZoneOffset getZone() {
            return zone;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
