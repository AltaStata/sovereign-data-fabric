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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import org.apache.commons.io.input.BoundedInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.altastata.s3gateway.util.AwsChunkedDecodingChecksumInputStream;
import com.altastata.s3gateway.util.AwsUnsignedChunkedDecodingChecksumInputStream;

/**
 * Abstract base class for S3 service implementations
 * Defines the common interface for all S3 operations with simplified authentication
 * and includes business logic functionality extracted from S3Controller
 */
public abstract class S3Service {

    private static final Logger logger = LoggerFactory.getLogger(S3Service.class);

    // Authorization header pattern
    private static final Pattern AUTH_PATTERN = Pattern.compile(
            "AWS4-HMAC-SHA256 Credential=([^/]+)/([^/]+)/([^/]+)/([^/]+)/aws4_request, SignedHeaders=([^,]+), Signature=(.+)"
    );

    /**
     * Largest declared body that a PutObject buffers fully in heap. Larger bodies and bodies of unknown
     * length ({@code expectedSize == -1}) are streamed to the store.
     */
    static final long MAX_BUFFERED_PUT_BYTES = 40L * 1024 * 1024;

    /**
     * Raised when a decoded PutObject body does not match its declared length. The controller maps it
     * to the S3 error named by {@link #getS3ErrorCode()} (HTTP 400).
     */
    public static final class BodySizeException extends IOException {
        private static final long serialVersionUID = 1L;
        public static final String ENTITY_TOO_LARGE = "EntityTooLarge";
        public static final String INCOMPLETE_BODY = "IncompleteBody";

        private final String s3ErrorCode;

        public BodySizeException(String s3ErrorCode, String message) {
            super(message);
            this.s3ErrorCode = s3ErrorCode;
        }

        public String getS3ErrorCode() {
            return s3ErrorCode;
        }
    }

    // ==================== INNER CLASSES ====================

    /**
     * Authorization components extracted from the Authorization header
     */
    private static class AuthorizationComponents {
        String accessKey;
        String date;
        String region;
        String service;
        String signedHeaders;
        String signature;

        AuthorizationComponents(String accessKey, String date, String region, String service,
                                String signedHeaders, String signature) {
            this.accessKey = accessKey;
            this.date = date;
            this.region = region;
            this.service = service;
            this.signedHeaders = signedHeaders;
            this.signature = signature;
        }
    }

    /**
     * Copy source information
     */
    public static class CopySource {
        private final String sourceBucket;
        private final String sourceKey;

        /**
          * Constructs a new CopySource instance.
          * @param sourceBucket source bucket name
          * @param sourceKey source object key
          */
        public CopySource(String sourceBucket, String sourceKey) {
            this.sourceBucket = sourceBucket;
            this.sourceKey = sourceKey;
        }

        /**
          * getSourceBucket operation.
          */
        public String getSourceBucket() { return sourceBucket; }
        /**
          * getSourceKey operation.
          */
        public String getSourceKey() { return sourceKey; }
    }

    /**
     * Validation error types
     */
    public enum ValidationErrorType {
        AccessDenied,
        InvalidAccessKeyId,
        NoSuchBucket,
        SignatureDoesNotMatch
    }

    /**
     * Validation result
     */
    public static class ValidationResult {
        private final ValidationErrorType errorType;
        private final String message;

        /**
          * Constructs a new ValidationResult instance.
          * @param errorType error type
          * @param message validation message
          */
        public ValidationResult(ValidationErrorType errorType, String message) {
            this.errorType = errorType;
            this.message = message;
        }

        /**
          * getErrorType operation.
          */
        public ValidationErrorType getErrorType() { return errorType; }
        /**
          * getMessage operation.
          */
        public String getMessage() { return message; }
        public boolean isValid() { return errorType == null; }
    }

    /**
     * Parsed range information
     */
    public static class ParsedRange {
        private long start;
        private Long end; // null if not specified, can be modified
        private final Long suffixLength; // "bytes=-N": last N bytes, start/end resolved against object size

        /**
          * Constructs a new ParsedRange instance.
          * @param start range start
          * @param end range end
          */
        public ParsedRange(long start, Long end) {
            this.start = start;
            this.end = end;
            this.suffixLength = null;
        }

        private ParsedRange(long suffixLength) {
            this.start = 0;
            this.end = null;
            this.suffixLength = suffixLength;
        }

        /**
          * Range for the last {@code length} bytes of the object ("bytes=-N").
          */
        public static ParsedRange suffix(long length) {
            return new ParsedRange(length);
        }

        public Long getSuffixLength() { return suffixLength; }

        /**
          * getStart operation.
          */
        public long getStart() { return start; }
        /**
          * getEnd operation.
          */
        public Long getEnd() { return end; }
        public void setEnd(long end) { this.end = end; }
    }

    /**
     * Result of range request with validation
     */
    public static class RangeResult {
        private final InputStream content;
        private final long objectSize;
        private final long start;
        private final long end;

        /**
          * Constructs a new RangeResult instance.
          * @param content stream of exactly the range bytes; the caller closes it
          * @param objectSize total object size
          * @param start range start
          * @param end range end
          */
        public RangeResult(InputStream content, long objectSize, long start, long end) {
            this.content = content;
            this.objectSize = objectSize;
            this.start = start;
            this.end = end;
        }

