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
import com.altastata.utils.Throwables;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * RCAPI host down / unreachable: login must fail with a message the Desktop UI can show,
 * abandon the session, and not sit on the old 30s connect timeout.
 *
 * <p>Uses the local Desktop account {@code google2.rsa.rcapi.catrina777} when present.
 * Skips when that package is missing so CI stays green.
 */
public class RcapiDownHostLoginTests {

    private static final File LIVE_ACCOUNT = resolveLiveAccount();

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void clientLoginToClosedPortFailsFastWithRcapiMessage() throws Exception {
        File accountDir = copyLiveAccount();
        rewriteBaseUrl(accountDir, "https://127.0.0.1:1");

        RcapiClient client = new RcapiClient(connectionFrom(accountDir));
        long started = System.currentTimeMillis();
        try {
            client.login();
            fail("RCAPI login to a closed port must fail");
        } catch (RuntimeException ex) {
            long elapsed = System.currentTimeMillis() - started;
            assertRcapiLoginFailure(ex);
            assertTrue("closed-port login should fail well under the old 30s hang, took " + elapsed + "ms",
                    elapsed < 8_000L);
        } finally {
            client.close();
        }
    }

    @Test
    public void clientLoginToBlackholeTimesOutAroundEightSeconds() throws Exception {
        assumeTestNetTimesOut();
        File accountDir = copyLiveAccount();
        rewriteBaseUrl(accountDir, "https://192.0.2.1:8443");

        RcapiClient client = new RcapiClient(connectionFrom(accountDir));
        long started = System.currentTimeMillis();
        try {
            client.login();
            fail("RCAPI login to TEST-NET must fail");
        } catch (RuntimeException ex) {
            long elapsed = System.currentTimeMillis() - started;
            assertRcapiLoginFailure(ex);
            assertTrue("connect timeout should stay under the old 30s hang, took " + elapsed + "ms",
                    elapsed < 20_000L);
        } finally {
            client.close();
        }
    }

    @Test
    public void concurrentLoginsShareOneConnectTimeout() throws Exception {
        assumeTestNetTimesOut();
        File accountDir = copyLiveAccount();
        rewriteBaseUrl(accountDir, "https://192.0.2.1:8443");

        final RcapiClient client = new RcapiClient(connectionFrom(accountDir));
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(2);
        final AtomicInteger failures = new AtomicInteger();
        final AtomicReference<String> message = new AtomicReference<String>();
        Runnable login = new Runnable() {
            @Override
            public void run() {
                try {
                    start.await();
                    client.login();
                } catch (Throwable ex) {
                    failures.incrementAndGet();
                    message.set(Throwables.userFacingMessage(ex));
                } finally {
                    done.countDown();
                }
            }
        };
        Thread first = new Thread(login, "rcapi-login-1");
        Thread second = new Thread(login, "rcapi-login-2");
        first.start();
        second.start();
        long started = System.currentTimeMillis();
        start.countDown();
        assertTrue("concurrent RCAPI logins did not finish", done.await(20, java.util.concurrent.TimeUnit.SECONDS));
        long elapsed = System.currentTimeMillis() - started;
        client.close();
        assertEquals(2, failures.get());
        assertNotNull(message.get());
        assertTrue(message.get().contains("RCAPI POST /users/login failed"));
        assertTrue("second waiter must not add another 8s timeout, took " + elapsed + "ms",
                elapsed < 14_000L);
    }

    @Test
    public void accountLoadWhenLiveRcapiHostIsDownSurfacesMessageAndAbandonsSession() throws Exception {
        File accountDir = liveAccountOrSkip();
        URI base = liveBaseUrl(accountDir);
        Assume.assumeFalse("Live RCAPI host is reachable; skip down-host login",
                tcpReachable(base.getHost(), portOf(base), 2_000));

        Account account = new Account();
        long started = System.currentTimeMillis();
        try {
            account.loadAccountProperties(accountDir.getAbsolutePath());
            fail("RCAPI account load must fail while the HSM host is down");
        } catch (Throwable ex) {
            long elapsed = System.currentTimeMillis() - started;
            assertFalse("Google reflective init must not leak InvocationTargetException",
                    ex instanceof InvocationTargetException);
            assertNotNull("login failure must carry a UI message", ex.getMessage());
            assertFalse(ex.getMessage().trim().isEmpty());
            assertTrue(Throwables.userFacingMessage(ex).contains("RCAPI"));
            assertTrue("Desktop login must fail without the old 30s hang, took " + elapsed + "ms",
                    elapsed < 20_000L);
        }

        assertFalse("failed RCAPI login must abandon the session", account.isPasswordSet());

        try {
            account.loadAccountProperties(accountDir.getAbsolutePath());
            fail("second RCAPI login while the host is down must also fail");
        } catch (Throwable retry) {
            assertTrue(Throwables.userFacingMessage(retry).contains("RCAPI"));
            assertFalse(retry instanceof InvocationTargetException);
        }
        assertFalse(account.isPasswordSet());
    }

