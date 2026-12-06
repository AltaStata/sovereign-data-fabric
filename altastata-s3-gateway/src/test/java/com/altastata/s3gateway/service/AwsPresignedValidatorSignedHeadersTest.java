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
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Presigned validation must honor {@code X-Amz-SignedHeaders} instead of hardcoding {@code host}.
 */
class AwsPresignedValidatorSignedHeadersTest {

    private static final String ACCESS_KEY = "AKIAIOSFODNN7EXAMPLE";
    private static final String SECRET_KEY = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";
    private static final String REGION = "us-east-1";
    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    @Test
    void hostOnlySignedHeadersStillValidates() throws Exception {
        String date = AMZ_DATE.format(Instant.now());
        String signedHeaders = "host";
        Map<String, List<String>> headers = Map.of("host", List.of("127.0.0.1:9876"));
        String query = buildQuery(date, signedHeaders, sign("GET", "/b/k", date, signedHeaders, headers));

        AwsPresignedValidator validator = new AwsPresignedValidator(ACCESS_KEY, SECRET_KEY, REGION);
        assertTrue(validator.validatePresignedUrlSignature("GET", "/b/k", query, headers));
    }

    @Test
    void extraSignedHeaderIsIncludedInCanonicalRequest() throws Exception {
        String date = AMZ_DATE.format(Instant.now());
        String signedHeaders = "host;x-amz-checksum-mode";
        Map<String, List<String>> headers = new HashMap<>();
        headers.put("host", List.of("127.0.0.1:9876"));
        headers.put("x-amz-checksum-mode", List.of("ENABLED"));
        String query = buildQuery(date, signedHeaders, sign("GET", "/b/k", date, signedHeaders, headers));

        AwsPresignedValidator validator = new AwsPresignedValidator(ACCESS_KEY, SECRET_KEY, REGION);
        assertTrue(validator.validatePresignedUrlSignature("GET", "/b/k", query, headers));

        // Host-only signature must not validate when SignedHeaders lists an extra header.
        String hostOnlySig = sign("GET", "/b/k", date, "host",
                Map.of("host", List.of("127.0.0.1:9876")));
        String mismatched = buildQuery(date, signedHeaders, hostOnlySig);
        assertFalse(validator.validatePresignedUrlSignature("GET", "/b/k", mismatched, headers));
    }

    private static String buildQuery(String date, String signedHeaders, String signature) {
        String credential = ACCESS_KEY + "/" + date.substring(0, 8) + "/" + REGION + "/s3/aws4_request";
        return "X-Amz-Algorithm=AWS4-HMAC-SHA256"
                + "&X-Amz-Credential=" + credential
                + "&X-Amz-Date=" + date
                + "&X-Amz-Expires=3600"
                + "&X-Amz-SignedHeaders=" + signedHeaders
                + "&X-Amz-Signature=" + signature;
    }

    private static String sign(String method, String path, String date, String signedHeadersParam,
                               Map<String, List<String>> headers) throws Exception {
        Map<String, String> queryParams = new HashMap<>();
        queryParams.put("X-Amz-Algorithm", "AWS4-HMAC-SHA256");
        queryParams.put("X-Amz-Credential",
                ACCESS_KEY + "/" + date.substring(0, 8) + "/" + REGION + "/s3/aws4_request");
        queryParams.put("X-Amz-Date", date);
        queryParams.put("X-Amz-Expires", "3600");
        queryParams.put("X-Amz-SignedHeaders", signedHeadersParam);

        TreeSet<String> signed = new TreeSet<>();
        for (String part : signedHeadersParam.split(";")) {
            signed.add(part.trim().toLowerCase());
        }

        Map<String, List<String>> normalized = new HashMap<>();
        headers.forEach((k, v) -> normalized.put(k.toLowerCase(), v));
        TreeMap<String, String> canonicalHeaders = new TreeMap<>();
        for (String name : signed) {
            List<String> values = normalized.get(name);
            canonicalHeaders.put(name, values == null || values.isEmpty() ? "" : values.get(0).trim());
        }
        StringBuilder canonicalHeadersStr = new StringBuilder();
        canonicalHeaders.forEach((k, v) -> canonicalHeadersStr.append(k).append(":").append(v).append("\n"));

        String canonicalRequest = method + "\n"
                + path + "\n"
                + AwsSigV4Calculator.createCanonicalQueryString(queryParams) + "\n"
                + canonicalHeadersStr
                + "\n"
                + String.join(";", signed) + "\n"
                + "UNSIGNED-PAYLOAD";

        String dateOnly = date.substring(0, 8);
        String stringToSign = AwsSigV4Calculator.buildStringToSign(
                date, dateOnly, REGION, "s3", canonicalRequest);
        return AwsSigV4Calculator.calculateSignature(stringToSign, dateOnly, REGION, "s3", SECRET_KEY);
    }
}
