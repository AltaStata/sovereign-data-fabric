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
import org.json.JSONObject;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;

/**
 * Standalone live verify for a {@code setup-rcapi-users.sh} bundle (HPCS-style main).
 *
 * <pre>
 *   RCAPI_BUNDLE_DIR=... RCAPI_BASE_URL=https://host:8443 \\
 *     ./gradlew :altastata-core:test --tests com.altastata.cloud.utimaco.RcapiBundleVerifyMain
 * </pre>
 *
 * Prefer {@link RcapiLiveBundleTests} under JUnit. This main prints a clear PASS/FAIL for ops.
 */
public final class RcapiBundleVerifyMain {

    private static final OAEPParameterSpec OAEP_SHA256 = new OAEPParameterSpec(
            "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);

    private RcapiBundleVerifyMain() {
    }

    public static void main(String[] args) throws Exception {
        Path bundle = args.length > 0
                ? Paths.get(args[0]).toAbsolutePath().normalize()
                : RcapiLiveBundleTests.resolveBundleDir();
        if (bundle == null || !Files.isDirectory(bundle)) {
            System.err.println("Usage: RcapiBundleVerifyMain <bundleDir>");
            System.err.println("Or set RCAPI_BUNDLE_DIR to ~/.altastata/admin/rcapi-bundles/<user>");
            System.exit(2);
        }

        JSONObject manifest = new JSONObject(new String(
                Files.readAllBytes(bundle.resolve("manifest.json")), StandardCharsets.UTF_8));
        Account account = RcapiLiveBundleTests.accountFromBundle(bundle, manifest);
        System.out.println("Bundle:   " + bundle);
        System.out.println("User:     " + manifest.optString("altastataUser"));
        System.out.println("HSM user: " + manifest.getString("rcapiUsername"));
        System.out.println("Key UUID: " + manifest.getString("hsmkey"));
        System.out.println("RCAPI:    " + account.getProperty(RcapiConnection.PROP_BASE_URL));

        RcapiKeyManager manager = new RcapiKeyManager(account);
        try {
            RSAPublicKey publicKey = RcapiPublicKeyMaterial.parsePem(
                    new String(Files.readAllBytes(bundle.resolve("public.pem")), StandardCharsets.UTF_8));

            byte[] plaintext = "altastata-rcapi-bundle-verify".getBytes(StandardCharsets.UTF_8);
            Cipher cipher = Cipher.getInstance(Constants.RSA_OAEP());
            cipher.init(Cipher.ENCRYPT_MODE, publicKey, OAEP_SHA256);
            byte[] ciphertext = cipher.doFinal(plaintext);
            byte[] decrypted = manager.decrypt(ciphertext, Constants.RSA_OAEP());
            if (!java.util.Arrays.equals(plaintext, decrypted)) {
                throw new IllegalStateException("OAEP decrypt mismatch");
            }
            System.out.println("PASS encrypt(public.pem) → RcapiKeyManager.decrypt (OAEP SHA-256)");

            // Path encryption in AltaStata uses RSA/None/NoPadding over a 32-byte AES key.
            byte[] aesKey = new byte[32];
            new java.security.SecureRandom().nextBytes(aesKey);
            if (aesKey[0] == 0) {
                aesKey[0] = 1;
            }
            Cipher nopad = Cipher.getInstance("RSA/None/NoPadding");
            nopad.init(Cipher.ENCRYPT_MODE, publicKey);
            byte[] nopadCipher = nopad.doFinal(aesKey);
            byte[] nopadPlain = manager.decrypt(nopadCipher, "RSA/None/NoPadding");
            if (!java.util.Arrays.equals(aesKey, nopadPlain)) {
                throw new IllegalStateException("NoPadding decrypt mismatch (len="
                        + (nopadPlain == null ? -1 : nopadPlain.length) + ")");
            }
            System.out.println("PASS encrypt(public.pem, NoPadding) → RcapiKeyManager.decrypt (path AES key)");

            byte[] message = "sign-verify".getBytes(StandardCharsets.UTF_8);
            byte[] signature = manager.sign(message);
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(publicKey);
            verifier.update(message);
            if (!verifier.verify(signature)) {
                throw new IllegalStateException("Signature does not verify with public.pem");
            }
            System.out.println("PASS RcapiKeyManager.sign → verify(public.pem)");
            System.out.println("ALL PASS");
        } finally {
            manager.cleanup();
        }
    }
}
