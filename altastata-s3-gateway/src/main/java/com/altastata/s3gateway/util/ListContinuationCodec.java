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

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * S3 ListObjectsV2 continuation tokens as base64url without padding.
 * Avoids {@code +}/{@code /}/{@code =} so page-2 SigV4 query strings stay intact.
 */
public final class ListContinuationCodec {

    private ListContinuationCodec() {
    }

    /**
     * Encode a catalog key (or common-prefix marker) into an opaque continuation token.
     *
     * @param key raw marker key; {@code null} stays {@code null}
     * @return base64url token without padding, or {@code null}
     */
    public static String encode(String key) {
        if (key == null) {
            return null;
        }
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(key.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Decode a continuation token back to the catalog marker.
     * Tokens that are not base64url (legacy raw keys, typically containing {@code /} or {@code .})
     * are returned unchanged.
     *
     * @param token client continuation-token; {@code null}/empty unchanged
     * @return decoded key or the original token when it is not base64url
     */
    public static String decode(String token) {
        if (token == null || token.isEmpty()) {
            return token;
        }
        if (!looksLikeBase64Url(token)) {
            return token;
        }
        try {
            return new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return token;
        }
    }

    static boolean looksLikeBase64Url(String token) {
        // Raw S3 keys almost always contain '/' or '.'; encoded tokens use only this alphabet.
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-'
                    || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
