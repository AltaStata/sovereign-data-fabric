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

package com.altastata.api.accountsetup;

import com.altastata.cloud.utimaco.RcapiConnection;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class RcapiCisoKitTests {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void overlayWinsOverUserProperties() throws Exception {
        Path account = temp.newFolder("google.rsa.rcapi.alice").toPath();
        write(account.resolve("altastata-myorg-alice.user.properties"),
                "key-protection=RCAPI\nrcapi-username=legacy\nrcapi-base-url=https://legacy.example:8443\n");
        write(account.resolve(RcapiConnection.CISO_PROPERTIES_FILE),
                "rcapi-base-url=https://rcapi.example:8443\n"
                        + "rcapi-username=alice\n"
                        + "rcapi-key-uuid=00000000-0000-0000-0000-000000000000\n");

        Properties props = new Properties();
        props.setProperty("key-protection", "RCAPI");
        props.setProperty(RcapiConnection.PROP_USERNAME, "legacy");
        props.setProperty(RcapiConnection.PROP_BASE_URL, "https://legacy.example:8443");
        RcapiConnection.overlayCisoProperties(props, account);

        assertEquals("alice", props.getProperty(RcapiConnection.PROP_USERNAME));
        assertEquals("https://rcapi.example:8443", props.getProperty(RcapiConnection.PROP_BASE_URL));
        assertEquals("00000000-0000-0000-0000-000000000000", props.getProperty(RcapiConnection.PROP_KEY_UUID));
    }

    @Test
    public void overlayDropsStaleRcapiNamesFromUserProperties() throws Exception {
        Path account = temp.newFolder("google.rsa.rcapi.alice-stale").toPath();
        write(account.resolve(RcapiConnection.CISO_PROPERTIES_FILE),
                "rcapi-base-url=https://rcapi.example:8443\n"
                        + "rcapi-username=alice\n"
                        + "rcapi-key-uuid=00000000-0000-0000-0000-000000000000\n");

        Properties props = new Properties();
        props.setProperty("key-protection", "RCAPI");
        props.setProperty(RcapiConnection.PROP_USERNAME, "legacy");
        props.setProperty(RcapiConnection.PROP_USER_KEY_FILE, "alice-utimaco-access.key");
        RcapiConnection.overlayCisoProperties(props, account);

        assertEquals("alice", props.getProperty(RcapiConnection.PROP_USERNAME));
        assertNull(props.getProperty(RcapiConnection.PROP_USER_KEY_FILE));
    }

    @Test
    public void legacyUserPropertiesStayWhenCisoFileIsAbsent() throws Exception {
        Path account = temp.newFolder("legacy.rsa.rcapi.alice").toPath();
        Properties props = new Properties();
        props.setProperty("key-protection", "RCAPI");
        props.setProperty(RcapiConnection.PROP_USERNAME, "alice");
        props.setProperty(RcapiConnection.PROP_USER_KEY_FILE, "alice-utimaco-access.key");
        RcapiConnection.overlayCisoProperties(props, account);
        assertEquals("alice", props.getProperty(RcapiConnection.PROP_USERNAME));
        assertEquals("alice-utimaco-access.key", props.getProperty(RcapiConnection.PROP_USER_KEY_FILE));
    }

    @Test
    public void adminKitThenCisoZipKeepsBoth() throws Exception {
        Path adminDir = temp.newFolder("properties.google").toPath();
        Path properties = adminDir.resolve("altastata-myorg-alice.user.properties");
        write(properties, "myuser=alice\nkey-protection=RCAPI\nmetadata-encryption=RSA\n");
        write(adminDir.resolve("license.jwt"), "aaa.bbb.ccc");
        write(adminDir.resolve("org-ca.pem"), "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n");
        Path adminZip = AdminAccountKit.writeZipBesideProperties(properties);

        Path account = temp.newFolder("google.rsa.rcapi.alice2").toPath();
        AdminAccountKit.installZip(adminZip, account);
        RcapiCisoKit.installZip(writeCisoZip("alice.rcapi.zip"), account);

        assertTrue(Files.isRegularFile(account.resolve("altastata-myorg-alice.user.properties")));
        assertTrue(Files.isRegularFile(account.resolve("license.jwt")));
        assertTrue(Files.isRegularFile(account.resolve(RcapiConnection.CISO_PROPERTIES_FILE)));
        assertTrue(Files.isRegularFile(account.resolve(RcapiConnection.DEFAULT_USER_KEY_FILE)));
        Properties props = load(account.resolve("altastata-myorg-alice.user.properties"));
        RcapiConnection.overlayCisoProperties(props, account);
        writeKitFiles(account);
        assertNull(RcapiConnection.missingKitMessage(props, account));
    }

    @Test
    public void cisoZipThenAdminKitKeepsBoth() throws Exception {
        Path account = temp.newFolder("google.rsa.rcapi.alice3").toPath();
        RcapiCisoKit.installZip(writeCisoZip("first.rcapi.zip"), account);

        Path adminDir = temp.newFolder("properties.google2").toPath();
        Path properties = adminDir.resolve("altastata-myorg-alice.user.properties");
        write(properties, "myuser=alice\nkey-protection=RCAPI\n");
        Path adminZip = AdminAccountKit.writeZipBesideProperties(properties);
        AdminAccountKit.installZip(adminZip, account);

        assertTrue(Files.isRegularFile(account.resolve(RcapiConnection.DEFAULT_CLIENT_KEY_FILE)));
        assertTrue(Files.isRegularFile(account.resolve("altastata-myorg-alice.user.properties")));
        assertEquals("alice",
                load(account.resolve(RcapiConnection.CISO_PROPERTIES_FILE)).getProperty("rcapi-username"));
    }

    @Test
    public void ignoresAdminPropertiesInsideCisoZip() throws Exception {
        Path zip = temp.newFile("mixed.rcapi.zip").toPath();
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
            put(out, "altastata-myorg-alice.user.properties", "myuser=alice\n");
            putCisoEntries(out);
        }
        Path account = temp.newFolder("safe.rsa.rcapi").toPath();
        RcapiCisoKit.installZip(zip, account);
        assertFalse(Files.exists(account.resolve("altastata-myorg-alice.user.properties")));
        assertTrue(Files.isRegularFile(account.resolve(RcapiConnection.CISO_PROPERTIES_FILE)));
    }

    @Test
    public void rejectsZipSlip() throws Exception {
        Path zip = temp.newFile("slip.rcapi.zip").toPath();
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
            put(out, "../escape.key", "nope");
        }
        Path account = temp.newFolder("safe.rsa.rcapi2").toPath();
        try {
            RcapiCisoKit.installZip(zip, account);
            fail("expected zip slip rejection");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("outside"));
        }
        assertFalse(Files.exists(temp.getRoot().toPath().resolve("escape.key")));
    }

    @Test
    public void liveCisoZipInstallsWhenBundlePresent() throws Exception {
        Path bundle = liveBundleDir();
        Assume.assumeTrue("No live CISO bundle", bundle != null);
        Path zip = bundle.resolve(bundle.getFileName().toString() + RcapiCisoKit.ZIP_SUFFIX);
        if (!Files.isRegularFile(zip)) {
            zip = firstRcapiZip(bundle);
        }
        Assume.assumeTrue("Live CISO zip missing in " + bundle, zip != null && Files.isRegularFile(zip));

        Path account = temp.newFolder("live.rsa.rcapi").toPath();
        RcapiCisoKit.installZip(zip, account);
        assertTrue(Files.isRegularFile(account.resolve(RcapiConnection.CISO_PROPERTIES_FILE)));
        assertTrue(Files.isRegularFile(account.resolve(RcapiConnection.DEFAULT_USER_KEY_FILE)));
        Properties props = new Properties();
        props.setProperty("key-protection", "RCAPI");
        RcapiConnection.overlayCisoProperties(props, account);
        assertNull(RcapiConnection.missingKitMessage(props, account));
    }

    private Path writeCisoZip(String name) throws Exception {
        Path zip = temp.newFile(name).toPath();
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
            putCisoEntries(out);
        }
        return zip;
    }

    private static void putCisoEntries(ZipOutputStream out) throws Exception {
        put(out, RcapiConnection.CISO_PROPERTIES_FILE,
                "rcapi-base-url=https://rcapi.example:8443\n"
                        + "rcapi-username=alice\n"
                        + "rcapi-key-uuid=00000000-0000-0000-0000-000000000000\n");
        put(out, RcapiConnection.DEFAULT_USER_KEY_FILE, "login-key");
        put(out, RcapiConnection.DEFAULT_CA_CERT_FILE, "ca");
        put(out, RcapiConnection.DEFAULT_CLIENT_CERT_FILE, "cert");
        put(out, RcapiConnection.DEFAULT_CLIENT_KEY_FILE, "client-key");
    }

    private static void writeKitFiles(Path account) throws Exception {
        write(account.resolve(RcapiConnection.DEFAULT_USER_KEY_FILE), "login-key");
        write(account.resolve(RcapiConnection.DEFAULT_CA_CERT_FILE), "ca");
        write(account.resolve(RcapiConnection.DEFAULT_CLIENT_CERT_FILE), "cert");
        write(account.resolve(RcapiConnection.DEFAULT_CLIENT_KEY_FILE), "client-key");
    }

    private static Path liveBundleDir() {
        String configured = System.getenv("RCAPI_BUNDLE_DIR");
        if (configured != null && !configured.trim().isEmpty()) {
            Path path = Paths.get(configured.trim());
            return Files.isDirectory(path) ? path : null;
        }
        Path root = Paths.get(System.getProperty("user.home"), ".altastata", "admin", "rcapi-bundles");
        return Files.isDirectory(root) ? root : null;
    }

    private static Path firstRcapiZip(Path root) throws Exception {
        if (Files.isRegularFile(root.resolve(RcapiConnection.CISO_PROPERTIES_FILE))) {
            try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(root, "*.rcapi.zip")) {
                for (Path zip : stream) {
                    return zip;
                }
            }
            return null;
        }
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
            for (Path child : stream) {
                if (!Files.isDirectory(child)) {
                    continue;
                }
                try (java.nio.file.DirectoryStream<Path> zips = Files.newDirectoryStream(child, "*.rcapi.zip")) {
                    for (Path zip : zips) {
                        return zip;
                    }
                }
            }
        }
        return null;
    }

    private static Properties load(Path file) throws Exception {
        Properties props = new Properties();
        try (java.io.InputStream in = Files.newInputStream(file)) {
            props.load(in);
        }
        return props;
    }

    private static void put(ZipOutputStream out, String name, String text) throws Exception {
        out.putNextEntry(new ZipEntry(name));
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
    }

    private static void write(Path path, String text) throws Exception {
        Files.write(path, text.getBytes(StandardCharsets.UTF_8));
    }
}