    private static File resolveLiveAccount() {
        File accounts = new File(System.getProperty("user.home"), ".altastata/accounts");
        File current = new File(accounts, "google2.rsa.rcapi.catrina777");
        if (current.isDirectory()) {
            return current;
        }
        return new File(accounts, "google.rsa.rcapi.alice222");
    }

    private static File liveAccountOrSkip() {
        Assume.assumeTrue("Local RCAPI account package is missing: " + LIVE_ACCOUNT,
                LIVE_ACCOUNT.isDirectory() && hasUserProperties(LIVE_ACCOUNT));
        return LIVE_ACCOUNT;
    }

    private static boolean hasUserProperties(File accountDir) {
        File[] files = accountDir.listFiles();
        if (files == null) {
            return false;
        }
        for (File file : files) {
            if (file.getName().endsWith("user.properties")) {
                return true;
            }
        }
        return false;
    }

    private File copyLiveAccount() throws Exception {
        File source = liveAccountOrSkip();
        File dest = temp.newFolder(source.getName());
        File[] files = source.listFiles();
        if (files == null) {
            fail("Cannot list " + source);
        }
        for (File file : files) {
            if (file.isFile()) {
                Files.copy(file.toPath(), new File(dest, file.getName()).toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
            }
        }
        return dest;
    }

    private static RcapiConnection connectionFrom(File accountDir) throws Exception {
        Properties properties = loadProperties(accountDir);
        RcapiConnection connection = RcapiConnection.fromProperties(properties, accountDir.toPath());
        connection.requireFilesExist();
        return connection;
    }

    private static void rewriteBaseUrl(File accountDir, String baseUrl) throws Exception {
        File propsFile = propertiesFile(accountDir);
        Properties properties = new Properties();
        try (FileInputStream in = new FileInputStream(propsFile)) {
            properties.load(in);
        }
        properties.setProperty(RcapiConnection.PROP_BASE_URL, baseUrl);
        try (FileOutputStream out = new FileOutputStream(propsFile)) {
            properties.store(out, null);
        }
        File ciso = new File(accountDir, RcapiConnection.CISO_PROPERTIES_FILE);
        if (ciso.isFile()) {
            Properties cisoProps = new Properties();
            try (FileInputStream in = new FileInputStream(ciso)) {
                cisoProps.load(in);
            }
            cisoProps.setProperty(RcapiConnection.PROP_BASE_URL, baseUrl);
            try (FileOutputStream out = new FileOutputStream(ciso)) {
                cisoProps.store(out, null);
            }
        }
    }

    private static Properties loadProperties(File accountDir) throws Exception {
        Properties properties = new Properties();
        try (FileInputStream in = new FileInputStream(propertiesFile(accountDir))) {
            properties.load(in);
        }
        RcapiConnection.overlayCisoProperties(properties, accountDir.toPath());
        return properties;
    }

    private static File propertiesFile(File accountDir) {
        File[] files = accountDir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.getName().endsWith("user.properties")) {
                    return file;
                }
            }
        }
        throw new IllegalStateException("No *user.properties in " + accountDir);
    }

    private static URI liveBaseUrl(File accountDir) throws Exception {
        return URI.create(loadProperties(accountDir).getProperty(RcapiConnection.PROP_BASE_URL));
    }

    private static int portOf(URI uri) {
        return uri.getPort() > 0 ? uri.getPort() : 443;
    }

    private static void assumeTestNetTimesOut() {
        long started = System.currentTimeMillis();
        boolean reachable = tcpReachable("192.0.2.1", 8443, 2_000);
        long elapsed = System.currentTimeMillis() - started;
        Assume.assumeFalse("TEST-NET is reachable on this network", reachable);
        Assume.assumeTrue("TEST-NET failed immediately on this network; skip timeout check",
                elapsed >= 1_500L);
    }

    private static boolean tcpReachable(String host, int port, int timeoutMs) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static void assertRcapiLoginFailure(Throwable ex) {
        String message = Throwables.userFacingMessage(ex);
        assertNotNull(message);
        assertTrue("expected RCAPI login failure, got: " + message,
                message.contains("RCAPI POST /users/login failed"));
        assertFalse("UI must not receive a blank reflective wrapper",
                "InvocationTargetException".equals(message));
    }
}
