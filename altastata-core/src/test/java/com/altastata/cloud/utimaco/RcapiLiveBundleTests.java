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
import org.junit.Assume;
import org.junit.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.util.Comparator;
import java.util.Optional;
import java.util.stream.StreamSupport;

/**
 * Live check of a bundle from {@code setup-rcapi-users.sh} against {@link RcapiKeyManager}.
 *
 * <p>Skipped unless a bundle directory is available and RCAPI answers. Typical usage after
 * copying bundles from the HSM host:
 *
 * <pre>
 *   export RCAPI_BUNDLE_DIR=$HOME/.altastata/admin/rcapi-bundles/alice222
 *   export RCAPI_BASE_URL=https://127.0.0.1:8443   # or the host reachable from this machine
 *   export RCAPI_TLS_INSECURE_HOSTNAME=true         # PoC when URL is an IP
 *   ./gradlew :altastata-core:test --tests com.altastata.cloud.utimaco.RcapiLiveBundleTests
 * </pre>
 *
 * Or run the standalone main: {@link RcapiBundleVerifyMain}.
 */
public class RcapiLiveBundleTests {

    private static final OAEPParameterSpec OAEP_SHA256 = new OAEPParameterSpec(
            "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);

    @Test
    public void encryptWithExportedPemDecryptAndSignViaRcapiKeyManager() throws Exception {
        Path bundle = resolveBundleDir();
        Assume.assumeTrue("Set RCAPI_BUNDLE_DIR to a setup-rcapi-users.sh bundle", bundle != null);
        Assume.assumeTrue("Bundle missing manifest.json: " + bundle,
                Files.isRegularFile(bundle.resolve("manifest.json")));
        // Utimaco RCAPI is TLS 1.3-only; skip on JREs without it (e.g. Java 8 before 8u261).
        Assume.assumeTrue(
                "Live RCAPI needs TLS 1.3 (Java 11+ or Java 8u261+). "
                        + "Use :altastata-core:rcapiBundleVerify on a JRE that supports TLSv1.3.",
                tls13Available());

        JSONObject manifest = new JSONObject(new String(
                Files.readAllBytes(bundle.resolve("manifest.json")), StandardCharsets.UTF_8));
        String accessKey = Files.isRegularFile(bundle.resolve(RcapiConnection.DEFAULT_USER_KEY_FILE))
                ? RcapiConnection.DEFAULT_USER_KEY_FILE
                : manifest.getString("rcapiUserKeyFile");
        Assume.assumeTrue(Files.isRegularFile(bundle.resolve(accessKey)));
        Assume.assumeTrue(Files.isRegularFile(bundle.resolve("public.pem")));
        Assume.assumeTrue(Files.isRegularFile(bundle.resolve(RcapiConnection.DEFAULT_CA_CERT_FILE)));

        Account account = accountFromBundle(bundle, manifest);
        RcapiKeyManager manager = null;
        try {
            String baseUrl = account.getProperty(RcapiConnection.PROP_BASE_URL);
            System.out.println("RCAPI live bundle test using baseUrl=" + baseUrl
                    + " accountDir=" + account.getAccountDir()
                    + " tlsInsecureHostname="
                    + account.getProperty(RcapiConnection.PROP_TLS_INSECURE_HOSTNAME)
                    + " java=" + System.getProperty("java.version"));
            try {
                manager = new RcapiKeyManager(account);
            } catch (RuntimeException ex) {
                Assume.assumeNoException("Cannot build RcapiKeyManager for " + baseUrl, ex);
            }

            RSAPublicKey publicKey = RcapiPublicKeyMaterial.parsePem(
                    new String(Files.readAllBytes(bundle.resolve("public.pem")), StandardCharsets.UTF_8));

            byte[] plaintext = "altastata-rcapi-live-bundle".getBytes(StandardCharsets.UTF_8);
            Cipher cipher = Cipher.getInstance(Constants.RSA_OAEP());
            cipher.init(Cipher.ENCRYPT_MODE, publicKey, OAEP_SHA256);
            byte[] ciphertext = cipher.doFinal(plaintext);

            byte[] decrypted;
            try {
                decrypted = manager.decrypt(ciphertext, Constants.RSA_OAEP());
            } catch (RuntimeException ex) {
                Assume.assumeNoException("RCAPI decrypt failed for " + baseUrl
                        + " — set -PRCAPI_BASE_URL / -PRCAPI_TLS_INSECURE_HOSTNAME", ex);
                return;
            }
            org.junit.Assert.assertArrayEquals(plaintext, decrypted);

            byte[] aesKey = new byte[32];
            new java.security.SecureRandom().nextBytes(aesKey);
            if (aesKey[0] == 0) {
                aesKey[0] = 1;
            }
            Cipher nopad = Cipher.getInstance("RSA/None/NoPadding");
            nopad.init(Cipher.ENCRYPT_MODE, publicKey);
            byte[] nopadCipher = nopad.doFinal(aesKey);
            byte[] nopadPlain;
            try {
                nopadPlain = manager.decrypt(nopadCipher, "RSA/None/NoPadding");
            } catch (RuntimeException ex) {
                Assume.assumeNoException("RCAPI NoPadding decrypt failed for " + baseUrl, ex);
                return;
            }
            org.junit.Assert.assertArrayEquals(aesKey, nopadPlain);

            byte[] message = "sign-bind-check".getBytes(StandardCharsets.UTF_8);
            byte[] signature = manager.sign(message);
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(publicKey);
            verifier.update(message);
            org.junit.Assert.assertTrue("HSM signature must verify with exported public.pem",
                    verifier.verify(signature));
        } finally {
            if (manager != null) {
                manager.cleanup();
            }
        }
    }

    static Account accountFromBundle(Path bundle, JSONObject manifest) {
        Account account = new Account();
        account.setAccountDir(bundle.toAbsolutePath().normalize().toString());
        account.userProps().setProperty("key-protection", "RCAPI");
        account.userProps().setProperty("metadata-encryption", "RSA");
        account.userProps().setProperty(RcapiConnection.PROP_KEY_UUID, manifest.getString("hsmkey"));
        account.userProps().setProperty(RcapiConnection.PROP_PUBLIC_KEY_NAME, manifest.optString("hsmkeySign", ""));
        account.userProps().setProperty(RcapiConnection.PROP_KEY_BITS,
                Integer.toString(manifest.optInt("rsaBits", RcapiClient.RSA_BITS)));
        account.userProps().setProperty(RcapiConnection.PROP_CA_CERT, RcapiConnection.DEFAULT_CA_CERT_FILE);
        account.userProps().setProperty(RcapiConnection.PROP_CLIENT_CERT, RcapiConnection.DEFAULT_CLIENT_CERT_FILE);
        account.userProps().setProperty(RcapiConnection.PROP_CLIENT_KEY, RcapiConnection.DEFAULT_CLIENT_KEY_FILE);
        account.userProps().setProperty(RcapiConnection.PROP_USERNAME, manifest.getString("rcapiUsername"));
        String accessKey = Files.isRegularFile(bundle.resolve(RcapiConnection.DEFAULT_USER_KEY_FILE))
                ? RcapiConnection.DEFAULT_USER_KEY_FILE
                : manifest.getString("rcapiUserKeyFile");
        account.userProps().setProperty(RcapiConnection.PROP_USER_KEY_FILE, accessKey);
        RcapiConnection.overlayCisoProperties(account.userProps(), bundle);
        String envUrl = configValue("RCAPI_BASE_URL", "");
        if (envUrl != null && !envUrl.isEmpty()) {
            account.userProps().setProperty(RcapiConnection.PROP_BASE_URL, envUrl);
        } else if (account.getProperty(RcapiConnection.PROP_BASE_URL) == null
                || account.getProperty(RcapiConnection.PROP_BASE_URL).trim().isEmpty()) {
            account.userProps().setProperty(RcapiConnection.PROP_BASE_URL, "https://127.0.0.1:8443");
        }
        if (parseBoolean(configValue("RCAPI_TLS_INSECURE_HOSTNAME", ""))) {
            account.userProps().setProperty(RcapiConnection.PROP_TLS_INSECURE_HOSTNAME, "true");
        }
        return account;
    }

    static Path resolveBundleDir() throws Exception {
        String configured = configValue("RCAPI_BUNDLE_DIR", "");
        if (configured != null && !configured.trim().isEmpty()) {
            Path path = Paths.get(configured.trim());
            return Files.isDirectory(path) ? path.toAbsolutePath().normalize() : null;
        }
        Path root = Paths.get(System.getProperty("user.home"), ".altastata", "admin", "rcapi-bundles");
        if (!Files.isDirectory(root)) {
            return null;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
            Optional<Path> first = StreamSupport.stream(stream.spliterator(), false)
                    .filter(Files::isDirectory)
                    .filter(dir -> Files.isRegularFile(dir.resolve("manifest.json")))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .findFirst();
            return first.orElse(null);
        }
    }

    /** Prefers {@code -Dname=}, then the environment, then {@code fallback}. */
    private static String configValue(String name, String fallback) {
        String fromProp = System.getProperty(name);
        if (fromProp != null && !fromProp.trim().isEmpty()) {
            return fromProp.trim();
        }
        String fromEnv = System.getenv(name);
        if (fromEnv != null && !fromEnv.trim().isEmpty()) {
            return fromEnv.trim();
        }
        return fallback;
    }

    private static boolean parseBoolean(String value) {
        if (value == null) {
            return false;
        }
        String v = value.trim();
        return "true".equalsIgnoreCase(v) || "1".equals(v) || "yes".equalsIgnoreCase(v);
    }

    private static boolean tls13Available() {
        try {
            javax.net.ssl.SSLContext.getInstance("TLSv1.3");
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
