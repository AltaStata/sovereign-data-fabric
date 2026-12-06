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

package com.altastata.s3gateway.util;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class AwsChunkedDecodedLengthTest {

    private static final String SIGNED = "5;chunk-signature=abc\r\nhello\r\n0;chunk-signature=def\r\n\r\n";
    private static final String UNSIGNED = "5\r\nhello\r\n0\r\n\r\n";

    private static ByteArrayInputStream in(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void signedStreamAcceptsMatchingLength() throws IOException {
        try (var stream = new AwsChunkedDecodingChecksumInputStream(in(SIGNED), 5)) {
            assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), stream.readAllBytes());
        }
    }

    @Test
    void signedStreamRejectsLengthMismatch() {
        var stream = new AwsChunkedDecodingChecksumInputStream(in(SIGNED), 10);
        assertThrows(IOException.class, stream::readAllBytes);
    }

    @Test
    void signedStreamIgnoresUnknownLength() throws IOException {
        try (var stream = new AwsChunkedDecodingChecksumInputStream(in(SIGNED), -1)) {
            assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), stream.readAllBytes());
        }
    }

    @Test
    void unsignedStreamAcceptsMatchingLength() throws IOException {
        try (var stream = new AwsUnsignedChunkedDecodingChecksumInputStream(in(UNSIGNED), 5)) {
            assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), stream.readAllBytes());
        }
    }

    @Test
    void unsignedStreamRejectsLengthMismatch() {
        var stream = new AwsUnsignedChunkedDecodingChecksumInputStream(in(UNSIGNED), 4);
        assertThrows(IOException.class, stream::readAllBytes);
    }

    @Test
    void signedStreamRejectsTruncatedChunkHeader() {
        // Ends mid-header after payload — must not look like clean EOF
        String truncated = "5;chunk-signature=abc\r\nhello\r\n3;chunk-signatu";
        var stream = new AwsChunkedDecodingChecksumInputStream(in(truncated), 5);
        assertThrows(IOException.class, stream::readAllBytes);
    }

    @Test
    void unsignedBulkReadMatchesPayload() throws IOException {
        try (var stream = new AwsUnsignedChunkedDecodingChecksumInputStream(in(UNSIGNED), 5)) {
            byte[] buf = new byte[8];
            int n = stream.read(buf, 0, buf.length);
            assertEquals(5, n);
            assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8),
                    java.util.Arrays.copyOf(buf, n));
            assertEquals(-1, stream.read(buf, 0, buf.length));
        }
    }
}
