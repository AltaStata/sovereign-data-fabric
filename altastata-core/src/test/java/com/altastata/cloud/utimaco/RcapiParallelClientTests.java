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

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Live check that one {@link RcapiClient} can sign in parallel.
 * Skips when the local RCAPI account or host is missing.
 */
public class RcapiParallelClientTests {

    @Test
    public void concurrentSignsAllSucceed() throws Exception {
        LiveRcapi live = LiveRcapi.openOrSkip();
        RcapiClient client = live.client;
        try {
            client.login();
            final int n = 8;
            final CountDownLatch start = new CountDownLatch(1);
            final CountDownLatch done = new CountDownLatch(n);
            final AtomicInteger ok = new AtomicInteger();
            final AtomicReference<Throwable> error = new AtomicReference<Throwable>();
            List<Thread> threads = new ArrayList<Thread>();
            for (int i = 0; i < n; i++) {
                Thread thread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            start.await();
                            byte[] signature = client.signRsaSha256(
                                    live.keyUuid, "parallel-sign".getBytes(StandardCharsets.UTF_8));
                            if (signature != null && signature.length > 0) {
                                ok.incrementAndGet();
                            }
                        } catch (Throwable t) {
                            error.compareAndSet(null, t);
                        } finally {
                            done.countDown();
                        }
                    }
                }, "rcapi-parallel-sign");
                threads.add(thread);
                thread.start();
            }
            start.countDown();
            assertTrue("parallel RCAPI signs did not finish", done.await(30, TimeUnit.SECONDS));
            if (error.get() != null) {
                fail("parallel RCAPI sign failed: " + error.get().getMessage());
            }
            assertEquals(n, ok.get());
        } finally {
            client.close();
        }
    }

    @Test
    public void abortUnblocksInFlightSign() throws Exception {
        LiveRcapi live = LiveRcapi.openOrSkip();
        final RcapiClient client = live.client;
        client.login();
        final CountDownLatch started = new CountDownLatch(1);
        final AtomicReference<Throwable> error = new AtomicReference<Throwable>();
        Thread signer = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    started.countDown();
                    client.signRsaSha256(live.keyUuid, "abort-sign".getBytes(StandardCharsets.UTF_8));
                } catch (Throwable t) {
                    error.set(t);
                }
            }
        }, "rcapi-abort-sign");
        signer.start();
        assertTrue(started.await(2, TimeUnit.SECONDS));
        Thread.sleep(20L);
        long t0 = System.currentTimeMillis();
        client.abort();
        signer.join(5_000L);
        assertTrue("abort should finish the in-flight sign quickly",
                System.currentTimeMillis() - t0 < 5_000L);
        assertTrue("aborted sign thread should stop", !signer.isAlive());
        if (error.get() != null) {
            assertNotNull(error.get().getMessage());
            assertTrue("abort must surface RCAPI session closed, got: " + error.get().getMessage(),
                    error.get().getMessage().contains("RCAPI session closed")
                            || (error.get().getCause() != null
                            && error.get().getCause().getMessage() != null
                            && error.get().getCause().getMessage().contains("RCAPI session closed")));
        }
    }

    private static final class LiveRcapi {
        final RcapiClient client;
        final String keyUuid;

        LiveRcapi(RcapiClient client, String keyUuid) {
            this.client = client;
            this.keyUuid = keyUuid;
        }

        static LiveRcapi openOrSkip() throws Exception {
            File accountDir = new File(System.getProperty("user.home"),
                    ".altastata/accounts/google2.rsa.rcapi.catrina777");
            Assume.assumeTrue("Live RCAPI account is missing: " + accountDir, accountDir.isDirectory());
            Properties properties = new Properties();
            File propsFile = userProperties(accountDir);
            Assume.assumeTrue("Live RCAPI user.properties missing", propsFile != null);
            try (FileInputStream in = new FileInputStream(propsFile)) {
                properties.load(in);
            }
            RcapiConnection.overlayCisoProperties(properties, accountDir.toPath());
            String uuid = properties.getProperty(RcapiConnection.PROP_KEY_UUID, "").trim();
            Assume.assumeTrue("Live RCAPI key UUID missing", !uuid.isEmpty());
            RcapiConnection connection = RcapiConnection.fromProperties(properties, accountDir.toPath());
            try {
                connection.requireFilesExist();
            } catch (RuntimeException ex) {
                Assume.assumeNoException("Live RCAPI kit incomplete", ex);
            }
            Assume.assumeTrue("Live RCAPI needs TLS 1.3", tls13Available());
            return new LiveRcapi(new RcapiClient(connection), uuid);
        }

        private static File userProperties(File accountDir) {
            File[] files = accountDir.listFiles();
            if (files == null) {
                return null;
            }
            for (File file : files) {
                if (file.getName().endsWith("user.properties")) {
                    return file;
                }
            }
            return null;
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
}
