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

package com.altastata.ui;

import com.altastata.api.accountsetup.RcapiCisoKit;
import com.altastata.cloud.utimaco.RcapiConnection;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.Locale;
import java.util.Properties;
import java.util.stream.Stream;

/**
 * Desktop helpers for RCAPI accounts: detect RCAPI folders and install the
 * CISO zip ({@code rcapi.properties} + standard credential files).
 */
final class RcapiDesktopSetup {
    private RcapiDesktopSetup() {
    }

    static Path findUserProperties(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return null;
        }
        try (Stream<Path> files = Files.list(directory)) {
            Iterator<Path> matches = files.filter(Files::isRegularFile)
                    .filter(file -> file.getFileName().toString().endsWith("user.properties")).iterator();
            Path file = matches.hasNext() ? matches.next() : null;
            if (matches.hasNext()) {
                throw new IOException("More than one user properties file in " + directory);
            }
            return file;
        }
    }

    static boolean isRcapi(Path file) throws IOException {
        return isRcapi(read(Files.readAllBytes(file)));
    }

    static boolean isRcapi(Properties properties) {
        return "RCAPI".equals(properties.getProperty("key-protection"));
    }

    static void installCisoZip(Path source, Path directory) throws IOException {
        String name = source.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".zip")) {
            throw new IOException("Choose the CISO zip (rcapi.properties + RCAPI credential files).");
        }
        RcapiCisoKit.installZip(source, directory);
    }

    static boolean cisoKitReady(Path directory) throws IOException {
        Properties properties = loadRuntimeProperties(directory);
        if (properties == null || !isRcapi(properties)) {
            return RcapiConnection.kitReady(cisoOnlyProperties(directory), directory);
        }
        return RcapiConnection.kitReady(properties, directory);
    }

    static String missingCisoKitMessage(Path directory) throws IOException {
        Properties properties = loadRuntimeProperties(directory);
        if (properties == null) {
            properties = cisoOnlyProperties(directory);
        }
        String message = RcapiConnection.missingKitMessage(properties, directory);
        return message == null ? "Import the CISO zip." : message;
    }

    private static Properties loadRuntimeProperties(Path directory) throws IOException {
        Path file = findUserProperties(directory);
        if (file == null) {
            return null;
        }
        Properties properties = read(Files.readAllBytes(file));
        RcapiConnection.overlayCisoProperties(properties, directory);
        return properties;
    }

    private static Properties cisoOnlyProperties(Path directory) throws IOException {
        Properties properties = new Properties();
        properties.setProperty("key-protection", "RCAPI");
        RcapiConnection.overlayCisoProperties(properties, directory);
        return properties;
    }

    private static Properties read(byte[] content) throws IOException {
        Properties properties = new Properties();
        properties.load(new StringReader(new String(content, Charset.defaultCharset())));
        return properties;
    }
}
