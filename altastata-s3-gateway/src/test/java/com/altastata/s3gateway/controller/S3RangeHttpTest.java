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
import com.altastata.grpc.S3CredentialsRegistry;
import com.altastata.grpc.SessionRegistry;
import io.micronaut.context.ApplicationContext;
import io.micronaut.runtime.server.EmbeddedServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Range GET over real HTTP (embedded server, issued credentials, core file system mocked):
 * a streamed body must still go out as 206 with Content-Range and an exact Content-Length.
 */
class S3RangeHttpTest {

    private static final String BUCKET = "altastata-bucket";
    private static final String KEY = "range.txt";
    private static final long CREATE_TIME = 1_700_000_000_000L;
    private static final String VERSION = KEY + AltaStataFileSystem.FILE_MARK_SIGN + "tag_" + CREATE_TIME;
    private static final String ETAG = "5d41402abc4b2a76b9719d911017c592";
    private static final byte[] CONTENT = "0123456789abcdefghij".getBytes(StandardCharsets.UTF_8);

    private static EmbeddedServer server;
    private static String authorization;
    private static final HttpClient client = HttpClient.newHttpClient();

    @BeforeAll
    static void startGateway() {
        System.setProperty("altastata.s3.accept-test-signatures", "true");
        server = ApplicationContext.run(EmbeddedServer.class, Map.of(
                "altastata.services.s3gateway.enabled", "true",
                "altastata.services.grpc.enabled", "false",
                "micronaut.server.port", "-1"));

        AltaStataFileSystem fs = mock(AltaStataFileSystem.class);
        when(fs.listCloudFilesVersions(any(), any(), any(), any()))
                .thenAnswer(call -> Collections.<String[]>emptyIterator());
        when(fs.listCloudFilesVersions(eq(KEY), any(), any(), any()))
                .thenAnswer(call -> List.<String[]>of(new String[] {VERSION}).iterator());
        when(fs.getFileAttributes(eq(VERSION), eq(CREATE_TIME), anyList()))
                .thenReturn(Map.of("size", String.valueOf(CONTENT.length), "eTag", ETAG));
        // Like the core stream: positioned at startPosition and readable through EOF.
        when(fs.getFileInputStream(eq(KEY), eq(CREATE_TIME), anyLong(), anyInt(), eq(true))).thenAnswer(S3RangeHttpTest::openAt);
        when(fs.getFileInputStream(eq(KEY), eq(CREATE_TIME), anyLong(), anyInt(), eq(true), anyLong())).thenAnswer(S3RangeHttpTest::openAt);

        ApplicationContext context = server.getApplicationContext();
        SessionRegistry sessions = context.getBean(SessionRegistry.class);
        sessions.create("bob", "range-test");
        String accessKey = context.getBean(S3CredentialsRegistry.class)
                .issue(sessions.tokensForAccount("bob").get(0), "bob", fs, "range-test").accessKeyId();
        authorization = "AWS4-HMAC-SHA256 Credential=" + accessKey + "/20240101/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=test-signature";
    }

    @AfterAll
    static void stopGateway() {
        if (server != null) {
            server.close();
        }
        System.clearProperty("altastata.s3.accept-test-signatures");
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
    void endPastEofIsClamped() throws Exception {
        assertPartialContent("bytes=10-1000", "bytes 10-19/20", "abcdefghij");
    }

    @Test
    void startPastEofIsNotSatisfiable() throws Exception {
        HttpResponse<String> response = get(KEY, "bytes=20-25");
        assertEquals(416, response.statusCode());
        assertEquals("bytes */20", response.headers().firstValue("Content-Range").orElse(null));
    }

    @Test
    void missingObjectIsNotFound() throws Exception {
        assertEquals(404, get("missing.txt", "bytes=0-3").statusCode());
    }

    @Test
    void etagAndSizeMatchHeadAndFullGet() throws Exception {
        HttpResponse<Void> head = client.send(request(KEY)
                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding());
        HttpResponse<String> full = client.send(request(KEY).GET().build(), HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> range = get(KEY, "bytes=3-7");

        assertEquals(200, head.statusCode());
        assertEquals("\"" + ETAG + "\"", head.headers().firstValue("ETag").orElse(null));
        assertEquals(head.headers().firstValue("ETag"), range.headers().firstValue("ETag"));
        assertEquals(head.headers().firstValue("ETag"), full.headers().firstValue("ETag"));

        String headSize = head.headers().firstValue("Content-Length").orElseThrow();
        assertEquals(String.valueOf(CONTENT.length), headSize);
        assertEquals("bytes 3-7/" + headSize, range.headers().firstValue("Content-Range").orElse(null));
        assertEquals(200, full.statusCode());
        assertEquals(headSize, full.headers().firstValue("Content-Length").orElse(null));
        assertEquals(new String(CONTENT, StandardCharsets.UTF_8), full.body());
    }

    private static InputStream openAt(InvocationOnMock call) {
        int start = ((Long) call.getArgument(2)).intValue();
        return new ByteArrayInputStream(CONTENT, start, CONTENT.length - start);
    }

    private void assertPartialContent(String rangeHeader, String contentRange, String body) throws Exception {
        HttpResponse<String> response = get(KEY, rangeHeader);

        assertEquals(206, response.statusCode());
        assertEquals(contentRange, response.headers().firstValue("Content-Range").orElse(null));
        assertEquals(List.of(String.valueOf(body.length())), response.headers().allValues("Content-Length"));
        assertEquals("\"" + ETAG + "\"", response.headers().firstValue("ETag").orElse(null));
        assertEquals(body, response.body());
    }

    private static HttpResponse<String> get(String key, String rangeHeader) throws Exception {
        return client.send(request(key).header("Range", rangeHeader).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static HttpRequest.Builder request(String key) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + server.getPort() + "/" + BUCKET + "/" + key))
                .header("Authorization", authorization);
    }
}
