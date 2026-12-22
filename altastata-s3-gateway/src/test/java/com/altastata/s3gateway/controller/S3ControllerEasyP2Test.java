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
import com.altastata.s3gateway.service.UserData;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Controller wiring for easy-p2 leftovers: MaxKeys=0, LIST InternalError, NoSuchUpload,
 * and abort-on-credential-eviction.
 */
class S3ControllerEasyP2Test {

    private static final String ACCESS_KEY = "AKIATESTKEY";
    private static final String SECRET_KEY = "secret-key";
    private static final String BUCKET = "test-bucket";

    private AltaStataFileSystem fs;
    private S3CredentialsRegistry credentials;
    private S3Controller controller;

    @BeforeEach
    void setUp() {
        System.setProperty("altastata.test.mode", "true");
        System.setProperty("altastata.s3.accept-test-signatures", "true");

        fs = mock(AltaStataFileSystem.class);
        when(fs.listCloudFilesVersions(any(), any(), any(), any()))
                .thenReturn(Collections.<String[]>emptyIterator());
        when(fs.listCloudFilesVersions(any(), any(), any(), any(), any()))
                .thenReturn(Collections.<String[]>emptyIterator());

        credentials = mock(S3CredentialsRegistry.class);
        when(credentials.resolveForS3(ACCESS_KEY)).thenReturn(Optional.of(
                new S3CredentialsRegistry.S3ResolveResult(fs, "bob", SECRET_KEY)));

        controller = new S3Controller(Optional.of(credentials));
    }

    @AfterEach
    void tearDown() {
        System.clearProperty("altastata.test.mode");
        System.clearProperty("altastata.s3.accept-test-signatures");
    }

    @Test
    void hyphenMaxKeysZeroReturnsEmptyPageWithoutCatalogAccess() throws Exception {
        MutableHttpRequest<Object> request = signedGet("/" + BUCKET + "?list-type=2&max-keys=0");

        HttpResponse<String> response = controller.getBucketLocationOrListObjects(
                BUCKET,
                Optional.empty(),
                "",
                Optional.empty(),
                "",
                "",
                "",
                "",
                1000,
                request);

        assertEquals(200, response.getStatus().getCode());
        String body = response.body();
        assertNotNull(body);
        assertTrue(body.contains("<MaxKeys>0</MaxKeys>"), body);
        assertTrue(body.contains("<IsTruncated>false</IsTruncated>"), body);
        assertFalse(body.contains("<Key>"), body);
        verify(fs, never()).listCloudFilesVersions(any(), any(), any(), any(), any());
    }

    @Test
    void listObjectsMapsCatalogFailureToInternalError() throws Exception {
        when(fs.listCloudFilesVersions(eq("data/"), eq(true), any(), any(), any()))
                .thenThrow(new RuntimeException("catalog unavailable"));

        MutableHttpRequest<Object> request = signedGet("/" + BUCKET + "?prefix=data/");
        HttpResponse<String> response = controller.getBucketLocationOrListObjects(
                BUCKET,
                Optional.empty(),
                "data/",
                Optional.of(10),
                "",
                "",
                "",
                "",
                1000,
                request);

        assertEquals(500, response.getStatus().getCode());
        assertTrue(response.body().contains("InternalError"), response.body());
    }

    @Test
    void listPartsReturnsNoSuchUploadForUnknownUploadId() throws Exception {
        HttpResponse<?> response = invokePrivate(
                "listParts",
                new Class<?>[]{String.class, String.class, String.class, Integer.class, Integer.class, HttpRequest.class},
                BUCKET, "obj.bin", "missing-upload-id", 0, 1000, signedGet("/" + BUCKET + "/obj.bin?uploadId=missing-upload-id"));

        assertEquals(404, response.getStatus().getCode());
        assertTrue(String.valueOf(response.body()).contains("NoSuchUpload"));
    }

    @Test
    void abortMultipartUploadReturnsNoSuchUploadForUnknownUploadId() throws Exception {
        HttpResponse<?> response = invokePrivate(
                "abortMultipartUpload",
                new Class<?>[]{String.class, String.class, String.class, HttpRequest.class},
                BUCKET, "obj.bin", "missing-upload-id",
                signedDelete("/" + BUCKET + "/obj.bin?uploadId=missing-upload-id"));

        assertEquals(404, response.getStatus().getCode());
        assertTrue(String.valueOf(response.body()).contains("NoSuchUpload"));
    }

    @Test
    void evictingIssuedCredentialsAbortsInProgressMultipartUploads() throws Exception {
        Method lookup = S3Controller.class.getDeclaredMethod("getUserDataByAccessKey", String.class);
        lookup.setAccessible(true);
        UserData userData = (UserData) lookup.invoke(controller, ACCESS_KEY);
        assertNotNull(userData);

        String uploadId = userData.getS3Service().initiateMultipartUpload(BUCKET, "orphan.bin", java.util.Map.of());
        assertTrue(userData.getS3Service().multipartUploadExists(BUCKET, "orphan.bin", uploadId));

        when(credentials.resolveForS3(ACCESS_KEY)).thenReturn(Optional.empty());
        assertEquals(null, lookup.invoke(controller, ACCESS_KEY));

        assertFalse(userData.getS3Service().multipartUploadExists(BUCKET, "orphan.bin", uploadId));
    }

    private HttpResponse<?> invokePrivate(String name, Class<?>[] types, Object... args) throws Exception {
        Method method = S3Controller.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        return (HttpResponse<?>) method.invoke(controller, args);
    }

    private static MutableHttpRequest<Object> signedGet(String pathAndQuery) {
        return HttpRequest.GET(pathAndQuery)
                .header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=" + ACCESS_KEY
                                + "/20240101/us-east-1/s3/aws4_request, "
                                + "SignedHeaders=host, Signature=test-signature")
                .header("Host", "127.0.0.1:9876");
    }

    private static MutableHttpRequest<Object> signedDelete(String pathAndQuery) {
        return HttpRequest.DELETE(pathAndQuery)
                .header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=" + ACCESS_KEY
                                + "/20240101/us-east-1/s3/aws4_request, "
                                + "SignedHeaders=host, Signature=test-signature")
                .header("Host", "127.0.0.1:9876");
    }
}
