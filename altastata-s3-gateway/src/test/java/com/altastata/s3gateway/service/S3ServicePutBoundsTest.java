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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.Test;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class S3ServicePutBoundsTest {

    private static final long MIB = 1024L * 1024;

    @Test
    void shouldBufferOnlyForKnownPositiveSizeUpToLimit() {
        assertFalse(S3Service.shouldBufferPut(-1), "unknown length must stream");
        assertFalse(S3Service.shouldBufferPut(0));
        assertTrue(S3Service.shouldBufferPut(1));
        assertTrue(S3Service.shouldBufferPut(40 * MIB));
        assertFalse(S3Service.shouldBufferPut(40 * MIB + 1));
        assertFalse(S3Service.shouldBufferPut(5L * 1024 * MIB));
    }

    @Test
    void boundDecodedBodyAllowsExactLengthAndRejectsLongerBody() throws Exception {
        byte[] exact = new byte[100];
        try (InputStream in = S3Service.boundDecodedBody(new ByteArrayInputStream(exact), 100)) {
            assertEquals(100, in.readAllBytes().length);
        }
        try (InputStream in = S3Service.boundDecodedBody(new ByteArrayInputStream(new byte[101]), 100)) {
            S3Service.BodySizeException e = assertThrows(S3Service.BodySizeException.class, in::readAllBytes);
            assertEquals(S3Service.BodySizeException.ENTITY_TOO_LARGE, e.getS3ErrorCode());
        }
    }

    @Test
    void boundDecodedBodyDoesNotWrapUnknownLength() throws Exception {
        InputStream source = new ByteArrayInputStream(new byte[10]);
        assertTrue(S3Service.boundDecodedBody(source, -1) == source);
    }

    @Test
    void unknownLengthStreamsInsteadOfBuffering() {
        S3Service service = mock(S3Service.class, CALLS_REAL_METHODS);
        doAnswer(invocation -> {
            ((InputStream) invocation.getArgument(2)).readAllBytes();
            return true;
        }).when(service).putObjectStream(anyString(), anyString(), any(InputStream.class), anyLong(), anyMap());

        byte[] body = new byte[2048];
        long total = service.putObjectStreamWithProgress("b", "k", new ByteArrayInputStream(body), -1, new HashMap<>());

        assertEquals(body.length, total);
        verify(service, never()).putObject(anyString(), anyString(), any(byte[].class), anyMap());
        verify(service).putObjectStream(eq("b"), eq("k"), any(InputStream.class), eq(-1L), anyMap());
    }

    @Test
    void smallKnownLengthBuffersAndStoresExactBytes() {
        S3Service service = mock(S3Service.class, CALLS_REAL_METHODS);
        ByteArrayOutputStream stored = new ByteArrayOutputStream();
        doAnswer(invocation -> {
            stored.writeBytes((byte[]) invocation.getArgument(2));
            return true;
        }).when(service).putObject(anyString(), anyString(), any(byte[].class), anyMap());

        byte[] body = "hello world".getBytes();
        service.putObjectStreamWithProgress("b", "k", new ByteArrayInputStream(body), body.length, new HashMap<>());

        assertArrayEquals(body, stored.toByteArray());
        verify(service, never()).putObjectStream(anyString(), anyString(), any(InputStream.class), anyLong(), anyMap());
    }

    @Test
    void bufferedBodyLongerThanDeclaredIsRejectedAsEntityTooLarge() {
        S3Service service = mock(S3Service.class, CALLS_REAL_METHODS);

        RuntimeException e = assertThrows(RuntimeException.class, () -> service.putObjectStreamWithProgress(
                "b", "k", new ByteArrayInputStream(new byte[50]), 10, new HashMap<>()));

        S3Service.BodySizeException size = S3Service.findCause(e, S3Service.BodySizeException.class);
        assertNotNull(size);
        assertEquals(S3Service.BodySizeException.ENTITY_TOO_LARGE, size.getS3ErrorCode());
        verify(service, never()).putObject(anyString(), anyString(), any(byte[].class), anyMap());
    }

    @Test
    void bufferedShortBodyIsRejectedAsIncomplete() {
        S3Service service = mock(S3Service.class, CALLS_REAL_METHODS);

        RuntimeException e = assertThrows(RuntimeException.class, () -> service.putObjectStreamWithProgress(
                "b", "k", new ByteArrayInputStream(new byte[5]), 10, new HashMap<>()));

        S3Service.BodySizeException size = S3Service.findCause(e, S3Service.BodySizeException.class);
        assertNotNull(size);
        assertEquals(S3Service.BodySizeException.INCOMPLETE_BODY, size.getS3ErrorCode());
        verify(service, never()).putObject(anyString(), anyString(), any(byte[].class), anyMap());
    }

    @Test
    void streamedBodyLongerThanDeclaredFailsWhileReading() {
        S3Service service = mock(S3Service.class, CALLS_REAL_METHODS);
        doAnswer(invocation -> {
            InputStream in = invocation.getArgument(2);
            try {
                in.readAllBytes();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            return true;
        }).when(service).putObjectStream(anyString(), anyString(), any(InputStream.class), anyLong(), anyMap());

        // Declared size above the buffering limit takes the streaming path, which must still be bounded.
        long declared = 40 * MIB + 1;
        InputStream body = new InputStream() {
            long remaining = declared + 10;

            @Override
            public int read() {
                return remaining-- > 0 ? 1 : -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (remaining <= 0) {
                    return -1;
                }
                int n = (int) Math.min(len, remaining);
                remaining -= n;
                return n;
            }
        };

        RuntimeException e = assertThrows(RuntimeException.class,
                () -> service.putObjectStreamWithProgress("b", "k", body, declared, new HashMap<>()));
        assertNotNull(S3Service.findCause(e, S3Service.BodySizeException.class));
    }
}
