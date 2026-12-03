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

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AwsGeneralSigV4ValidatorQueryEncodingTest {

    private static final String ACCESS_KEY = "AKIAIOSFODNN7EXAMPLE";
    private static final String SECRET_KEY = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";
    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    @Test
    void percentDecodePreservesPlus() {
        assertEquals("ab+cd", AwsGeneralSigV4Validator.percentDecode("ab%2Bcd"));
        assertEquals("ab+cd", AwsGeneralSigV4Validator.percentDecode("ab+cd"));
    }

    @Test
    void rawAndDecodedContinuationTokenQueriesShareSignature() {
        AwsGeneralSigV4Validator validator =
                new AwsGeneralSigV4Validator(ACCESS_KEY, SECRET_KEY, "us-east-1");
        Map<String, String> headers = baseHeaders("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        String path = "/test-bucket";
        String decoded = "list-type=2&continuation-token=abc-def_ghi&prefix=data/";
        String raw = "list-type=2&continuation-token=abc-def_ghi&prefix=data%2F";
        String sigDecoded = AwsSigV4Calculator.extractSignature(
                validator.getRecreatedAuthorizationHeader("GET", path, decoded, headers));
        String sigRaw = AwsSigV4Calculator.extractSignature(
                validator.getRecreatedAuthorizationHeader("GET", path, raw, headers));
        assertEquals(sigDecoded, sigRaw);
    }

    @Test
    void unsignedPayloadLiteralIsUsedInCanonicalHash() {
        AwsGeneralSigV4Validator validator =
                new AwsGeneralSigV4Validator(ACCESS_KEY, SECRET_KEY, "us-east-1");
        Map<String, String> headers = baseHeaders("UNSIGNED-PAYLOAD");
        String auth = validator.getRecreatedAuthorizationHeader(
                "PUT", "/test-bucket/key", null, headers);
        assertTrue(auth != null && auth.contains("Signature="));
        // Empty-body SHA would diverge; UNSIGNED-PAYLOAD must verify against itself.
        Map<String, String> emptyBodyHeaders = baseHeaders(
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        String emptyAuth = validator.getRecreatedAuthorizationHeader(
                "PUT", "/test-bucket/key", null, emptyBodyHeaders);
        assertTrue(!AwsSigV4Calculator.extractSignature(auth)
                .equals(AwsSigV4Calculator.extractSignature(emptyAuth)));
    }

    private Map<String, String> baseHeaders(String contentSha) {
        Map<String, String> headers = new HashMap<>();
        headers.put("host", "127.0.0.1:9876");
        headers.put("x-amz-date", AMZ_DATE.format(Instant.now()));
        headers.put("x-amz-content-sha256", contentSha);
        headers.put("authorization",
                "AWS4-HMAC-SHA256 Credential=" + ACCESS_KEY
                        + "/20240101/us-east-1/s3/aws4_request, "
                        + "SignedHeaders=host;x-amz-content-sha256;x-amz-date, "
                        + "Signature=placeholder");
        return headers;
    }
}
