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

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * How an AltaStata process reaches a Utimaco RCAPI server.
 * The RSA private key stays in the HSM. Credential files authenticate the TLS session
 * and the HSM user that is allowed to use that key. Account packages resolve those
 * files only as bare names inside the account directory (same idea as
 * {@code hpcs-privkey.blob}) — never via absolute paths or process environment.
 */
public final class RcapiConnection {

    public static final String PROP_BASE_URL = "rcapi-base-url";
    public static final String PROP_CA_CERT = "rcapi-ca-cert";
    public static final String PROP_CLIENT_CERT = "rcapi-client-cert";
    public static final String PROP_CLIENT_KEY = "rcapi-client-key";
    public static final String PROP_USERNAME = "rcapi-username";
    public static final String PROP_USER_KEY_FILE = "rcapi-user-key-file";
    public static final String PROP_KEY_UUID = "rcapi-key-uuid";
    public static final String PROP_KEY_BITS = "rcapi-key-bits";
    public static final String PROP_PUBLIC_KEY_NAME = "rcapi-public-key-name";
    public static final String PROP_TLS_INSECURE_HOSTNAME = "rcapi-tls-insecure-hostname";

    /** Default login-key filename inside the account directory. */
    public static final String DEFAULT_USER_KEY_FILE = "rcapi-user.key";
    public static final String DEFAULT_CA_CERT_FILE = "rcapi-ca.crt";
    public static final String DEFAULT_CLIENT_CERT_FILE = "rcapi-client.crt";
    public static final String DEFAULT_CLIENT_KEY_FILE = "rcapi-client.key";
    public static final String CISO_PROPERTIES_FILE = "rcapi.properties";

    public final String baseUrl;
    public final String caCertPath;
    public final String clientCertPath;
    public final String clientKeyPath;
    public final String username;
    public final String userKeyFilePath;
    /**
     * When true, skip TLS hostname checks. Default is false (JVM verifier).
     * Use only for PoC when the server cert SAN is {@code localhost} but the URL is an IP.
     */
    public final boolean tlsInsecureHostname;

    public RcapiConnection(String baseUrl,
                           String caCertPath,
                           String clientCertPath,
                           String clientKeyPath,
                           String username,
                           String userKeyFilePath) {
        this(baseUrl, caCertPath, clientCertPath, clientKeyPath, username, userKeyFilePath, false);
    }

    public RcapiConnection(String baseUrl,
                           String caCertPath,
                           String clientCertPath,
                           String clientKeyPath,
                           String username,
                           String userKeyFilePath,
                           boolean tlsInsecureHostname) {
        this.baseUrl = trimToEmpty(baseUrl);
        this.caCertPath = trimToEmpty(caCertPath);
        this.clientCertPath = trimToEmpty(clientCertPath);
        this.clientKeyPath = trimToEmpty(clientKeyPath);
        this.username = trimToEmpty(username);
        this.userKeyFilePath = trimToEmpty(userKeyFilePath);
        this.tlsInsecureHostname = tlsInsecureHostname;
    }

