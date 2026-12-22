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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ListContinuationCodecTest {

    @Test
    void roundTripsKeysWithSlashAndAmpersand() {
        String key = "data/part-0001&x.parquet";
        String token = ListContinuationCodec.encode(key);
        assertFalse(token.contains("+"));
        assertFalse(token.contains("/"));
        assertFalse(token.contains("="));
        assertTrue(ListContinuationCodec.looksLikeBase64Url(token));
        assertEquals(key, ListContinuationCodec.decode(token));
    }

    @Test
    void legacyRawKeyWithSlashIsNotDecoded() {
        String raw = "data/part-00001.parquet";
        assertFalse(ListContinuationCodec.looksLikeBase64Url(raw));
        assertEquals(raw, ListContinuationCodec.decode(raw));
    }

    @Test
    void nullAndEmptyPassThrough() {
        assertNull(ListContinuationCodec.encode(null));
        assertNull(ListContinuationCodec.decode(null));
        assertEquals("", ListContinuationCodec.decode(""));
    }
}
