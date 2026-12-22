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
import com.altastata.utils.FileSecurity;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * CISO-issued RCAPI kit: {@code rcapi.properties} plus the four standard
 * credential files. Independent of the Admin kit; either zip may be imported first.
 */
public final class RcapiCisoKit {
    public static final String ZIP_SUFFIX = ".rcapi.zip";

    private RcapiCisoKit() {
    }

    public static boolean isKitEntry(String fileName) {
        return RcapiConnection.CISO_PROPERTIES_FILE.equals(fileName)
                || RcapiConnection.DEFAULT_USER_KEY_FILE.equals(fileName)
                || RcapiConnection.DEFAULT_CA_CERT_FILE.equals(fileName)
                || RcapiConnection.DEFAULT_CLIENT_CERT_FILE.equals(fileName)
                || RcapiConnection.DEFAULT_CLIENT_KEY_FILE.equals(fileName);
    }

    /**
     * Installs a CISO zip into {@code accountDir}. Existing Admin kit files and
     * local keys stay in place. Previous CISO files are replaced.
     */
    public static void installZip(Path zipFile, Path accountDir) throws IOException {
        Files.createDirectories(accountDir);
        Path staging = Files.createTempDirectory(accountDir.getParent(), ".rcapi-ciso-");
        try {
            extractAllowed(zipFile, staging);
            requireCompleteStaging(staging);
            copyKitFiles(staging, accountDir);
        } finally {
            deleteRecursively(staging);
        }
    }

    private static void extractAllowed(Path zipFile, Path staging) throws IOException {
        Path targetRoot = staging.toAbsolutePath().normalize();
        try (InputStream in = Files.newInputStream(zipFile);
             ZipInputStream zip = new ZipInputStream(in)) {
            ZipEntry entry;
            boolean any = false;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                String entryName = entry.getName().replace('\\', '/');
                while (entryName.startsWith("./")) {
                    entryName = entryName.substring(2);
                }
                if (entryName.isEmpty() || entryName.contains("..")) {
                    throw new IOException("Refusing zip entry outside the account folder: " + entry.getName());
                }
                Path relative = java.nio.file.Paths.get(entryName);
                if (relative.getNameCount() > 1) {
                    relative = relative.getFileName();
                }
                String baseName = relative.toString();
                if (!isKitEntry(baseName)) {
                    continue;
                }
                Path out = targetRoot.resolve(baseName).normalize();
                if (!out.startsWith(targetRoot) || !out.getParent().equals(targetRoot)) {
                    throw new IOException("Refusing zip entry outside the account folder: " + entry.getName());
                }
                Files.copy(zip, out, StandardCopyOption.REPLACE_EXISTING);
                FileSecurity.restrictToOwner(out);
                any = true;
            }
            if (!any) {
                throw new IOException("CISO zip has no RCAPI kit files.");
            }
        }
    }

    private static void requireCompleteStaging(Path staging) throws IOException {
        String[] required = {
                RcapiConnection.CISO_PROPERTIES_FILE,
                RcapiConnection.DEFAULT_USER_KEY_FILE,
                RcapiConnection.DEFAULT_CA_CERT_FILE,
                RcapiConnection.DEFAULT_CLIENT_CERT_FILE,
                RcapiConnection.DEFAULT_CLIENT_KEY_FILE
        };
        for (String name : required) {
            if (!Files.isRegularFile(staging.resolve(name))) {
                throw new IOException("CISO zip is missing " + name);
            }
        }
    }

    private static void copyKitFiles(Path staging, Path accountDir) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(staging)) {
            for (Path file : stream) {
                if (!Files.isRegularFile(file)) {
                    continue;
                }
                Path dest = accountDir.resolve(file.getFileName().toString());
                Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING);
                FileSecurity.restrictToOwner(dest);
            }
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (root == null || !Files.exists(root)) {
            return;
        }
        Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<Path>() {
            @Override
            public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs)
                    throws IOException {
                Files.deleteIfExists(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.deleteIfExists(dir);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }
}