    /**
     * Overlay {@code rcapi-*} keys from {@code rcapi.properties} when the account
     * uses RCAPI. Overlay wins. When that file exists, stale {@code rcapi-*}
     * keys from {@code user.properties} are dropped first. Absent file keeps
     * legacy {@code user.properties}.
     */
    public static void overlayCisoProperties(Properties properties, Path accountDir) {
        if (properties == null || accountDir == null) {
            return;
        }
        if (!"RCAPI".equals(properties.getProperty("key-protection"))) {
            return;
        }
        Path file = accountDir.resolve(CISO_PROPERTIES_FILE);
        if (!Files.isRegularFile(file)) {
            return;
        }
        Properties ciso = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            ciso.load(in);
        } catch (IOException e) {
            throw new IllegalStateException("Can't load " + CISO_PROPERTIES_FILE + " from " + accountDir, e);
        }
        List<String> stale = new ArrayList<String>();
        for (String name : properties.stringPropertyNames()) {
            if (name.startsWith("rcapi-")) {
                stale.add(name);
            }
        }
        for (String name : stale) {
            properties.remove(name);
        }
        for (String name : ciso.stringPropertyNames()) {
            if (name.startsWith("rcapi-")) {
                String value = ciso.getProperty(name);
                if (value != null) {
                    properties.setProperty(name, value);
                }
            }
        }
    }

    /**
     * {@code true} when URL, username, UUID, and the four credential files are present.
     */
    public static boolean kitReady(Properties properties, Path accountDir) {
        return missingKitMessage(properties, accountDir) == null;
    }

    /**
     * Human-readable reason the CISO kit is incomplete, or {@code null} when ready.
     */
    public static String missingKitMessage(Properties properties, Path accountDir) {
        if (properties == null) {
            return "RCAPI account properties are missing";
        }
        try {
            RcapiConnection connection = fromProperties(properties, accountDir);
            connection.requireFilesExist();
            String uuid = properties.getProperty(PROP_KEY_UUID, "").trim();
            if (uuid.isEmpty()) {
                return "RCAPI setup is missing private key UUID. Import the CISO zip.";
            }
            return null;
        } catch (IllegalStateException | IllegalArgumentException | IOException ex) {
            String message = ex.getMessage();
            if (message == null || message.trim().isEmpty()) {
                return "Import the CISO zip (rcapi.properties and RCAPI credential files).";
            }
            return message;
        }
    }

    /**
     * Builds a connection from account properties. Credential files resolve only as
     * {@code accountDir/<bare-name>} — no absolute paths and no environment fallback.
     */
    public static RcapiConnection fromAccount(Account account) {
        String accountDir = account != null ? account.getAccountDir() : null;
        RcapiConnection connection = new RcapiConnection(
                account.getProperty(PROP_BASE_URL),
                resolveAccountCredential(accountDir, account.getProperty(PROP_CA_CERT),
                        DEFAULT_CA_CERT_FILE),
                resolveAccountCredential(accountDir, account.getProperty(PROP_CLIENT_CERT),
                        DEFAULT_CLIENT_CERT_FILE),
                resolveAccountCredential(accountDir, account.getProperty(PROP_CLIENT_KEY),
                        DEFAULT_CLIENT_KEY_FILE),
                account.getProperty(PROP_USERNAME),
                resolveAccountCredential(accountDir, account.getProperty(PROP_USER_KEY_FILE),
                        DEFAULT_USER_KEY_FILE),
                parseBoolean(account.getProperty(PROP_TLS_INSECURE_HOSTNAME)));
        connection.requireComplete();
        return connection;
    }

    /** Same resolution rules as {@link #fromAccount(Account)} for a properties + account folder pair. */
    public static RcapiConnection fromProperties(Properties properties, Path accountDir) {
        String dir = accountDir == null ? null : accountDir.toAbsolutePath().normalize().toString();
        RcapiConnection connection = new RcapiConnection(
                properties.getProperty(PROP_BASE_URL),
                resolveAccountCredential(dir, properties.getProperty(PROP_CA_CERT),
                        DEFAULT_CA_CERT_FILE),
                resolveAccountCredential(dir, properties.getProperty(PROP_CLIENT_CERT),
                        DEFAULT_CLIENT_CERT_FILE),
                resolveAccountCredential(dir, properties.getProperty(PROP_CLIENT_KEY),
                        DEFAULT_CLIENT_KEY_FILE),
                properties.getProperty(PROP_USERNAME),
                resolveAccountCredential(dir, properties.getProperty(PROP_USER_KEY_FILE),
                        DEFAULT_USER_KEY_FILE),
                parseBoolean(properties.getProperty(PROP_TLS_INSECURE_HOSTNAME)));
        connection.requireComplete();
        return connection;
    }

    /**
     * Resolves a credential to {@code accountDir/<bare-file-name>}.
     * Absolute paths and {@code ..} segments are rejected; only the file name is kept.
     */
    public static String resolveAccountCredential(String accountDir,
                                                  String configured,
                                                  String defaultFileName) {
        if (accountDir == null || accountDir.trim().isEmpty()) {
            throw new IllegalStateException(
                    "RCAPI credential files must live inside an account directory");
        }
        String fileName = accountLocalFileName(configured, defaultFileName);
        Path root = Paths.get(accountDir).toAbsolutePath().normalize();
        Path resolved = root.resolve(fileName).normalize();
        if (!resolved.startsWith(root) || !resolved.getParent().equals(root)) {
            throw new IllegalArgumentException(
                    "RCAPI credential file must be a single file name inside the account directory");
        }
        return resolved.toString();
    }

    /**
     * Accepts a bare file name for the account package (rejects directories / {@code ..}).
     * Absolute paths are reduced to their file name so Admin can paste a host path safely.
     */
    public static String accountLocalFileName(String value, String defaultFileName) {
        String trimmed = trimToEmpty(value);
        if (trimmed.isEmpty()) {
            return defaultFileName;
        }
        Path path = Paths.get(trimmed);
        if (path.isAbsolute() || path.getNameCount() != 1 || trimmed.contains("\\")) {
            Path fileName = path.getFileName();
            if (fileName == null || fileName.toString().isEmpty()
                    || ".".equals(fileName.toString()) || "..".equals(fileName.toString())) {
                throw new IllegalArgumentException(
                        "RCAPI credential file must be a single file name inside the account directory");
            }
            return fileName.toString();
        }
        if (".".equals(trimmed) || "..".equals(trimmed)) {
            throw new IllegalArgumentException(
                    "RCAPI credential file must be a single file name inside the account directory");
        }
        return trimmed;
    }

    /**
     * Admin / HSM-host helpers: RCAPI URL and optional TLS hostname override from the
     * process environment. Not used to locate end-user credential files.
     */
    public static RcapiConnection fromEnvironment() {
        return new RcapiConnection(
                env("RCAPI_BASE_URL"),
                env("RCAPI_CA_CERT"),
                env("RCAPI_CLIENT_CERT"),
                env("RCAPI_CLIENT_KEY"),
                env("RCAPI_USERNAME"),
                env("RCAPI_USER_KEY_FILE"),
                parseBoolean(env("RCAPI_TLS_INSECURE_HOSTNAME")));
    }

    public void requireComplete() {
        require(baseUrl, "RCAPI URL");
        require(caCertPath, "CA certificate");
        require(clientCertPath, "client certificate");
        require(clientKeyPath, "client private key");
        require(username, "HSM user name");
        require(userKeyFilePath, "HSM user key file");
    }

    public void requireFilesExist() throws IOException {
        requireFile(caCertPath, "CA certificate");
        requireFile(clientCertPath, "client certificate");
        requireFile(clientKeyPath, "client private key");
        requireFile(userKeyFilePath, "HSM user key file");
    }

    private static void requireFile(String path, String label) throws IOException {
        if (path == null || path.isEmpty() || !Files.isRegularFile(Paths.get(path))) {
            throw new IOException("RCAPI account is missing " + label
                    + (path == null || path.isEmpty() ? "" : ": " + path));
        }
    }

    private static boolean parseBoolean(String value) {
        if (value == null) {
            return false;
        }
        String v = value.trim();
        return "true".equalsIgnoreCase(v) || "1".equals(v) || "yes".equalsIgnoreCase(v);
    }

    private static void require(String value, String label) {
        if (value == null || value.isEmpty()) {
            throw new IllegalStateException("RCAPI setup is missing " + label);
        }
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null ? "" : value.trim();
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
