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

package com.altastata.s3gateway.controller;

import java.io.InputStream;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.io.*;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.tika.Tika;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import com.altastata.s3gateway.config.S3GatewayConfig;
import com.altastata.s3gateway.service.AwsSigV4Calculator;
import com.altastata.s3gateway.service.S3Service;
import com.altastata.s3gateway.service.UserData;
import com.altastata.s3gateway.service.MockS3ServiceSimple;
import com.altastata.s3gateway.service.ObjectTaggingResult;
import com.altastata.s3gateway.util.ObjectTaggingXml;
import com.altastata.s3gateway.util.S3XmlUtils;

import com.altastata.grpc.S3CredentialsRegistry;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpMethod;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MediaType;
import io.micronaut.context.annotation.Requires;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Consumes;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Delete;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Head;
import io.micronaut.http.annotation.Header;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.annotation.Put;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import jakarta.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import io.micronaut.http.server.types.files.StreamedFile;

/**
 * S3-compatible REST API controller that translates S3 operations to AltaStata calls.
 * 
 * This controller implements core S3 API endpoints following the same patterns
 * as the existing AltaStataFileSystemController.
 */
/**
 * Gated by {@code altastata.services.s3gateway.enabled} (default {@code false})
 * so the unified {@code altastata-services} JVM does not register S3 routes in
 * the gRPC-only deployment (Python wheel). When the gate is on, S3 listens on
 * :9876 and gRPC / the Web Console listen on :9877 in the same process.
 */
/**
 * The S3Controller implements a subset of the Amazon S3 REST API.
 *
 * This controller allows standard S3 clients (like AWS CLI, Boto3, or Cyberduck) to interact 
 * with the AltaStata secure file system transparently. It translates S3 abstractions (Buckets, Keys,
 * Multipart Uploads) into AltaStata abstractions (Directories, Files, Chunks, Accounts).
 * 
 * Security: It authenticates requests using AWS Signature Version 4 (SigV4) against the configured 
 * user credentials and enforces Path Traversal protection (via SecurityValidationFilter).
 */
@Controller
@Singleton
@Requires(property = "altastata.services.s3gateway.enabled", value = "true", defaultValue = "false")
public class S3Controller {
    
    private static final Logger logger = LoggerFactory.getLogger(S3Controller.class);

    /**
     * Accept the literal {@code test-signature} shortcut. Off by default.
     * Set {@code ALTASTATA_S3_ACCEPT_TEST_SIGNATURES=true} only for local/unit tests.
     */
    private static boolean acceptTestSignatures() {
        if (Boolean.parseBoolean(System.getenv("ALTASTATA_S3_ACCEPT_TEST_SIGNATURES"))) {
            return true;
        }
        return Boolean.parseBoolean(System.getProperty("altastata.s3.accept-test-signatures"));
    }
    
    // Configuration and Services
    private final S3GatewayConfig config;
    private static final Tika tika = new Tika();

    /** Reuse {@link UserData} (and its {@code MultipartUploadManager}) per issued access key. */
    private final Map<String, UserData> issuedCredentialsUserData = new ConcurrentHashMap<>();
    private final java.util.Optional<S3CredentialsRegistry> credentialsRegistry;

    /**
     * Default constructor for S3Controller initializing with no credentials registry.
     */
    public S3Controller() {
        this(java.util.Optional.empty());
    }

    /**
     * Constructs S3Controller with the specified credentials registry and default gateway config
     * (used by tests; Micronaut uses the {@link S3GatewayConfig}-injecting constructor).
     *
     * @param credentialsRegistry optional credentials registry for S3 session lookup
     */
    public S3Controller(java.util.Optional<S3CredentialsRegistry> credentialsRegistry) {
        this(credentialsRegistry, new S3GatewayConfig());
    }

    /**
     * Constructs S3Controller with the specified credentials registry.
     *
     * @param credentialsRegistry optional credentials registry for S3 session lookup
     * @param config gateway settings bound from the {@code s3gateway} configuration prefix
     */
    @Inject
    public S3Controller(java.util.Optional<S3CredentialsRegistry> credentialsRegistry, S3GatewayConfig config) {
        this.config = config == null ? new S3GatewayConfig() : config;
        this.credentialsRegistry = credentialsRegistry == null
                ? java.util.Optional.empty() : credentialsRegistry;
        logger.info("S3 Controller initialized");
        if (this.credentialsRegistry.isPresent()) {
            logger.info("S3 Controller: S3CredentialsRegistry wired for issued credential lookup");
        } else {
            logger.warn("S3 Controller: no S3CredentialsRegistry — only test-mode testkey auth is available");
        }
    }
    
    // ==================== XML TEMPLATES ====================
    
    private static final String BUCKET_LIST_XML = """
        <?xml version="1.0" encoding="UTF-8"?>
        <ListAllMyBucketsResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
            <Owner>
                <ID>%s</ID>
                <DisplayName>%s</DisplayName>
            </Owner>
            <Buckets>%s</Buckets>
        </ListAllMyBucketsResult>
        """;
    
    private static final String OBJECT_LIST_XML =
        "<ListBucketResult>\n" +
        "    <Name>%s</Name>\n" +
        "    <Prefix>%s</Prefix>\n" +
        "  <KeyCount>%d</KeyCount>\n" +
        "    <MaxKeys>%d</MaxKeys>\n" +
        "    <IsTruncated>%b</IsTruncated>\n" +
        "%s" + // CommonPrefixes
        "%s" + // Contents
        "%s" + // NextContinuationToken
        "</ListBucketResult>";

    private static final String OBJECT_ENTRY_XML = """
        <Contents>
            <Key>%s</Key>
            <LastModified>%s</LastModified>
            <ETag>"%s"</ETag>
            <Size>%d</Size>
            <StorageClass>STANDARD</StorageClass>
        </Contents>
        """;

    private static final String S3_ERROR_XML = """
        <?xml version="1.0" encoding="UTF-8"?>
        <Error>
            <Code>%s</Code>
            <Message>%s</Message>
            <Resource>%s</Resource>
            <RequestId>%s</RequestId>
            <HostId>%s</HostId>
        </Error>
        """;
    
    private static final String S3_BUCKET_ERROR_XML = """
        <?xml version="1.0" encoding="UTF-8"?>
        <Error>
            <Code>%s</Code>
            <Message>%s</Message>
            <BucketName>%s</BucketName>
            <RequestId>%s</RequestId>
            <HostId>%s</HostId>
        </Error>
        """;


    /** Max DeleteObjects request body (characters of the decoded XML): 1 MiB. */
    private static final int MAX_DELETE_XML_CHARS = 1_048_576;
    /** Max PutObjectTagging / CompleteMultipartUpload request body: 1 MiB. */
    private static final int MAX_TAGGING_XML_BYTES = 1_048_576;
    private static final int MAX_COMPLETE_MULTIPART_XML_CHARS = 1_048_576;
    /** Max keys per DeleteObjects request (S3 limit). */
    private static final int MAX_DELETE_KEYS = 1000;

    // ==================== VALIDATION METHODS ====================

    /**
     * Validate S3 bucket name format
     */
    private boolean isValidBucketName(String bucketName) {
        return bucketName != null && bucketName.matches("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$");
    }

    /**
     * Validate presigned URL credentials
     */
    private HttpResponse<String> validatePresignedUrl(HttpRequest<?> request, String bucket, String key) {
        String queryString = request.getUri().getQuery();

        if (!hasAnyPresignedParam(queryString)) {
            return null; // Not a presigned URL
        }

        // Any presigned parameter present => ALL of them are required. Never treat a partial
        // set as "valid" (null).
        if (!isPresignedQuery(queryString)) {
            logger.warn("Rejecting incomplete presigned URL query parameters");
            return createSignatureDoesNotMatchError(bucket, key);
        }

        logger.info("Validating presigned URL credentials");
        
        String signatureParam = extractQueryParameter(queryString, "X-Amz-Signature");

        if (acceptTestSignatures() && signatureParam != null && signatureParam.equals("test-signature")) {
            return null;
        }
        
        S3Service.ValidationResult validationResult = validatePresignedUrlWithContext(
            request.getMethod().name(),
            request.getUri().toString(),
            queryString,
            request.getHeaders().asMap(),
            bucket,
            key
        );
        
        if (!validationResult.isValid()) {
            logger.info("Presigned validation failed: errorType={}", validationResult.getErrorType());
            
            String errorCode = validationResult.getErrorType().name();
            String errorMessage = validationResult.getMessage();
            io.micronaut.http.HttpStatus status = io.micronaut.http.HttpStatus.FORBIDDEN;

            return createS3Error(errorCode, errorMessage, bucket, key, status);
        }
        logger.debug("validatePresignedUrl: Valid presigned URL, returning null");
        return null; // Valid presigned URL
    }

    private static final String[] PRESIGNED_PARAMS = {
        "X-Amz-Algorithm", "X-Amz-Credential", "X-Amz-Signature",
        "X-Amz-Date", "X-Amz-Expires", "X-Amz-SignedHeaders"
    };

    private static boolean hasQueryParam(String queryString, String paramName) {
        if (queryString == null || queryString.isEmpty()) {
            return false;
        }
        for (String param : queryString.split("&")) {
            if (param.equals(paramName) || param.startsWith(paramName + "=")) {
                return true;
            }
        }
        return false;
    }

    /** True when at least one SigV4 presigned query parameter is present. */
    private static boolean hasAnyPresignedParam(String queryString) {
        for (String name : PRESIGNED_PARAMS) {
            if (hasQueryParam(queryString, name)) {
                return true;
            }
        }
        return false;
    }

    /** True only when ALL six SigV4 presigned query parameters are present. */
    static boolean isPresignedQuery(String queryString) {
        for (String name : PRESIGNED_PARAMS) {
            if (!hasQueryParam(queryString, name)) {
                return false;
            }
        }
        return true;
    }

    /** Show first 4 + "…" + last 4 characters of an access key for logs; short keys are fully masked. */
    static String truncateAccessKey(String accessKey) {
        return S3Service.truncateAccessKey(accessKey);
    }

    /**
     * Validate presigned URL with full request context
     */
    public S3Service.ValidationResult validatePresignedUrlWithContext(String method, String uri, String queryString,
                                                                      Map<String, List<String>> headers, String bucket, String key) {
        logger.info("Validating presigned URL with context for bucket={}, key={}", bucket, key);

        // Extract access key from presigned URL query parameters
        String accessKey = extractAccessKeyFromPresignedUrl(queryString);
        UserData userData = getUserDataByAccessKey(accessKey);

        // Check if userData is null (invalid access key)
        if (userData == null) {
            logger.warn("Invalid access key for presigned URL validation: {}", truncateAccessKey(accessKey));
            return new S3Service.ValidationResult(S3Service.ValidationErrorType.InvalidAccessKeyId,
                    "The Access Key Id you provided does not exist in our records.");
        }

        if (userData.getPresignedValidator() == null) {
            logger.warn("Validator not initialized, rejecting request");
            return new S3Service.ValidationResult(S3Service.ValidationErrorType.SignatureDoesNotMatch,
                    "Signature validation not available.");
        }

        boolean isValid = userData.getPresignedValidator().validatePresignedUrlSignature(method, uri, queryString, headers);

        if (isValid) {
            logger.info("Presigned URL signature validation passed");
            return new S3Service.ValidationResult(null, null); // Valid
        } else {
            logger.info("Presigned URL signature validation failed");
            return new S3Service.ValidationResult(S3Service.ValidationErrorType.SignatureDoesNotMatch,
                    "The request signature we calculated does not match the signature you provided. Check your key and signing method.");
        }
    }

    // ==================== ERROR RESPONSE METHODS ====================
    
