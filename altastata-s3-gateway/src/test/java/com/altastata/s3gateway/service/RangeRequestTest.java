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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

class RangeRequestTest {

    private static final String BUCKET = "test-bucket";
    private static final String KEY = "range.txt";
    private static final byte[] CONTENT = "0123456789abcdefghij".getBytes(StandardCharsets.UTF_8);

    private MockS3ServiceSimple service;

    @BeforeEach
    void setUp() {
        service = new MockS3ServiceSimple("testkey", "testsecret", "us-east-1");
        assertTrue(service.putObject(BUCKET, KEY, CONTENT, Collections.emptyMap()));
    }

    private S3Service.ParsedRange resolve(String header) {
        S3Service.ParsedRange range = service.parseRangeHeader(header);
        assertNotNull(range, header);
        assertEquals(CONTENT.length, service.validateAndResolveRange(BUCKET, KEY, range));
        return range;
    }

    @Test
    void closedRange() {
        S3Service.ParsedRange r = resolve("bytes=3-7");
        assertEquals(3, r.getStart());
        assertEquals(7, r.getEnd());
    }

    @Test
    void openEndedRange() {
        S3Service.ParsedRange r = resolve("bytes=15-");
        assertEquals(15, r.getStart());
        assertEquals(19, r.getEnd());
    }

    @Test
    void suffixRangeReturnsLastBytes() {
        S3Service.ParsedRange r = resolve("bytes=-4");
        assertEquals(16, r.getStart());
        assertEquals(19, r.getEnd());
    }

    @Test
    void suffixLongerThanObjectReturnsWholeObject() {
        S3Service.ParsedRange r = resolve("bytes=-100");
        assertEquals(0, r.getStart());
        assertEquals(19, r.getEnd());
    }

    @Test
    void endPastEofIsClamped() {
        S3Service.ParsedRange r = resolve("bytes=10-1000");
        assertEquals(10, r.getStart());
        assertEquals(19, r.getEnd());
    }

    @Test
    void startPastEofIsRejected() {
        S3Service.ParsedRange range = service.parseRangeHeader("bytes=20-25");
        assertThrows(IllegalArgumentException.class, () -> service.validateAndResolveRange(BUCKET, KEY, range));
    }

    @Test
    void malformedRangesAreRejected() {
        assertNull(service.parseRangeHeader("bytes=-0"));
        assertNull(service.parseRangeHeader("bytes=7-3"));
        assertNull(service.parseRangeHeader("items=0-1"));
        assertNull(service.parseRangeHeader("bytes=abc"));
    }
}