        /**
          * getContent operation.
          */
        public InputStream getContent() { return content; }
        /**
          * getObjectSize operation.
          */
        public long getObjectSize() { return objectSize; }
        /**
          * getStart operation.
          */
        public long getStart() { return start; }
        /**
          * getEnd operation.
          */
        public long getEnd() { return end; }
        /**
          * getLength operation.
          */
        public long getLength() { return end - start + 1; }
    }

    /**
     * Signals a syntactically valid or malformed Range request that cannot be satisfied.
     * The controller maps this to HTTP 416 and includes the current object length.
     */
    public static class RangeNotSatisfiableException extends IllegalArgumentException {
        private final long objectSize;

        public RangeNotSatisfiableException(String message, long objectSize) {
            super(message);
            this.objectSize = objectSize;
        }

        public long getObjectSize() {
            return objectSize;
        }
    }

    // ==================== ABSTRACT S3 OPERATIONS ====================

    /**
     * Get all buckets (for testing)
     */
    public abstract Set<String> getBuckets();

    /**
     * Create a bucket
     */
    public abstract boolean createBucket(String bucketName);

    /**
     * Store an object with metadata
     */
    public abstract boolean putObject(String bucketName, String key, byte[] content, Map<String, String> metadata);

    /**
     * Store an object from InputStream with metadata (for large files)
     */
    public abstract boolean putObjectStream(String bucketName, String key, InputStream content, long size, Map<String, String> metadata);

    /**
     * Get an object
     */
    public abstract InputStream getObject(String bucketName, String key);

    /**
     * Get object metadata
     */
    public abstract Map<String, String> getObjectMetadata(String bucketName, String key);

    /**
     * Delete an object
     */
    public abstract boolean deleteObject(String bucketName, String key);

    /**
     * Get virtual object tags (owner, readers) for GET ?tagging.
     */
    public abstract ObjectTaggingResult getObjectTagging(String bucketName, String key);

    /**
     * Apply share/unshare via PUT ?tagging XML body.
     */
    public abstract ObjectTaggingResult putObjectTagging(String bucketName, String key, String taggingXml);

    /**
     * List objects in a bucket
     */
    public abstract List<String> listObjects(String bucketName, String prefix);

    /**
     * List objects in a bucket with pagination support
     * @param bucketName The bucket name
     * @param prefix The prefix to filter by
     * @param delimiter The delimiter for hierarchical listing
     * @param maxKeys Maximum number of keys to return (null for no limit)
     * @param continuationToken Token to continue from previous request (null for start)
     * @return PaginatedListResult containing the list of keys and pagination info
     */
    public abstract PaginatedListResult listObjectsPaginated(String bucketName, String prefix, String delimiter, Integer maxKeys, String continuationToken);

    /**
     * Result class for paginated listing
     */
    public static class PaginatedListResult {
        private final List<S3ObjectSummary> objects;
        private final List<String> commonPrefixes;
        private final boolean isTruncated;
        private final String nextContinuationToken;
        private final int maxKeys;

        /**
          * Constructs a new PaginatedListResult instance.
          * @param objects list of objects
          * @param commonPrefixes list of common prefixes
          * @param isTruncated whether the list is truncated
          * @param nextContinuationToken next continuation token
          * @param maxKeys max keys returned
          */
        public PaginatedListResult(List<S3ObjectSummary> objects, List<String> commonPrefixes, boolean isTruncated, String nextContinuationToken, int maxKeys) {
            this.objects = objects;
            this.commonPrefixes = commonPrefixes;
            this.isTruncated = isTruncated;
            this.nextContinuationToken = nextContinuationToken;
            this.maxKeys = maxKeys;
        }

        /**
          * getObjects operation.
          */
        public List<S3ObjectSummary> getObjects() { return objects; }
        /**
          * getCommonPrefixes operation.
          */
        public List<String> getCommonPrefixes() { return commonPrefixes; }
        /**
          * isTruncated operation.
          */
        public boolean isTruncated() { return isTruncated; }
        /**
          * getNextContinuationToken operation.
          */
        public String getNextContinuationToken() { return nextContinuationToken; }
        /**
          * getMaxKeys operation.
          */
        public int getMaxKeys() { return maxKeys; }
    }

    /**
     * Summary of an S3 object containing key and metadata
     */
    public static class S3ObjectSummary {
        private final String key;
        private final long lastModified;
        private final String eTag;
        private final long size;

        /**
          * Constructs a new S3ObjectSummary instance.
          * @param key object key
          * @param lastModified last modified timestamp
          * @param eTag object etag
          * @param size object size
          */
        public S3ObjectSummary(String key, long lastModified, String eTag, long size) {
            this.key = key;
            this.lastModified = lastModified;
            this.eTag = eTag;
            this.size = size;
        }

        /**
          * getKey operation.
          */
        public String getKey() { return key; }
        /**
          * getLastModified operation.
          */
        public long getLastModified() { return lastModified; }
        /**
          * getETag operation.
          */
        public String getETag() { return eTag; }
        /**
          * getSize operation.
          */
        public long getSize() { return size; }
    }

    /**
     * Get object size
     */
    public abstract long getObjectSize(String bucketName, String key);

    /**
     * Check if bucket exists
     */
    public abstract boolean bucketExists(String bucketName);

    /**
     * Check if object exists
     */
    public abstract boolean objectExists(String bucketName, String key);

    /**
     * Get object last modified time
     */
    public abstract long getObjectLastModified(String bucketName, String key);

    /**
     * Get object ETag
     */
    public abstract String getObjectETag(String bucketName, String key);

    /**
     * Get object with range support (partial content)
     */
    public abstract byte[] getObjectRange(String bucketName, String key, long start, long end);

