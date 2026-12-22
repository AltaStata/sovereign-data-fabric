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

package com.altastata.cloud.utimaco;

import com.altastata.utils.Account;
import com.altastata.utils.Constants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;

/**
 * Runtime unwrap and sign for {@code key-protection=RCAPI}.
 * One client per account. The bearer token is refreshed inside {@link RcapiClient}.
 *
 * <p>Runtime needs TLS 1.3 (Java 11+ or Java 8u261+). See {@link RcapiClient}.
 */
public final class RcapiKeyManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(RcapiKeyManager.class);

    private final String privateKeyUuid;
    private final int modulusBytes;
    private final RcapiClient client;

    public RcapiKeyManager(Account account) {
        this.privateKeyUuid = required(account, RcapiConnection.PROP_KEY_UUID);
        String bits = account.getProperty(RcapiConnection.PROP_KEY_BITS);
        int bitLength = bits == null || bits.isEmpty() ? RcapiClient.RSA_BITS : Integer.parseInt(bits.trim());
        this.modulusBytes = bitLength / 8;
        this.client = new RcapiClient(RcapiConnection.fromAccount(account));
        LOGGER.info("RCAPI key manager ready for key {}", privateKeyUuid);
    }

    public int getRSABlockSize() {
        return modulusBytes;
    }

    public byte[] decrypt(byte[] ciphertext, String transformation) {
        byte[] plain = client.decryptRsa(privateKeyUuid, ciphertext, paddingJson(transformation));
        // Raw RSA on the HSM returns a full modulus-length block. Local BouncyCastle
        // NoPadding strips leading zeros; path encryption expects that shape.
        if (transformation != null && transformation.contains("NoPadding")) {
            return stripLeadingZeros(plain);
        }
        return plain;
    }

    public byte[] sign(byte[] data) {
        return client.signRsaSha256(privateKeyUuid, data);
    }

    /** Remote sign of one byte. Used while opening an existing account. */
    public boolean verifyPrivateKeyAccessible() {
        try {
            byte[] signature = sign(new byte[] {0x01});
            return signature != null && signature.length > 0;
        } catch (RuntimeException e) {
            LOGGER.warn("RCAPI key verification failed: {}", e.getMessage());
            return false;
        }
    }

    public void cleanup() {
        client.close();
    }

    static String paddingJson(String transformation) {
        if (transformation == null || transformation.equals(Constants.RSA_OAEP()) || transformation.contains("OAEP")) {
            return "{\"paddingType\":\"OAEP\",\"hashAlgorithm\":\"SHA256\"}";
        }
        if (transformation.contains("NoPadding")) {
            return "{\"paddingType\":\"NONE\"}";
        }
        if (transformation.contains("PKCS1")) {
            return "{\"paddingType\":\"PKCS1\"}";
        }
        return "{\"paddingType\":\"OAEP\",\"hashAlgorithm\":\"SHA256\"}";
    }

    /** Match BouncyCastle RSA/None/NoPadding: drop leading 0x00 bytes. */
    static byte[] stripLeadingZeros(byte[] data) {
        if (data == null || data.length == 0) {
            return data;
        }
        int i = 0;
        while (i < data.length - 1 && data[i] == 0) {
            i++;
        }
        if (i == 0) {
            return data;
        }
        return Arrays.copyOfRange(data, i, data.length);
    }

    private static String required(Account account, String name) {
        String value = account.getProperty(name);
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalStateException("RCAPI account is missing " + name);
        }
        return value.trim();
    }
}
