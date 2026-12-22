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

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class AdminAccountKitTests {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void enterpriseZipContainsPropertiesLicenseAndOrgCa() throws Exception {
        Path adminDir = temp.newFolder("properties.google").toPath();
        Path properties = adminDir.resolve("altastata-myorg-alice.user.properties");
        Files.write(properties, "myuser=alice\naccounttype=google-secure\n".getBytes(StandardCharsets.UTF_8));
        Files.write(adminDir.resolve("license.jwt"), "aaa.bbb.ccc".getBytes(StandardCharsets.UTF_8));
        Files.write(adminDir.resolve("org-ca.pem"),
                "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n".getBytes(StandardCharsets.UTF_8));

        Path zip = AdminAccountKit.writeZipBesideProperties(properties);
        assertEquals("altastata-myorg-alice.admin.zip", zip.getFileName().toString());

        Path account = temp.newFolder("google.rsa.alice").toPath();
        Files.write(account.resolve("private.key"), "local-key".getBytes(StandardCharsets.UTF_8));
        Path installed = AdminAccountKit.installZip(zip, account);

        assertEquals("altastata-myorg-alice.user.properties", installed.getFileName().toString());
        assertEquals("myuser=alice\naccounttype=google-secure\n",
                new String(Files.readAllBytes(installed), StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(account.resolve("license.jwt")));
        assertTrue(Files.isRegularFile(account.resolve("org-ca.pem")));
        assertTrue(Files.isRegularFile(account.resolve("private.key")));
    }

    @Test
    public void communityZipContainsOnlyProperties() throws Exception {
        Path adminDir = temp.newFolder("properties.amazon").toPath();
        Path properties = adminDir.resolve("altastata-myorg-bob.user.properties");
        Files.write(properties, "myuser=bob\n".getBytes(StandardCharsets.UTF_8));

        Path zip = AdminAccountKit.writeZipBesideProperties(properties);
        Path account = temp.newFolder("amazon.rsa.bob").toPath();
        AdminAccountKit.installZip(zip, account);

        assertTrue(Files.isRegularFile(account.resolve("altastata-myorg-bob.user.properties")));
        assertFalse(Files.exists(account.resolve("license.jwt")));
        assertFalse(Files.exists(account.resolve("org-ca.pem")));
    }

    @Test
    public void installReplacesExistingUserPropertiesAndKeepsKeys() throws Exception {
        Path adminDir = temp.newFolder("properties.localfs").toPath();
        Path properties = adminDir.resolve("altastata-myorg-carol.user.properties");
        Files.write(properties, "myuser=carol\n".getBytes(StandardCharsets.UTF_8));
        Path zip = AdminAccountKit.writeZipBesideProperties(properties);

        Path account = temp.newFolder("localfs.rsa.carol").toPath();
        Files.write(account.resolve("my.user.properties"), "old=true\n".getBytes(StandardCharsets.UTF_8));
        Files.write(account.resolve("private.key"), "keep-me".getBytes(StandardCharsets.UTF_8));

        AdminAccountKit.installZip(zip, account);

        assertFalse(Files.exists(account.resolve("my.user.properties")));
        assertEquals("keep-me", new String(Files.readAllBytes(account.resolve("private.key")), StandardCharsets.UTF_8));
        assertEquals("myuser=carol\n",
                new String(Files.readAllBytes(account.resolve("altastata-myorg-carol.user.properties")),
                        StandardCharsets.UTF_8));
    }

    @Test
    public void ignoresForeignSecretsInZip() throws Exception {
        Path zip = temp.newFile("mixed.admin.zip").toPath();
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
            out.putNextEntry(new ZipEntry("private.key"));
            out.write("nope".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new ZipEntry("altastata-myorg-alice.user.properties"));
            out.write("myuser=alice\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }

        Path account = temp.newFolder("safe.rsa.alice").toPath();
        AdminAccountKit.installZip(zip, account);
        assertTrue(Files.isRegularFile(account.resolve("altastata-myorg-alice.user.properties")));
        assertFalse(Files.exists(account.resolve("private.key")));
    }

    @Test
    public void rejectsZipSlip() throws Exception {
        Path zip = temp.newFile("slip.admin.zip").toPath();
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
            out.putNextEntry(new ZipEntry("../escape.user.properties"));
            out.write("myuser=evil\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        Path account = temp.newFolder("safe.rsa.alice2").toPath();
        try {
            AdminAccountKit.installZip(zip, account);
            fail("expected zip slip rejection");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("outside"));
        }
        assertFalse(Files.exists(temp.getRoot().toPath().resolve("escape.user.properties")));
    }

    @Test
    public void rejectsKitWithoutProperties() throws Exception {
        Path zip = temp.newFile("emptyish.admin.zip").toPath();
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
            out.putNextEntry(new ZipEntry("license.jwt"));
            out.write("aaa.bbb.ccc".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        Path account = temp.newFolder("acct").toPath();
        try {
            AdminAccountKit.installZip(zip, account);
            fail("expected missing properties");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("user.properties"));
        }
    }
}
