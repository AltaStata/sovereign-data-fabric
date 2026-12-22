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

import com.altastata.utils.FileSecurity;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Admin-issued account kit: {@code *.user.properties} and, for Enterprise,
 * {@code license.jwt} plus {@code org-ca.pem}. The local account folder name
 * is chosen by the user; the zip file name is only a delivery label.
 */
public final class AdminAccountKit {
    public static final String LICENSE_JWT = "license.jwt";
    public static final String ORG_CA_PEM = "org-ca.pem";
    public static final String USER_PROPERTIES_SUFFIX = ".user.properties";
    public static final String ZIP_SUFFIX = ".admin.zip";

    private AdminAccountKit() {
    }

    /**
     * Writes {@code altastata-{org}-{user}.admin.zip} next to a generated
     * {@code *.user.properties} file. Includes license files when they sit in
     * the same Admin output directory.
     */
    public static Path writeZipBesideProperties(Path propertiesFile) throws IOException {
        Path properties = propertiesFile.toAbsolutePath().normalize();
        String fileName = properties.getFileName().toString();
        if (!fileName.endsWith(USER_PROPERTIES_SUFFIX)) {
            throw new IOException("Admin kit requires a *" + USER_PROPERTIES_SUFFIX + " file: " + fileName);
        }
        Path directory = properties.getParent();
        if (directory == null) {
            throw new IOException("Properties file has no parent directory: " + properties);
        }
        String zipName = fileName.substring(0, fileName.length() - USER_PROPERTIES_SUFFIX.length()) + ZIP_SUFFIX;
        Path zipFile = directory.resolve(zipName);
        Path tmp = directory.resolve(zipName + ".tmp");
        try (OutputStream out = Files.newOutputStream(tmp);
             ZipOutputStream zip = new ZipOutputStream(out)) {
            putFile(zip, properties, fileName);
            Path license = directory.resolve(LICENSE_JWT);
            if (Files.isRegularFile(license)) {
                putFile(zip, license, LICENSE_JWT);
            }
            Path orgCa = directory.resolve(ORG_CA_PEM);
            if (Files.isRegularFile(orgCa)) {
                putFile(zip, orgCa, ORG_CA_PEM);
            }
        }
        Files.move(tmp, zipFile, StandardCopyOption.REPLACE_EXISTING);
        FileSecurity.restrictToOwner(zipFile);
        return zipFile;
    }

    /**
     * Installs an Admin kit zip into {@code accountDir}. Existing local keys
     * and other account files stay in place. Previous {@code *.user.properties}
     * files in the folder are replaced so the account keeps a single properties file.
     *
     * @return the installed user properties path
     */
    public static Path installZip(Path zipFile, Path accountDir) throws IOException {
        Files.createDirectories(accountDir);
        Path staging = Files.createTempDirectory(accountDir.getParent(), ".admin-kit-");
        try {
            extractAllowed(zipFile, staging);
            Path properties = findSingleUserProperties(staging);
            if (properties == null) {
                throw new IOException("Admin kit has no *" + USER_PROPERTIES_SUFFIX + " file.");
            }
            copyKitFiles(staging, accountDir);
            deleteExistingUserPropertiesExcept(accountDir, properties.getFileName().toString());
            Path installed = findSingleUserProperties(accountDir);
            if (installed == null) {
                throw new IOException("Admin kit install did not produce a properties file.");
            }
            return installed;
        } finally {
            deleteRecursively(staging);
        }
    }

    static boolean isKitEntry(String fileName) {
        return fileName.endsWith(USER_PROPERTIES_SUFFIX)
                || LICENSE_JWT.equals(fileName)
                || ORG_CA_PEM.equals(fileName);
    }

    private static void putFile(ZipOutputStream zip, Path file, String entryName) throws IOException {
        zip.putNextEntry(new ZipEntry(entryName));
        Files.copy(file, zip);
        zip.closeEntry();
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
                throw new IOException("Admin kit zip is empty.");
            }
        }
    }

    private static Path findSingleUserProperties(Path directory) throws IOException {
        List<Path> matches = new ArrayList<Path>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path file : stream) {
                if (Files.isRegularFile(file)
                        && file.getFileName().toString().endsWith(USER_PROPERTIES_SUFFIX)) {
                    matches.add(file);
                }
            }
        }
        if (matches.size() > 1) {
            throw new IOException("More than one *" + USER_PROPERTIES_SUFFIX + " file in " + directory);
        }
        return matches.isEmpty() ? null : matches.get(0);
    }

    private static void deleteExistingUserPropertiesExcept(Path accountDir, String keepFileName)
            throws IOException {
        if (!Files.isDirectory(accountDir)) {
            return;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(accountDir)) {
            for (Path file : stream) {
                String name = file.getFileName().toString();
                if (Files.isRegularFile(file)
                        && name.endsWith(USER_PROPERTIES_SUFFIX)
                        && !name.equals(keepFileName)) {
                    Files.deleteIfExists(file);
                }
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
