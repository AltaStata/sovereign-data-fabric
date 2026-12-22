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
import com.altastata.utils.Constants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A ranged read must open the core stream at the range start and stop after the range length,
 * never materialize the range through {@code getBuffer}.
 */
class AltaStataS3ServiceRangeStreamTest {

    private static final String BUCKET = "altastata-bucket";
    private static final String KEY = "range.txt";
    private static final long CREATE_TIME = 1_700_000_000_000L;
    private static final long CHUNK = Constants.PLAIN_CHUNK_MAX_SIZE();
    private static final byte[] CONTENT = "0123456789abcdefghij".getBytes(StandardCharsets.UTF_8);

    private AltaStataFileSystem fs;
    private AltaStataS3Service service;
    private S3Service.ObjectInfo info;
    private final AtomicBoolean coreStreamClosed = new AtomicBoolean(false);

    @BeforeEach
    void setUp() {
        fs = mock(AltaStataFileSystem.class);
        service = new AltaStataS3Service(fs);
        info = new S3Service.ObjectInfo(CONTENT.length, "etag", Collections.emptyMap(), CREATE_TIME);
        // Like the core stream: positioned at startPosition and readable through EOF.
        when(fs.getFileInputStream(eq(KEY), anyLong(), anyLong(), anyInt(), anyBoolean(), anyLong())).thenAnswer(call -> {
            int start = ((Long) call.getArgument(2)).intValue();
            return new ByteArrayInputStream(CONTENT, start, CONTENT.length - start) {
                @Override
                public void close() {
                    coreStreamClosed.set(true);
                }
            };
        });
    }

    @Test
    void rangeIsStreamedFromTheResolvedVersionAndCutAtTheRangeEnd() throws IOException {
        InputStream range = service.getObjectRangeStream(BUCKET, KEY, 3, 7, info);

        assertEquals("34567", new String(range.readAllBytes(), StandardCharsets.UTF_8));
        assertEquals(-1, range.read(), "the stream must end at the range end, not at EOF of the object");
        verify(fs).getFileInputStream(KEY, CREATE_TIME, 3L, 6, true, 5L);
        verify(fs, never()).getBuffer(any(), any(), any(), anyInt(), anyInt());
        verify(fs, never()).getBuffer(any(), any(), any(), anyInt(), anyInt(), anyBoolean());
    }

    @Test
    void closingTheRangeClosesTheCoreStream() throws IOException {
        InputStream range = service.getObjectRangeStream(BUCKET, KEY, 0, 4, info);
        assertEquals('0', range.read());
        range.close();
        assertTrue(coreStreamClosed.get(), "an aborted download must release the core stream");
    }

    @Test
    void validatedRangeResultCarriesTheStream() throws IOException {
        S3Service.RangeResult result = service.getObjectRangeWithValidation(
                BUCKET, KEY, service.parseRangeHeader("bytes=-4"), info);

        assertEquals(16, result.getStart());
        assertEquals(19, result.getEnd());
        assertEquals(4, result.getLength());
        assertEquals(CONTENT.length, result.getObjectSize());
        assertEquals("ghij", new String(result.getContent().readAllBytes(), StandardCharsets.UTF_8));
    }

    @Test
    void coreIsToldTheRangeLengthSoLookAheadStopsAtTheRangeEnd() {
        // Parquet footer: a few KB inside one chunk.
        service.getObjectRangeStream(BUCKET, KEY, 3 * CHUNK + 100, 3 * CHUNK + 4195, info);
        verify(fs).getFileInputStream(KEY, CREATE_TIME, 3 * CHUNK + 100, 6, true, 4096L);

        // Larger than Integer.MAX_VALUE: was impossible to buffer.
        service.getObjectRangeStream(BUCKET, KEY, 0, 400 * CHUNK - 1, info);
        verify(fs).getFileInputStream(KEY, CREATE_TIME, 0L, 6, true, 400 * CHUNK);
    }

    @Test
    void unresolvedVersionReadsTheLatestWithoutTrustingCachedSize() throws IOException {
        InputStream range = service.getObjectRangeStream(BUCKET, KEY, 3, 7, null);

        assertEquals("34567", new String(range.readAllBytes(), StandardCharsets.UTF_8));
        verify(fs).getFileInputStream(eq(KEY), anyLong(), eq(3L), eq(6), eq(false), eq(5L));
    }

    @Test
    void emptyOrNegativeRangeIsRejectedInsteadOfStreamingTheWholeObject() {
        assertThrows(RuntimeException.class, () -> service.getObjectRangeStream(BUCKET, KEY, 8, 7, info));
        assertThrows(RuntimeException.class, () -> service.getObjectRangeStream(BUCKET, KEY, -5, 7, info));
        verify(fs, never()).getFileInputStream(any(), any(), any(), anyInt(), anyBoolean(), anyLong());
    }
}