    /**
     * Resolved view of one object version, fetched once per request so GET/HEAD/Range do not
     * re-resolve the object for every header.
     */
    public static class ObjectInfo {
        private final long size;
        private final String eTag;
        private final Map<String, String> metadata;
        private final Long versionCreateTime;

        public ObjectInfo(long size, String eTag, Map<String, String> metadata, Long versionCreateTime) {
            this.size = size;
            this.eTag = eTag;
            this.metadata = metadata;
            this.versionCreateTime = versionCreateTime;
        }

        public long getSize() { return size; }
        public String getETag() { return eTag; }
        public Map<String, String> getMetadata() { return metadata; }
        /** Creation time of the resolved version, or null when the implementation is not versioned. */
        public Long getVersionCreateTime() { return versionCreateTime; }
    }

    /**
     * Resolve object size, ETag and user metadata in one step.
     *
     * @return object info, or null if the object does not exist
     */
    public ObjectInfo getObjectInfo(String bucketName, String key) {
        if (!objectExists(bucketName, key)) {
            return null;
        }
        return new ObjectInfo(getObjectSize(bucketName, key), getObjectETag(bucketName, key),
                getObjectMetadata(bucketName, key), null);
    }

    /**
     * Open the object content for the version described by {@code info}.
     */
    public InputStream getObject(String bucketName, String key, ObjectInfo info) {
        return getObject(bucketName, key);
    }

    /**
     * Open a stream over bytes {@code start..end} (inclusive) of the version described by
     * {@code info} (null: latest version). The stream ends after the last byte of the range.
     * This default buffers the range; storage that can open a stream at an offset overrides it.
     */
    public InputStream getObjectRangeStream(String bucketName, String key, long start, long end, ObjectInfo info) {
        byte[] content = getObjectRange(bucketName, key, start, end);
        return content == null ? null : new ByteArrayInputStream(content);
    }
    
    // ==================== MULTIPART UPLOAD OPERATIONS ====================
    
    /**
     * Initiate a multipart upload
     * @param bucketName The bucket name
     * @param key The object key
     * @param metadata Additional metadata for the upload
     * @return Upload ID for the multipart upload
     */
    public abstract String initiateMultipartUpload(String bucketName, String key, Map<String, String> metadata);
    
    /**
     * Store a multipart upload part
     * @param bucketName The bucket name
     * @param key The object key
     * @param uploadId The upload ID
     * @param partNumber The part number
     * @param content The part content
     * @param metadata Additional metadata for the part
     * @return ETag of the uploaded part
     */
    public abstract String putMultipartPart(String bucketName, String key, String uploadId, 
                                           int partNumber, InputStream content, long contentLength, 
                                           Map<String, String> metadata);
    
    /**
     * Complete a multipart upload by combining all parts
     * @param bucketName The bucket name
     * @param key The object key
     * @param uploadId The upload ID
     * @param parts List of completed parts with their ETags
     * @return Final ETag of the completed object
     */
    public abstract String completeMultipartUpload(String bucketName, String key, String uploadId,
                                                  List<CompletedPartInfo> parts);
    
    /**
     * Abort a multipart upload and clean up all parts
     * @param bucketName The bucket name
     * @param key The object key
     * @param uploadId The upload ID
     */
    public abstract void abortMultipartUpload(String bucketName, String key, String uploadId);
    
    /**
     * Get information about a multipart upload part
     * @param bucketName The bucket name
     * @param key The object key
     * @param uploadId The upload ID
     * @param partNumber The part number
     * @return Part information or null if not found
     */
    public abstract PartInfo getMultipartPart(String bucketName, String key, String uploadId, int partNumber);
    
    /**
     * Abort every in-progress multipart upload owned by this service (session eviction).
     * Default is a no-op for implementations without upload state.
     */
    public void abortAllMultipartUploads() {
        // no-op by default
    }

    /**
     * List all parts of a multipart upload
     * @param bucketName The bucket name
     * @param key The object key
     * @param uploadId The upload ID
     * @return List of part information
     */
    public abstract List<PartInfo> listMultipartParts(String bucketName, String key, String uploadId);
    
    /**
     * Check if a multipart upload exists
     * @param bucketName The bucket name
     * @param key The object key
     * @param uploadId The upload ID
     * @return true if the upload exists
     */
    public abstract boolean multipartUploadExists(String bucketName, String key, String uploadId);
    
    /**
     * Summary of an active multipart upload
     * TODO: API present; behavior covered in unit tests for manager but not full E2E controller tests yet
     */
    public static class MultipartUploadSummary {
        private final String key;
        private final String uploadId;
        private final long initiated;

        /**
          * Constructs a new MultipartUploadSummary instance.
          * @param key object key
          * @param uploadId upload identifier
          * @param initiated initiation timestamp
          */
        public MultipartUploadSummary(String key, String uploadId, long initiated) {
            this.key = key;
            this.uploadId = uploadId;
            this.initiated = initiated;
        }

        /**
          * getKey operation.
          */
        public String getKey() { return key; }
        /**
          * getUploadId operation.
          */
        public String getUploadId() { return uploadId; }
        /**
          * getInitiated operation.
          */
        public long getInitiated() { return initiated; }
    }

    /**
     * List active multipart uploads for a bucket, optionally filtered by prefix
     * @param bucketName The bucket name
     * @param prefix Optional key prefix filter (nullable)
     * @return List of multipart upload summaries
     */
    public abstract List<MultipartUploadSummary> listMultipartUploads(String bucketName, String prefix);
    
