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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Security;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Date;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Offline {@link RcapiClient} checks against a local mTLS server: keep-alive,
 * parallel signs, 401 re-login, and abort classification.
 */
public class RcapiOfflineClientTests {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private HttpsServer server;
    private ExecutorService serverPool;
    private RcapiConnection connection;
    private RcapiClient client;
    private final AtomicInteger logins = new AtomicInteger();
    private final AtomicInteger signs = new AtomicInteger();
    private final AtomicReference<String> currentToken = new AtomicReference<String>();
    private final AtomicBoolean rejectFirstToken = new AtomicBoolean();
    private final AtomicInteger signDelayMs = new AtomicInteger();
    private final AtomicInteger loginDelayMs = new AtomicInteger();
    private final AtomicInteger logoutDelayMs = new AtomicInteger();
    private final Set<Integer> remotePorts = ConcurrentHashMap.newKeySet();
    private CountDownLatch signStarted = new CountDownLatch(1);
    private CountDownLatch loginStarted = new CountDownLatch(1);
    private CountDownLatch logoutStarted = new CountDownLatch(1);

    @Before
    public void startServerAndClient() throws Exception {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
        Path dir = temp.newFolder("rcapi-offline").toPath();
        KeyPair serverKeys = rsa();
        KeyPair clientKeys = rsa();
        X509Certificate serverCert = selfSigned(serverKeys, "CN=localhost");
        X509Certificate clientCert = selfSigned(clientKeys, "CN=rcapi-client");
        writePem(dir.resolve("rcapi-ca.crt"), serverCert);
        writePem(dir.resolve("rcapi-client.crt"), clientCert);
        writePem(dir.resolve("rcapi-client.key"), clientKeys.getPrivate());
        Files.write(dir.resolve("rcapi-user.key"), "login-key".getBytes(StandardCharsets.UTF_8));

        SSLContext serverSsl = serverSsl(serverKeys, serverCert, clientCert);
        server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverSsl) {
            @Override
            public void configure(HttpsParameters params) {
                SSLParameters ssl = getSSLContext().getDefaultSSLParameters();
                ssl.setNeedClientAuth(true);
                params.setSSLParameters(ssl);
            }
        });
        serverPool = Executors.newCachedThreadPool();
        server.setExecutor(serverPool);
        server.createContext("/hsm/cryptography/v1", this::handle);
        server.start();

        loginStarted = new CountDownLatch(1);
        logoutStarted = new CountDownLatch(1);
        signStarted = new CountDownLatch(1);
        loginDelayMs.set(0);
        logoutDelayMs.set(0);
        signDelayMs.set(0);
        connection = new RcapiConnection(
                "https://127.0.0.1:" + server.getAddress().getPort(),
                dir.resolve("rcapi-ca.crt").toString(),
                dir.resolve("rcapi-client.crt").toString(),
                dir.resolve("rcapi-client.key").toString(),
                "alice",
                dir.resolve("rcapi-user.key").toString(),
                false);
        client = new RcapiClient(connection);
    }

    @After
    public void stop() {
        if (client != null) {
            client.abort();
        }
        if (server != null) {
            server.stop(0);
        }
        if (serverPool != null) {
            serverPool.shutdownNow();
        }
    }

    @Test
    public void sequentialSignsReuseOneSocket() throws Exception {
        client.login();
        for (int i = 0; i < 5; i++) {
            byte[] signature = client.signRsaSha256("key-1", "keep-alive".getBytes(StandardCharsets.UTF_8));
            assertTrue(signature.length > 0);
        }
        assertEquals(1, logins.get());
        assertEquals("keep-alive should reuse one client port, got " + remotePorts, 1, remotePorts.size());
    }

    @Test
    public void concurrentSignsShareOneLogin() throws Exception {
        client.login();
        final int n = 8;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(n);
        final AtomicInteger ok = new AtomicInteger();
        final AtomicReference<Throwable> error = new AtomicReference<Throwable>();
        for (int i = 0; i < n; i++) {
            Thread thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        start.await();
                        byte[] signature = client.signRsaSha256(
                                "key-1", "parallel".getBytes(StandardCharsets.UTF_8));
                        if (signature != null && signature.length > 0) {
                            ok.incrementAndGet();
                        }
                    } catch (Throwable t) {
                        error.compareAndSet(null, t);
                    } finally {
                        done.countDown();
                    }
                }
            }, "offline-parallel-sign");
            thread.start();
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS));
        if (error.get() != null) {
            fail("parallel offline sign failed: " + error.get().getMessage());
        }
        assertEquals(n, ok.get());
        assertEquals(1, logins.get());
        assertEquals(n, signs.get());
    }

    @Test
    public void staleUnauthorizedClearsOnlyTheUsedToken() throws Exception {
        rejectFirstToken.set(true);
        byte[] signature = client.signRsaSha256("key-1", "relogin".getBytes(StandardCharsets.UTF_8));
        assertTrue(signature.length > 0);
        assertEquals(2, logins.get());
    }

    @Test
    public void abortDuringSignSurfacesSessionClosed() throws Exception {
        signDelayMs.set(1500);
        client.login();
        final AtomicReference<Throwable> error = new AtomicReference<Throwable>();
        Thread signer = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    client.signRsaSha256("key-1", "abort".getBytes(StandardCharsets.UTF_8));
                } catch (Throwable t) {
                    error.set(t);
                }
            }
        }, "offline-abort-sign");
        signer.start();
        assertTrue("sign request should reach the server", signStarted.await(5, TimeUnit.SECONDS));
        client.abort();
        signer.join(5_000L);
        assertTrue("aborted sign thread should stop", !signer.isAlive());
        assertNotNull("aborted sign must fail", error.get());
        assertTrue("abort must surface RCAPI session closed, got: " + error.get().getMessage(),
                containsSessionClosed(error.get()));
    }

    @Test
    public void abortDuringLoginDoesNotWaitForLoginTimeout() throws Exception {
        loginDelayMs.set(4000);
        final AtomicReference<Throwable> error = new AtomicReference<Throwable>();
        Thread login = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    client.login();
                } catch (Throwable t) {
                    error.set(t);
                }
            }
        }, "offline-abort-login");
        login.start();
        assertTrue("login request should reach the server", loginStarted.await(5, TimeUnit.SECONDS));
        long started = System.currentTimeMillis();
        client.abort();
        long elapsed = System.currentTimeMillis() - started;
        login.join(5_000L);
        assertTrue("abort during login must return quickly, waited " + elapsed + " ms", elapsed < 1500L);
        assertTrue("aborted login thread should stop", !login.isAlive());
        assertNotNull("aborted login must fail", error.get());
        assertTrue("abort must surface RCAPI session closed, got: " + error.get().getMessage(),
                containsSessionClosed(error.get()));
    }

    @Test
    public void abortAfterLoginDoesNotWaitForLogoutTimeout() throws Exception {
        client.login();
        logoutDelayMs.set(4000);
        logoutStarted = new CountDownLatch(1);
        long started = System.currentTimeMillis();
        client.abort();
        long elapsed = System.currentTimeMillis() - started;
        assertTrue("abort must not wait for logout, waited " + elapsed + " ms", elapsed < 1500L);
        assertTrue("abort should start logout", logoutStarted.await(2, TimeUnit.SECONDS));
    }

    private void handle(HttpExchange exchange) {
        try {
            remotePorts.add(exchange.getRemoteAddress().getPort());
            String path = exchange.getRequestURI().getPath();
            drain(exchange.getRequestBody());
            if (path.endsWith("/users/login")) {
                loginStarted.countDown();
                int delay = loginDelayMs.get();
                if (delay > 0) {
                    Thread.sleep(delay);
                }
                int n = logins.incrementAndGet();
                String token = "tok-" + n;
                currentToken.set(token);
                send(exchange, 200, "{\"token\":\"" + token + "\"}");
                return;
            }
            if (path.endsWith("/users/logout")) {
                logoutStarted.countDown();
                int delay = logoutDelayMs.get();
                if (delay > 0) {
                    Thread.sleep(delay);
                }
                send(exchange, 200, "{}");
                return;
            }
            if (path.contains("/sign")) {
                signStarted.countDown();
                int delay = signDelayMs.get();
                if (delay > 0) {
                    Thread.sleep(delay);
                }
                String auth = exchange.getRequestHeaders().getFirst("Authorization");
                String expected = currentToken.get();
                boolean firstToken = expected != null && expected.equals("tok-1");
                if (auth == null || expected == null || !auth.equals("Bearer " + expected)
                        || (rejectFirstToken.get() && firstToken)) {
                    send(exchange, 401, "{\"error\":\"unauthorized\"}");
                    return;
                }
                signs.incrementAndGet();
                String data = Base64.getEncoder().encodeToString("sig".getBytes(StandardCharsets.UTF_8));
                send(exchange, 200, "{\"signature\":{\"data\":\"" + data + "\"}}");
                return;
            }
            send(exchange, 404, "{\"error\":\"missing\"}");
        } catch (Exception e) {
            try {
                send(exchange, 500, "{\"error\":\"server\"}");
            } catch (Exception ignored) {
            }
        } finally {
            exchange.close();
        }
    }

    private static boolean containsSessionClosed(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current.getMessage() != null && current.getMessage().contains("RCAPI session closed")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static void send(HttpExchange exchange, int status, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        OutputStream out = exchange.getResponseBody();
        out.write(bytes);
        out.close();
    }

    private static void drain(InputStream in) throws Exception {
        if (in == null) {
            return;
        }
        byte[] chunk = new byte[1024];
        while (in.read(chunk) >= 0) {
            // consume so the client can reuse the connection
        }
        in.close();
    }

    private static SSLContext serverSsl(KeyPair serverKeys, X509Certificate serverCert, X509Certificate clientCert)
            throws Exception {
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(null, null);
        char[] password = "rcapi".toCharArray();
        keys.setKeyEntry("server", serverKeys.getPrivate(), password, new Certificate[] {serverCert});
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, password);

        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        trust.setCertificateEntry("client", clientCert);
        TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(trust);

        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), trustManagers.getTrustManagers(), null);
        return context;
    }

    private static KeyPair rsa() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static X509Certificate selfSigned(KeyPair keys, String dn) throws Exception {
        long now = System.currentTimeMillis();
        X500Name name = new X500Name(dn);
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                name,
                BigInteger.valueOf(now),
                new Date(now - 3_600_000L),
                new Date(now + 86_400_000L),
                name,
                keys.getPublic());
        if (dn.contains("localhost")) {
            builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName[] {
                    new GeneralName(GeneralName.dNSName, "localhost"),
                    new GeneralName(GeneralName.iPAddress, "127.0.0.1")
            }));
        }
        ContentSigner signer = new JcaContentSignerBuilder("SHA256WithRSA").build(keys.getPrivate());
        return new JcaX509CertificateConverter()
                .setProvider(BouncyCastleProvider.PROVIDER_NAME)
                .getCertificate(builder.build(signer));
    }

    private static void writePem(Path path, Object object) throws Exception {
        FileWriter writer = new FileWriter(path.toFile());
        try {
            JcaPEMWriter pem = new JcaPEMWriter(writer);
            pem.writeObject(object);
            pem.close();
        } finally {
            writer.close();
        }
    }
}
