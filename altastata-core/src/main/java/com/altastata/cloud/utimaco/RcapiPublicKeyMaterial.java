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

import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;

import java.io.StringReader;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Security;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;

/**
 * RCAPI public-key helpers: Utimaco {@code cxitool ExportPubKeyFile} text and PEM parse.
 * RCAPI's generate/get-key responses contain the key id and bit length, not the modulus.
 */
public final class RcapiPublicKeyMaterial {

    private RcapiPublicKeyMaterial() {
    }

    /** Parses SPKI ({@code BEGIN PUBLIC KEY}) or PKCS#1 ({@code BEGIN RSA PUBLIC KEY}) PEM. */
    public static RSAPublicKey parsePem(String pem) {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
        try (PEMParser parser = new PEMParser(new StringReader(pem))) {
            Object object = parser.readObject();
            JcaPEMKeyConverter converter = new JcaPEMKeyConverter().setProvider(BouncyCastleProvider.PROVIDER_NAME);
            if (object instanceof SubjectPublicKeyInfo) {
                return (RSAPublicKey) converter.getPublicKey((SubjectPublicKeyInfo) object);
            }
            if (object instanceof org.bouncycastle.asn1.pkcs.RSAPublicKey) {
                org.bouncycastle.asn1.pkcs.RSAPublicKey rsa =
                        (org.bouncycastle.asn1.pkcs.RSAPublicKey) object;
                RSAPublicKeySpec spec = new RSAPublicKeySpec(rsa.getModulus(), rsa.getPublicExponent());
                return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(spec);
            }
            throw new IllegalStateException(
                    "Expected BEGIN PUBLIC KEY or BEGIN RSA PUBLIC KEY in public.key PEM, got "
                            + (object == null ? "null" : object.getClass().getName()));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot parse public.key PEM: " + e.getMessage(), e);
        }
    }

    public static RSAPublicKey fromUtimacoFile(Path file) {
        try {
            return fromUtimacoText(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read Utimaco public key file " + file, e);
        }
    }

    public static RSAPublicKey fromUtimacoText(String text) {
        String modulus = null;
        String exponent = null;
        for (String line : text.split("\\r?\\n")) {
            if (line.startsWith("MOD=")) {
                modulus = line.substring(4).trim();
            } else if (line.startsWith("PEXP=")) {
                exponent = line.substring(5).trim();
            }
        }
        if (modulus == null || exponent == null) {
            throw new IllegalStateException("Utimaco public key file is missing MOD or PEXP");
        }
        try {
            PublicKey key = KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(
                    new BigInteger(modulus, 16),
                    new BigInteger(exponent, 16)));
            return (RSAPublicKey) key;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot build RSA public key from Utimaco MOD/PEXP", e);
        }
    }

    public static String toPem(PublicKey publicKey) {
        String body = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(publicKey.getEncoded());
        return "-----BEGIN PUBLIC KEY-----\n" + body + "\n-----END PUBLIC KEY-----\n";
    }
}