    /**
     * Information about a completed part in multipart upload
     */
    public static class CompletedPartInfo {
        private final int partNumber;
        private final String etag;
        
        /**
          * Constructs a new CompletedPartInfo instance.
          * @param partNumber part number
          * @param etag part etag
          */
        public CompletedPartInfo(int partNumber, String etag) {
            this.partNumber = partNumber;
            this.etag = etag;
        }
        
        /**
          * getPartNumber operation.
          */
        public int getPartNumber() { return partNumber; }
        /**
          * getEtag operation.
          */
        public String getEtag() { return etag; }
    }
    
    /**
     * Information about a part in multipart upload
     */
    public static class PartInfo {
        private final int partNumber;
        private final String etag;
        private final long size;
        private final long lastModified;
        
        /**
          * Constructs a new PartInfo instance.
          * @param partNumber part number
          * @param etag part etag
          * @param size part size
          * @param lastModified last modified timestamp
          */
        public PartInfo(int partNumber, String etag, long size, long lastModified) {
            this.partNumber = partNumber;
            this.etag = etag;
            this.size = size;
            this.lastModified = lastModified;
        }
        
        /**
          * getPartNumber operation.
          */
        public int getPartNumber() { return partNumber; }
        /**
          * getEtag operation.
          */
        public String getEtag() { return etag; }
        /**
          * getSize operation.
          */
        public long getSize() { return size; }
        /**
          * getLastModified operation.
          */
        public long getLastModified() { return lastModified; }
    }
    
    /**
     * Copy object using streaming approach to support large files
     * @param sourceBucket Source bucket name
     * @param sourceKey Source object key
     * @param destBucket Destination bucket name
     * @param destKey Destination object key
     * @return true if copy was successful
     */
    public boolean copyObjectStreaming(String sourceBucket, String sourceKey, String destBucket, String destKey) {
        try {
            logger.info("Starting streaming copy from {}/{} to {}/{}", sourceBucket, sourceKey, destBucket, destKey);
            
            // Get source object as stream
            InputStream sourceStream = getObject(sourceBucket, sourceKey);
            if (sourceStream == null) {
                logger.error("Source object not found: {}/{}", sourceBucket, sourceKey);
                return false;
            }
            
            // Get source object metadata to preserve it
            Map<String, String> sourceMetadata = getObjectMetadata(sourceBucket, sourceKey);
            long sourceSize = getObjectSize(sourceBucket, sourceKey);
            
            logger.info("Copying object with size {} bytes and {} metadata entries", sourceSize, sourceMetadata.size());
            
            // Stream directly to destination without loading into memory
            boolean success = putObjectStream(destBucket, destKey, sourceStream, sourceSize, sourceMetadata);
            
            // Close source stream
            try {
                sourceStream.close();
            } catch (Exception e) {
                logger.warn("Error closing source stream: {}", e.getMessage());
            }
            
            if (success) {
                logger.info("Successfully completed streaming copy from {}/{} to {}/{}", 
                           sourceBucket, sourceKey, destBucket, destKey);
            } else {
                logger.error("Failed streaming copy from {}/{} to {}/{}", 
                           sourceBucket, sourceKey, destBucket, destKey);
            }
            
            return success;
            
        } catch (Exception e) {
            logger.error("Error during streaming copy from {}/{} to {}/{}: {}", 
                        sourceBucket, sourceKey, destBucket, destKey, e.getMessage(), e);
            return false;
        }
    }
    
    /**
     * Get object range with ParsedRange validation and resolution
     * @param bucketName The bucket name
     * @param key The object key
     * @param parsedRange The parsed range (will be modified if end is null)
     * @return Stream of the range content (closed by the caller) and object size
     * @throws IllegalArgumentException if range is invalid
     * @throws RuntimeException if object doesn't exist
     */
    public RangeResult getObjectRangeWithValidation(String bucketName, String key, ParsedRange parsedRange) {
        return getObjectRangeWithValidation(bucketName, key, parsedRange, null);
    }

    /**
     * Same as {@link #getObjectRangeWithValidation(String, String, ParsedRange)}, reusing an
     * already-resolved {@link ObjectInfo} (size and version) when {@code info} is not null.
     */
    public RangeResult getObjectRangeWithValidation(String bucketName, String key, ParsedRange parsedRange, ObjectInfo info) {
        long objectSize = info != null
                ? resolveRange(bucketName, key, parsedRange, info.getSize())
                : validateAndResolveRange(bucketName, key, parsedRange);

        InputStream content = getObjectRangeStream(bucketName, key, parsedRange.getStart(), parsedRange.getEnd(), info);
        if (content == null) {
            throw new RuntimeException("Failed to retrieve object range: " + bucketName + "/" + key);
        }

        return new RangeResult(content, objectSize, parsedRange.getStart(), parsedRange.getEnd());
    }

    /**
     * Validate and resolve range, modifying ParsedRange in place if needed
     * @param bucket The bucket name
     * @param key The object key
     * @param parsedRange The parsed range from header (will be modified if end is null)
     * @return The object size (useful for Content-Range header)
     * @throws IllegalArgumentException if range is invalid
     * @throws RuntimeException if object doesn't exist or can't get object size
     */
    public long validateAndResolveRange(String bucket, String key, ParsedRange parsedRange) {
        if (parsedRange == null) {
            throw new RangeNotSatisfiableException("Parsed range cannot be null", 0L);
        }
        return resolveRange(bucket, key, parsedRange, getObjectSize(bucket, key));
    }

