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

package com.altastata.s3gateway.controller;

import com.altastata.api.AltaStataFileSystem;
import com.altastata.s3gateway.service.UserData;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.server.types.files.StreamedFile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Range GET responses built by the controller over the real {@code AltaStataS3Service}
 * (core file system mocked): status, headers, and a streamed body limited to the range.
 */
class S3ControllerRangeResponseTest {

    private static final String BUCKET = "altastata-bucket";
    private static final String KEY = "range.txt";
    private static final long CREATE_TIME = 1_700_000_000_000L;
    private static final String VERSION = KEY + AltaStataFileSystem.FILE_MARK_SIGN + "tag_" + CREATE_TIME;
    private static final String ETAG = "5d41402abc4b2a76b9719d911017c592";
    private static final byte[] CONTENT = "0123456789abcdefghij".getBytes(StandardCharsets.UTF_8);

    private AltaStataFileSystem fs;
    private UserData userData;

    @BeforeEach
    void setUp() {
        fs = mock(AltaStataFileSystem.class);
        when(fs.listCloudFilesVersions(any(), any(), any(), any()))
                .thenAnswer(call -> Collections.<String[]>emptyIterator());
        when(fs.listCloudFilesVersions(eq(KEY), any(), any(), any()))
                .thenAnswer(call -> List.<String[]>of(new String[] {VERSION}).iterator());
        when(fs.getFileAttributes(eq(VERSION), eq(CREATE_TIME), anyList()))
                .thenReturn(Map.of("size", String.valueOf(CONTENT.length), "eTag", ETAG));
        // Like the core stream: positioned at startPosition and readable through EOF.
        when(fs.getFileInputStream(eq(KEY), eq(CREATE_TIME), anyLong(), anyInt(), eq(true))).thenAnswer(S3ControllerRangeResponseTest::openAt);
        when(fs.getFileInputStream(eq(KEY), eq(CREATE_TIME), anyLong(), anyInt(), eq(true), anyLong())).thenAnswer(S3ControllerRangeResponseTest::openAt);
        userData = UserData.forIssuedCredentials("AKIATESTKEY", "secret-key", fs, "us-east-1");
    }

    @Test
    void closedRange() throws Exception {
        assertPartialContent("bytes=3-7", "bytes 3-7/20", "34567");
    }

    @Test
    void openEndedRange() throws Exception {
        assertPartialContent("bytes=15-", "bytes 15-19/20", "fghij");
    }

    @Test
    void suffixRange() throws Exception {
        assertPartialContent("bytes=-4", "bytes 16-19/20", "ghij");
    }

    @Test
    void suffixLongerThanObjectReturnsWholeObject() throws Exception {
        assertPartialContent("bytes=-100", "bytes 0-19/20", "0123456789abcdefghij");
    }

    @Test
    void endPastEofIsClamped() throws Exception {
        assertPartialContent("bytes=10-1000", "bytes 10-19/20", "abcdefghij");
    }

    @Test
    void rangeIsNotBufferedThroughGetBuffer() throws Exception {
        get(KEY, "bytes=3-7");
        verify(fs).getFileInputStream(KEY, CREATE_TIME, 3L, 6, true, 5L);
        verify(fs, never()).getBuffer(any(), any(), any(), anyInt(), anyInt());
        verify(fs, never()).getBuffer(any(), any(), any(), anyInt(), anyInt(), anyBoolean());
    }

    @Test
    void startPastEofIsNotSatisfiable() throws Exception {
        HttpResponse<?> response = get(KEY, "bytes=20-25");
        assertEquals(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE, response.getStatus());
        assertEquals("bytes */20", response.getHeaders().get("Content-Range"));
        verify(fs, never()).getFileInputStream(any(), any(), any(), anyInt(), anyBoolean(), anyLong());
    }

    @Test
    void missingObjectIsNotFound() throws Exception {
        HttpResponse<?> response = get("missing.txt", "bytes=0-3");
        assertEquals(HttpStatus.NOT_FOUND, response.getStatus());
        verify(fs, never()).getFileInputStream(any(), any(), any(), anyInt(), anyBoolean(), anyLong());
    }

    @Test
    void etagAndSizeMatchHeadAndFullGet() throws Exception {
        HttpResponse<?> head = retrieve(KEY, true, Optional.empty());
        HttpResponse<?> full = retrieve(KEY, false, Optional.empty());
        HttpResponse<?> range = get(KEY, "bytes=3-7");

        assertEquals(HttpStatus.OK, head.getStatus());
        assertEquals("\"" + ETAG + "\"", head.getHeaders().get("ETag"));
        assertEquals(head.getHeaders().get("ETag"), range.getHeaders().get("ETag"));
        assertEquals(head.getHeaders().get("ETag"), full.getHeaders().get("ETag"));

        String headSize = head.getHeaders().get("Content-Length");
        assertEquals(String.valueOf(CONTENT.length), headSize);
        assertEquals("bytes 3-7/" + headSize, range.getHeaders().get("Content-Range"));
        assertEquals(Long.parseLong(headSize), assertInstanceOf(StreamedFile.class, full.body()).getLength());
    }

    private static InputStream openAt(InvocationOnMock call) {
        int start = ((Long) call.getArgument(2)).intValue();
        return new ByteArrayInputStream(CONTENT, start, CONTENT.length - start);
    }

    private void assertPartialContent(String rangeHeader, String contentRange, String body) throws Exception {
        HttpResponse<?> response = get(KEY, rangeHeader);

        assertEquals(HttpStatus.PARTIAL_CONTENT, response.getStatus());
        assertEquals(contentRange, response.getHeaders().get("Content-Range"));
        assertEquals(String.valueOf(body.length()), response.getHeaders().get("Content-Length"));
        assertEquals("\"" + ETAG + "\"", response.getHeaders().get("ETag"));

        StreamedFile streamed = assertInstanceOf(StreamedFile.class, response.body());
        assertEquals(body.length(), streamed.getLength());
        assertEquals(body, new String(streamed.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    private HttpResponse<?> get(String key, String rangeHeader) throws Exception {
        return retrieve(key, false, Optional.of(rangeHeader));
    }

    private HttpResponse<?> retrieve(String key, boolean head, Optional<String> rangeHeader) throws Exception {
        Method method = S3Controller.class.getDeclaredMethod("retrieveAndReturnObject",
                String.class, String.class, boolean.class, Optional.class, UserData.class);
        method.setAccessible(true);
        return (HttpResponse<?>) method.invoke(new S3Controller(), BUCKET, key, head, rangeHeader, userData);
    }
}
