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

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class RcapiAccountLocalPathTests {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void resolvesRelativeNamesInsideAccountDir() throws Exception {
        Path account = temp.newFolder("google.rsa.rcapi.alice222").toPath();
        write(account.resolve("alice-utimaco-access.key"), "login-key");
        write(account.resolve(RcapiConnection.DEFAULT_CA_CERT_FILE), "ca");
        write(account.resolve(RcapiConnection.DEFAULT_CLIENT_CERT_FILE), "cert");
        write(account.resolve(RcapiConnection.DEFAULT_CLIENT_KEY_FILE), "key");

        Properties props = new Properties();
        props.setProperty(RcapiConnection.PROP_BASE_URL, "https://rcapi.example:8443");
        props.setProperty(RcapiConnection.PROP_CA_CERT, RcapiConnection.DEFAULT_CA_CERT_FILE);
        props.setProperty(RcapiConnection.PROP_CLIENT_CERT, RcapiConnection.DEFAULT_CLIENT_CERT_FILE);
        props.setProperty(RcapiConnection.PROP_CLIENT_KEY, RcapiConnection.DEFAULT_CLIENT_KEY_FILE);
        props.setProperty(RcapiConnection.PROP_USERNAME, "alice");
        props.setProperty(RcapiConnection.PROP_USER_KEY_FILE, "alice-utimaco-access.key");

        RcapiConnection connection = RcapiConnection.fromProperties(props, account);
        connection.requireFilesExist();
        assertEquals("alice", connection.username);
        assertTrue(connection.userKeyFilePath.endsWith("alice-utimaco-access.key"));
        assertTrue(connection.caCertPath.endsWith(RcapiConnection.DEFAULT_CA_CERT_FILE));
        assertTrue(connection.userKeyFilePath.startsWith(account.toAbsolutePath().normalize().toString()));
    }

    @Test
    public void absoluteConfiguredPathIsReducedToAccountLocalName() throws Exception {
        Path account = temp.newFolder("acct").toPath();
        write(account.resolve("login.key"), "login-key");
        write(account.resolve(RcapiConnection.DEFAULT_CA_CERT_FILE), "ca");
        write(account.resolve(RcapiConnection.DEFAULT_CLIENT_CERT_FILE), "cert");
        write(account.resolve(RcapiConnection.DEFAULT_CLIENT_KEY_FILE), "key");

        Properties props = new Properties();
        props.setProperty(RcapiConnection.PROP_BASE_URL, "https://rcapi.example:8443");
        props.setProperty(RcapiConnection.PROP_CA_CERT, RcapiConnection.DEFAULT_CA_CERT_FILE);
        props.setProperty(RcapiConnection.PROP_CLIENT_CERT, RcapiConnection.DEFAULT_CLIENT_CERT_FILE);
        props.setProperty(RcapiConnection.PROP_CLIENT_KEY, RcapiConnection.DEFAULT_CLIENT_KEY_FILE);
        props.setProperty(RcapiConnection.PROP_USERNAME, "alice");
        // Gateway must not follow /secret/login.key — only accountDir/login.key.
        props.setProperty(RcapiConnection.PROP_USER_KEY_FILE, "/secret/login.key");

        RcapiConnection connection = RcapiConnection.fromProperties(props, account);
        assertEquals(account.resolve("login.key").toAbsolutePath().normalize().toString(),
                connection.userKeyFilePath);
    }

    @Test
    public void rejectsMissingAccountDirectory() {
        try {
            RcapiConnection.resolveAccountCredential(null, "login.key",
                    RcapiConnection.DEFAULT_USER_KEY_FILE);
            fail("Expected missing account directory");
        } catch (IllegalStateException ex) {
            assertTrue(ex.getMessage(), ex.getMessage().contains("account directory"));
        }
    }

    @Test
    public void accountLocalFileNameKeepsBareNameAndStripsDirectories() {
        assertEquals("alice-utimaco-access.key",
                RcapiConnection.accountLocalFileName("alice-utimaco-access.key",
                        RcapiConnection.DEFAULT_USER_KEY_FILE));
        assertEquals("login.key",
                RcapiConnection.accountLocalFileName("/secret/login.key",
                        RcapiConnection.DEFAULT_USER_KEY_FILE));
        assertEquals(RcapiConnection.DEFAULT_USER_KEY_FILE,
                RcapiConnection.accountLocalFileName("  ", RcapiConnection.DEFAULT_USER_KEY_FILE));
    }

    private static void write(Path path, String text) throws Exception {
        Files.write(path, text.getBytes(StandardCharsets.UTF_8));
    }
}