    private long resolveRange(String bucket, String key, ParsedRange parsedRange, long objectSize) {
        if (parsedRange == null) {
            throw new RangeNotSatisfiableException("Parsed range cannot be null", Math.max(objectSize, 0L));
        }

        if (objectSize < 0) {
            throw new IllegalStateException("Object has invalid size " + objectSize + ": " + bucket + "/" + key);
        }
        if (objectSize == 0) {
            throw new RangeNotSatisfiableException("Range cannot be satisfied for an empty object", 0L);
        }

        if (parsedRange.getSuffixLength() != null) {
            parsedRange.start = Math.max(0, objectSize - parsedRange.getSuffixLength());
            parsedRange.setEnd(objectSize - 1);
        } else if (parsedRange.getEnd() == null || parsedRange.getEnd() >= objectSize) {
            // "bytes=1000-" or an end past EOF (RFC 7233): serve through the last byte
            parsedRange.setEnd(objectSize - 1);
        }

        long start = parsedRange.getStart();
        
        long end = parsedRange.getEnd();
        
        // Validate range
        if (start < 0 || start >= objectSize || end >= objectSize || start > end) {
            throw new RangeNotSatisfiableException(
                    "Invalid range " + start + "-" + end + " for object size " + objectSize, objectSize);
        }
        
        return objectSize;
    }

    // ==================== AUTHENTICATION AND VALIDATION ====================

    /**
     * Truncates an access key for logging: first 4 + "…" + last 4 characters when long enough
     * (more than 8 characters); shorter keys are fully masked.
     *
     * @param accessKey access key ID (may be null)
     * @return log-safe representation
     */
    public static String truncateAccessKey(String accessKey) {
        if (accessKey == null) {
            return "null";
        }
        if (accessKey.length() <= 8) {
            return "****";
        }
        return accessKey.substring(0, 4) + "…" + accessKey.substring(accessKey.length() - 4);
    }

    /**
     * Validate if the access key is valid (known)
     */
    public abstract boolean isValidAccessKey(String accessKey);

    /**
     * Determine if an access key should return InvalidAccessKeyId error
     */
    public abstract boolean shouldReturnInvalidAccessKeyIdError(String accessKey);

    /**
     * Validate AWS credentials - delegates invalid key logic to implementation
     */
    public ValidationResult validateCredentials(String authHeader, String bucket, String key) {
        if (authHeader == null || authHeader.trim().isEmpty()) {
            return new ValidationResult(ValidationErrorType.AccessDenied, "Access Denied");
        }

        String accessKey = extractAccessKey(authHeader);
        if (accessKey == null || accessKey.trim().isEmpty()) {
            return new ValidationResult(ValidationErrorType.InvalidAccessKeyId,
                "The AWS Access Key Id you provided does not exist in our records.");
        }

        if (shouldReturnInvalidAccessKeyIdError(accessKey)) {
            return new ValidationResult(ValidationErrorType.InvalidAccessKeyId,
                "The AWS Access Key Id you provided does not exist in our records.");
        }

        if (!doesBucketExist(bucket)) {
            return new ValidationResult(ValidationErrorType.NoSuchBucket,
                "The specified bucket does not exist.");
        }

        if (!isBucketAccessible(bucket)) {
            return new ValidationResult(ValidationErrorType.AccessDenied, "Access Denied");
        }

        return null; // Valid
    }

    /**
     * Check if bucket exists and is accessible
     */
    public abstract boolean isBucketAccessible(String bucket);

    /**
     * Check if bucket exists (different from accessible - some buckets exist but aren't accessible)
     */
    public abstract boolean doesBucketExist(String bucket);

    /**
     * Validate AWS signature
     */
    public abstract boolean validateAwsSignature(String method, String uri, String queryString,
                                        Map<String, String> headers, String body);

    // ==================== CONTENT PROCESSING ====================

    /**
     * Process and store object with streaming to S3
     * This eliminates the need for interim files and memory buffering
     */
    public String processAndStoreObject(String bucket, String key, InputStream inputStream,
                                        String decodedContentLength, boolean isChunked,
                                        Map<String, String> userMetadata, long expectedSize) {
        logger.info("Processing and storing object: bucket={}, key={}, expectedSize={}", bucket, key, expectedSize);
        
        try {
            // Only use chunked processing if we actually have chunked content
            if (isChunked) {
                logger.info("Using chunked processing path: isChunked={}, decodedContentLength={}, expectedSize={}", isChunked, decodedContentLength, expectedSize);
                // Handle chunked content - decode and stream directly to S3
                return processAwsChunkedAndStore(bucket, key, inputStream, decodedContentLength, isChunked, userMetadata, expectedSize);
            } else {
                logger.info("Using regular processing path: isChunked={}, decodedContentLength={}, expectedSize={}", isChunked, decodedContentLength, expectedSize);
                // Handle regular content - stream directly to S3
                return processRegularAndStore(bucket, key, inputStream, userMetadata, expectedSize);
            }
        } catch (Exception e) {
            logger.error("Error processing and storing object: bucket={}, key={}", bucket, key, e);
            throw e;
        }
    }

