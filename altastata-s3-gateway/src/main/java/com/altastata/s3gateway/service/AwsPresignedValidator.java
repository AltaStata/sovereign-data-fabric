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

package com.altastata.s3gateway.service;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;



/**
 * AWS Presigned URL Signature Validator
 * 
 * This class validates AWS Signature Version 4 signatures specifically for presigned URLs.
 * It handles the unique requirements of presigned URL validation including query parameter
 * parsing, expiry time validation, and specialized signature reconstruction.
 * 
 * Key responsibilities:
 * - Validate presigned URL signatures using query parameters (X-Amz-Algorithm, X-Amz-Credential, etc.)
 * - Parse and validate presigned URL query parameters
 * - Check expiry times for presigned URLs
 * - Recreate signatures for presigned URL comparison
 * - Handle presigned URL specific signature calculation
 * 
 * This is the "presigned URL specialist" - it handles presigned URLs with query parameters,
 * not regular AWS SigV4 requests with Authorization headers.
 * 
 * Uses: AwsSigV4Calculator for signature calculation operations
 */
public class AwsPresignedValidator {
    private static final Logger logger = LoggerFactory.getLogger(AwsPresignedValidator.class);
    
    private final String accessKey;
    private final String secretKey;
    private final String region;
    
    /**
     * Constructs AwsPresignedValidator with specified parameters.
     *
     * @param accessKey S3 access key
     * @param secretKey S3 secret key
     * @param region AWS region name
     */
    public AwsPresignedValidator(String accessKey, String secretKey, String region) {
        this.accessKey = accessKey;
        this.secretKey = secretKey;
        this.region = region;
    }
    