    /**
     * Create S3 error response - consolidated method to eliminate redundancy
     */
    private HttpResponse<String> createS3Error(String code, String message, String bucket, String key, io.micronaut.http.HttpStatus status) {
        String resource = "/" + bucket + (key != null ? "/" + key : "");
        String requestId = java.util.UUID.randomUUID().toString();
        String hostId = requestId + "-" + System.currentTimeMillis();
        
        String errorXml;
        if (code.equals("InvalidAccessKeyId")) {
            errorXml = String.format(S3_ERROR_XML, escapeXml(code), escapeXml(message), escapeXml(resource), requestId, hostId);
        } else if (key == null && (code.equals("NoSuchBucket") || code.equals("InvalidBucketName") || 
                                  code.equals("AccessDenied") || code.equals("SignatureDoesNotMatch"))) {
            errorXml = String.format(S3_BUCKET_ERROR_XML, escapeXml(code), escapeXml(message), escapeXml(bucket), requestId, hostId);
        } else {
            errorXml = String.format(S3_ERROR_XML, escapeXml(code), escapeXml(message), escapeXml(resource), requestId, hostId);
        }
        
        HttpResponse<String> response = HttpResponse.status(status)
                .body(errorXml)
                .header("Content-Type", "application/xml")
                .header("Date", java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)))
                .header("X-Amz-Request-Id", requestId)
                .header("X-Amz-Id-2", hostId)
                .header("Server", "AltaStata-S3Gateway");
        
        logResponse(response, code + " Error");
        return response;
    }
    
    /**
     * Creates an S3 NoSuchKey error HTTP response.
     *
     * @param bucket target bucket name
     * @param key target key path
     * @return NoSuchKey error response
     */
    private HttpResponse<String> createNoSuchKeyError(String bucket, String key) {
        return createS3Error("NoSuchKey", "The specified key does not exist.", bucket, key, io.micronaut.http.HttpStatus.NOT_FOUND);
    }

    /**
     * Creates an S3 NoSuchUpload error HTTP response.
     *
     * @param bucket target bucket name
     * @param key target key path
     * @return NoSuchUpload error response
     */
    private HttpResponse<String> createNoSuchUploadError(String bucket, String key) {
        return createS3Error("NoSuchUpload",
                "The specified multipart upload does not exist. The upload ID might be invalid, or the multipart upload might have been aborted or completed.",
                bucket, key, io.micronaut.http.HttpStatus.NOT_FOUND);
    }

    /**
     * Creates an S3 NoSuchBucket error HTTP response.
     *
     * @param bucket target bucket name
     * @return NoSuchBucket error response
     */
    private HttpResponse<String> createNoSuchBucketError(String bucket) {
        return createS3Error("NoSuchBucket", "The specified bucket does not exist.", bucket, null, io.micronaut.http.HttpStatus.NOT_FOUND);
    }

    /**
     * Creates an S3 AccessDenied error HTTP response.
     *
     * @param bucket target bucket name
     * @param key target key path
     * @return AccessDenied error response
     */
    private HttpResponse<String> createAccessDeniedError(String bucket, String key) {
        return createS3Error("AccessDenied", "Access Denied", bucket, key, io.micronaut.http.HttpStatus.FORBIDDEN);
    }

    /**
     * Creates an S3 SignatureDoesNotMatch error HTTP response.
     *
     * @param bucket target bucket name
     * @param key target key path
     * @return SignatureDoesNotMatch error response
     */
    private HttpResponse<String> createSignatureDoesNotMatchError(String bucket, String key) {
        return createS3Error("SignatureDoesNotMatch", "The request signature we calculated does not match the signature you provided. Check your key and signing method.", bucket, key, io.micronaut.http.HttpStatus.FORBIDDEN);
    }

    /**
     * Creates an S3 InvalidBucketName error HTTP response.
     *
     * @param bucket target bucket name
     * @return InvalidBucketName error response
     */
    private HttpResponse<String> createInvalidBucketNameError(String bucket) {
        return createS3Error("InvalidBucketName", "The specified bucket is not valid.", bucket, null, io.micronaut.http.HttpStatus.BAD_REQUEST);
    }

    /**
     * Creates an S3 InvalidTag error HTTP response.
     *
     * @param bucket target bucket name
     * @param key target key path
     * @return InvalidTag error response
     */
    private HttpResponse<String> createInvalidTagError(String bucket, String key) {
        return createS3Error("InvalidTag", "Your tag key or value is invalid.", bucket, key, io.micronaut.http.HttpStatus.BAD_REQUEST);
    }

    /**
     * Creates an S3 MalformedXML error HTTP response.
     *
     * @param bucket target bucket name
     * @param key target key path
     * @return MalformedXML error response
     */
    private HttpResponse<String> createMalformedXmlError(String bucket, String key) {
        return createS3Error("MalformedXML", "The XML you provided was not well-formed or did not validate against our published schema.", bucket, key, io.micronaut.http.HttpStatus.BAD_REQUEST);
    }

    /**
     * Creates an S3 InternalError HTTP response.
     *
     * @param bucket target bucket name
     * @param key target key path
     * @return InternalError response
     */
    private HttpResponse<String> createInternalError(String bucket, String key) {
        return createS3Error("InternalError", "We encountered an internal error. Please try again.", bucket, key, io.micronaut.http.HttpStatus.INTERNAL_SERVER_ERROR);
    }

    /**
     * Checks if the incoming request is specifically an S3 object tagging sub-resource operation.
     *
     * @param request the incoming HTTP request
     * @return true if the tagging parameter is present; false otherwise
     */
    private boolean isObjectTaggingRequest(HttpRequest<?> request) {
        String queryString = request.getUri().getQuery();
        if (queryString == null) {
            return false;
        }
        for (String param : queryString.split("&")) {
            String name = param.contains("=") ? param.substring(0, param.indexOf('=')) : param;
            if ("tagging".equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Maps an internal ObjectTaggingResult state to an appropriate error response if needed.
     *
     * @param result target tagging result
     * @param bucket target bucket name
     * @param key target key path
     * @return error HTTP response or null if successful
     */
    private HttpResponse<?> mapObjectTaggingResult(ObjectTaggingResult result, String bucket, String key) {
        switch (result.getStatus()) {
            case SUCCESS:
                return null;
            case NO_SUCH_KEY:
                return createNoSuchKeyError(bucket, key);
            case ACCESS_DENIED:
                return createAccessDeniedError(bucket, key);
            case INVALID_TAG:
                return createInvalidTagError(bucket, key);
            case MALFORMED_XML:
                return createMalformedXmlError(bucket, key);
            case INTERNAL_ERROR:
            default:
                return createInternalError(bucket, key);
        }
    }

    /**
     * Resolves and returns the object tags associated with the given bucket and key path.
     *
     * @param bucket target bucket name
     * @param key target key path
     * @param request the incoming HTTP request
     * @return object tagging XML response or error response
     */
    private HttpResponse<?> handleGetObjectTagging(String bucket, String key, HttpRequest<?> request) {
        logger.info("S3 API: GetObjectTagging: {}/{}", bucket, key);
        logSignatureHeaders(request, "getObjectTagging");

        AuthContext auth = authenticateAndCheckBucket(request, "getObjectTagging", bucket, key, true);
        if (auth.hasError()) {
            return auth.error();
        }
        UserData userData = auth.userData();

        ObjectTaggingResult result = userData.getS3Service().getObjectTagging(bucket, key);
        HttpResponse<?> errorResponse = mapObjectTaggingResult(result, bucket, key);
        if (errorResponse != null) {
            logResponse(errorResponse, "GetObjectTagging");
            return errorResponse;
        }

        String xml = ObjectTaggingXml.toXml(result.getTags());
        HttpResponse<String> response = HttpResponse.ok(xml)
                .header("Content-Type", "application/xml")
                .header("Date", java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)))
                .header("Server", "AltaStata-S3Gateway");
        logResponse(response, "GetObjectTagging");
        return response;
    }

    private HttpResponse<?> handlePutObjectTagging(String bucket, String key, HttpRequest<?> request,
                                                   InputStream inputStream) {
        logger.info("S3 API: PutObjectTagging: {}/{}", bucket, key);
        logSignatureHeaders(request, "putObjectTagging");

        AuthContext auth = authenticateAndCheckBucket(request, "putObjectTagging", bucket, key, true);
        if (auth.hasError()) {
            return auth.error();
        }
        UserData userData = auth.userData();

        if (inputStream == null) {
            HttpResponse<?> response = createMalformedXmlError(bucket, key);
            logResponse(response, "PutObjectTagging");
            return response;
        }

        String taggingXml;
        try {
            byte[] taggingBytes = org.apache.commons.io.input.BoundedInputStream.builder()
                    .setInputStream(inputStream)
                    .setMaxCount(MAX_TAGGING_XML_BYTES + 1L)
                    .get()
                    .readAllBytes();
            if (taggingBytes.length > MAX_TAGGING_XML_BYTES) {
                HttpResponse<?> response = createS3Error("EntityTooLarge",
                        "Your proposed request body exceeds the maximum allowed size.", bucket, key,
                        io.micronaut.http.HttpStatus.BAD_REQUEST);
                logResponse(response, "PutObjectTagging");
                return response;
            }
            taggingXml = new String(taggingBytes, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            HttpResponse<?> response = createMalformedXmlError(bucket, key);
            logResponse(response, "PutObjectTagging");
            return response;
        }

        ObjectTaggingResult result = userData.getS3Service().putObjectTagging(bucket, key, taggingXml);
        HttpResponse<?> errorResponse = mapObjectTaggingResult(result, bucket, key);
        if (errorResponse != null) {
            logResponse(errorResponse, "PutObjectTagging");
            return errorResponse;
        }

        HttpResponse<?> response = HttpResponse.ok()
                .header("Date", java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)))
                .header("Server", "AltaStata-S3Gateway");
        logResponse(response, "PutObjectTagging");
        return response;
    }

    /**
     * Creates an S3 InvalidAccessKeyId error HTTP response.
     *
     * @param accessKey target access key ID
     * @param key target key path
     * @return InvalidAccessKeyId error response
     */
    private HttpResponse<String> createInvalidAccessKeyError(String accessKey, String key) {
        logger.warn("InvalidAccessKeyId for access key {}", truncateAccessKey(accessKey));
        return createS3Error("InvalidAccessKeyId",
                "The Access Key Id you provided does not exist in our records.", "", key,
                io.micronaut.http.HttpStatus.FORBIDDEN);
    }

    // ==================== UTILITY METHODS ====================
    
    /**
     * Detect content type from object key using Apache Tika
     */
    private String detectContentType(String objectKey) {
        try {
            String detectedType = tika.detect(objectKey);
            logger.debug("Detected content type for '{}': {}", objectKey, detectedType);
            return detectedType != null ? detectedType : "application/octet-stream";
        } catch (Exception e) {
            logger.debug("Failed to detect content type for '{}', using fallback: {}", objectKey, e.getMessage());
            return "application/octet-stream";
        }
    }
    
    /**
     * Log response status, operation and body length at DEBUG (never headers or body content)
     */
    private void logResponse(HttpResponse<?> response, String operation) {
        if (!logger.isDebugEnabled()) {
            return;
        }
        try {
            String bodyLength = "0";
            if (response.getBody().isPresent()) {
                Object body = response.getBody().get();
                if (body instanceof String str) {
                    bodyLength = String.valueOf(str.length());
                } else if (body instanceof byte[] bytes) {
                    bodyLength = String.valueOf(bytes.length);
                } else {
                    bodyLength = "n/a";
                }
            }
            logger.debug("S3 response: operation={} status={} bodyLength={}",
                    operation, response.getStatus().getCode(), bodyLength);
        } catch (Exception e) {
            logger.debug("Error logging response", e);
        }
    }

    /**
     * Log signature-related headers for debugging
     */
    private void logSignatureHeaders(HttpRequest<?> request, String operation) {
        if (!logger.isDebugEnabled()) {
            return;
        }
        logger.debug("=== SIGNATURE HEADERS DEBUG [{}] ===", operation);
        logger.debug("Request Path: {}", request.getUri().getPath());
        logger.debug("Request Method: {}", request.getMethod());
        logger.debug("Has Query String: {}", request.getUri().getQuery() != null);

        // Log all headers
        logger.debug("All Headers:");
        request.getHeaders().forEach((name, values) -> {
            for (String value : values) {
                logger.debug("  {}: {}", name, redactHeader(name, value));
            }
        });

        // Log signature-specific headers
        logger.debug("Signature-Related Headers:");
        String authHeader = request.getHeaders().get("Authorization");
        String dateHeader = request.getHeaders().get("X-Amz-Date");
        String contentSha256 = request.getHeaders().get("X-Amz-Content-SHA256");
        String securityToken = request.getHeaders().get("X-Amz-Security-Token");
        String hostHeader = request.getHeaders().get("Host");

        logger.debug("  Authorization: {}", redactHeader("Authorization", authHeader));
        logger.debug("  X-Amz-Date: {}", dateHeader);
        logger.debug("  X-Amz-Content-SHA256: {}", contentSha256);
        logger.debug("  X-Amz-Security-Token: {}", redactHeader("X-Amz-Security-Token", securityToken));
        logger.debug("  Host: {}", hostHeader);
        logger.debug("=== END SIGNATURE HEADERS DEBUG ===");
    }
    
    /**
     * Perform signature validation using AWS SDK v2
     * Returns error response if validation fails, null if successful
     */
    private HttpResponse<String> performSignatureValidation(HttpRequest<?> request, String operation) {
        try {
            logger.debug("=== SIGNATURE VALIDATION [{}] ===", operation);
            
            // Non-SigV4 Authorization schemes (e.g. legacy "AWS key:secret") are never accepted
            String presentAuth = request.getHeaders().get("Authorization");
            if (presentAuth != null && !presentAuth.trim().isEmpty()
                    && !presentAuth.startsWith("AWS4-HMAC-SHA256")
                    && !(acceptTestSignatures() && presentAuth.contains("test-signature"))) {
                logger.warn("Invalid signature format - not AWS SigV4");
                return createSignatureDoesNotMatchError("", "");
            }
            
            // Extract access key from request
            String accessKey = extractAccessKeyFromRequest(request);
            
            // Check if access key is provided
            if (!isValidAccessKeyFormat(accessKey)) {
                logger.warn("No access key provided");
                return createAccessDeniedError("", "");
            }
            
            UserData userData = getUserDataByAccessKey(accessKey);
            
            if (userData == null) {
                logger.warn("Invalid access key: {}", truncateAccessKey(accessKey));
                return createInvalidAccessKeyError(accessKey, "");
            }
            
            // Extract headers for signature validation
            String authHeader = request.getHeaders().get("Authorization");

            // Check if Authorization header exists
            if (authHeader == null || authHeader.trim().isEmpty()) {
                logger.warn("No Authorization header found");
                return createAccessDeniedError("", "");
            }
            
            if (acceptTestSignatures() && authHeader.contains("test-signature")) {
                logger.info("Accepting test signature for operation: {}", operation);
                return null;
            }

            // Only AWS SigV4 is supported
            if (authHeader.startsWith("AWS4-HMAC-SHA256")) {
                logger.debug("Processing AWS SigV4 signature for operation: {}", operation);
            } else {
                logger.warn("Invalid signature format - not AWS SigV4");
                return createSignatureDoesNotMatchError("", "");
            }
            
            // Convert headers to Map for validation
            Map<String, String> headers = new HashMap<>();
            request.getHeaders().forEach((name, values) -> {
                if (!values.isEmpty()) {
                    headers.put(name, values.get(0));
                }
            });
                        
            if (logger.isDebugEnabled()) {
                logger.debug("=== SIGNATURE VALIDATION DEBUG ===");
                logger.debug("Method: {}", request.getMethod());
                logger.debug("Path: {}", request.getUri().getPath());
                logger.debug("Raw Path: {}", request.getUri().getRawPath());
                logger.debug("Has Query: {}", request.getUri().getQuery() != null);
                logger.debug("All Headers:");
                headers.forEach((name, value) -> {
                    logger.debug("  {}: {}", name, redactHeader(name, value));
                });
            }
            
            // Recreate signature for comparison using x-amz-content-sha256 header
            // This avoids reading the body and consuming the InputStream
            // Use raw path/query so percent-encoding (and literal '+') survive; getQuery() would
            // turn '+' into space and break continuation-token / SigV4 on page 2 (F-17).
            String rawPath = request.getUri().getRawPath();
            String rawQueryString = request.getUri().getRawQuery();
            String recreatedAuthHeader = userData.getGeneralValidator().getRecreatedAuthorizationHeader(
                request.getMethod().toString(),
                rawPath,
                rawQueryString,
                headers
            );
            
            logger.debug("Client Authorization: {}", redactHeader("Authorization", authHeader));
            logger.debug("Server Recreated: {}", redactHeader("Authorization", recreatedAuthHeader));
            
            // Compare signatures
            boolean signaturesMatch = userData.getGeneralValidator().compareSignatures(authHeader, recreatedAuthHeader);
            logger.debug("Signatures Match: {}", signaturesMatch);
            
            // Return error if signatures don't match
            if (!signaturesMatch) {
                logger.warn("Signature validation failed - signatures do not match");
                return createSignatureDoesNotMatchError("", "");
            }
            
            return null; // Validation successful
            
        } catch (Exception e) {
            logger.error("Error during signature validation: {}", e.getMessage(), e);
            return createSignatureDoesNotMatchError("", "");
        }
    }

    /**
     * Extract a query parameter from a query string
     */
    private String extractQueryParameter(String queryString, String paramName) {
        if (queryString == null || paramName == null) {
            return null;
        }
        
        String[] params = queryString.split("&");
        for (String param : params) {
            if (param.startsWith(paramName + "=")) {
                return param.substring(paramName.length() + 1);
            }
        }
        return null;
    }

    private String redactHeader(String name, String value) {
        if (value == null) {
            return null;
        }
        if ("authorization".equalsIgnoreCase(name) || "x-amz-security-token".equalsIgnoreCase(name)) {
            return "<redacted>";
        }
        return value;
    }
    
    /**
     * Extract access key from authorization header
     */
    private String extractAccessKeyFromAuthHeader(String authHeader) {
        if (authHeader == null || !authHeader.startsWith("AWS4-HMAC-SHA256")) {
            return null;
        }
        
        try {
            // Parse: AWS4-HMAC-SHA256 Credential=testkey/20240101/us-east-1/s3/aws4_request
            String credentialPart = authHeader.split("Credential=")[1].split(",")[0];
            return credentialPart.split("/")[0];
        } catch (Exception e) {
            logger.warn("Failed to extract access key from Authorization header");
            return null;
        }
    }
    
    /**
     * Extract access key from presigned URL query parameters
     */
    private String extractAccessKeyFromPresignedUrl(String queryString) {
        if (queryString == null || !queryString.contains("X-Amz-Credential=")) {
            return null;
        }
        
        try {
            // Parse query string to find X-Amz-Credential
            String[] pairs = queryString.split("&");
            for (String pair : pairs) {
                if (pair.startsWith("X-Amz-Credential=")) {
                    String credential = pair.split("=")[1];
                    return credential.split("/")[0];
                }
            }
        } catch (Exception e) {
            logger.warn("Failed to extract access key from presigned URL");
        }
        
        return null;
    }
    
    /**
     * Extract access key from request (tries all methods)
     */
    private String extractAccessKeyFromRequest(HttpRequest<?> request) {
        String authHeader = request.getHeaders().get("Authorization");
        String queryString = request.getUri().getQuery();
        
        // Try AWS SigV4 authorization header first
        if (authHeader != null) {
            String accessKey = extractAccessKeyFromAuthHeader(authHeader);
            if (accessKey != null) {
                return accessKey;
            }
        }
        
        // Try presigned URL query parameters
        if (queryString != null) {
            String accessKey = extractAccessKeyFromPresignedUrl(queryString);
            if (accessKey != null) {
                return accessKey;
            }
        }
        
        return null;
    }
    
    /**
     * Drop the cached {@link UserData} for an access key that is no longer issued and abort any
     * multipart uploads it still holds (buffered parts / partial file versions would otherwise leak).
     */
    private void evictIssuedUserData(String accessKey) {
        evictIssuedUserData(accessKey, null);
    }

    /**
     * Drop cached {@link UserData} for {@code accessKey}. When {@code expected}
     * is set, remove only that instance so a parallel request cannot discard a
     * {@link UserData} just rebuilt on the live filesystem after a password change.
     */
    private void evictIssuedUserData(String accessKey, UserData expected) {
        UserData evicted;
        if (expected != null) {
            if (!issuedCredentialsUserData.remove(accessKey, expected)) {
                return;
            }
            evicted = expected;
        } else {
            evicted = issuedCredentialsUserData.remove(accessKey);
            if (evicted == null) {
                return;
            }
        }
        try {
            evicted.getS3Service().abortAllMultipartUploads();
        } catch (RuntimeException e) {
            logger.warn("Failed to abort multipart uploads while evicting UserData for {}: {}",
                    truncateAccessKey(accessKey), e.getMessage());
        }
    }

    /**
     * Get UserData for the given access key
     */
    private UserData getUserDataByAccessKey(String accessKey) {
        if (accessKey == null) {
            // Return null for null access key
            return null;
        }

        if (credentialsRegistry.isPresent()) {
            java.util.Optional<S3CredentialsRegistry.S3ResolveResult> resolved =
                    credentialsRegistry.get().resolveForS3(accessKey);
            if (resolved.isPresent()) {
                S3CredentialsRegistry.S3ResolveResult result = resolved.get();
                UserData cached = issuedCredentialsUserData.get(accessKey);
                if (cached != null && cached.getAltaStataFileSystem() != result.fileSystem()) {
                    evictIssuedUserData(accessKey, cached);
                }
                return issuedCredentialsUserData.computeIfAbsent(accessKey, k ->
                        UserData.forIssuedCredentials(
                                k,
                                result.secretAccessKey(),
                                result.fileSystem(),
                                config.getDefaultRegion()));
            }
            evictIssuedUserData(accessKey);
        }

        // In test mode, automatically create a test UserData for testkey
        if ("testkey".equals(accessKey) && isTestMode()) {
            logger.info("Creating test UserData for testkey in test mode");
            return issuedCredentialsUserData.computeIfAbsent("testkey", k -> new UserData("us-east-1"));
        }

        // Return null if not found
        logger.warn("UserData not found for accessKey: {}", truncateAccessKey(accessKey));
        return null;
    }

    /**
     * Check if test mode is enabled
     */
    private boolean isTestMode() {
        String testMode = System.getProperty("altastata.test.mode");
        return "true".equals(testMode) || "1".equals(testMode);
    }
    
    /**
     * Check if access key is valid format (not null and not empty)
     */
    private boolean isValidAccessKeyFormat(String accessKey) {
        return accessKey != null && !accessKey.trim().isEmpty();
    }

    // ==================== BUCKET OPERATIONS ====================
    
    /**
     * List all buckets (S3 API: GET /)
     */
    @Get("/")
    @Produces(MediaType.APPLICATION_XML)
    public HttpResponse<String> listBuckets(HttpRequest<?> request) {
        logger.info("S3 API: List buckets");
        
        // Log signature-related headers for debugging
        logSignatureHeaders(request, "listBuckets");

        AuthContext auth = authenticateAndCheckBucket(request, "listBuckets", null, null, false);
        if (auth.hasError()) {
            logResponse(auth.error(), "ListBuckets");
            return auth.error();
        }
        
        try {
            UserData userData = auth.userData();
            StringBuilder buckets = new StringBuilder();
            for (String bucketName : userData.getS3Service().getBuckets()) {
                buckets.append(String.format("""
                    <Bucket>
                        <Name>%s</Name>
                        <CreationDate>%s</CreationDate>
                    </Bucket>
                    """, escapeXml(bucketName), escapeXml(config.getDefaultBucketCreationDate())));
            }
            
            String responseXml = String.format(BUCKET_LIST_XML, escapeXml(config.getOwnerId()), escapeXml(config.getOwnerDisplayName()), buckets.toString());
            HttpResponse<String> response = HttpResponse.ok(responseXml);
            logResponse(response, "ListBuckets");
            return response;
            
        } catch (Exception e) {
            logger.error("Error listing buckets", e);
            HttpResponse<String> response = HttpResponse.serverError();
            logResponse(response, "ListBuckets");
            return response;
        }
    }
    
    /**
     * Create bucket (S3 API: PUT /{bucket})
     */
    @Put("/{bucket}")
    @Produces(MediaType.APPLICATION_XML)
    @Consumes(MediaType.ALL)
    public HttpResponse<String> createBucket(@PathVariable String bucket, HttpRequest<?> request) {
        // Log signature-related headers for debugging
        logSignatureHeaders(request, "createBucket");

        // Bucket does not exist yet — authenticate only (requireBucket=false).
        AuthContext auth = authenticateAndCheckBucket(request, "createBucket", bucket, null, false);
        if (auth.hasError()) {
            logResponse(auth.error(), "CreateBucket");
            return auth.error();
        }
        
        try {
            UserData userData = auth.userData();
            boolean success = userData.getS3Service().createBucket(bucket);
            
            if (success) {
                HttpResponse<String> response = HttpResponse.ok();
                logResponse(response, "CreateBucket Success");
                return response;
            } else {
                HttpResponse<String> response = HttpResponse.serverError();
                logResponse(response, "CreateBucket Error");
                return response;
            }
            
        } catch (Exception e) {
            logger.error("Error creating bucket: {}", bucket, e);
            HttpResponse<String> response = HttpResponse.serverError();
            logResponse(response, "CreateBucket");
            return response;
        }
    }

    /**
     * Get bucket location, list objects, or list multipart uploads (S3 API: GET /{bucket})
     * This route must be more specific than the getObject route to avoid conflicts
     */
    @Get("/{bucket}")
    @Produces(MediaType.APPLICATION_XML)
    @ExecuteOn(TaskExecutors.BLOCKING)
    public HttpResponse<String> getBucketLocationOrListObjects(
            @PathVariable String bucket,
            @QueryValue Optional<String> location,
            @QueryValue(defaultValue = "") String prefix,
            @QueryValue Optional<Integer> maxKeys,
            @QueryValue(defaultValue = "") String uploads,
            @QueryValue(defaultValue = "") String delimiter,
            @QueryValue(defaultValue = "") String keyMarker,
            @QueryValue(defaultValue = "") String uploadIdMarker,
            @QueryValue(defaultValue = "1000") Integer maxUploads,
            HttpRequest<?> request) {

        logger.info("=== getBucketLocationOrListObjects CALLED ===");
        logger.info("Bucket: {}", bucket);
        logger.info("Location: {}", location.orElse("null"));
        logger.info("Prefix: {}", prefix);
        logger.info("MaxKeys: {}", maxKeys.orElse(null));
        logger.info("Request Path: {}", request.getUri().getPath());
        logger.info("Has Query: {}", request.getUri().getQuery() != null);
        logger.info("=== END getBucketLocationOrListObjects DEBUG ===");

        String rawQuery = request.getUri().getQuery();

        // Log signature-related headers for debugging
        logSignatureHeaders(request, "getBucketLocationOrListObjects");
        
        // Basic validation FIRST
        if (bucket.contains(" ") || !isValidBucketName(bucket)) {
            HttpResponse<String> response = createInvalidBucketNameError(bucket);
            logResponse(response, "getBucketLocationOrListObjects");
            return response;
        }

        // F-07: SigV4 validation BEFORE bucket existence / accessibility checks
        // (syntactic InvalidBucketName above intentionally stays first)
        AuthContext auth = authenticateAndCheckBucket(request, "getBucketLocationOrListObjects", bucket, null, true);
        if (auth.hasError()) {
            logResponse(auth.error(), "getBucketLocationOrListObjects");
            return auth.error();
        }
        UserData userData = auth.userData();

        // Handle list multipart uploads request
        if ("uploads".equals(uploads)) {
            return handleListMultipartUploads(bucket, prefix, delimiter, keyMarker, uploadIdMarker, maxUploads, userData);
        }
        
        // Handle bucket location request
        boolean isGetBucketLocation = rawQuery != null && rawQuery.matches("(^|&)location(=|&|$)");
        logger.info("IsGetBucketLocation detected: {}", isGetBucketLocation);
        
        if (isGetBucketLocation || location.isPresent()) {
            String locationXml = String.format("""
                <?xml version="1.0" encoding="UTF-8"?>
                <LocationConstraint xmlns="http://s3.amazonaws.com/doc/2006-03-01/">%s</LocationConstraint>
                """, config.getDefaultRegion());
            HttpResponse<String> response = HttpResponse.ok(locationXml);
            logResponse(response, "GetBucketLocation");
            return response;
        }
        
        // Handle list objects request
        Integer effectiveMaxKeys = maxKeys.orElse(null);
        String hyphenMaxKeys = request.getParameters().get("max-keys");
        if (effectiveMaxKeys == null && hyphenMaxKeys != null) {
            // S3 spells the parameter max-keys; an explicit 0 must stay distinct from "absent".
            try {
                effectiveMaxKeys = Integer.valueOf(hyphenMaxKeys.trim());
            } catch (NumberFormatException e) {
                HttpResponse<String> response = createS3Error("InvalidArgument",
                        "Provided max-keys not an integer or within integer range", bucket, null,
                        io.micronaut.http.HttpStatus.BAD_REQUEST);
                logResponse(response, "ListObjects");
                return response;
            }
        }
        return handleListObjects(bucket, prefix, delimiter, effectiveMaxKeys, request, userData);
    }

    /**
     * Handle list multipart uploads operation
     * 
     * TODO: Implement standard S3-compatible ListMultipartUploads functionality:
     * 1. Track active multipart uploads in S3Service implementations
     * 2. Store upload metadata when create_multipart_upload is called (upload ID, key, initiation date, storage class)
     * 3. Remove upload metadata when complete_multipart_upload or abort_multipart_upload is called
     * 4. Return actual upload data instead of empty list
     * 5. Support query parameters: prefix, delimiter, key-marker, upload-id-marker, max-uploads
     * 6. Return proper XML with Upload elements containing Key, UploadId, Initiated, StorageClass, etc.
     * 7. Handle pagination with NextKeyMarker and NextUploadIdMarker
     * 
     * Current implementation returns empty list (works for tests but not S3-compatible)
     */
    private HttpResponse<String> handleListMultipartUploads(String bucket, String prefix, String delimiter, 
                                                           String keyMarker, String uploadIdMarker, 
                                                           Integer maxUploads, UserData userData) {
        logger.info("S3 API: List multipart uploads: {} (prefix={})", bucket, prefix);
        
        try {
            // Get active uploads via S3Service
            List<S3Service.MultipartUploadSummary> uploadsList = userData.getS3Service().listMultipartUploads(bucket, prefix);

            StringBuilder uploadsXml = new StringBuilder();
            for (S3Service.MultipartUploadSummary u : uploadsList) {
                uploadsXml.append(String.format("""
                    <Upload>
                        <Key>%s</Key>
                        <UploadId>%s</UploadId>
                        <Initiated>%s</Initiated>
                        <StorageClass>STANDARD</StorageClass>
                    </Upload>
                """,
                    escapeXml(u.getKey()),
                    escapeXml(u.getUploadId()),
                    java.time.format.DateTimeFormatter.ISO_INSTANT.format(java.time.Instant.ofEpochMilli(u.getInitiated()))
                ));
            }

            String responseXml = String.format("""
                <?xml version="1.0" encoding="UTF-8"?>
                <ListMultipartUploadsResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <Bucket>%s</Bucket>
                    <KeyMarker>%s</KeyMarker>
                    <UploadIdMarker>%s</UploadIdMarker>
                    <MaxUploads>%d</MaxUploads>
                    <IsTruncated>false</IsTruncated>
                    %s
                </ListMultipartUploadsResult>
                """,
                escapeXml(bucket),
                keyMarker == null ? "" : escapeXml(keyMarker),
                uploadIdMarker == null ? "" : escapeXml(uploadIdMarker),
                maxUploads == null ? 1000 : maxUploads,
                uploadsXml.toString());
            
            HttpResponse<String> response = HttpResponse.ok(responseXml);
            logResponse(response, "ListMultipartUploads");
            return response;
            
        } catch (Exception e) {
            logger.error("Error listing multipart uploads: {}", bucket, e);
            HttpResponse<String> response = createInternalError(bucket, "");
            logResponse(response, "ListMultipartUploads");
            return response;
        }
    }

    /**
     * Escapes standard characters for XML serialization correctness.
     *
     * @param input raw text to escape
     * @return XML-safe escaped string
     */
    private static String escapeXml(String input) {
        return S3XmlUtils.escapeXml(input);
    }

    /**
     * SigV4 first (F-07), then resolve credentials and optionally check bucket access.
     */
    private record AuthContext(String accessKey, UserData userData, HttpResponse<String> error) {
        boolean hasError() {
            return error != null;
        }
    }

    private AuthContext authenticateAndCheckBucket(HttpRequest<?> request, String operation,
                                                   String bucket, String key, boolean requireBucket) {
        HttpResponse<String> sigError = performSignatureValidation(request, operation);
        if (sigError != null) {
            return new AuthContext(null, null, sigError);
        }
        String accessKey = extractAccessKeyFromRequest(request);
        if (!isValidAccessKeyFormat(accessKey)) {
            return new AuthContext(null, null, createAccessDeniedError("", ""));
        }
        UserData userData = getUserDataByAccessKey(accessKey);
        if (userData == null) {
            return new AuthContext(accessKey, null, createInvalidAccessKeyError(accessKey, ""));
        }
        if (requireBucket) {
            if (!userData.getS3Service().bucketExists(bucket)) {
                return new AuthContext(accessKey, userData, createNoSuchBucketError(bucket));
            }
            if (!userData.getS3Service().isBucketAccessible(bucket)) {
                return new AuthContext(accessKey, userData, createAccessDeniedError(bucket, key));
            }
        }
        return new AuthContext(accessKey, userData, null);
    }

    /**
     * Handle list objects operation. Caller must already authenticate and check the bucket.
     */
    private HttpResponse<String> handleListObjects(String bucket, String prefix, String delimiter, Integer maxKeys,
                                                   HttpRequest<?> request, UserData userData) {
        try {
            String continuationToken = request.getParameters().getFirst("continuation-token").orElse(null);
            
            // Use the new paginated method to avoid loading all objects into memory
            S3Service.PaginatedListResult paginatedResult = userData.getS3Service().listObjectsPaginated(bucket, prefix, delimiter, maxKeys, continuationToken);
            List<S3Service.S3ObjectSummary> objects = paginatedResult.getObjects();
            
            // Build objects XML from summaries
            StringBuilder objectsXml = new StringBuilder();
            for (S3Service.S3ObjectSummary summary : objects) {
                String lastModifiedString = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(summary.getLastModified()));
                objectsXml.append(String.format(OBJECT_ENTRY_XML, 
                    escapeXml(summary.getKey()), 
                    lastModifiedString, 
                    escapeXml(summary.getETag()), // unquoted hex; OBJECT_ENTRY_XML adds the surrounding quotes
                    summary.getSize()));
            }
            int objectCount = objects.size();

            // Build CommonPrefixes XML if delimiter is used
            StringBuilder commonPrefixesXml = new StringBuilder();
            if (paginatedResult.getCommonPrefixes() != null && !paginatedResult.getCommonPrefixes().isEmpty()) {
                for (String commonPrefix : paginatedResult.getCommonPrefixes()) {
                    commonPrefixesXml.append(String.format("  <CommonPrefixes><Prefix>%s</Prefix></CommonPrefixes>\n", escapeXml(commonPrefix)));
                }
            }
            
            String nextTokenXml = (paginatedResult.isTruncated() && paginatedResult.getNextContinuationToken() != null)
                ? "  <NextContinuationToken>" + escapeXml(paginatedResult.getNextContinuationToken()) + "</NextContinuationToken>\n"
                : "";

            // Use the effective maxKeys from the service response for XML
            int maxKeysForXml = paginatedResult.getMaxKeys();
            String xmlResponse = String.format(OBJECT_LIST_XML, escapeXml(bucket), escapeXml(prefix), objectCount, maxKeysForXml, paginatedResult.isTruncated(), commonPrefixesXml.toString(), objectsXml, nextTokenXml);
            
            HttpResponse<String> response = HttpResponse.ok(xmlResponse);
            logResponse(response, "ListObjects");
            return response;
            
        } catch (Exception e) {
            logger.error("Error listing objects in bucket: {}", bucket, e);
            HttpResponse<String> response = createInternalError(bucket, null);
            logResponse(response, "ListObjects");
            return response;
        }
    }

    // ==================== OBJECT OPERATIONS ====================
    
    /**
     * Upload object (S3 API: PUT /{bucket}/{key})
     * Also handles multipart upload parts (PUT /{bucket}/{key}?partNumber=X&uploadId=Y)
     */
    @Put("/{bucket}/{key:.*}")
    @Consumes({MediaType.APPLICATION_OCTET_STREAM, MediaType.APPLICATION_JSON, MediaType.TEXT_PLAIN,
            MediaType.APPLICATION_XML, MediaType.MULTIPART_FORM_DATA, MediaType.ALL})
    @ExecuteOn(TaskExecutors.BLOCKING)
    public HttpResponse<?> putObject(@PathVariable String bucket, @PathVariable String key,
                                     @QueryValue Optional<Integer> partNumber,
                                     @QueryValue Optional<String> uploadId,
                                     HttpRequest<?> request, @Body @Nullable InputStream inputStream, HttpHeaders headers) {
        
        // Check if this is a multipart upload part
        if (partNumber.isPresent() && uploadId.isPresent()) {
            return uploadPart(bucket, key, partNumber.get(), uploadId.get(), request, inputStream, headers);
        }

        if (isObjectTaggingRequest(request)) {
            return handlePutObjectTagging(bucket, key, request, inputStream);
        }

/*
        // Log ALL headers for debugging
        logger.info("=== PUT OBJECT HEADERS DEBUG ===");
        logger.info("Bucket: {}, Key: {}", bucket, key);
        logger.info("Content-Type: {}", headers.getContentType().orElse("null"));
        logger.info("Content-Length: {}", headers.getFirst("Content-Length").orElse("null"));
        
        // Log all headers
        headers.forEach((name, values) -> {
            if (!values.isEmpty()) {
                logger.info("Header '{}': '{}'", name, values.get(0));
            }
        });
        
        // Log specific headers we're interested in
        logger.info("X-Decoded-Content-Length: {}", headers.getFirst("X-Decoded-Content-Length").orElse("null"));
        logger.info("x-amz-decoded-content-length: {}", headers.getFirst("x-amz-decoded-content-length").orElse("null"));
        logger.info("X-Amz-Decoded-Content-Length: {}", headers.getFirst("X-Amz-Decoded-Content-Length").orElse("null"));
        logger.info("Content-Length: {}", headers.getFirst("Content-Length").orElse("null"));
        logger.info("x-amz-content-sha256: {}", headers.getFirst("x-amz-content-sha256").orElse("null"));
        logger.info("Transfer-Encoding: {}", headers.getFirst("Transfer-Encoding").orElse("null"));
        logger.info("=== END HEADERS DEBUG ===");
*/

        // Log signature-related headers for debugging
        logSignatureHeaders(request, "putObject");
        
        try {
            // Check for copy operation
            Optional<String> copySourceHeader = headers.getFirst("x-amz-copy-source")
                .or(() -> headers.getFirst("X-Amz-Copy-Source"))
                .or(() -> headers.getFirst("X-AMZ-COPY-SOURCE"));
                
            if (copySourceHeader.isPresent()) {
                // F-02: full SigV4 verification BEFORE any copy-source parsing / bucket lookups.
                // The validator must see the raw x-amz-copy-source header from request.getHeaders().
                AuthContext copyAuth = authenticateAndCheckBucket(request, "putObject", bucket, key, true);
                if (copyAuth.hasError()) {
                    logResponse(copyAuth.error(), "PutObject");
                    return copyAuth.error();
                }
                HttpResponse<?> response = handleCopyObject(bucket, key, copySourceHeader.get(), copyAuth.userData());
                logResponse(response, "PutObject");
                return response;
            }

            // Check if this is a directory creation request (original URI ends with /)
            String originalPath = request.getUri().getPath();
            boolean isDirectoryCreation = originalPath.endsWith("/");
            logger.info("Directory creation check - originalPath: '{}', key: '{}', endsWith('/'): {}, inputStream null: {}", originalPath, key, isDirectoryCreation, inputStream == null);
            
            if (inputStream == null && !isDirectoryCreation) {
                HttpResponse<String> response = HttpResponse.badRequest("No input stream provided");
                logResponse(response, "PutObject");
                return response;
            }

            // F-07: SigV4 validation BEFORE bucket existence / accessibility checks
            AuthContext auth = authenticateAndCheckBucket(request, "putObject", bucket, key, true);
            if (auth.hasError()) {
                logResponse(auth.error(), "PutObject");
                return auth.error();
            }
            UserData userData = auth.userData();

            // Process upload
            String decodedContentLength = headers.getFirst("x-amz-decoded-content-length").orElse(null);
            String authorization = headers.getFirst("Authorization").orElse(null);
            String transferEncoding = headers.getFirst("Transfer-Encoding").orElse(null);
            String contentLength = headers.getFirst("Content-Length").orElse(null);

            // Determine if content is actually chunked transfer encoded
            boolean isChunkedTransfer = transferEncoding != null && transferEncoding.equalsIgnoreCase("chunked");
            boolean isV4Signed = authorization != null && authorization.contains("AWS4-HMAC-SHA256");
            
            // Detect AWS streaming/chunked content
            String xAmzContentSha256 = headers.getFirst("x-amz-content-sha256").orElse(null);
            String xAmzDecodedContentLength = headers.getFirst("x-amz-decoded-content-length").orElse(null);
            
            // F-10: modern SDKs may send STREAMING-* payload hash and/or Content-Encoding: aws-chunked
            // independently — never require both.
            String contentEncodingHeader = headers.getFirst("Content-Encoding").orElse("");
            boolean contentEncodingAwsChunked = contentEncodingHeader.toLowerCase(java.util.Locale.ROOT)
                    .contains(com.altastata.s3gateway.util.AwsHttpHeaders.AWS_CHUNKED);
            boolean streamingPayloadHash = xAmzContentSha256 != null
                    && xAmzContentSha256.regionMatches(true, 0, "STREAMING-", 0, "STREAMING-".length());
            boolean isAwsStreaming = streamingPayloadHash || contentEncodingAwsChunked;

            // Simple logic: Use chunked processing for Transfer-Encoding: chunked OR AWS streaming content
            boolean isChunked = isChunkedTransfer || isAwsStreaming;
            
            // Parse expected size for storage optimization
            long expectedSize = -1;
            if (decodedContentLength != null) {
                try {
                    expectedSize = Long.parseLong(decodedContentLength);
                } catch (NumberFormatException e) {
                    logger.warn("Invalid decoded content length: {}", decodedContentLength);
                }
            } else if (contentLength != null) {
                try {
                    expectedSize = Long.parseLong(contentLength);
                } catch (NumberFormatException e) {
                    logger.warn("Invalid content length: {}", contentLength);
                }
            }
            
/*
            // Log the detection logic for debugging
            logger.info("=== CHUNKED DETECTION DEBUG ===");
            logger.info("Transfer-Encoding: {}", transferEncoding);
            logger.info("Content-Length: {}", contentLength);
            logger.info("X-Decoded-Content-Length: {}", decodedContentLength);
            logger.info("x-amz-content-sha256: {}", xAmzContentSha256);
            logger.info("x-amz-decoded-content-length: {}", xAmzDecodedContentLength);
            logger.info("isChunkedTransfer: {}", isChunkedTransfer);
            logger.info("isAwsStreaming: {}", isAwsStreaming);
            logger.info("isV4Signed: {}", isV4Signed);
            logger.info("isChunked: {}", isChunked);
            logger.info("=== END CHUNKED DETECTION DEBUG ===");
*/

            Map<String, String> headerMap = new HashMap<>();
            headers.forEach((name, values) -> {
                if (!values.isEmpty()) {
                    headerMap.put(name, values.get(0));
                }
            });

            Map<String, String> userMetadata = new HashMap<>();
            headerMap.forEach((name, value) -> {
                if (name.startsWith("x-amz-meta-")) {
                    userMetadata.put(name.substring(11), value);
                }
            });

            // Handle directory creation - just return success (S3 directories are created implicitly)
            if (isDirectoryCreation) {
                logger.info("Directory creation request for: {}", key);
                HttpResponse<?> response = HttpResponse.ok().header("ETag", "\"d41d8cd98f00b204e9800998ecf8427e\"");
                logResponse(response, "PutObject");
                return response;
            }

            String calculatedMD5 = userData.getS3Service().processAndStoreObject(
                    bucket, key, inputStream, decodedContentLength, isChunked, userMetadata, expectedSize);

            HttpResponse<?> response = HttpResponse.ok().header("ETag", "\"" + calculatedMD5 + "\"");
            logResponse(response, "PutObject");
            return response;
            
        } catch (Exception e) {
            S3Service.BodySizeException sizeError = S3Service.findCause(e, S3Service.BodySizeException.class);
            if (sizeError != null) {
                logger.warn("Rejected putObject body: {}/{}: {}", bucket, key, sizeError.getMessage());
                String message = S3Service.BodySizeException.ENTITY_TOO_LARGE.equals(sizeError.getS3ErrorCode())
                        ? "Your proposed upload exceeds the maximum allowed size."
                        : "You did not provide the number of bytes specified by the Content-Length HTTP header.";
                HttpResponse<String> response = createS3Error(sizeError.getS3ErrorCode(), message, bucket, key,
                        io.micronaut.http.HttpStatus.BAD_REQUEST);
                logResponse(response, "PutObject");
                return response;
            }
            logger.error("Error in putObject: {}/{}", bucket, key, e);
            HttpResponse<String> response = createInternalError(bucket, key);
            logResponse(response, "PutObject");
            return response;
        }
    }
    
    /**
     * Get object (S3 API: GET /{bucket}/{key}) - Also handles HEAD requests
     * Also handles multipart list parts (GET /{bucket}/{key}?uploadId=Y)
     * Note: This route should not match when there are query parameters for bucket operations
     */
    @Get("/{bucket}/{key:.*}")
    @Head("/{bucket}/{key:.*}")
    @Produces(MediaType.APPLICATION_OCTET_STREAM)
    @ExecuteOn(TaskExecutors.BLOCKING)
    public HttpResponse<?> getObject(
            @PathVariable String bucket,
            @PathVariable String key,
            @QueryValue Optional<String> uploadId,
            @QueryValue Optional<Integer> partNumberMarker,
            @QueryValue Optional<Integer> maxParts,
            @Header("Range") Optional<String> rangeHeader,
            HttpRequest<?> request) {
        
        // Check if this is a multipart list parts request
        if (uploadId.isPresent()) {
            return listParts(bucket, key, uploadId.get(), 
                           partNumberMarker.orElse(0), 
                           maxParts.orElse(1000), request);
        }

        if (isObjectTaggingRequest(request)) {
            return handleGetObjectTagging(bucket, key, request);
        }
        
        // Check if this is actually a bucket operation request (like getBucketLocation)
        // This check must happen BEFORE any signature validation
        String queryString = request.getUri().getQuery();
        if (queryString != null && (queryString.contains("location") || queryString.contains("prefix") || queryString.contains("maxKeys"))) {
            logger.info("getObject: Detected bucket operation request with query parameters, this should be handled by getBucketLocationOrListObjects");
            logger.info("getObject: Bucket: {}, Key: {}, Has query: {}", bucket, key,
                    queryString != null && !queryString.isEmpty());
            
            // This is a bucket operation, not an object operation
            // The key is actually a query parameter, not an object key
            // Return AccessDenied to indicate this is not a valid object request
            HttpResponse<String> response = createAccessDeniedError(bucket, key);
            logResponse(response, "GetObject");
            return response;
        }
        
        boolean isHeadRequest = request.getMethod().equals(HttpMethod.HEAD);
        logger.info("S3 API: {} object: {}/{} (Range: {})", 
                   isHeadRequest ? "Head" : "Get", bucket, key, rangeHeader.orElse("none"));
        
        // Log signature-related headers for debugging
        logSignatureHeaders(request, "getObject");
        
        // A request must authenticate either via presigned query parameters OR the Authorization
        // header - never both (prevents identity confusion between the two credentials).
        String presignedCheckQuery = request.getUri().getQuery();
        String presentAuthHeader = request.getHeaders().get("Authorization");
        if (hasAnyPresignedParam(presignedCheckQuery)
                && presentAuthHeader != null && !presentAuthHeader.trim().isEmpty()) {
            logger.warn("Rejecting request with both presigned query parameters and Authorization header");
            HttpResponse<String> response = createAccessDeniedError(bucket, key);
            logResponse(response, "GetObject");
            return response;
        }

        // Check for presigned URL FIRST (before signature validation).
        // Returns null when the request is not presigned OR is a fully valid presigned URL;
        // partial presigned parameter sets are rejected with 403 inside.
        HttpResponse<String> presignedValidation = validatePresignedUrl(request, bucket, key);
        if (presignedValidation != null) {
            logResponse(presignedValidation, "GetObject");
            return presignedValidation;
        }
        
        boolean isPresignedUrl = isPresignedQuery(presignedCheckQuery);
        logger.debug("isPresignedUrl: {}", isPresignedUrl);

        UserData userData;
        if (!isPresignedUrl) {
            // F-07: authenticate (SigV4) BEFORE any bucket existence / accessibility check
            // so unauthenticated callers cannot probe bucket names.
            AuthContext auth = authenticateAndCheckBucket(request, "getObject", bucket, key, true);
            if (auth.hasError()) {
                logResponse(auth.error(), "GetObject");
                return auth.error();
            }
            userData = auth.userData();
        } else {
            logger.info("Presigned URL detected, skipping Authorization-header signature validation");
            String accessKey = extractAccessKeyFromPresignedUrl(presignedCheckQuery);
            if (!isValidAccessKeyFormat(accessKey)) {
                logger.warn("No access key provided");
                return createAccessDeniedError("", "");
            }
            userData = getUserDataByAccessKey(accessKey);
            if (userData == null) {
                logger.warn("Invalid access key: {}", truncateAccessKey(accessKey));
                return createInvalidAccessKeyError(accessKey, "");
            }
            if (!userData.getS3Service().bucketExists(bucket)) {
                HttpResponse<String> response = createNoSuchBucketError(bucket);
                logResponse(response, "GetObject");
                return response;
            }
            if (!userData.getS3Service().isBucketAccessible(bucket)) {
                HttpResponse<String> response = createAccessDeniedError(bucket, key);
                logResponse(response, "GetObject");
                return response;
            }
        }
        
        HttpResponse<?> response = retrieveAndReturnObject(bucket, key, isHeadRequest, rangeHeader, userData);
        logResponse(response, "GetObject");
        return response;
    }
    
    /**
     * Delete object (S3 API: DELETE /{bucket}/{key})
     */
    @Delete("/{bucket}/{key:.*}")
    @Consumes({MediaType.APPLICATION_OCTET_STREAM, MediaType.APPLICATION_JSON, MediaType.TEXT_PLAIN, MediaType.APPLICATION_XML, MediaType.ALL})
    @ExecuteOn(TaskExecutors.BLOCKING)
    public HttpResponse<?> deleteObject(@PathVariable String bucket, @PathVariable String key, 
                                       @QueryValue Optional<String> uploadId,
                                       HttpRequest<?> request) {
        
        // Check if this is a multipart abort upload request
        if (uploadId.isPresent()) {
            return abortMultipartUpload(bucket, key, uploadId.get(), request);
        }
        // Log signature-related headers for debugging
        logSignatureHeaders(request, "deleteObject");

        // Keep historical DeleteObject behavior: no bucketExists gate (requireBucket=false).
        AuthContext auth = authenticateAndCheckBucket(request, "deleteObject", bucket, key, false);
        if (auth.hasError()) {
            logResponse(auth.error(), "DeleteObject");
            return auth.error();
        }

        try {
            UserData userData = auth.userData();
            userData.getS3Service().deleteObject(bucket, key);
            HttpResponse<?> response = HttpResponse.noContent();
            logResponse(response, "DeleteObject");
            return response;
            
        } catch (Exception e) {
            logger.error("Error deleting object: {}/{}", bucket, key, e);
            HttpResponse<?> response = HttpResponse.serverError();
            logResponse(response, "DeleteObject");
            return response;
        }
    }

    /**
     * Bulk delete objects (S3 API: POST /{bucket}?delete)
     */
    @Post("/{bucket}")
    @Consumes({MediaType.APPLICATION_XML, MediaType.TEXT_XML, MediaType.ALL})
    @Produces(MediaType.APPLICATION_XML)
    @ExecuteOn(TaskExecutors.BLOCKING)
    public HttpResponse<String> deleteObjects(
            @PathVariable String bucket,
            @QueryValue Optional<String> delete,
            @Body String xmlBody,
            HttpRequest<?> request) {
        
        // Log signature-related headers for debugging
        logSignatureHeaders(request, "deleteObjects");
        
        if (!delete.isPresent()) {
            HttpResponse<String> response = HttpResponse.notFound();
            logResponse(response, "DeleteObjects");
            return response;
        }
        
        AuthContext auth = authenticateAndCheckBucket(request, "deleteObjects", bucket, null, true);
        if (auth.hasError()) {
            logResponse(auth.error(), "DeleteObjects");
            return auth.error();
        }
        UserData userData = auth.userData();

        // Body integrity / size limits (S3: DeleteObjects XML is bounded, max 1000 keys)
        if (xmlBody != null && xmlBody.length() > MAX_DELETE_XML_CHARS) {
            HttpResponse<String> response = createS3Error("EntityTooLarge",
                    "Your proposed request body exceeds the maximum allowed size.", bucket, null,
                    io.micronaut.http.HttpStatus.BAD_REQUEST);
            return response;
        }
        String declaredSha256 = request.getHeaders().get("x-amz-content-sha256");
        if (xmlBody != null && declaredSha256 != null && declaredSha256.matches("[0-9a-fA-F]{64}")) {
            String actualSha256 = AwsSigV4Calculator.sha256Hex(xmlBody);
            if (!java.security.MessageDigest.isEqual(
                    actualSha256.toLowerCase(java.util.Locale.ROOT).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    declaredSha256.toLowerCase(java.util.Locale.ROOT).getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                logger.warn("DeleteObjects x-amz-content-sha256 mismatch");
                return createS3Error("XAmzContentSHA256Mismatch",
                        "The provided 'x-amz-content-sha256' header does not match what was computed.",
                        bucket, null, io.micronaut.http.HttpStatus.BAD_REQUEST);
            }
        }
        
        try {
            List<String> keysToDelete;
            try {
                keysToDelete = userData.getS3Service().parseDeleteKeysFromXml(xmlBody);
            } catch (IllegalArgumentException e) {
                logger.warn("Malformed DeleteObjects XML for bucket {}", bucket);
                return createMalformedXmlError(bucket, null);
            }
            if (keysToDelete.size() > MAX_DELETE_KEYS) {
                return createS3Error("MalformedXML",
                        "The request must not contain more than 1000 keys.", bucket, null,
                        io.micronaut.http.HttpStatus.BAD_REQUEST);
            }
            
            List<String> deletedKeys = new ArrayList<>();
            List<String> errorKeys = new ArrayList<>();
            
            for (String key : keysToDelete) {
                try {
                    boolean success = userData.getS3Service().deleteObject(bucket, key);
                    if (success) {
                        deletedKeys.add(key);
                    } else {
                        errorKeys.add(key);
                    }
                } catch (Exception e) {
                    errorKeys.add(key);
                    logger.error("S3 API: Error deleting object: {}/{}", bucket, key, e);
                }
            }
            
            StringBuilder deletedXml = new StringBuilder();
            StringBuilder errorXml = new StringBuilder();
            
            for (String key : deletedKeys) {
                String deletedEntry = """
                      <Deleted>
                        <Key>%s</Key>
                      </Deleted>
                    """.formatted(escapeXml(key));
                deletedXml.append(deletedEntry);
            }
            
            for (String key : errorKeys) {
                String errorEntry = """
                      <Error>
                        <Key>%s</Key>
                        <Code>InternalError</Code>
                        <Message>Internal Server Error</Message>
                      </Error>
                    """.formatted(escapeXml(key));
                errorXml.append(errorEntry);
            }
            
            String xmlResponse = """
                <?xml version="1.0" encoding="UTF-8"?>
                <DeleteResult>
                %s%s</DeleteResult>
                """.formatted(deletedXml, errorXml);
            
            HttpResponse<String> response = HttpResponse.ok(xmlResponse)
                .header("Content-Type", "application/xml");
            logResponse(response, "DeleteObjects");
            return response;
            
        } catch (Exception e) {
            logger.error("Error in bulk delete operation", e);
            HttpResponse<String> response = HttpResponse.serverError();
            logResponse(response, "DeleteObjects");
            return response;
        }
    }

    // ==================== HELPER METHODS ====================
    
    /**
     * Common method to retrieve and return an object (GET or HEAD request)
     */
        private HttpResponse<?> retrieveAndReturnObject(String bucket, String key, boolean isHeadRequest, Optional<String> rangeHeader, UserData userData) {
        try {
            S3Service.ObjectInfo info = userData.getS3Service().getObjectInfo(bucket, key);
            if (info == null) {
                return createNoSuchKeyError(bucket, key);
            }
            
            if (isHeadRequest) {
                return buildHeadResponse(key, info);
            } else {
                if (rangeHeader.isPresent()) {
                    return handleRangeRequest(bucket, key, rangeHeader.get(), userData, info);
                }
                return buildGetResponse(bucket, key, userData, info);
            }
        } catch (Exception e) {
            logger.error("Error getting object {}/{}: {}", bucket, key, e.getMessage());
            return HttpResponse.serverError();
        }
    }

    /**
     * Build HEAD response with metadata
     */
    private HttpResponse<?> buildHeadResponse(String key, S3Service.ObjectInfo info) {
        long objectSize = info.getSize();
        String etag = info.getETag();
        Map<String, String> metadata = info.getMetadata();
        
        var responseBuilder = HttpResponse.ok()
                .header("Content-Length", String.valueOf(objectSize))
                .header("ETag", quoteETag(etag))
                .header("Content-Type", detectContentType(key))
                .header("Last-Modified", lastModifiedHeader(info));
        
        // Include user metadata headers (same as GET response)
        for (Map.Entry<String, String> entry : metadata.entrySet()) {
            String headerName = entry.getKey().startsWith("x-amz-meta-") ? 
                entry.getKey() : "x-amz-meta-" + entry.getKey();
            responseBuilder = responseBuilder.header(headerName, entry.getValue());
        }
        
        return responseBuilder;
    }

    /**
     * Build GET response with content - StreamedFile with explicit Content-Length for AWS compatibility
     */
    private HttpResponse<?> buildGetResponse(String bucket, String key, UserData userData, S3Service.ObjectInfo info) throws Exception {
        InputStream objectStream = userData.getS3Service().getObject(bucket, key, info);
        if (objectStream == null) {
            return HttpResponse.serverError();
        }
        String etag = info.getETag();
        Map<String, String> metadata = info.getMetadata();
        long objectSize = info.getSize();
        
        var responseBuilder = HttpResponse.ok()
                .header("ETag", quoteETag(etag))
                .header("Content-Type", detectContentType(key))
                .header("Last-Modified", lastModifiedHeader(info));
        
        for (Map.Entry<String, String> entry : metadata.entrySet()) {
            String headerName = entry.getKey().startsWith("x-amz-meta-") ? 
                entry.getKey() : "x-amz-meta-" + entry.getKey();
            responseBuilder = responseBuilder.header(headerName, entry.getValue());
        }
        
        // Use StreamedFile with explicit contentLength to set Content-Length header for AWS SDK compatibility
        logger.debug("Using StreamedFile with explicit contentLength for file: {} bytes", objectSize);
        StreamedFile streamedFile = new StreamedFile(objectStream, MediaType.APPLICATION_OCTET_STREAM_TYPE, System.currentTimeMillis(), objectSize);
        return responseBuilder.body(streamedFile);
    }

    /**
     * Handle HTTP Range requests for partial content
     */
    private HttpResponse<?> handleRangeRequest(String bucket, String key, String rangeHeader, UserData userData, S3Service.ObjectInfo info) {
        try {
            S3Service.ParsedRange parsedRange = userData.getS3Service().parseRangeHeader(rangeHeader);
            if (parsedRange == null) {
                return HttpResponse.badRequest("Invalid range header");
            }
            
            S3Service.RangeResult rangeResult = userData.getS3Service().getObjectRangeWithValidation(bucket, key, parsedRange, info);
            
            Map<String, String> metadata = info.getMetadata();
            String etag = info.getETag();
            
            logger.info("S3 API: Range request {}-{} returning {} bytes", 
                       rangeResult.getStart(), rangeResult.getEnd(), rangeResult.getLength());
            
            // Stream the range (like the full GET) instead of holding it in memory; the explicit length sets Content-Length.
            StreamedFile rangeBody = new StreamedFile(rangeResult.getContent(), MediaType.APPLICATION_OCTET_STREAM_TYPE, System.currentTimeMillis(), rangeResult.getLength());
            var responseBuilder = HttpResponse.status(io.micronaut.http.HttpStatus.PARTIAL_CONTENT).body(rangeBody)
                    .header("ETag", quoteETag(etag))
                    .header("Content-Length", String.valueOf(rangeResult.getLength()))
                    .header("Content-Range", String.format("bytes %d-%d/%d", rangeResult.getStart(), rangeResult.getEnd(), rangeResult.getObjectSize()))
                    .header("Content-Type", detectContentType(key))
                    .header("Last-Modified", lastModifiedHeader(info));
            
            for (Map.Entry<String, String> entry : metadata.entrySet()) {
                String headerName = entry.getKey().startsWith("x-amz-meta-") ? 
                    entry.getKey() : "x-amz-meta-" + entry.getKey();
                responseBuilder = responseBuilder.header(headerName, entry.getValue());
            }
            
            return responseBuilder;
            
        } catch (S3Service.RangeNotSatisfiableException e) {
            logger.debug("Unsatisfiable range request for {}/{}: {}", bucket, key, e.getMessage());
            return rangeNotSatisfiable(e.getObjectSize());
        } catch (IllegalArgumentException e) {
            logger.debug("Invalid range request for {}/{}: {}", bucket, key, e.getMessage());
            return rangeNotSatisfiable(info.getSize());
        } catch (RuntimeException e) {
            logger.error("Error handling range request for {}/{}: {}", bucket, key, e.getMessage());
            return HttpResponse.serverError("Error retrieving object range");
        } catch (Exception e) {
            logger.error("Unexpected error handling range request for {}/{}: {}", bucket, key, e.getMessage());
            return HttpResponse.badRequest("Error processing range request");
        }
    }

    private HttpResponse<String> multipartConflict(IllegalStateException error, String operation) {
        logger.warn("Rejected multipart operation {}: {}", operation, error.getMessage());
        HttpResponse<String> response = HttpResponse.status(io.micronaut.http.HttpStatus.CONFLICT)
                .body("The multipart upload request conflicts with the current state of the upload.");
        logResponse(response, operation);
        return response;
    }

    private HttpResponse<String> rangeNotSatisfiable(long objectSize) {
        return HttpResponse.status(io.micronaut.http.HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                .header("Content-Range", "bytes */" + Math.max(objectSize, 0L))
                .body("The requested range is not satisfiable");
    }

    /**
     * RFC 1123 (UTC) Last-Modified value: the object's version create time when known, else now.
     */
    private static String lastModifiedHeader(S3Service.ObjectInfo info) {
        java.time.ZonedDateTime when = (info != null && info.getVersionCreateTime() != null)
                ? java.time.Instant.ofEpochMilli(info.getVersionCreateTime()).atZone(java.time.ZoneOffset.UTC)
                : java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC);
        return java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(when);
    }

    private String quoteETag(String etag) {
        String normalized = etag == null ? "" : etag.trim();
        while (normalized.length() >= 2 && normalized.startsWith("\"") && normalized.endsWith("\"")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        return "\"" + normalized + "\"";
    }

    /**
     * Handle COPY object operation.
     * Caller ({@link #putObject}) must already authenticate and check the destination bucket.
     */
    private HttpResponse<?> handleCopyObject(String destBucket, String destKey, String copySourceHeader,
                                             UserData userData) {
        try {
            S3Service.CopySource copySourceInfo;
            try {
                copySourceInfo = userData.getS3Service().parseCopySource(copySourceHeader);
            } catch (IllegalArgumentException e) {
                logger.error("Invalid copy source format: {}", copySourceHeader);
                return HttpResponse.badRequest("Invalid copy source format");
            }
            
            String sourceBucket = copySourceInfo.getSourceBucket();
            String sourceKey = copySourceInfo.getSourceKey();
            
            if (!userData.getS3Service().bucketExists(sourceBucket)) {
                return createNoSuchBucketError(sourceBucket);
            }
            if (!userData.getS3Service().isBucketAccessible(sourceBucket)) {
                return createAccessDeniedError(sourceBucket, sourceKey);
            }
            
            if (!userData.getS3Service().objectExists(sourceBucket, sourceKey)) {
                return createNoSuchKeyError(sourceBucket, sourceKey);
            }
            
            boolean success = userData.getS3Service().copyObjectStreaming(sourceBucket, sourceKey, destBucket, destKey);
            if (success) {
                String etag = userData.getS3Service().getObjectETag(destBucket, destKey);
                String copyResultXml = String.format("""
                    <?xml version="1.0" encoding="UTF-8"?>
                    <CopyObjectResult>
                        <ETag>"%s"</ETag>
                        <LastModified>%s</LastModified>
                    </CopyObjectResult>
                    """, escapeXml(etag), Instant.now().toString());
                
                return HttpResponse.ok(copyResultXml)
                    .contentType(MediaType.APPLICATION_XML)
                    .header("ETag", "\"" + etag + "\"");
            } else {
                return HttpResponse.serverError();
            }
            
        } catch (Exception e) {
            logger.error("Error copying object from '{}' to {}/{}", copySourceHeader, destBucket, destKey, e);
            return HttpResponse.serverError();
        }
    }
    
    /**
     * S3 Gateway status check endpoint.
     *
     * @return status message JSON response
     */
    @Get("/status")
    @Produces(MediaType.APPLICATION_JSON)
    public HttpResponse<String> getStatus() {
        return HttpResponse.ok("{\"status\": \"running\", \"message\": \"S3 Gateway is running. Authenticate via gRPC IssueCredentials.\"}");
    }

    // ==================== MULTIPART UPLOAD OPERATIONS ====================
    
    /**
     * Initiate multipart upload (S3 API: POST /{bucket}/{key}?uploads)
     * Also handles complete multipart upload (POST /{bucket}/{key}?uploadId=Y)
     */
    @Post("/{bucket}/{key:.*}")
    @Produces(MediaType.APPLICATION_XML)
    @Consumes(MediaType.ALL)
    @ExecuteOn(TaskExecutors.BLOCKING)
    public HttpResponse<?> initiateMultipartUpload(@PathVariable String bucket, @PathVariable String key,
                                                  @QueryValue(defaultValue = "") String uploads,
                                                  @QueryValue Optional<String> uploadId,
                                                  @Body Optional<String> completeRequestXml,
                                                  HttpRequest<?> request, HttpHeaders headers) {
        
        // Check if this is a complete multipart upload request
        if (uploadId.isPresent()) {
            return completeMultipartUpload(bucket, key, uploadId.get(), 
                                         completeRequestXml.orElse(""), request);
        }
        
        // Debug logging
        logger.info("initiateMultipartUpload called - bucket: {}, key: {}, uploads: '{}', uploadId: {}", 
                   bucket, key, uploads, uploadId.orElse("null"));
        
        // Check raw query string
        String rawQuery = request.getUri().getQuery();
        logger.info("Raw query string: '{}'", rawQuery);
        
        // Only handle multipart upload initiation
        // Check if uploads parameter is present (either "uploads" or empty string)
        if (!"uploads".equals(uploads) && !uploads.isEmpty()) {
            // This is not a multipart upload request, let it be handled by other endpoints
            logger.info("Not a multipart upload request, uploads parameter: '{}'", uploads);
            return HttpResponse.badRequest("Invalid query parameter");
        }
        
        logger.info("S3 API: Initiate multipart upload: {}/{}", bucket, key);
        
        // Log signature-related headers for debugging
        logSignatureHeaders(request, "initiateMultipartUpload");

        AuthContext auth = authenticateAndCheckBucket(request, "initiateMultipartUpload", bucket, key, true);
        if (auth.hasError()) {
            logResponse(auth.error(), "InitiateMultipartUpload");
            return auth.error();
        }

        try {
            UserData userData = auth.userData();

            // Extract metadata from headers
            Map<String, String> metadata = new HashMap<>();
            headers.forEach((name, values) -> {
                if (!values.isEmpty() && name.startsWith("x-amz-meta-")) {
                    metadata.put(name.substring(11), values.get(0));
                }
            });
            
            // Create multipart upload in S3Service
            String generatedUploadId = userData.getS3Service().initiateMultipartUpload(bucket, key, metadata);
            String responseXml = String.format("""
                <?xml version="1.0" encoding="UTF-8"?>
                <InitiateMultipartUploadResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <Bucket>%s</Bucket>
                    <Key>%s</Key>
                    <UploadId>%s</UploadId>
                </InitiateMultipartUploadResult>
                """, escapeXml(bucket), escapeXml(key), escapeXml(generatedUploadId));
            
            HttpResponse<String> response = HttpResponse.ok(responseXml);
            logResponse(response, "InitiateMultipartUpload");
            return response;
            
        } catch (IllegalStateException e) {
            return multipartConflict(e, "InitiateMultipartUpload");
        } catch (Exception e) {
            logger.error("Error initiating multipart upload: {}/{}", bucket, key, e);
            HttpResponse<String> response = createInternalError(bucket, key);
            logResponse(response, "InitiateMultipartUpload");
            return response;
        }
    }
    
    /**
     * Upload part (S3 API: PUT /{bucket}/{key}?partNumber={partNumber}&uploadId={uploadId})
     */
    private HttpResponse<?> uploadPart(String bucket, String key, Integer partNumber, String uploadId,
                                     HttpRequest<?> request, @Nullable InputStream inputStream, HttpHeaders headers) {
        
        logger.info("S3 API: Upload part: {}/{} (partNumber={}, uploadId={})", bucket, key, partNumber, uploadId);
        
        // Log signature-related headers for debugging
        logSignatureHeaders(request, "uploadPart");

        AuthContext auth = authenticateAndCheckBucket(request, "uploadPart", bucket, key, true);
        if (auth.hasError()) {
            logResponse(auth.error(), "UploadPart");
            return auth.error();
        }

        try {
            UserData userData = auth.userData();

            if (!userData.getS3Service().multipartUploadExists(bucket, key, uploadId)) {
                HttpResponse<String> response = createNoSuchUploadError(bucket, key);
                logResponse(response, "UploadPart");
                return response;
            }

            if (inputStream == null) {
                HttpResponse<String> response = HttpResponse.badRequest("No input stream provided");
                logResponse(response, "UploadPart");
                return response;
            }

            String contentEncoding = headers.getFirst("Content-Encoding").orElse("");
            if (contentEncoding.toLowerCase(java.util.Locale.ROOT).contains("aws-chunked")) {
                HttpResponse<String> response = HttpResponse.badRequest(
                        "aws-chunked encoding is not supported for multipart parts");
                logResponse(response, "UploadPart");
                return response;
            }
            
            // Get content length
            String contentLengthStr = headers.getFirst("Content-Length").orElse("0");
            long contentLength = Long.parseLong(contentLengthStr);
            
            // Extract metadata from headers
            Map<String, String> metadata = new HashMap<>();
            headers.forEach((name, values) -> {
                if (!values.isEmpty() && name.startsWith("x-amz-meta-")) {
                    metadata.put(name.substring(11), values.get(0));
                }
            });
            
            // Upload the part using S3Service
            String etag = userData.getS3Service().putMultipartPart(bucket, key, uploadId, partNumber, inputStream, contentLength, metadata);
            
            HttpResponse<?> response = HttpResponse.ok().header("ETag", etag);
            logResponse(response, "UploadPart");
            return response;
            
        } catch (IllegalArgumentException e) {
            logger.error("Invalid request for upload part: {}/{}", bucket, key, e);
            HttpResponse<String> response = createS3Error("InvalidRequest", "The request is invalid.", bucket, key, io.micronaut.http.HttpStatus.BAD_REQUEST);
            logResponse(response, "UploadPart");
            return response;
        } catch (IllegalStateException e) {
            return multipartConflict(e, "UploadPart");
        } catch (Exception e) {
            logger.error("Error uploading part: {}/{}", bucket, key, e);
            HttpResponse<String> response = createInternalError(bucket, key);
            logResponse(response, "UploadPart");
            return response;
        }
    }
    
    /**
     * List parts (S3 API: GET /{bucket}/{key}?uploadId={uploadId})
     */
    private HttpResponse<?> listParts(String bucket, String key, String uploadId,
                                    Integer partNumberMarker, Integer maxParts, HttpRequest<?> request) {
        
        logger.info("S3 API: List parts: {}/{} (uploadId={})", bucket, key, uploadId);
        
        // Log signature-related headers for debugging
        logSignatureHeaders(request, "listParts");

        AuthContext auth = authenticateAndCheckBucket(request, "listParts", bucket, key, true);
        if (auth.hasError()) {
            logResponse(auth.error(), "ListParts");
            return auth.error();
        }

        try {
            UserData userData = auth.userData();

            if (!userData.getS3Service().multipartUploadExists(bucket, key, uploadId)) {
                HttpResponse<String> response = createNoSuchUploadError(bucket, key);
                logResponse(response, "ListParts");
                return response;
            }

            // List parts using S3Service
            List<S3Service.PartInfo> parts = userData.getS3Service().listMultipartParts(bucket, key, uploadId);
            
            // Build XML response
            StringBuilder partsXml = new StringBuilder();
            for (S3Service.PartInfo part : parts) {
                String partXml = String.format("""
                    <Part>
                        <PartNumber>%d</PartNumber>
                        <LastModified>%s</LastModified>
                        <ETag>%s</ETag>
                        <Size>%d</Size>
                    </Part>
                    """, part.getPartNumber(), 
                    java.time.format.DateTimeFormatter.ISO_INSTANT.format(java.time.Instant.ofEpochMilli(part.getLastModified())),
                    escapeXml(part.getEtag()), part.getSize());
                partsXml.append(partXml);
            }
            
            String responseXml = String.format("""
                <?xml version="1.0" encoding="UTF-8"?>
                <ListPartsResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <Bucket>%s</Bucket>
                    <Key>%s</Key>
                    <UploadId>%s</UploadId>
                    <PartNumberMarker>%d</PartNumberMarker>
                    <MaxParts>%d</MaxParts>
                    <IsTruncated>false</IsTruncated>
                    %s
                </ListPartsResult>
                """, escapeXml(bucket), escapeXml(key), escapeXml(uploadId), partNumberMarker, maxParts, partsXml.toString());
            
            HttpResponse<String> response = HttpResponse.ok(responseXml);
            logResponse(response, "ListParts");
            return response;
            
        } catch (IllegalArgumentException e) {
            logger.error("Invalid request for list parts: {}/{}", bucket, key, e);
            HttpResponse<String> response = createS3Error("InvalidRequest", "The request is invalid.", bucket, key, io.micronaut.http.HttpStatus.BAD_REQUEST);
            logResponse(response, "ListParts");
            return response;
        } catch (Exception e) {
            logger.error("Error listing parts: {}/{}", bucket, key, e);
            HttpResponse<String> response = createInternalError(bucket, key);
            logResponse(response, "ListParts");
            return response;
        }
    }
    
    /**
     * Complete multipart upload (S3 API: POST /{bucket}/{key}?uploadId={uploadId})
     */
    private HttpResponse<?> completeMultipartUpload(String bucket, String key, String uploadId,
                                                  String completeRequestXml, HttpRequest<?> request) {
        
        logger.info("S3 API: Complete multipart upload: {}/{} (uploadId={})", bucket, key, uploadId);
        
        // Log signature-related headers for debugging
        logSignatureHeaders(request, "completeMultipartUpload");

        AuthContext auth = authenticateAndCheckBucket(request, "completeMultipartUpload", bucket, key, true);
        if (auth.hasError()) {
            logResponse(auth.error(), "CompleteMultipartUpload");
            return auth.error();
        }

        try {
            UserData userData = auth.userData();

            if (!userData.getS3Service().multipartUploadExists(bucket, key, uploadId)) {
                HttpResponse<String> response = createNoSuchUploadError(bucket, key);
                logResponse(response, "CompleteMultipartUpload");
                return response;
            }

            if (completeRequestXml == null || completeRequestXml.trim().isEmpty()) {
                HttpResponse<String> response = HttpResponse.badRequest("Invalid complete multipart upload request");
                logResponse(response, "CompleteMultipartUpload");
                return response;
            }
            
            if (completeRequestXml.length() > MAX_COMPLETE_MULTIPART_XML_CHARS) {
                HttpResponse<String> response = createS3Error("EntityTooLarge",
                        "Your proposed request body exceeds the maximum allowed size.", bucket, key,
                        io.micronaut.http.HttpStatus.BAD_REQUEST);
                logResponse(response, "CompleteMultipartUpload");
                return response;
            }

            // Parse the complete request XML to extract parts
            List<S3Service.CompletedPartInfo> parts = parseCompleteMultipartRequest(completeRequestXml);
            
            // Complete the multipart upload using S3Service
            String finalEtag = userData.getS3Service().completeMultipartUpload(bucket, key, uploadId, parts);
            
            String responseXml = String.format("""
                <?xml version="1.0" encoding="UTF-8"?>
                <CompleteMultipartUploadResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <Location>http://%s.%s/%s</Location>
                    <Bucket>%s</Bucket>
                    <Key>%s</Key>
                    <ETag>%s</ETag>
                </CompleteMultipartUploadResult>
                """, escapeXml(bucket), "s3.amazonaws.com", escapeXml(key), escapeXml(bucket), escapeXml(key), escapeXml(quoteETag(finalEtag)));
            
            HttpResponse<String> response = HttpResponse.ok(responseXml);
            logResponse(response, "CompleteMultipartUpload");
            return response;
            
        } catch (IllegalArgumentException e) {
            logger.error("Invalid request for complete multipart upload: {}/{}", bucket, key, e);
            HttpResponse<String> response = createS3Error("InvalidRequest", "The request is invalid.", bucket, key, io.micronaut.http.HttpStatus.BAD_REQUEST);
            logResponse(response, "CompleteMultipartUpload");
            return response;
        } catch (IllegalStateException e) {
            return multipartConflict(e, "CompleteMultipartUpload");
        } catch (Exception e) {
            logger.error("Error completing multipart upload: {}/{}", bucket, key, e);
            HttpResponse<String> response = createInternalError(bucket, key);
            logResponse(response, "CompleteMultipartUpload");
            return response;
        }
    }
    
    /**
     * Abort multipart upload (S3 API: DELETE /{bucket}/{key}?uploadId={uploadId})
     */
    private HttpResponse<?> abortMultipartUpload(String bucket, String key, String uploadId,
                                               HttpRequest<?> request) {
        
        logger.info("S3 API: Abort multipart upload: {}/{} (uploadId={})", bucket, key, uploadId);
        
        // Log signature-related headers for debugging
        logSignatureHeaders(request, "abortMultipartUpload");

        AuthContext auth = authenticateAndCheckBucket(request, "abortMultipartUpload", bucket, key, true);
        if (auth.hasError()) {
            logResponse(auth.error(), "AbortMultipartUpload");
            return auth.error();
        }

        try {
            UserData userData = auth.userData();

            if (!userData.getS3Service().multipartUploadExists(bucket, key, uploadId)) {
                HttpResponse<String> response = createNoSuchUploadError(bucket, key);
                logResponse(response, "AbortMultipartUpload");
                return response;
            }

            // Abort the multipart upload using S3Service
            userData.getS3Service().abortMultipartUpload(bucket, key, uploadId);
            
            HttpResponse<?> response = HttpResponse.noContent();
            logResponse(response, "AbortMultipartUpload");
            return response;
            
        } catch (IllegalArgumentException e) {
            logger.error("Invalid request for abort multipart upload: {}/{}", bucket, key, e);
            HttpResponse<String> response = createS3Error("InvalidRequest", "The request is invalid.", bucket, key, io.micronaut.http.HttpStatus.BAD_REQUEST);
            logResponse(response, "AbortMultipartUpload");
            return response;
        } catch (IllegalStateException e) {
            return multipartConflict(e, "AbortMultipartUpload");
        } catch (Exception e) {
            logger.error("Error aborting multipart upload: {}/{}", bucket, key, e);
            HttpResponse<String> response = createInternalError(bucket, key);
            logResponse(response, "AbortMultipartUpload");
            return response;
        }
    }
    

    
    /**
     * Parse the complete multipart upload request XML
     */
    List<S3Service.CompletedPartInfo> parseCompleteMultipartRequest(String xml) {
        List<S3Service.CompletedPartInfo> parts = new ArrayList<>();

        try {
            NodeList partNodes = S3XmlUtils.newSecureDocumentBuilder()
                    .parse(new ByteArrayInputStream(xml.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                    .getElementsByTagNameNS("*", "Part");
            for (int i = 0; i < partNodes.getLength(); i++) {
                Node node = partNodes.item(i);
                if (!(node instanceof Element partElement)) {
                    continue;
                }
                String partNumberText = childText(partElement, "PartNumber");
                String etag = childText(partElement, "ETag");
                if (partNumberText == null || etag == null || etag.isBlank()) {
                    throw new IllegalArgumentException("Each Part requires PartNumber and ETag");
                }
                int partNumber = Integer.parseInt(partNumberText.trim());
                if (partNumber < 1 || partNumber > 10000) {
                    throw new IllegalArgumentException("Invalid part number: " + partNumber);
                }
                parts.add(new S3Service.CompletedPartInfo(partNumber, etag.trim()));
            }
            if (parts.isEmpty()) {
                throw new IllegalArgumentException("CompleteMultipartUpload must contain at least one Part");
            }
        } catch (Exception e) {
            logger.error("Error parsing complete multipart upload request XML", e);
            if (e instanceof IllegalArgumentException illegalArgumentException) {
                throw illegalArgumentException;
            }
            throw new IllegalArgumentException("Invalid complete multipart upload request XML");
        }

        return parts;
    }

    private String childText(Element parent, String localName) {
        NodeList nodes = parent.getElementsByTagNameNS("*", localName);
        if (nodes.getLength() == 0) {
            nodes = parent.getElementsByTagName(localName);
        }
        return nodes.getLength() == 0 ? null : nodes.item(0).getTextContent();
    }
    
} 