    /**
     * Process AWS chunked content and write directly to S3
     */
    private String processAwsChunkedAndStore(String bucket, String key, InputStream inputStream,
                                             String decodedContentLength, boolean isChunked,
                                             Map<String, String> userMetadata, long expectedSize) {
        logger.info("Starting processAwsChunkedAndStore: bucket={}, key={}, expectedSize={}", bucket, key, expectedSize);
        
        try {
            // Use the expectedSize parameter instead of parsing again
            long decodedLength = expectedSize >= 0 ? expectedSize : (decodedContentLength != null ? Long.parseLong(decodedContentLength) : -1);
            logger.info("Decoded content length: {}", decodedLength);

            // Create appropriate decoder based on signing
            InputStream decodingStream;
            if (isChunked) {
                logger.info("Creating AwsChunkedDecodingChecksumInputStream for chunked content");
                decodingStream = new AwsChunkedDecodingChecksumInputStream(inputStream, decodedLength);
            } else {
                logger.info("Creating AwsUnsignedChunkedDecodingChecksumInputStream for unsigned chunked content");
                decodingStream = new AwsUnsignedChunkedDecodingChecksumInputStream(inputStream, decodedLength);
            }

            // Calculate MD5 while streaming to S3
            MessageDigest md5Digest = MessageDigest.getInstance("MD5");
            java.security.DigestInputStream digestStream = new java.security.DigestInputStream(decodingStream, md5Digest);

            // Stream directly to S3 without interim file
            long totalDecodedBytes = putObjectStreamWithProgress(bucket, key, digestStream, decodedLength, userMetadata);
            logger.info("AWS chunked streaming completed, total bytes: {}", totalDecodedBytes);

            String calculatedMD5 = bytesToHex(md5Digest.digest());
            logger.info("Successfully processed and stored AWS chunked content: {} bytes, MD5: {}", totalDecodedBytes, calculatedMD5);

            return calculatedMD5;

        } catch (Exception e) {
            logger.error("Error processing AWS chunked content: bucket={}, key={}", bucket, key, e);
            throw new RuntimeException("Failed to process chunked content", e);
        }
    }

    /**
     * Process regular content and write directly to S3
     */
    private String processRegularAndStore(String bucket, String key, InputStream inputStream,
                                          Map<String, String> userMetadata, long expectedSize) {
        logger.info("Starting processRegularAndStore: bucket={}, key={}, expectedSize={}", bucket, key, expectedSize);
        
        try {
            // Calculate MD5 while streaming to S3
            MessageDigest md5Digest = MessageDigest.getInstance("MD5");
            java.security.DigestInputStream digestStream = new java.security.DigestInputStream(inputStream, md5Digest);
            
            // Debug: Log what we're about to process
            logger.info("=== CONTENT PROCESSING DEBUG ===");
            logger.info("Input stream type: {}", inputStream.getClass().getSimpleName());
            logger.info("User metadata: {}", userMetadata);
            logger.info("=== END CONTENT PROCESSING DEBUG ===");

            // Stream directly to S3
            long totalBytes = putObjectStreamWithProgress(bucket, key, digestStream, expectedSize, userMetadata);
            logger.info("Regular streaming completed, total bytes: {}", totalBytes);

            // Calculate MD5 hash for ETag
            byte[] md5Hash = md5Digest.digest();
            String calculatedMD5 = bytesToHex(md5Hash);

/*
            // Debug: Log the actual content being hashed
            logger.info("=== MD5 CALCULATION DEBUG ===");
            logger.info("Total bytes processed: {}", totalBytes);
            logger.info("MD5 hash (hex): {}", calculatedMD5);
            logger.info("MD5 hash (base64): {}", bytesToBase64(md5Hash));
            
            // Log first few bytes of content for debugging
            if (totalBytes > 0) {
                // We can't access the content directly since it's been streamed
                // But we can log what we know about the stream
                logger.info("Content was streamed via digestStream with MD5 calculation");
                logger.info("Digest stream processed {} bytes", totalBytes);
            }
            logger.info("=== END MD5 CALCULATION DEBUG ===");
            
            logger.info("Successfully processed and stored regular content: {} bytes, MD5: {}", totalBytes, calculatedMD5);
*/

            return calculatedMD5;

        } catch (Exception e) {
            logger.error("Error processing regular content: bucket={}, key={}", bucket, key, e);
            throw new RuntimeException("Failed to process content", e);
        }
    }

    /**
     * Store implementations return false on failure; propagate as an exception so
     * S3Controller returns 5xx instead of 200 with a bogus ETag.
     */
    private void requirePutSuccess(boolean success, String bucket, String key) {
        if (!success) {
            throw new RuntimeException("Failed to store object: " + bucket + "/" + key);
        }
    }

