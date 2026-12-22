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

import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Base64;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Small RCAPI client: mTLS, user-key login, RSA generate / sign / decrypt.
 * Compiles to Java 8 bytecode ({@link HttpsURLConnection}).
 *
 * <p><b>Runtime:</b> Utimaco RCAPI accepts only TLS 1.3. That needs a JRE with TLS 1.3
 * (Java 11+, or Java 8u261+ such as recent Temurin/Zulu 8). Older Java 8 (for example
 * 8u231) cannot connect.
 */
public final class RcapiClient implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(RcapiClient.class);
    private static final String API_PREFIX = "/hsm/cryptography/v1";
    private static final long TOKEN_TTL_MS = 12L * 60L * 1000L;
    public static final int RSA_BITS = 4096;

    private final RcapiConnection connection;
    private final SSLContext sslContext;
    /** One factory for the client so JDK keep-alive can reuse the mTLS socket. */
    private final SSLSocketFactory socketFactory;
    private final String userKeyFileText;
    /** Token and issue time move together so a reader cannot see a half-updated pair. */
    private volatile TokenSession session;
    /** Last login failure; reused so a second waiter does not sit through another connect timeout. */
    private RuntimeException lastLoginFailure;
    private long lastLoginFailureAt;
    private static final long LOGIN_FAILURE_REUSE_MS = 5_000L;
    private final Object loginLock = new Object();
    private final AtomicBoolean aborted = new AtomicBoolean();
    private final Set<HttpsURLConnection> inFlight = ConcurrentHashMap.newKeySet();
    /** Serializes login HTTP without holding {@link #loginLock} across the network call. */
    private boolean loginInProgress;

    public RcapiClient(RcapiConnection connection) {
        connection.requireComplete();
        this.connection = connection;
        this.sslContext = buildSslContext(connection);
        this.socketFactory = this.sslContext.getSocketFactory();
        try {
            this.userKeyFileText = new String(
                    Files.readAllBytes(Paths.get(connection.userKeyFilePath)), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read HSM user key file " + connection.userKeyFilePath, e);
        }
    }

    public void login() {
        ensureToken();
    }

    public void logout() {
        TokenSession current = session;
        session = null;
        if (current == null || current.token == null || aborted.get()) {
            return;
        }
        try {
            execute("POST", "/users/logout", null, current.token, false);
        } catch (RuntimeException e) {
            LOGGER.warn("RCAPI logout failed: {}", e.getMessage());
        }
    }

    /**
     * Drop the session immediately. Account switch must not wait for in-flight
     * HSM calls to finish. Logout waits until those client calls have left the
     * in-flight set, so the server is not asked to revoke a token while it is
     * still handling the disconnected sign or decrypt.
     */
    public void abort() {
        // Mark aborted and drop in-flight sockets first. Login HTTP must not keep
        // loginLock, or an account switch waits for the connect/read timeout.
        aborted.set(true);
        for (HttpsURLConnection currentConnection : inFlight) {
            currentConnection.disconnect();
        }
        TokenSession current;
        synchronized (loginLock) {
            current = session;
            session = null;
            loginLock.notifyAll();
        }
        if (current != null && current.token != null) {
            final String tokenToRevoke = current.token;
            Thread logout = new Thread(new Runnable() {
                @Override
                public void run() {
                    waitForInFlight(5_000L);
                    try {
                        execute("POST", "/users/logout", null, tokenToRevoke, true);
                    } catch (RuntimeException e) {
                        LOGGER.warn("RCAPI logout after abort failed: {}", e.getMessage());
                    }
                }
            }, "rcapi-logout");
            logout.setDaemon(true);
            logout.start();
        }
    }

    private void waitForInFlight(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!inFlight.isEmpty() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(20L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    public static final class RsaKeyIds {
        public final String privateKeyUuid;
        public final String publicKeyName;

        public RsaKeyIds(String privateKeyUuid, String publicKeyName) {
            this.privateKeyUuid = privateKeyUuid;
            this.publicKeyName = publicKeyName;
        }
    }

    /** Generates an RSA pair. The private key stays in the HSM. */
    public RsaKeyIds generateRsaKey(String name, int bits) {
        JSONObject parameters = new JSONObject();
        parameters.put("schemeType", "RSA");
        parameters.put("keyLength", bits);
        JSONObject usage = new JSONObject();
        usage.put("sign", true);
        usage.put("verify", true);
        usage.put("encrypt", true);
        usage.put("decrypt", true);
        usage.put("wrap", true);
        usage.put("unwrap", true);
        usage.put("derive", false);
        JSONObject exportPolicy = new JSONObject();
        exportPolicy.put("allowWrappedExport", false);
        JSONObject body = new JSONObject();
        body.put("name", name);
        body.put("parameters", parameters);
        body.put("usage", usage);
        body.put("exportPolicy", exportPolicy);
        JSONObject response = request("POST", "/keys", body, true);
        return new RsaKeyIds(
                response.getJSONObject("privateKey").getString("uuid"),
                response.getJSONObject("publicKey").getString("name"));
    }

    public byte[] signRsaSha256(String privateKeyUuid, byte[] message) {
        JSONObject scheme = new JSONObject();
        scheme.put("schemeType", "RSA");
        scheme.put("padding", "PKCS1");
        scheme.put("hashAlgorithm", "SHA256");
        scheme.put("isPreHashed", false);
        JSONObject body = new JSONObject();
        body.put("message", Base64.getEncoder().encodeToString(message));
        body.put("scheme", scheme);
        JSONObject response = request("POST", "/keys/" + privateKeyUuid + "/sign", body, true);
        return Base64.getDecoder().decode(response.getJSONObject("signature").getString("data"));
    }

    public byte[] decryptRsa(String privateKeyUuid, byte[] ciphertext, String paddingJson) {
        JSONObject padding = new JSONObject(paddingJson);
        JSONObject cipherText = new JSONObject();
        cipherText.put("cipherTextType", "RSA");
        cipherText.put("padding", padding);
        cipherText.put("data", Base64.getEncoder().encodeToString(ciphertext));
        JSONObject body = new JSONObject();
        body.put("cipherText", cipherText);
        JSONObject response = request("POST", "/keys/" + privateKeyUuid + "/decrypt", body, true);
        return Base64.getDecoder().decode(response.getString("plaintext"));
    }

    @Override
    public void close() {
        abort();
    }

    private String ensureToken() {
        if (aborted.get()) {
            throw sessionClosed();
        }
        TokenSession current = session;
        if (tokenValid(current)) {
            return current.token;
        }
        synchronized (loginLock) {
            while (loginInProgress) {
                try {
                    loginLock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw sessionClosed();
                }
                if (aborted.get()) {
                    throw sessionClosed();
                }
                current = session;
                if (tokenValid(current)) {
                    return current.token;
                }
            }
            if (aborted.get()) {
                throw sessionClosed();
            }
            current = session;
            if (tokenValid(current)) {
                return current.token;
            }
            if (lastLoginFailure != null
                    && System.currentTimeMillis() - lastLoginFailureAt < LOGIN_FAILURE_REUSE_MS) {
                throw new IllegalStateException(lastLoginFailure.getMessage(), lastLoginFailure);
            }
            loginInProgress = true;
        }
        JSONObject credentials = new JSONObject();
        credentials.put("keyFile", userKeyFileText);
        credentials.put("type", "RAW");
        JSONObject body = new JSONObject();
        body.put("username", connection.username);
        body.put("credentials", credentials);
        body.put("passphrase", "");
        try {
            JSONObject response = execute("POST", "/users/login", body, null, false);
            String token = response.getString("token");
            boolean abandoned;
            synchronized (loginLock) {
                abandoned = aborted.get();
                if (!abandoned) {
                    session = new TokenSession(token, System.currentTimeMillis());
                    lastLoginFailure = null;
                    LOGGER.info("RCAPI login succeeded for user {}", connection.username);
                    return token;
                }
            }
            // Logout stays outside loginLock so abort() is not blocked on the
            // connect/read timeout of this leftover token revoke.
            final String abandonedToken = token;
            Thread logout = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        execute("POST", "/users/logout", null, abandonedToken, true);
                    } catch (RuntimeException logoutError) {
                        LOGGER.warn("RCAPI logout after aborted login failed: {}", logoutError.getMessage());
                    }
                }
            }, "rcapi-logout-aborted-login");
            logout.setDaemon(true);
            logout.start();
            throw sessionClosed();
        } catch (RuntimeException e) {
            synchronized (loginLock) {
                lastLoginFailure = e;
                lastLoginFailureAt = System.currentTimeMillis();
            }
            throw e;
        } finally {
            synchronized (loginLock) {
                loginInProgress = false;
                loginLock.notifyAll();
            }
        }
    }

    private static boolean tokenValid(TokenSession current) {
        return current != null
                && current.token != null
                && System.currentTimeMillis() - current.obtainedAt <= TOKEN_TTL_MS;
    }

    private void clearTokenIfCurrent(String usedToken) {
        if (usedToken == null) {
            return;
        }
        synchronized (loginLock) {
            TokenSession current = session;
            if (current != null && usedToken.equals(current.token)) {
                session = null;
            }
        }
    }

    /**
     * Sign and decrypt run concurrently. Only login/token refresh is serialized.
     */
    private JSONObject request(String method, String path, JSONObject body, boolean authenticated) {
        RuntimeException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (aborted.get()) {
                throw sessionClosed();
            }
            String usedToken = null;
            if (authenticated) {
                usedToken = ensureToken();
            }
            try {
                return execute(method, path, body, usedToken, false);
            } catch (RcapiAuthException auth) {
                clearTokenIfCurrent(usedToken);
                last = auth;
                if (!authenticated || attempt == 1) {
                    throw auth;
                }
            }
        }
        throw last;
    }

    private JSONObject execute(String method, String path, JSONObject body, String bearerToken, boolean afterAbort) {
        HttpsURLConnection connection = null;
        boolean reuse = false;
        try {
            URL url = new URL(apiBase() + path);
            connection = (HttpsURLConnection) url.openConnection();
            inFlight.add(connection);
            if (!afterAbort && aborted.get()) {
                connection.disconnect();
                throw sessionClosed();
            }
            // Same factory instance on every call so HttpURLConnection can reuse the mTLS socket.
            connection.setSSLSocketFactory(socketFactory);
            // Default: JVM hostname verification. Opt in to skip only for PoC
            // (server cert SAN is often "localhost" while the URL is an IP).
            if (this.connection.tlsInsecureHostname) {
                connection.setHostnameVerifier(new HostnameVerifier() {
                    @Override
                    public boolean verify(String hostname, javax.net.ssl.SSLSession session) {
                        return true;
                    }
                });
            }
            connection.setConnectTimeout(8_000);
            // Login/logout should fail quickly if the host accepts TCP but never answers.
            // Decrypt and sign keep the longer timeout for HSM work.
            boolean sessionCall = "/users/login".equals(path) || "/users/logout".equals(path);
            connection.setReadTimeout(sessionCall ? 20_000 : 180_000);
            connection.setRequestMethod(method);
            connection.setRequestProperty("Accept", "application/json");
            if (bearerToken != null) {
                connection.setRequestProperty("Authorization", "Bearer " + bearerToken);
            } else if (!"/users/login".equals(path) && !afterAbort) {
                throw new IllegalStateException("RCAPI authentication failed: missing token");
            }
            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
            }
            // connect() after timeouts and headers. Re-check abort before the body goes out.
            connection.connect();
            if (!afterAbort && aborted.get()) {
                connection.disconnect();
                throw sessionClosed();
            }
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                OutputStream out = connection.getOutputStream();
                out.write(bytes);
                out.close();
            }
            int status = connection.getResponseCode();
            String text = readBody(status >= 400 ? connection.getErrorStream() : connection.getInputStream());
            if (!afterAbort && aborted.get()) {
                throw sessionClosed();
            }
            if (status == 401) {
                reuse = true;
                throw new RcapiAuthException("RCAPI authentication failed (" + status + "): " + text);
            }
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("RCAPI " + method + " " + path + " failed (" + status + "): " + text);
            }
            reuse = true;
            if (text == null || text.isEmpty()) {
                return new JSONObject();
            }
            return new JSONObject(text);
        } catch (RcapiAuthException e) {
            if (!afterAbort && aborted.get()) {
                throw sessionClosed();
            }
            throw e;
        } catch (RuntimeException e) {
            if (!afterAbort && aborted.get() && !isSessionClosed(e)) {
                throw sessionClosed();
            }
            throw e;
        } catch (Exception e) {
            if (!afterAbort && aborted.get()) {
                throw sessionClosed();
            }
            throw new IllegalStateException("RCAPI " + method + " " + path + " failed: " + e.getMessage(), e);
        } finally {
            if (connection != null) {
                inFlight.remove(connection);
            }
            // Keep-alive: a fully consumed HTTP/1.1 response can reuse the mTLS socket.
            if (connection != null && !reuse) {
                connection.disconnect();
            }
        }
    }

    private static boolean isSessionClosed(RuntimeException e) {
        return e.getMessage() != null && e.getMessage().contains("RCAPI session closed");
    }

    private static IllegalStateException sessionClosed() {
        return new IllegalStateException("RCAPI session closed");
    }

    private String apiBase() {
        String base = connection.baseUrl;
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + API_PREFIX;
    }

    private static String readBody(InputStream in) throws Exception {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        while ((n = in.read(chunk)) >= 0) {
            buffer.write(chunk, 0, n);
        }
        in.close();
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
    }

    private static SSLContext buildSslContext(RcapiConnection connection) {
        try {
            if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
                Security.addProvider(new BouncyCastleProvider());
            }
            CertificateFactory certificates = CertificateFactory.getInstance("X.509");
            Certificate ca;
            Certificate clientCert;
            try (FileInputStream caIn = new FileInputStream(connection.caCertPath)) {
                ca = certificates.generateCertificate(caIn);
            }
            try (FileInputStream certIn = new FileInputStream(connection.clientCertPath)) {
                clientCert = certificates.generateCertificate(certIn);
            }
            PrivateKey clientKey = loadPrivateKey(connection.clientKeyPath);

            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            trust.setCertificateEntry("rcapi-ca", ca);
            TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManagers.init(trust);

            KeyStore keys = KeyStore.getInstance("PKCS12");
            keys.load(null, null);
            char[] password = "rcapi".toCharArray();
            keys.setKeyEntry("rcapi-client", clientKey, password, new Certificate[] {clientCert});
            KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagers.init(keys, password);

            // RCAPI accepts TLS 1.3 only. Ask for that protocol explicitly: some
            // Java 8 builds include TLS 1.3 but leave it off the default "TLS" client.
            SSLContext context;
            try {
                context = SSLContext.getInstance("TLSv1.3");
            } catch (java.security.NoSuchAlgorithmException tls13Missing) {
                context = SSLContext.getInstance("TLS");
            }
            context.init(keyManagers.getKeyManagers(), trustManagers.getTrustManagers(), new SecureRandom());
            return context;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot build RCAPI TLS context: " + e.getMessage(), e);
        }
    }

    private static PrivateKey loadPrivateKey(String path) throws Exception {
        try (PEMParser parser = new PEMParser(new FileReader(path))) {
            Object object = parser.readObject();
            JcaPEMKeyConverter converter = new JcaPEMKeyConverter().setProvider(BouncyCastleProvider.PROVIDER_NAME);
            if (object instanceof PEMKeyPair) {
                return converter.getKeyPair((PEMKeyPair) object).getPrivate();
            }
            if (object instanceof PrivateKeyInfo) {
                return converter.getPrivateKey((PrivateKeyInfo) object);
            }
            throw new IllegalArgumentException("Unsupported private key PEM: " + path);
        }
    }

    private static final class TokenSession {
        final String token;
        final long obtainedAt;

        TokenSession(String token, long obtainedAt) {
            this.token = token;
            this.obtainedAt = obtainedAt;
        }
    }

    private static final class RcapiAuthException extends IllegalStateException {
        RcapiAuthException(String message) {
            super(message);
        }
    }
}