    /**
     * Validates a presigned URL signature by recomputing the signature
     * 
     * @param method HTTP method (GET, PUT, etc.)
     * @param uri The request URI
     * @param queryString The query string containing AWS signature parameters
     * @param headers Request headers
     * @return true if signature is valid, false otherwise
     */
    public boolean validatePresignedUrlSignature(String method, String uri, String queryString, 
                                               Map<String, List<String>> headers) {
        try {
            logger.debug("=== PRESIGNED URL VALIDATION DEBUG ===");
            logger.debug("Method: {}", method);
            logger.debug("Path: {}", uri == null ? null : uri.split("\\?", 2)[0]);
            logger.debug("Header names: {}", headers.keySet());
            
            // Parse the query string to extract AWS signature parameters
            Map<String, String> queryParams = parseQueryString(queryString);
            logger.debug("Query parameter names: {}", queryParams.keySet());
            
            // Extract required AWS signature parameters
            String algorithm = queryParams.get("X-Amz-Algorithm");
            String credential = queryParams.get("X-Amz-Credential");
            String signature = queryParams.get("X-Amz-Signature");
            String signedHeaders = queryParams.get("X-Amz-SignedHeaders");
            String date = queryParams.get("X-Amz-Date");
            String expires = queryParams.get("X-Amz-Expires");
            
            logger.debug("Algorithm: {}", algorithm);
            logger.debug("Signed Headers: {}", signedHeaders);
            logger.debug("Date: {}", date);
            logger.debug("Expires: {}", expires);
            
            if (algorithm == null || credential == null || signature == null || 
                signedHeaders == null || date == null || expires == null) {
                logger.warn("Missing required AWS signature parameters");
                return false;
            }
            
            // Validate algorithm
            if (!"AWS4-HMAC-SHA256".equals(algorithm)) {
                logger.warn("Unsupported algorithm: {}", algorithm);
                return false;
            }
            
            // Extract access key from credential parameter
            String requestAccessKey = credential.split("/")[0];
            
            // Check if access key matches
            if (!accessKey.equals(requestAccessKey)) {
                logger.warn("Access key mismatch");
                return false;
            }
            
            // Validate credential format: accessKey/date/region/service/aws4_request
            String[] credentialParts = credential.split("/");
            
            if (credentialParts.length != 5) {
                logger.warn("Invalid credential format");
                return false;
            }
            
            // Validate region
            String requestRegion = credentialParts[2];
            logger.debug("Request Region: {}", requestRegion);
            logger.debug("Expected Region: {}", region);
            
            if (!region.equals(requestRegion)) {
                logger.warn("Region mismatch: expected {}, got {}", region, requestRegion);
                return false;
            }
            
            // Validate service name
            String service = credentialParts[3];
            logger.debug("Service: {}", service);
            
            if (!"s3".equals(service)) {
                logger.warn("Service mismatch: expected s3, got {}", service);
                return false;
            }
            
            // Validate signature format (should be a hex string)
            if (!signature.matches("[0-9a-f]{64}")) {
                logger.warn("Invalid signature format");
                return false;
            }
            
            // Validate expiry time
            if (!validateExpiryTime(date, expires)) {
                logger.warn("Presigned URL has expired");
                return false;
            }
            
            // Validate signature using AWS SigV4 algorithm to match AWS SDK v1
            String computedSignature = recomputeSignatureManually(
                    method, uri, queryString, headers, date, signedHeaders);
            
            if (computedSignature != null && java.security.MessageDigest.isEqual(
                    computedSignature.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    signature.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                logger.debug("Signature validation passed using manual implementation");
                logger.debug("=== END PRESIGNED URL VALIDATION DEBUG ===");
                return true;
            } else {
                logger.warn("Manual signature validation failed");
                logger.debug("=== END PRESIGNED URL VALIDATION DEBUG ===");
                return false;
            }
            
        } catch (Exception e) {
            logger.error("Error validating signature", e);
            return false;
        }
    }
    

    
    /**
     * Recomputes the AWS SigV4 signature manually following the AWS specification
     */
    private String recomputeSignatureManually(String method, String uri, String queryString, 
                                            Map<String, List<String>> headers, String date,
                                            String signedHeadersParam) {
        try {
            logger.debug("Recomputing presigned signature for method: {}", method);
            
            // Extract the path from the URI (remove query string if present)
            String path = uri;
            if (path.contains("?")) {
                path = path.substring(0, path.indexOf("?"));
            }
            
            // AWS SDK v1 normalizes the path (removes duplicate slashes, etc.)
            path = normalizePath(path);
            
            // Parse query parameters (excluding the signature)
            Map<String, String> queryParams = parseQueryString(queryString);
            queryParams.remove("X-Amz-Signature"); // Remove the signature we're validating
            
            Set<String> signedHeaderNames = parseSignedHeaders(signedHeadersParam);
            
            // Create canonical request
            String canonicalRequest = createCanonicalRequest(
                    method, path, queryParams, headers, signedHeaderNames);
            
            // Create string to sign
            String stringToSign = createStringToSign(date, region, canonicalRequest);
            
            // Calculate signature
            String signature = calculateSignature(date, region, stringToSign);
            
            return signature;
            
        } catch (Exception e) {
            logger.error("Error recomputing signature manually", e);
            return null;
        }
    }
    
    /**
     * Creates the canonical request string as per AWS SigV4 specification
     */
    private String createCanonicalRequest(String method, String path, Map<String, String> queryParams, 
                                        Map<String, List<String>> headers, Set<String> signedHeaderNames) {
        StringBuilder canonicalRequest = new StringBuilder();
        
        // HTTPRequestMethod
        canonicalRequest.append(method).append("\n");
        logger.debug("HTTPRequestMethod: {}", method);
        
        // CanonicalURI
        canonicalRequest.append(path).append("\n");
        logger.debug("CanonicalURI: {}", path);
        
        // CanonicalQueryString
        String canonicalQueryString = createCanonicalQueryString(queryParams);
        canonicalRequest.append(canonicalQueryString).append("\n");
        logger.debug("CanonicalQueryString: {}", canonicalQueryString);
        
        // CanonicalHeaders
        String canonicalHeaders = createCanonicalHeaders(headers, signedHeaderNames);
        canonicalRequest.append(canonicalHeaders).append("\n");
        logger.debug("CanonicalHeaders: {}", canonicalHeaders);
        
        // SignedHeaders
        String signedHeaders = createSignedHeaders(signedHeaderNames);
        canonicalRequest.append(signedHeaders).append("\n");
        logger.debug("SignedHeaders: {}", signedHeaders);
        
        // HashedPayload (empty for presigned URLs)
        canonicalRequest.append("UNSIGNED-PAYLOAD");
        logger.debug("HashedPayload: UNSIGNED-PAYLOAD");
        
        String result = canonicalRequest.toString();
        logger.debug("Final canonical request: {}", result);
        return result;
    }
    
    /**
     * Creates the canonical query string using shared utilities
     */
    private String createCanonicalQueryString(Map<String, String> queryParams) {
        String result = AwsSigV4Calculator.createCanonicalQueryString(queryParams);
        logger.debug("Canonical query string: {}", result);
        return result;
    }
    
    /**
     * Normalizes the path according to AWS SDK v1 conventions
     */
    private String normalizePath(String path) {
        if (path == null || path.isEmpty()) {
            return "/";
        }
        
        // SigV4 for S3 does not normalize the path: keep duplicate and trailing slashes as-is.
        // Only ensure the path starts with /.
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        
        return path;
    }
    
    /**
     * Validates the expiry time of a presigned URL
     */
    private boolean validateExpiryTime(String date, String expires) {
        try {
            logger.debug("=== EXPIRY VALIDATION DEBUG ===");
            logger.debug("Input date: {}", date);
            logger.debug("Input expires: {}", expires);
            
            // Parse the date (format: YYYYMMDDTHHMMSSZ)
            String dateStr = date.substring(0, 8) + " " + date.substring(9, 11) + ":" + 
                           date.substring(11, 13) + ":" + date.substring(13, 15);
            logger.debug("Parsed date string: {}", dateStr);
            
            java.time.LocalDateTime requestTime = java.time.LocalDateTime.parse(dateStr, 
                java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd HH:mm:ss"));
            
            // Parse the expiry time (in seconds)
            int expirySeconds = Integer.parseInt(expires);
            if (expirySeconds <= 0 || expirySeconds > 604800) {
                logger.warn("Presigned URL X-Amz-Expires out of range (1..604800): {}", expirySeconds);
                return false;
            }
            
            // Calculate the expiry time
            java.time.LocalDateTime expiryTime = requestTime.plusSeconds(expirySeconds);
            
            // Get current time in UTC to match the request time
            java.time.ZonedDateTime currentTimeZoned = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC);
            java.time.LocalDateTime currentTime = currentTimeZoned.toLocalDateTime();
            
            // Reject requests signed in the future beyond a 15 minute clock-skew allowance
            if (requestTime.isAfter(currentTime.plusMinutes(15))) {
                logger.warn("Presigned URL X-Amz-Date is too far in the future");
                return false;
            }
            
            logger.debug("Request time: {}", requestTime);
            logger.debug("Expiry time: {}", expiryTime);
            logger.debug("Current time: {}", currentTime);
            logger.debug("Expiry seconds: {}", expirySeconds);
            
            // Check if the URL has expired
            boolean isValid = currentTime.isBefore(expiryTime);
            logger.debug("URL expiry validation: {}", isValid);
            logger.debug("=== END EXPIRY VALIDATION DEBUG ===");
            
            return isValid;
            
        } catch (Exception e) {
            logger.error("Error validating expiry time: date={}, expires={}", date, expires, e);
            return false;
        }
    }
    
    /**
     * Creates the canonical headers string for the headers named in {@code signedHeaderNames}.
     */
    private String createCanonicalHeaders(Map<String, List<String>> headers, Set<String> signedHeaderNames) {
        Map<String, List<String>> normalized = new HashMap<>();
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            normalized.put(entry.getKey().toLowerCase(Locale.ROOT), entry.getValue());
        }

        TreeMap<String, String> canonicalHeaders = new TreeMap<>();
        for (String headerName : signedHeaderNames) {
            List<String> values = normalized.get(headerName);
            String headerValue = (values == null || values.isEmpty()) ? "" : values.get(0).trim();
            if (values == null) {
                logger.warn("Signed header '{}' not found in request headers: {}", headerName, headers.keySet());
            }
            canonicalHeaders.put(headerName, headerValue);
        }
        
        StringBuilder canonicalHeadersString = new StringBuilder();
        for (Map.Entry<String, String> entry : canonicalHeaders.entrySet()) {
            canonicalHeadersString.append(entry.getKey()).append(":").append(entry.getValue()).append("\n");
        }
        
        return canonicalHeadersString.toString();
    }
    