    /**
     * Stream content to S3 with progress logging
     */
    long putObjectStreamWithProgress(String bucket, String key, InputStream rawInputStream,
                                     long expectedSize, Map<String, String> userMetadata) {
        logger.info("Starting putObjectStreamWithProgress: bucket={}, key={}, expectedSize={}", bucket, key, expectedSize);
        
        try {
            // Bound the decoded body (never the raw HTTP / aws-chunked wire stream) so a client cannot
            // send more bytes than it declared.
            final InputStream inputStream = boundDecodedBody(rawInputStream, expectedSize);

            // Stream directly to S3 without any temporary files
            // The inputStream is already processed (decoded if chunked, with MD5 calculation)
            // We just need to pass it to the S3 storage implementation

            final AtomicLong totalBytes = new AtomicLong(0);
            final AtomicLong lastLoggedBytes = new AtomicLong(0);
            final long logInterval = 100 * 1024 * 1024; // 100MB - less verbose logging
            
            // Create a counting wrapper to track bytes and log progress
            InputStream countingStream = new InputStream() {
                /**
                  * Reads a byte of data.
                  * @return byte read or -1
                  * @throws IOException on error
                  */
                @Override
                public int read() throws IOException {
                    int b = inputStream.read();
                    if (b != -1) {
                        long currentTotal = totalBytes.incrementAndGet();
                        if (currentTotal - lastLoggedBytes.get() >= logInterval) {
                            logger.info("Upload progress: {} MB processed", currentTotal / (1024 * 1024));
                            lastLoggedBytes.set(currentTotal);
                        }
                    }
                    return b;
                }

                /**
                  * Reads a sequence of bytes.
                  * @param b byte array
                  * @param off offset
                  * @param len length
                  * @return bytes read or -1
                  * @throws IOException on error
                  */
                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    int bytesRead = inputStream.read(b, off, len);
                    if (bytesRead > 0) {
                        long currentTotal = totalBytes.addAndGet(bytesRead);
                        if (currentTotal - lastLoggedBytes.get() >= logInterval) {
                            logger.info("Upload progress: {} MB processed", currentTotal / (1024 * 1024));
                            lastLoggedBytes.set(currentTotal);
                        }
                    }
                    return bytesRead;
                }

                /**
                  * Closes the resource.
                  * @throws IOException on error
                  */
                @Override
                public void close() throws IOException {
                    inputStream.close();
                }
            };

/*
            // Store directly to S3 using the processed stream
            logger.info("=== STREAMING DEBUG ===");
            logger.info("About to call putObjectStream with countingStream");
            logger.info("Expected size: {}", expectedSize);
            logger.info("User metadata: {}", userMetadata);
            logger.info("=== END STREAMING DEBUG ===");
*/

            if (shouldBufferPut(expectedSize)) {
                logger.info("putObjectStreamWithProgress run putObject: {}", expectedSize);

                byte[] content = inputStreamToByteArray(countingStream);
                if (content.length != expectedSize) {
                    throw new BodySizeException(content.length > expectedSize
                            ? BodySizeException.ENTITY_TOO_LARGE : BodySizeException.INCOMPLETE_BODY,
                            "Request body length " + content.length + " does not match declared length " + expectedSize);
                }
                requirePutSuccess(putObject(bucket, key, content, userMetadata), bucket, key);
            }
            else {
                logger.info("putObjectStreamWithProgress run putObjectStream: {}", expectedSize);

                requirePutSuccess(putObjectStream(bucket, key, countingStream, expectedSize, userMetadata), bucket, key);
            }

            long finalTotal = totalBytes.get();
            logger.info("putObjectStreamWithProgress completed: {} bytes processed", finalTotal);

            return finalTotal;

        } catch (Exception e) {
            if (hasCause(e, BodySizeException.class)) {
                logger.warn("Rejected PutObject body: bucket={}, key={}, expectedSize={}: {}",
                        bucket, key, expectedSize, e.getMessage());
            } else {
                logger.error("Error streaming to S3: bucket={}, key={}, expectedSize={}", bucket, key, expectedSize, e);
            }
            throw new RuntimeException("Failed to stream to S3", e);
        }
    }

    /**
     * Whether a PutObject of the declared decoded size is buffered in heap. Only a known, positive size
     * up to {@link #MAX_BUFFERED_PUT_BYTES} is; {@code -1} (unknown), {@code 0} and larger sizes stream.
     */
    static boolean shouldBufferPut(long expectedSize) {
        return expectedSize > 0 && expectedSize <= MAX_BUFFERED_PUT_BYTES;
    }

    /**
     * When the decoded length is known, caps the stream at {@code expectedSize + 1} bytes and fails with
     * {@link BodySizeException} as soon as a reader tries to go beyond that, so an over-long body is
     * rejected instead of being stored or buffered. Unknown lengths are returned unchanged.
     */
    static InputStream boundDecodedBody(InputStream decoded, long expectedSize) throws IOException {
        if (expectedSize <= 0) {
            return decoded;
        }
        return BoundedInputStream.builder()
                .setInputStream(decoded)
                .setMaxCount(expectedSize + 1)
                .setOnMaxCount((max, count) -> {
                    throw new BodySizeException(BodySizeException.ENTITY_TOO_LARGE,
                            "Request body exceeds declared length " + expectedSize);
                })
                .get();
    }

    /** Whether {@code error} or any of its causes is an instance of {@code type}. */
    public static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        return findCause(error, type) != null;
    }

    /** First instance of {@code type} in the cause chain of {@code error}, or null. */
    public static <T extends Throwable> T findCause(Throwable error, Class<T> type) {
        int depth = 0;
        for (Throwable t = error; t != null && depth < 16; t = t.getCause(), depth++) {
            if (type.isInstance(t)) {
                return type.cast(t);
            }
        }
        return null;
    }

    // ==================== UTILITY METHODS ====================

    /**
     * Convert InputStream to byte array
     */
    private byte[] inputStreamToByteArray(InputStream inputStream) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int nRead;
        byte[] data = new byte[8192]; // 8KB buffer
        while ((nRead = inputStream.read(data, 0, data.length)) != -1) {
            buffer.write(data, 0, nRead);
        }
        buffer.flush();
        return buffer.toByteArray();
    }

    /**
     * Convert byte array to hex string
     */
    public String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /**
     * Convert byte array to base64 string
     */
    public String bytesToBase64(byte[] bytes) {
        return java.util.Base64.getEncoder().encodeToString(bytes);
    }

    /**
     * Parse XML to extract object keys for bulk delete operations
     */
    public List<String> parseDeleteKeysFromXml(String xmlBody) {
        List<String> keysToDelete = new ArrayList<>();
        if (xmlBody == null || xmlBody.isBlank()) {
            return keysToDelete;
        }
        try {
            org.w3c.dom.NodeList objectNodes = com.altastata.s3gateway.util.S3XmlUtils.newSecureDocumentBuilder()
                    .parse(new ByteArrayInputStream(xmlBody.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                    .getElementsByTagNameNS("*", "Object");
            for (int i = 0; i < objectNodes.getLength(); i++) {
                org.w3c.dom.Node node = objectNodes.item(i);
                if (!(node instanceof org.w3c.dom.Element objectElement)) {
                    continue;
                }
                org.w3c.dom.NodeList keyNodes = objectElement.getElementsByTagNameNS("*", "Key");
                if (keyNodes.getLength() == 0) {
                    continue;
                }
                String keyText = keyNodes.item(0).getTextContent();
                if (keyText != null && !keyText.isEmpty()) {
                    keysToDelete.add(keyText);
                }
            }
        } catch (Exception e) {
            throw new IllegalArgumentException("Malformed delete request XML", e);
        }
        return keysToDelete;
    }

    /**
     * Parse copy source header. The key portion is URL-decoded once (a literal {@code +} is
     * preserved) and path segments {@code .} / {@code ..} are rejected.
     */
    public CopySource parseCopySource(String copySourceHeader) {
        if (copySourceHeader == null) {
            throw new IllegalArgumentException("Invalid copy source format");
        }
        String copySource = copySourceHeader.startsWith("/") ? copySourceHeader.substring(1) : copySourceHeader;
        String[] parts = copySource.split("/", 2);
        if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            throw new IllegalArgumentException("Invalid copy source format");
        }
        String sourceKey = parts[1];
        if (sourceKey.indexOf('%') >= 0) {
            try {
                sourceKey = java.net.URLDecoder.decode(sourceKey.replace("+", "%2B"),
                        java.nio.charset.StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Invalid copy source encoding");
            }
        }
        if (com.altastata.s3gateway.util.SecurityValidationFilter.hasDotSegment(parts[0])
                || com.altastata.s3gateway.util.SecurityValidationFilter.hasDotSegment(sourceKey)) {
            throw new IllegalArgumentException("Invalid copy source path");
        }
        return new CopySource(parts[0], sourceKey);
    }

    /**
     * Generate presigned URL that can be accessed without authentication
     */
    public String generatePresignedUrl(String baseUrl, String bucket, String key, Integer expiryTime) {
        // Generate a presigned URL that bypasses authentication
        // This simulates AWS S3 presigned URLs that work without additional auth headers
        String presignedUrl = String.format("%s/%s/%s", baseUrl, bucket, key);

        // Add query parameters to indicate this is a presigned request
        StringBuilder queryParams = new StringBuilder();
        queryParams.append("?X-Amz-Algorithm=AWS4-HMAC-SHA256");
        queryParams.append("&X-Amz-Credential=testkey%2F20240101%2Fus-east-1%2Fs3%2Faws4_request");
        queryParams.append("&X-Amz-Date=20240101T120000Z");
        queryParams.append("&X-Amz-Expires=3600");
        queryParams.append("&X-Amz-SignedHeaders=host");
        queryParams.append("&X-Amz-Signature=test-signature");

        // Add expiry time if specified
        if (expiryTime != null && expiryTime > 0) {
            queryParams.append("&expires=").append(expiryTime);
        }

        presignedUrl += queryParams.toString();
        return presignedUrl;
    }

    /**
     * Parse Range header and return start/end values
     * @param rangeHeader Range header value (e.g., "bytes=0-8")
     * @return ParsedRange with start and end positions, or null if invalid
     */
    public ParsedRange parseRangeHeader(String rangeHeader) {
        try {
            // Parse Range header (e.g., "bytes=0-8" or "bytes=50-")
            if (rangeHeader == null || !rangeHeader.startsWith("bytes=")) {
                return null;
            }
            
            String rangeSpec = rangeHeader.substring(6); // Remove "bytes="
            
            // Handle open-ended ranges properly
            if (!rangeSpec.contains("-")) {
                return null;
            }
            
            int dashIndex = rangeSpec.indexOf("-");
            String startPart = rangeSpec.substring(0, dashIndex);
            String endPart = rangeSpec.substring(dashIndex + 1);
            
            if (startPart.isEmpty()) {
                long suffixLength = Long.parseLong(endPart);
                return suffixLength > 0 ? ParsedRange.suffix(suffixLength) : null;
            }
            
            long start = Long.parseLong(startPart);
            Long end = endPart.isEmpty() ? null : Long.parseLong(endPart);
            
            // Basic validation
            if (start < 0 || (end != null && start > end)) {
                return null;
            }
            
            return new ParsedRange(start, end);
            
        } catch (Exception e) {
            logger.warn("Error parsing range header '{}': {}", rangeHeader, e.getMessage());
            return null;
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

    /**
     * Extract access key from authorization header
     */
    private String extractAccessKey(String authHeader) {
        if (authHeader.startsWith("AWS4-HMAC-SHA256")) {
            if (authHeader.contains("Credential=")) {
                String credentialPart = authHeader.substring(authHeader.indexOf("Credential=") + 11);
                return credentialPart.substring(0, credentialPart.indexOf("/"));
            }
        }
        return null;
    }
}
