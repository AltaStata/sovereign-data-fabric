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
import com.altastata.s3gateway.service.AwsGeneralSigV4Validator;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class S3ControllerSignatureGateTest {

    private static final String ACCESS_KEY = "AKIATESTKEY";
    private static final String SECRET_KEY = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";
    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final String EMPTY_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    @AfterEach
    void clearTestSignatureProperty() {
        System.clearProperty("altastata.s3.accept-test-signatures");
    }

    @Test
    void testSignatureRejectedByDefault() throws Exception {
        HttpResponse<String> result = invokeValidation(testSignatureRequest(), "deleteObjects");
        assertNotNull(result, "test-signature must not skip SigV4 when the test gate is off");
        assertTrue(result.body() == null || result.body().contains("SignatureDoesNotMatch")
                || result.getStatus().getCode() >= 400);
    }

    @Test
    void testSignatureAcceptedWhenGateEnabled() throws Exception {
        System.setProperty("altastata.s3.accept-test-signatures", "true");
        HttpResponse<String> result = invokeValidation(testSignatureRequest(), "deleteObjects");
        assertNull(result, "test-signature should be accepted when the test gate is on");
    }

    @Test
    void deleteObjectsAcceptsValidSigV4() throws Exception {
        HttpResponse<String> result = invokeValidation(signedDeleteObjectsRequest(), "deleteObjects");
        assertNull(result, "valid SigV4 must pass for deleteObjects without the old access-key bypass");
    }

    @Test
    void deleteObjectsRejectsWrongSignature() throws Exception {
        MutableHttpRequest<String> valid = signedDeleteObjectsRequest();
        String tamperedAuth = valid.getHeaders().get("Authorization")
                .replaceAll("Signature=[A-Fa-f0-9]+", "Signature=deadbeef");
        MutableHttpRequest<String> request = HttpRequest.POST("/mybucket?delete", "<Delete/>")
                .header("Authorization", tamperedAuth)
                .header("Host", valid.getHeaders().get("Host"))
                .header("x-amz-date", valid.getHeaders().get("x-amz-date"))
                .header("x-amz-content-sha256", valid.getHeaders().get("x-amz-content-sha256"));
        HttpResponse<String> result = invokeValidation(request, "deleteObjects");
        assertNotNull(result, "tampered SigV4 must be rejected");
    }

    @Test
    void copyObjectAcceptsValidSigV4WithCopySourceSigned() throws Exception {
        MutableHttpRequest<String> request = signedCopyObjectRequest();
        assertTrue(request.getHeaders().get("Authorization").contains("x-amz-copy-source"),
                "x-amz-copy-source must be part of SignedHeaders");
        HttpResponse<String> result = invokeValidation(request, "putObject");
        assertNull(result, "valid SigV4 CopyObject (copy-source signed) must pass");
    }

    @Test
    void copyObjectRejectsTamperedSignature() throws Exception {
        MutableHttpRequest<String> valid = signedCopyObjectRequest();
        String tamperedAuth = valid.getHeaders().get("Authorization")
                .replaceAll("Signature=[A-Fa-f0-9]+", "Signature=deadbeef");
        MutableHttpRequest<String> request = copyObjectRequest(tamperedAuth, valid, COPY_SOURCE);
        HttpResponse<String> result = invokeValidation(request, "putObject");
        assertNotNull(result, "tampered SigV4 CopyObject must be rejected");
        assertEquals(403, result.getStatus().getCode());
    }

    @Test
    void copyObjectRejectsSwappedCopySource() throws Exception {
        // Signature covers x-amz-copy-source; changing it after signing must fail validation.
        MutableHttpRequest<String> valid = signedCopyObjectRequest();
        MutableHttpRequest<String> request = copyObjectRequest(
                valid.getHeaders().get("Authorization"), valid, "/other-bucket/secret.txt");
        HttpResponse<String> result = invokeValidation(request, "putObject");
        assertNotNull(result, "swapped x-amz-copy-source must invalidate the signature");
        assertEquals(403, result.getStatus().getCode());
    }

    @Test
    void legacyAwsBasicAuthIsRejected() throws Exception {
        MutableHttpRequest<String> request = HttpRequest.POST("/mybucket?delete", "<Delete/>")
                .header("Authorization", "AWS " + ACCESS_KEY + ":" + SECRET_KEY)
                .header("Host", "127.0.0.1:9876");
        HttpResponse<String> result = invokeValidation(request, "deleteObjects");
        assertNotNull(result, "legacy 'AWS key:secret' auth must not be accepted");
        assertTrue(result.body().contains("SignatureDoesNotMatch"));
    }

    @Test
    void presignedQueryRequiresAllSixParameters() {
        String full = "X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Credential=k%2F20240101%2Fus-east-1%2Fs3%2Faws4_request"
                + "&X-Amz-Date=20240101T000000Z&X-Amz-Expires=60&X-Amz-SignedHeaders=host&X-Amz-Signature=abc";
        assertTrue(S3Controller.isPresignedQuery(full));
        assertTrue(!S3Controller.isPresignedQuery("X-Amz-Signature=abc"));
        assertTrue(!S3Controller.isPresignedQuery(null));
        assertTrue(!S3Controller.isPresignedQuery("prefix=a"));
    }

    @Test
    void truncatesAccessKeyForLogs() {
        assertTrue(S3Controller.truncateAccessKey("AKIAIOSFODNN7EXAMPLE").equals("AKIA…MPLE"));
        assertTrue(!S3Controller.truncateAccessKey("short").contains("short"));
    }

    private HttpResponse<String> invokeValidation(HttpRequest<?> request, String operation) throws Exception {
        AltaStataFileSystem fs = mock(AltaStataFileSystem.class);
        S3CredentialsRegistry credentials = mock(S3CredentialsRegistry.class);
        when(credentials.resolveForS3(ACCESS_KEY)).thenReturn(Optional.of(
                new S3CredentialsRegistry.S3ResolveResult(fs, "bob", SECRET_KEY)));

        S3Controller controller = new S3Controller(Optional.of(credentials));
        Method method = S3Controller.class.getDeclaredMethod(
                "performSignatureValidation", HttpRequest.class, String.class);
        method.setAccessible(true);
        @SuppressWarnings("unchecked")
        HttpResponse<String> response = (HttpResponse<String>) method.invoke(controller, request, operation);
        return response;
    }

    private MutableHttpRequest<String> testSignatureRequest() {
        return HttpRequest.POST("/mybucket?delete", "<Delete/>")
                .header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=" + ACCESS_KEY
                                + "/20240101/us-east-1/s3/aws4_request, "
                                + "SignedHeaders=host, Signature=test-signature")
                .header("Host", "127.0.0.1:9876");
    }

    private static final String COPY_SOURCE = "/srcbucket/folder/src%20file.txt";

    private MutableHttpRequest<String> copyObjectRequest(String auth, MutableHttpRequest<String> template,
                                                         String copySource) {
        return HttpRequest.PUT("/destbucket/dest/key.txt", "")
                .header("Authorization", auth)
                .header("Host", template.getHeaders().get("Host"))
                .header("x-amz-date", template.getHeaders().get("x-amz-date"))
                .header("x-amz-content-sha256", template.getHeaders().get("x-amz-content-sha256"))
                .header("x-amz-copy-source", copySource);
    }

    private MutableHttpRequest<String> signedCopyObjectRequest() {
        String amzDate = AMZ_DATE.format(Instant.now());
        Map<String, String> headers = new HashMap<>();
        headers.put("host", "127.0.0.1:9876");
        headers.put("x-amz-copy-source", COPY_SOURCE);
        headers.put("x-amz-date", amzDate);
        headers.put("x-amz-content-sha256", EMPTY_SHA256);
        headers.put("authorization",
                "AWS4-HMAC-SHA256 Credential=" + ACCESS_KEY
                        + "/20240101/us-east-1/s3/aws4_request, "
                        + "SignedHeaders=host;x-amz-content-sha256;x-amz-copy-source;x-amz-date, "
                        + "Signature=placeholder");

        AwsGeneralSigV4Validator validator =
                new AwsGeneralSigV4Validator(ACCESS_KEY, SECRET_KEY, "us-east-1");
        // The validator's rebuilt header always prints a fixed SignedHeaders list; the signature value
        // itself covers the SignedHeaders from the placeholder above (incl. x-amz-copy-source).
        // Print the real SignedHeaders list like an SDK client would.
        String auth = validator.getRecreatedAuthorizationHeader(
                "PUT", "/destbucket/dest/key.txt", null, headers)
                .replace("SignedHeaders=host;x-amz-content-sha256;x-amz-date",
                        "SignedHeaders=host;x-amz-content-sha256;x-amz-copy-source;x-amz-date");

        return HttpRequest.PUT("/destbucket/dest/key.txt", "")
                .header("Authorization", auth)
                .header("Host", "127.0.0.1:9876")
                .header("x-amz-date", amzDate)
                .header("x-amz-content-sha256", EMPTY_SHA256)
                .header("x-amz-copy-source", COPY_SOURCE);
    }

    private MutableHttpRequest<String> signedDeleteObjectsRequest() {
        String amzDate = AMZ_DATE.format(Instant.now());
        Map<String, String> headers = new HashMap<>();
        headers.put("host", "127.0.0.1:9876");
        headers.put("x-amz-date", amzDate);
        headers.put("x-amz-content-sha256", EMPTY_SHA256);
        // recreateSignature only signs headers listed in Authorization. Without this
        // placeholder the canonical request has an empty SignedHeaders set and will
        // not match performSignatureValidation (which reads SignedHeaders from auth).
        headers.put("authorization",
                "AWS4-HMAC-SHA256 Credential=" + ACCESS_KEY
                        + "/20240101/us-east-1/s3/aws4_request, "
                        + "SignedHeaders=host;x-amz-content-sha256;x-amz-date, "
                        + "Signature=placeholder");

        AwsGeneralSigV4Validator validator =
                new AwsGeneralSigV4Validator(ACCESS_KEY, SECRET_KEY, "us-east-1");
        String auth = validator.getRecreatedAuthorizationHeader(
                "POST", "/mybucket", "delete", headers);

        return HttpRequest.POST("/mybucket?delete", "<Delete/>")
                .header("Authorization", auth)
                .header("Host", "127.0.0.1:9876")
                .header("x-amz-date", amzDate)
                .header("x-amz-content-sha256", EMPTY_SHA256);
    }
}