    /**
     * Creates the signed headers string (lexicographically sorted, lowercase, semicolon-joined).
     */
    private String createSignedHeaders(Set<String> signedHeaderNames) {
        return String.join(";", signedHeaderNames);
    }

    private static Set<String> parseSignedHeaders(String signedHeadersParam) {
        Set<String> names = new TreeSet<>();
        if (signedHeadersParam == null || signedHeadersParam.isBlank()) {
            return names;
        }
        for (String part : signedHeadersParam.split(";")) {
            String name = part.trim().toLowerCase(Locale.ROOT);
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        return names;
    }
    
    /**
     * Creates the string to sign using shared utilities
     */
    private String createStringToSign(String date, String region, String canonicalRequest) {
        String dateOnly = date.substring(0, 8); // YYYYMMDD
        return AwsSigV4Calculator.buildStringToSign(date, dateOnly, region, "s3", canonicalRequest);
    }
    
    /**
     * Calculates the final signature using shared utilities
     */
    private String calculateSignature(String date, String region, String stringToSign) {
        try {
            String dateOnly = date.substring(0, 8); // YYYYMMDD
            return AwsSigV4Calculator.calculateSignature(stringToSign, dateOnly, region, "s3", secretKey);
        } catch (Exception e) {
            logger.error("Error calculating signature", e);
            return null;
        }
    }
    
    /**
     * Parses a query string into a map of parameter names to values
     */
    private Map<String, String> parseQueryString(String queryString) {
        Map<String, String> params = new HashMap<>();
        if (queryString == null || queryString.isEmpty()) {
            return params;
        }
        
        String[] pairs = queryString.split("&");
        for (String pair : pairs) {
            String[] keyValue = pair.split("=", 2);
            if (keyValue.length == 2) {
                params.put(keyValue[0], keyValue[1]);
            }
        }
        return params;
    }
} 
