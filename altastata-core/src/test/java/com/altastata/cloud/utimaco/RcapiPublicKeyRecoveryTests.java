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

import org.junit.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

public class RcapiPublicKeyRecoveryTests {

    @Test
    public void readsUtimacoModAndPexp() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(RcapiClient.RSA_BITS);
        KeyPair pair = generator.generateKeyPair();
        RSAPublicKey original = (RSAPublicKey) pair.getPublic();
        String text = "# RSA key\nMOD=" + original.getModulus().toString(16)
                + "\nPEXP=" + original.getPublicExponent().toString(16) + "\n";
        RSAPublicKey parsed = RcapiPublicKeyMaterial.fromUtimacoText(text);
        assertEquals(original.getModulus(), parsed.getModulus());
        assertEquals(original.getPublicExponent(), parsed.getPublicExponent());
        String pem = RcapiPublicKeyMaterial.toPem(parsed);
        org.junit.Assert.assertTrue(pem.contains("BEGIN PUBLIC KEY"));
    }

    @Test
    public void parsePemAcceptsSpkiAndPkcs1() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(RcapiClient.RSA_BITS);
        RSAPublicKey original = (RSAPublicKey) generator.generateKeyPair().getPublic();
        String spki = RcapiPublicKeyMaterial.toPem(original);
        assertEquals(original.getModulus(), RcapiPublicKeyMaterial.parsePem(spki).getModulus());

        org.bouncycastle.asn1.pkcs.RSAPublicKey pkcs1 =
                new org.bouncycastle.asn1.pkcs.RSAPublicKey(original.getModulus(), original.getPublicExponent());
        String pkcs1Pem = "-----BEGIN RSA PUBLIC KEY-----\n"
                + java.util.Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(pkcs1.getEncoded())
                + "\n-----END RSA PUBLIC KEY-----\n";
        assertEquals(original.getModulus(), RcapiPublicKeyMaterial.parsePem(pkcs1Pem).getModulus());
    }

    @Test
    public void mapsAltaStataPaddingOntoRcapi() {
        assertEquals(
                "{\"paddingType\":\"OAEP\",\"hashAlgorithm\":\"SHA256\"}",
                RcapiKeyManager.paddingJson("RSA/ECB/OAEPWithSHA-256AndMGF1Padding"));
        assertEquals("{\"paddingType\":\"NONE\"}", RcapiKeyManager.paddingJson("RSA/None/NoPadding"));
        assertEquals("{\"paddingType\":\"PKCS1\"}", RcapiKeyManager.paddingJson("RSA/ECB/PKCS1Padding"));
    }

    @Test
    public void stripLeadingZerosMatchesBouncyCastleNoPadding() {
        byte[] fullBlock = new byte[512];
        for (int i = 480; i < 512; i++) {
            fullBlock[i] = (byte) (i - 479);
        }
        byte[] stripped = RcapiKeyManager.stripLeadingZeros(fullBlock);
        assertEquals(32, stripped.length);
        assertEquals(1, stripped[0]);
        assertEquals(32, stripped[31] & 0xff);
        assertArrayEquals(new byte[] {1, 2, 3}, RcapiKeyManager.stripLeadingZeros(new byte[] {0, 0, 1, 2, 3}));
        assertArrayEquals(new byte[] {0}, RcapiKeyManager.stripLeadingZeros(new byte[] {0}));
    }
}
