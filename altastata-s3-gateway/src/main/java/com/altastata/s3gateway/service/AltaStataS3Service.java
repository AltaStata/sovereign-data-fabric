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

import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.commons.io.input.BoundedInputStream;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.altastata.api.AltaStataFileSystem;
import com.altastata.api.AltaStataFileSystem.OperationState;
import com.altastata.api.CloudFileOperationStatus;
import com.altastata.s3gateway.util.ObjectTaggingXml;
import com.altastata.utils.Account;
import com.altastata.utils.Constants;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

/**
 * Core business logic for S3 Gateway operations, mapping S3 requests to AltaStata API.
 * 
 * Uses virtual bucket simulation with directory prefixes: S3 "buckets" are translated 
 * into top-level directory names in the user's AltaStata account. It seamlessly manages
 * encrypted chunking and distributed storage transparently to the S3 client.
 * 
 * Features:
 * - Transparent end-to-end encryption/decryption on the fly.
 * - Chunking and pagination for objects (Lists).
 * - Multi-part upload coordination.
 * - AWS Chunked Streaming support.
 */
public class AltaStataS3Service extends S3Service {
    
    private static final Logger logger = LoggerFactory.getLogger(AltaStataS3Service.class);
    
    // Performance configuration. LIST size knobs live in account *.user.properties (see Account).
    private static final int FIXED_PAGE_SIZE = 1000; // S3 ListObjects max page size
    // Shared ceiling for LIST size reads (matches ecFastFileOps scale). Per-account concurrency is
    // capped by altastata.s3.list.metadata-fetch-threads via a Semaphore acquired on the request
    // thread before queueing work (F-14: do not park pool workers on acquire).
    private static final int METADATA_FETCH_POOL_PARALLELISM = 200;
    private static final ForkJoinPool METADATA_FETCH_POOL = new ForkJoinPool(METADATA_FETCH_POOL_PARALLELISM);
    /** Per-key LIST metadata fetch timeout; on expiry the page keeps the key with Size 0 (F-14). */
    private static final long METADATA_FETCH_TIMEOUT_SEC =
            Math.max(1L, Long.getLong("altastata.s3.list.metadata-fetch-timeout-sec", 30L));

    // Writes the s3metadata attribute of a PUT while the request thread writes the ETag.
    // Bounded pool: unbounded cached threads can explode under concurrent PUTs with user metadata.
    private static final int ATTRIBUTE_WRITE_POOL_SIZE =
            Math.max(2, Integer.getInteger("altastata.s3.attribute-write-threads", 16));
    private static final ExecutorService ATTRIBUTE_WRITE_POOL = new ThreadPoolExecutor(
            Math.min(4, ATTRIBUTE_WRITE_POOL_SIZE),
            ATTRIBUTE_WRITE_POOL_SIZE,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(256),
            runnable -> {
                Thread thread = new Thread(runnable, "altastata-s3-attribute-write");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.CallerRunsPolicy());

    // Chunks a streamed read keeps in flight (the current one plus look-ahead), 8 MiB each; 1 disables look-ahead.
    private static final int READ_AHEAD_CHUNKS = Math.max(1, Integer.getInteger("altastata.s3.read-ahead-chunks", 6));

    // Virtual bucket configuration
    private final Set<String> allowedBuckets;
    private final Set<String> accessibleBuckets;
    
    // AltaStata filesystem instance
    private final AltaStataFileSystem altaStataFS;
    
    // Configuration
    private final int defaultParallelChunks;

    // Per-service LIST/HEAD size cache: object key → (versionInfo, size). O(1) invalidate on write.
    // Only versions older than SIZE_CACHE_MIN_AGE_MS are stored/served (F-12).
    private final Object listSizeCacheLock = new Object();
    private volatile Cache<String, CachedSize> listSizeCache;
    private volatile long listSizeCacheMaxEntries = -1L;

    /** Size cache is only used when version createTime is at least this old (streaming SizePublisher). */
    private static final long SIZE_CACHE_MIN_AGE_MS = 86_400_000L;

    /** Cached LIST/HEAD size bound to a specific version of an object key. */
    private static final class CachedSize {
        final String versionInfo;
        final long size;

        CachedSize(String versionInfo, long size) {
            this.versionInfo = versionInfo;
            this.size = size;
        }
    }

    /**
     * Constructs AltaStataS3Service with default parallel chunks count.
     *
     * @param altaStataFileSystem backing AltaStata filesystem
     */
    public AltaStataS3Service(AltaStataFileSystem altaStataFileSystem) {
        this(altaStataFileSystem, READ_AHEAD_CHUNKS);
    }
    
    /**
     * Constructs AltaStataS3Service with custom parallel chunks count.
     *
     * @param altaStataFileSystem backing AltaStata filesystem
     * @param defaultParallelChunks number of parallel chunks to process
     */
    public AltaStataS3Service(AltaStataFileSystem altaStataFileSystem, int defaultParallelChunks) {
        this.altaStataFS = altaStataFileSystem;
        this.defaultParallelChunks = defaultParallelChunks;
        this.multipartManager = new MultipartUploadManager(altaStataFileSystem);

        this.allowedBuckets = new HashSet<>();
        this.accessibleBuckets = new HashSet<>();
        
        // Always add the primary production bucket
        this.allowedBuckets.add("altastata-bucket");
        this.accessibleBuckets.add("altastata-bucket");

        String testMode = System.getProperty("altastata.test.mode");
        boolean isTestMode = "true".equals(testMode) || "1".equals(testMode);

        if (isTestMode) {
            logger.info("Running in TEST mode, adding test buckets.");
            this.allowedBuckets.add("test-bucket");
            this.allowedBuckets.add("not-accessible-bucket");
            this.accessibleBuckets.add("test-bucket");
        } else {
            logger.info("Running in PRODUCTION mode, test buckets are excluded.");
        }

        logger.info("AltaStata S3 service initialized with allowed buckets: {} and accessible buckets: {}", 
                   allowedBuckets, accessibleBuckets);
    }
    
    /**
     * Creates a virtual S3 bucket.
     *
     * @param bucketName target bucket name
     * @return true if successful or bucket already exists and is allowed; false otherwise
     */
    @Override
    public boolean createBucket(String bucketName) {
        logger.info("AltaStata: Creating virtual bucket: {} (current accessible buckets: {})", bucketName, accessibleBuckets);
        
        if (!allowedBuckets.contains(bucketName)) {
            logger.warn("AltaStata: Bucket {} not in allowed list", bucketName);
            return false;
        }
        
        // Virtual bucket creation - no AltaStata operations needed
        // Bucket accessibility is pre-configured in constructor like MockS3ServiceSimple
        logger.info("AltaStata: Successfully created virtual bucket: {} (accessible buckets: {})", bucketName, accessibleBuckets);
        return true;
    }
    
    /**
     * Uploads and stores an object payload.
     *
     * @param bucketName target bucket name
     * @param key target object key
     * @param content raw object payload bytes
     * @param metadata custom user metadata to attach
     * @return true if successfully put
     */
    @Override
    public boolean putObject(String bucketName, String key, byte[] content, Map<String, String> metadata) {
        logger.info("AltaStata: Putting object: {}/{} ({} bytes) with {} metadata entries", 
                   bucketName, key, content.length, metadata.size());
        
        try {
            // Calculate proper MD5 hash for ETag (like S3Service.java)
            MessageDigest md5Digest = MessageDigest.getInstance("MD5");
            byte[] hash = md5Digest.digest(content);
            String etag = bytesToHex(hash);
            
            CloudFileOperationStatus status = altaStataFS.createFile(key, content, extraAttributesFor(metadata));
            
            if (status.getOperationState().equals(OperationState.ERROR)) {
                throw new RuntimeException("AltaStata operation failed: " + status.getError());
            }
            
            storeS3MetadataAndETag(key, metadata, etag);
            invalidateListSizeCacheForKey(key);

            logger.info("AltaStata: Successfully stored object {}/{}", bucketName, key);
            return true;
        } catch (Exception e) {
            logger.error("AltaStata: Failed to put object {}/{}: {}", bucketName, key, e.getMessage(), e);
            throw new RuntimeException("AltaStata putObject failed for " + bucketName + "/" + key + ": " + e.getMessage(), e);
        }
    }
    
    /**
     * Uploads and stores an object from an input stream.
     *
     * @param bucketName target bucket name
     * @param key target object key
     * @param content source input stream
     * @param size total payload stream size
     * @param metadata custom user metadata to attach
     * @return true if successfully put
     */
    @Override
    public boolean putObjectStream(String bucketName, String key, InputStream content, long size, Map<String, String> metadata) {
        logger.info("AltaStata: Putting object stream: {}/{} ({} bytes) with {} metadata entries", 
                   bucketName, key, size, metadata.size());

        // Version created by this call (null until createFile succeeds); used for failure cleanup
        Long versionCreateTime = null;
        try {
            // Calculate MD5 hash while streaming (like S3Service.java)
            MessageDigest md5Digest = MessageDigest.getInstance("MD5");
            java.security.DigestInputStream digestStream = new java.security.DigestInputStream(content, md5Digest);
            
            // Create empty file first to ensure clean state (overwrite any existing file)
            CloudFileOperationStatus status = altaStataFS.createFile(key, new byte[0], extraAttributesFor(metadata));
            if (status.getOperationState().equals(OperationState.ERROR)) {
                throw new RuntimeException("AltaStata createFile operation failed: " + status.getError());
            }
            // Single version timestamp for this PUT: used to open the stream and to clean up on failure
            versionCreateTime = parseVersionCreateTime(status);
            // Size changes while the stream is open (SizePublisher); do not serve a stale LIST size.
            invalidateListSizeCacheForKey(key);

            // Now append to the fresh empty file (effectively gives us overwrite behavior)
            long streamVersionTime = versionCreateTime != null ? versionCreateTime : System.currentTimeMillis();
            OutputStream outputStream = altaStataFS.getFileOutputStream(key, streamVersionTime, true);

            // Copy the input stream to the output stream efficiently
            try {
                // Use AltaStata's optimal chunk size for encryption
                byte[] buffer = new byte[Constants.PLAIN_CHUNK_MAX_SIZE()];
                int bytesRead;
                long totalBytesWritten = 0;
                
                while ((bytesRead = digestStream.read(buffer)) != -1) {
                    outputStream.write(buffer, 0, bytesRead);
                    totalBytesWritten += bytesRead;
                    
                    // Log progress for large files
                    if (totalBytesWritten % (Constants.PLAIN_CHUNK_MAX_SIZE() * 25) == 0) { // Every 100MB
                        logger.info("AltaStata: Streamed {} MB of {}/{}", totalBytesWritten / (1024 * 1024), bucketName, key);
                    }
                }
                
                outputStream.flush();
                logger.info("AltaStata: Successfully streamed {} bytes to object {}/{}", totalBytesWritten, bucketName, key);
            } finally {
                outputStream.close();
            }
            
            // Calculate final ETag from MD5 digest (like S3Service.java)
            String etag = bytesToHex(md5Digest.digest());
            
            storeS3MetadataAndETag(key, metadata, etag);
            invalidateListSizeCacheForKey(key);

            return true;
        } catch (Exception e) {
            logger.error("AltaStata: Failed to put object stream {}/{}: {}", bucketName, key, e.getMessage(), e);
            cleanupFailedStreamVersion(key, versionCreateTime);
            throw new RuntimeException("AltaStata putObjectStream failed for " + bucketName + "/" + key + ": " + e.getMessage(), e);
        }
    }
    
    private static Long parseVersionCreateTime(CloudFileOperationStatus status) {
        try {
            String createTime = status.getCloudFileCreateTime();
            return createTime == null ? null : Long.valueOf(createTime);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Best-effort removal of the partial version left by a failed streaming PUT (mirrors multipart
     * abort). Deletes only {@code versionCreateTime}, so a concurrent/successful retry that created
     * its own version is never touched.
     */
    private void cleanupFailedStreamVersion(String key, Long versionCreateTime) {
        if (versionCreateTime == null) {
            return;
        }
        try {
            List<CloudFileOperationStatus> results = altaStataFS.deleteFileVersion(key, versionCreateTime);
            boolean failed = results == null || results.isEmpty()
                    || results.stream().anyMatch(r -> r.getOperationState() == OperationState.ERROR);
            if (failed) {
                logger.warn("AltaStata: Failed to delete partial stream version {} of {}", versionCreateTime, key);
            } else {
                logger.info("AltaStata: Deleted partial stream version {} of {} after failed PUT", versionCreateTime, key);
            }
        } catch (Exception cleanupError) {
            logger.warn("AltaStata: Error deleting partial stream version {} of {}: {}",
                    versionCreateTime, key, cleanupError.getMessage());
        } finally {
            invalidateListSizeCacheForKey(key);
        }
    }

    /**
     * Resolves and downloads an object stream.
     *
     * @param bucketName target bucket name
     * @param key target object key
     * @return object decrypted input stream
     */
    @Override
    public InputStream getObject(String bucketName, String key) {
        logger.info("AltaStata: Getting object: {}/{}", bucketName, key);
        
        try {
            return altaStataFS.getFileInputStream(key, System.currentTimeMillis(), 0L, defaultParallelChunks);
        } catch (Exception e) {
            logger.error("AltaStata: Failed to get object {}/{}: {}", bucketName, key, e.getMessage(), e);
            return null;
        }
    }
    
    private static final List<String> OBJECT_INFO_ATTRIBUTES = Arrays.asList("size", "eTag", "s3metadata");
    private static final List<String> LIST_SUMMARY_ATTRIBUTES = Arrays.asList("size", "eTag");

    /**
     * Resolves the exact latest version once, then reads size, ETag and user metadata for that
     * version in a single attribute call (no per-attribute re-listing).
     *
     * @param bucketName bucket name
     * @param key object key
     * @return object info, or null if no file with exactly this key exists
     */
    @Override
    public ObjectInfo getObjectInfo(String bucketName, String key) {
        String versionInfo = findExactLatestVersionInfo(key);
        if (versionInfo == null) {
            return null;
        }
        // The versioned-path fast path requires an explicit createTime: CloudFile.getBestMatchingVersionAttributes takes a primitive long.
        long createTime = getTimestampFromVersionInfo(versionInfo);
        Map<String, String> attrs = altaStataFS.getFileAttributes(versionInfo, createTime, OBJECT_INFO_ATTRIBUTES);
        if (attrs == null || attrs.get("size") == null) {
            return null;
        }

        final long size;
        try {
            size = Long.parseLong(attrs.get("size"));
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Invalid size attribute for " + key + ": " + attrs.get("size"), e);
        }
        if (size < 0) {
            throw new IllegalStateException("Negative size attribute for " + key + ": " + size);
        }

        String eTag = attrs.get("eTag");
        if (eTag == null) {
            eTag = Integer.toHexString(key.hashCode());
        }

        putListSizeCache(key, versionInfo, size, createTime);
        return new ObjectInfo(size, eTag, parseS3Metadata(key, attrs.get("s3metadata")), createTime);
    }

    /**
     * Opens the content of the already-resolved version. {@code size} was just read fresh by
     * {@link #getObjectInfo}, so the stream may trust the cached value instead of re-fetching it.
     */
    @Override
    public InputStream getObject(String bucketName, String key, ObjectInfo info) {
        if (info == null || info.getVersionCreateTime() == null) {
            return getObject(bucketName, key);
        }
        try {
            return altaStataFS.getFileInputStream(key, info.getVersionCreateTime(), 0L, defaultParallelChunks, true);
        } catch (Exception e) {
            logger.error("AltaStata: Failed to get object {}/{}: {}", bucketName, key, e.getMessage(), e);
            return null;
        }
    }

    /**
     * Streams the range instead of buffering it: the core stream is opened at {@code start} and
     * cut off after the range length, so memory stays bounded by the core chunk window. Core is
     * told the range length, so it does not fetch chunks ahead past the end of the range.
     */
    @Override
    public InputStream getObjectRangeStream(String bucketName, String key, long start, long end, ObjectInfo info) {
        try {
            long rangeLength = end - start + 1;
            if (start < 0 || rangeLength <= 0) {
                throw new IllegalArgumentException("Invalid range " + start + "-" + end);
            }
            // size was just read fresh by getObjectInfo, so the stream may trust the cached value.
            boolean resolved = info != null && info.getVersionCreateTime() != null;
            InputStream objectStream = altaStataFS.getFileInputStream(key,
                    resolved ? info.getVersionCreateTime() : System.currentTimeMillis(), start, defaultParallelChunks, resolved, rangeLength);
            return BoundedInputStream.builder().setInputStream(objectStream).setMaxCount(rangeLength).get();
        } catch (Exception e) {
            logger.error("AltaStata: Failed to get object range {}/{}: {}", bucketName, key, e.getMessage(), e);
            throw new RuntimeException("Failed to retrieve object range " + bucketName + "/" + key, e);
        }
    }

    /**
     * Returns the latest version string ("path" + FILE_MARK_SIGN + "tag_createTime") of the file whose
     * key equals {@code key} exactly; prefix listing also returns siblings such as "key.txt".
     * <p>
     * {@code listCloudFilesVersions} merges versions per path into one {@code String[]}. Still pick
     * the newest timestamp — do not return the first string in the array.
     */
    private String findExactLatestVersionInfo(String key) {
        Iterator<String[]> filesIterator = altaStataFS.listCloudFilesVersions(key, true, null, null);
        String latest = null;
        long latestTimestamp = Long.MIN_VALUE;
        while (filesIterator.hasNext()) {
            String[] versions = filesIterator.next();
            for (String versionInfo : versions) {
                if (!versionInfo.contains(AltaStataFileSystem.FILE_MARK_SIGN)
                        || !getKeyFromVersionInfo(versionInfo).equals(key)) {
                    continue;
                }
                long timestamp = getTimestampFromVersionInfo(versionInfo);
                if (latest == null || timestamp > latestTimestamp) {
                    latest = versionInfo;
                    latestTimestamp = timestamp;
                }
            }
        }
        return latest;
    }

    /**
      * Gets object metadata.
      * @param bucketName bucket name
      * @param key object key
      * @return map of metadata
      */
    @Override
    public Map<String, String> getObjectMetadata(String bucketName, String key) {
        logger.info("AltaStata: Getting metadata for object: {}/{}", bucketName, key);
        
        try {
            return retrieveS3Metadata(key);
        } catch (Exception e) {
            logger.error("AltaStata: Failed to get metadata for {}/{}: {}", bucketName, key, e.getMessage(), e);
            return new HashMap<>();
        }
    }
    
    /**
     * Deletes the specified object.
     *
     * @param bucketName target bucket name
     * @param key target object key to delete
     * @return true if deleted successfully
     */
    @Override
    public boolean deleteObject(String bucketName, String key) {
        logger.info("AltaStata: Deleting object: {}/{}", bucketName, key);

        try {
            // S3 DeleteObject is single-key and idempotent. Never call AltaStataFS.delete(prefix, true):
            // that is a prefix wipe. S3A deletes fake directory markers (keys ending in '/') after
            // creating children under that path — a recursive delete would remove those children and
            // break Iceberg rename/commit (PUT uuid.metadata.json → DELETE metadata/ → HEAD uuid 404).
            if (key.endsWith("/")) {
                logger.info("AltaStata: Directory-marker delete {}/{} — no child recursion (S3 single-key)",
                        bucketName, key);
                invalidateListSizeCacheForKey(key);
                logger.info("AltaStata: Successfully deleted object {}/{}", bucketName, key);
                return true;
            }

            List<Long> versionTimes = listExactVersionCreateTimes(key);
            if (versionTimes.isEmpty()) {
                invalidateListSizeCacheForKey(key);
                logger.info("AltaStata: Successfully deleted object {}/{} (already absent)", bucketName, key);
                return true;
            }
            for (Long createTime : versionTimes) {
                List<CloudFileOperationStatus> results = altaStataFS.deleteFileVersion(key, createTime);
                for (CloudFileOperationStatus status : results) {
                    if (status.getOperationState().equals(OperationState.ERROR)) {
                        throw new RuntimeException("AltaStata delete operation failed: " + status.getError());
                    }
                }
            }

            invalidateListSizeCacheForKey(key);
            logger.info("AltaStata: Successfully deleted object {}/{}", bucketName, key);
            return true;
        } catch (Exception e) {
            logger.error("AltaStata: Failed to delete object {}/{}: {}", bucketName, key, e.getMessage(), e);
            return false;
        }
    }

    /**
     * Create-times of every version whose path equals {@code key} exactly (not prefix siblings such as
     * {@code key.gz}).
     */
    private List<Long> listExactVersionCreateTimes(String key) {
        List<Long> times = new ArrayList<>();
        Iterator<String[]> filesIterator = altaStataFS.listCloudFilesVersions(key, true, null, null);
        if (filesIterator == null) {
            return times;
        }
        while (filesIterator.hasNext()) {
            for (String versionInfo : filesIterator.next()) {
                if (!versionInfo.contains(AltaStataFileSystem.FILE_MARK_SIGN)
                        || !getKeyFromVersionInfo(versionInfo).equals(key)) {
                    continue;
                }
                times.add(getTimestampFromVersionInfo(versionInfo));
            }
        }
        return times;
    }
    
    /**
     * Lists keys matching the given search prefix in a bucket.
     *
     * @param bucketName target bucket name
     * @param prefix filter prefix
     * @return sorted list of matching object keys
     */
    @Override
    public List<String> listObjects(String bucketName, String prefix) {
        logger.info("AltaStata: Listing objects in bucket: {} with prefix: {}", bucketName, prefix);
        
        try {
            // Since buckets are virtual, we search by prefix only
            String searchPrefix = "";
            if (prefix != null && !prefix.isEmpty()) {
                searchPrefix = prefix;
            }
            
            // Same latest-version rule as paginated LIST / getObjectInfo (max createTime per exact key).
            ListingSnapshot snapshot = listPrefix(searchPrefix, true, null, null, null);
            List<String> result = new ArrayList<>();
            for (String key : snapshot.sortedKeys) {
                if (snapshot.latestVersionMap.get(key) == null) {
                    continue; // directory marker
                }
                if (prefix == null || prefix.isEmpty() || key.startsWith(prefix)) {
                    result.add(key);
                }
            }

            logger.info("AltaStata: Found {} objects in bucket {} with prefix {}", result.size(), bucketName, prefix);
            return result;
        } catch (Exception e) {
            logger.error("AltaStata: Failed to list objects in bucket {}: {}", bucketName, e.getMessage(), e);
            return new ArrayList<>();
        }
    }

    /**
     * Lists keys matching parameters in a paginated manner.
     *
     * @param bucketName target bucket name
     * @param prefix filter prefix
     * @param delimiter hierarchy folder delimiter
     * @param maxKeys max keys page size
     * @param continuationToken pagination marker token
     * @return structured paginated S3 listing results
     */
    @Override
    public PaginatedListResult listObjectsPaginated(String bucketName, String prefix, String delimiter, Integer maxKeys, String continuationToken) {
        // Start timing for complete server-side processing
        long methodStartTime = System.currentTimeMillis();
        logger.info("=== listObjectsPaginated START - {} ===", new java.text.SimpleDateFormat("HH:mm:ss.SSS").format(new java.util.Date()));
        
        // Opaque base64url tokens on the wire; decode before using as a catalog after-key.
        String markerKey = com.altastata.s3gateway.util.ListContinuationCodec.decode(continuationToken);

        logger.info("AltaStata: Listing objects paginated in bucket: {} with prefix: {}, delimiter: {}, maxKeys: {}, continuationToken: {}",
                bucketName, prefix, delimiter, maxKeys, continuationToken);

        // Honor client MaxKeys (s3a/Spark often probes with MaxKeys=1 or 2) but never exceed
        // FIXED_PAGE_SIZE. Absent (null) → FIXED_PAGE_SIZE. Explicit 0 → empty page (S3 semantics).
        // Negative is invalid in S3; treat like absent rather than failing the listing.
        int effectiveMaxKeys = (maxKeys == null || maxKeys < 0)
                ? FIXED_PAGE_SIZE
                : Math.min(maxKeys, FIXED_PAGE_SIZE);
        logger.info("Using page size {} (client MaxKeys: {}, cap: {})",
                effectiveMaxKeys, maxKeys, FIXED_PAGE_SIZE);

        // Explicit MaxKeys=0: S3 returns an empty page with IsTruncated=false (and no continuation
        // token), so clients never loop on a truncated page they cannot continue. No catalog access.
        if (effectiveMaxKeys == 0) {
            logger.info("AltaStata: MaxKeys=0 requested - returning empty page without listing");
            return new PaginatedListResult(new ArrayList<>(), new ArrayList<>(), false, null, 0);
        }

        try {
            String searchPrefix = (prefix != null && !prefix.isEmpty()) ? prefix : "";

            // Optimization: If the delimiter is a forward slash, we are browsing directories.
            // In this case, we don't need to list recursively.
            boolean includeSubdirectories = !"/".equals(delimiter);
            logger.debug("Delimiter is '{}', so setting includeSubdirectories to {}", delimiter, includeSubdirectories);

            // Step 1: Page the catalog with maxFiles in catalog encounter order (path+FILE_MARK+tag).
            // Fetch one extra key to detect truncation without draining the rest of the prefix.
            // Continuation skips keys <= token in that same order (see compareCatalogKeyOrder).
            boolean isContinuation = markerKey != null && !markerKey.isEmpty();
            String afterKey = isContinuation ? markerKey : null;
            int fetchLimit = effectiveMaxKeys + 1;
            ListingSnapshot snapshot = listPrefix(searchPrefix, includeSubdirectories, delimiter, afterKey, fetchLimit);
            Map<String, String> latestVersionMap = snapshot.latestVersionMap;
            List<String> sortedKeys = snapshot.sortedKeys;

            logger.info("AltaStata: Catalog page has {} entries (afterKey={}, fetchLimit={})",
                    sortedKeys.size(), afterKey, fetchLimit);

            // Step 2: Emit at most MaxKeys entries (files + common prefixes) in catalog order.
            // Directories are map entries with null version; token = last emitted so dir-only pages continue.
            Set<String> commonPrefixes = new TreeSet<>();
            Map<String, String> itemsToProcess = new LinkedHashMap<>();
            boolean isTruncated = false;
            String nextContinuationToken = null;
            String lastEmittedKey = null;

            for (String key : sortedKeys) {
                if ((itemsToProcess.size() + commonPrefixes.size()) >= effectiveMaxKeys) {
                    isTruncated = true;
                    nextContinuationToken = lastEmittedKey;
                    logger.info("AltaStata: Pagination limit reached - files: {}, prefixes: {}, token: {}",
                            itemsToProcess.size(), commonPrefixes.size(), nextContinuationToken);
                    break;
                }

                String latestVersionInfo = latestVersionMap.get(key);
                if (latestVersionInfo == null) {
                    if (commonPrefixes.add(key)) {
                        lastEmittedKey = key;
                    }
                    continue;
                }

                if (delimiter != null && !delimiter.isEmpty() && includeSubdirectories) {
                    String keyRelativeToPrefix = key.substring(searchPrefix.length());
                    int delimiterPos = keyRelativeToPrefix.indexOf(delimiter);
                    if (delimiterPos >= 0) {
                        String commonPrefix = searchPrefix + keyRelativeToPrefix.substring(0, delimiterPos + 1);
                        if (commonPrefixes.add(commonPrefix)) {
                            lastEmittedKey = commonPrefix;
                        }
                    } else {
                        itemsToProcess.put(key, latestVersionInfo);
                        lastEmittedKey = key;
                    }
                } else {
                    itemsToProcess.put(key, latestVersionInfo);
                    lastEmittedKey = key;
                }
            }

            // Full fetch window with collapsed prefixes may still have more keys after this page.
            if (!isTruncated && sortedKeys.size() >= fetchLimit) {
                isTruncated = true;
                nextContinuationToken = lastEmittedKey;
                logger.info("AltaStata: Catalog fetchLimit reached - token: {}", nextContinuationToken);
            }

            // Step 3: Fetch size in parallel for the collected items (or Size 0 when disabled / over threshold).
            boolean fetchListSize = listFetchSize();
            int fetchSizeMaxKeys = listFetchSizeMaxKeys();
            int metadataFetchThreads = listMetadataFetchThreads();
            boolean fetchSizes = fetchListSize
                    && fetchSizeMaxKeys > 0
                    && itemsToProcess.size() <= fetchSizeMaxKeys;
            logger.info("AltaStata: About to process {} items, altastata.s3.list.fetch-size={}, fetch-size-max-keys={}, metadata-fetch-threads={}",
                    itemsToProcess.size(), fetchListSize, fetchSizeMaxKeys, metadataFetchThreads);

            List<S3ObjectSummary> objectSummaries;
            if (fetchSizes) {
                logger.info("Starting parallel metadata fetch for {} items with {} threads", itemsToProcess.size(), metadataFetchThreads);
                long parallelStartTime = System.currentTimeMillis();
                Semaphore permits = new Semaphore(metadataFetchThreads);

                // Acquire on the request thread so pool workers never block on the semaphore (F-14).
                // Preserve LinkedHashMap encounter order so the page stays key-sorted.
                List<CompletableFuture<S3ObjectSummary>> sizeFutures = new ArrayList<>(itemsToProcess.size());
                for (Map.Entry<String, String> entry : itemsToProcess.entrySet()) {
                    final String objectKey = entry.getKey();
                    final String versionInfo = entry.getValue();
                    permits.acquireUninterruptibly();
                    sizeFutures.add(CompletableFuture.supplyAsync(() -> {
                        try {
                            return createSummaryWithRealMetadata(bucketName, objectKey, versionInfo);
                        } finally {
                            permits.release();
                        }
                    }, METADATA_FETCH_POOL)
                            .orTimeout(METADATA_FETCH_TIMEOUT_SEC, TimeUnit.SECONDS)
                            .exceptionally(ex -> {
                                Throwable cause = ex instanceof java.util.concurrent.CompletionException && ex.getCause() != null
                                        ? ex.getCause() : ex;
                                if (cause instanceof TimeoutException) {
                                    logger.warn("AltaStata: LIST metadata fetch timed out for {}/{} after {}s; Size 0",
                                            bucketName, objectKey, METADATA_FETCH_TIMEOUT_SEC);
                                } else {
                                    logger.warn("AltaStata: LIST metadata fetch failed for {}/{}: {}",
                                            bucketName, objectKey, cause.getMessage());
                                }
                                // Keep the key on the page; only degrade size (Snowflake asserts counts).
                                return createSummaryWithDummyMetadata(objectKey, versionInfo);
                            }));
                }
                objectSummaries = new ArrayList<>(sizeFutures.size());
                for (CompletableFuture<S3ObjectSummary> future : sizeFutures) {
                    objectSummaries.add(future.join());
                }

                long parallelEndTime = System.currentTimeMillis();
                logger.info("Parallel metadata fetch completed in {}ms for {} items", parallelEndTime - parallelStartTime, itemsToProcess.size());
            } else {
                logger.info("Skipping list size fetch for {} items (fetch-size={}, max-keys={}), using Size 0.",
                        itemsToProcess.size(), fetchListSize, fetchSizeMaxKeys);
                objectSummaries = new ArrayList<>(itemsToProcess.size());
                for (Map.Entry<String, String> entry : itemsToProcess.entrySet()) {
                    objectSummaries.add(createSummaryWithDummyMetadata(entry.getKey(), entry.getValue()));
                }
            }

            logger.info("AltaStata: Found {} objects and {} common prefixes in bucket {} with prefix {} (truncated: {})",
                    objectSummaries.size(), commonPrefixes.size(), bucketName, prefix, isTruncated);
            logger.info("AltaStata: Pagination details - effectiveMaxKeys: {}, nextContinuationToken: {}, catalog entries: {}",
                    effectiveMaxKeys, nextContinuationToken, sortedKeys.size());

            // Calculate and log total method execution time
            long methodEndTime = System.currentTimeMillis();
            long totalMethodTime = methodEndTime - methodStartTime;
            logger.info("=== listObjectsPaginated COMPLETED in {}ms ({}s) - {} ===", 
                    totalMethodTime, String.format("%.3f", totalMethodTime / 1000.0), 
                    new java.text.SimpleDateFormat("HH:mm:ss.SSS").format(new java.util.Date()));

            String encodedNext = com.altastata.s3gateway.util.ListContinuationCodec.encode(nextContinuationToken);
            return new PaginatedListResult(objectSummaries, new ArrayList<>(commonPrefixes), isTruncated, encodedNext, effectiveMaxKeys);

        } catch (Exception e) {
            // Log timing even on error
            long methodEndTime = System.currentTimeMillis();
            long totalMethodTime = methodEndTime - methodStartTime;
            logger.error("=== listObjectsPaginated FAILED after {}ms ({}s) - {} ===", 
                    totalMethodTime, String.format("%.3f", totalMethodTime / 1000.0), 
                    new java.text.SimpleDateFormat("HH:mm:ss.SSS").format(new java.util.Date()));
            
            logger.error("AltaStata: Failed to list objects paginated in bucket {}: {}", bucketName, e.getMessage(), e);
            // Do not mask catalog/backend failures as an empty (successful) listing: callers such as
            // the S3 controller map this to 500 InternalError.
            throw new RuntimeException("Failed to list objects in bucket " + bucketName, e);
        }
    }

    /**
     * One catalog page: latest version per key (path order). Directories are stored with a
     * {@code null} version. {@code maxFiles} caps entries after {@code afterKeyExclusive}.
     */
    private static final class ListingSnapshot {
        private final List<String> sortedKeys;
        private final Map<String, String> latestVersionMap;

        private ListingSnapshot(List<String> sortedKeys, Map<String, String> latestVersionMap) {
            this.sortedKeys = sortedKeys;
            this.latestVersionMap = latestVersionMap;
        }
    }

    /**
     * Lists the prefix with optional start-after key and maxFiles early-stop.
     * With encrypt-names=false, catalog order is plaintext path order.
     *
     * @param afterKeyExclusive skip keys &lt;= this (S3 continuation); null = from the start
     * @param maxFiles stop after this many files/dirs; null = unlimited
     */
    private ListingSnapshot listPrefix(String searchPrefix, boolean includeSubdirectories, String delimiter,
            String afterKeyExclusive, Integer maxFiles) {
        Map<String, String> latestVersionMap = new LinkedHashMap<>();
        Map<String, Long> latestTimestampMap = new HashMap<>();

        // When skipping to a continuation token, do not pass maxFiles to the catalog API — that
        // would stop before reaching afterKey. Break the loop once the page is full instead.
        Integer catalogMaxFiles = (afterKeyExclusive == null) ? maxFiles : null;
        Iterator<String[]> filesIterator = altaStataFS.listCloudFilesVersions(
                searchPrefix, includeSubdirectories, null, null, catalogMaxFiles);
        while (filesIterator.hasNext()) {
            String[] versions = filesIterator.next();

            // Optimization: If not including subdirectories, the result might be a directory path.
            // A directory is returned as a single path string without version info.
            if (!includeSubdirectories && versions.length == 1 && !versions[0].contains(AltaStataFileSystem.FILE_MARK_SIGN)) {
                String key = getKeyFromVersionInfo(versions[0]);
                // S3 common prefixes must end with the delimiter; normalize before compare/emit
                // so a continuation token like "dir/" skips the same catalog dir row.
                if (delimiter != null && !key.endsWith(delimiter)) {
                    key += delimiter;
                }
                if (afterKeyExclusive != null && compareCatalogKeyOrder(key, afterKeyExclusive) <= 0) {
                    continue;
                }
                latestVersionMap.put(key, null);
                if (maxFiles != null && latestVersionMap.size() >= maxFiles) {
                    break;
                }
                continue;
            }

            // The key is the same for all versions in the array.
            String key = getKeyFromVersionInfo(versions[0]);
            if (key.isEmpty() || !key.startsWith(searchPrefix)) {
                continue;
            }
            if (afterKeyExclusive != null && compareCatalogKeyOrder(key, afterKeyExclusive) <= 0) {
                continue;
            }

            for (String versionInfo : versions) {
                long timestamp = getTimestampFromVersionInfo(versionInfo);
                if (!latestTimestampMap.containsKey(key) || timestamp > latestTimestampMap.get(key)) {
                    latestTimestampMap.put(key, timestamp);
                    latestVersionMap.put(key, versionInfo);
                }
            }

            if (maxFiles != null && latestVersionMap.size() >= maxFiles) {
                break;
            }
        }

        // Keep catalog encounter order (LinkedHashMap). Do not re-sort by logical key: FILE_MARK
        // places longer prefix-siblings (file.a) before the shorter key (file), so a lex sort
        // plus lex skip can drop the shorter key across MaxKeys pages.
        return new ListingSnapshot(new ArrayList<>(latestVersionMap.keySet()), latestVersionMap);
    }

    /**
     * Ordering used by the encrypted catalog (path + {@link AltaStataFileSystem#FILE_MARK_SIGN}).
     * Continuation must use this, not bare {@link String#compareTo(String)} on the logical key.
     */
    private static int compareCatalogKeyOrder(String key, String otherKey) {
        String mark = AltaStataFileSystem.FILE_MARK_SIGN;
        return (key + mark).compareTo(otherKey + mark);
    }

    /**
     * LIST size knobs from the bound account's {@code *.user.properties} (see {@link Account}).
     * Mocked / unbound FS falls back to the same defaults as {@link Account#addDefaultProps}.
     */
    private Account accountOrNull() {
        try {
            return altaStataFS != null ? altaStataFS.getAccount() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private boolean listFetchSize() {
        Account account = accountOrNull();
        return account != null ? account.s3ListFetchSize() : true;
    }

    private int listFetchSizeMaxKeys() {
        Account account = accountOrNull();
        return account != null ? account.s3ListFetchSizeMaxKeys() : 2000;
    }

    private int listMetadataFetchThreads() {
        Account account = accountOrNull();
        int configured = account != null ? account.s3ListMetadataFetchThreads() : 100;
        return Math.max(1, Math.min(configured, METADATA_FETCH_POOL_PARALLELISM));
    }

    private long listSizeCacheMaxEntries() {
        Account account = accountOrNull();
        // No account (unit mocks): disable cache so tests see every attr GET.
        return account != null ? account.s3ListSizeCacheMaxEntries() : 0L;
    }

    /**
     * Returns the list-size cache when max-entries &gt; 0, rebuilding if account props changed.
     *
     * @return caffeine cache, or null when caching is disabled
     */
    private Cache<String, CachedSize> listSizeCacheOrNull() {
        long maxEntries = listSizeCacheMaxEntries();
        if (maxEntries <= 0L) {
            return null;
        }
        Cache<String, CachedSize> cache = listSizeCache;
        if (cache != null && listSizeCacheMaxEntries == maxEntries) {
            return cache;
        }
        synchronized (listSizeCacheLock) {
            if (listSizeCache != null && listSizeCacheMaxEntries == maxEntries) {
                return listSizeCache;
            }
            listSizeCache = Caffeine.newBuilder()
                    .maximumSize(maxEntries)
                    .build();
            listSizeCacheMaxEntries = maxEntries;
            return listSizeCache;
        }
    }

    private boolean isSizeCacheEligible(long createTime) {
        return System.currentTimeMillis() - createTime >= SIZE_CACHE_MIN_AGE_MS;
    }

    /**
     * Returns a cached size only when it matches {@code versionInfo} and the version is old enough.
     */
    private Long getListSizeCache(String key, String versionInfo, long createTime) {
        if (key == null || versionInfo == null || !isSizeCacheEligible(createTime)) {
            return null;
        }
        Cache<String, CachedSize> cache = listSizeCacheOrNull();
        if (cache == null) {
            return null;
        }
        CachedSize cached = cache.getIfPresent(key);
        if (cached != null && versionInfo.equals(cached.versionInfo)) {
            return cached.size;
        }
        return null;
    }

    /**
     * Stores size for {@code key} only when the version is old enough to trust (F-12).
     */
    private void putListSizeCache(String key, String versionInfo, long size, long createTime) {
        if (key == null || versionInfo == null || !isSizeCacheEligible(createTime)) {
            return;
        }
        Cache<String, CachedSize> cache = listSizeCacheOrNull();
        if (cache != null) {
            cache.put(key, new CachedSize(versionInfo, size));
        }
    }

    /**
     * Drops the cached size for {@code key} in O(1) (PUT/DELETE/multipart/stream).
     *
     * @param key object key whose cached size must not be served
     */
    private void invalidateListSizeCacheForKey(String key) {
        Cache<String, CachedSize> cache = listSizeCache;
        if (cache == null || key == null) {
            return;
        }
        cache.invalidate(key);
    }

    /**
     * Resolves the key name from formatted version info.
     *
     * @param versionInfo formatted version string
     * @return clean object key
     */
    private String getKeyFromVersionInfo(String versionInfo) {
        String key = versionInfo;
        if (key.contains(AltaStataFileSystem.FILE_MARK_SIGN)) {
            key = key.substring(0, key.indexOf(AltaStataFileSystem.FILE_MARK_SIGN));
        }
        return key.startsWith("/") ? key.substring(1) : key;
    }
    
    /**
     * Creates an S3ObjectSummary model populated with real file metadata retrieved from the cloud.
     *
     * @param bucketName target bucket name
     * @param key target object key
     * @param latestVersionInfo latest version string
     * @return populated S3ObjectSummary
     */
    private S3ObjectSummary createSummaryWithRealMetadata(String bucketName, String key, String latestVersionInfo) {
        long lastModified = getTimestampFromVersionInfo(latestVersionInfo);
        if (!latestVersionInfo.contains(AltaStataFileSystem.FILE_MARK_SIGN)) {
            long size = getObjectSize(bucketName, key);
            String eTag = unquoteETag(getObjectETag(bucketName, key));
            return new S3ObjectSummary(key, lastModified, eTag, size);
        }
        Long cachedSize = getListSizeCache(key, latestVersionInfo, lastModified);
        if (cachedSize != null) {
            // Size cache hit: only fetch eTag (avoid a second size round-trip).
            return new S3ObjectSummary(key, lastModified,
                    readVersionETagOrFallback(bucketName, key, latestVersionInfo, lastModified), cachedSize);
        }
        try {
            // Cache miss: one attribute fetch for size + eTag (was two getFileAttribute calls).
            Map<String, String> attrs = altaStataFS.getFileAttributes(
                    latestVersionInfo, lastModified, LIST_SUMMARY_ATTRIBUTES);
            String sizeAttribute = attrs != null ? attrs.get("size") : null;
            long size = sizeAttribute != null ? Long.parseLong(sizeAttribute) : 0L;
            putListSizeCache(key, latestVersionInfo, size, lastModified);
            String eTag = attrs != null ? attrs.get("eTag") : null;
            if (eTag == null || eTag.isBlank()) {
                eTag = Integer.toHexString(key.hashCode());
            } else {
                eTag = unquoteETag(eTag);
            }
            return new S3ObjectSummary(key, lastModified, eTag, size);
        } catch (Exception e) {
            logger.warn("AltaStata: Failed to get LIST metadata for {}/{}: {}", bucketName, key, e.getMessage());
            return new S3ObjectSummary(key, lastModified, Integer.toHexString(key.hashCode()), 0L);
        }
    }

    private String readVersionETagOrFallback(String bucketName, String key, String versionInfo, long createTime) {
        try {
            String eTagAttribute = altaStataFS.getFileAttribute(versionInfo, createTime, "eTag");
            if (eTagAttribute != null && !eTagAttribute.isBlank()) {
                return unquoteETag(eTagAttribute);
            }
        } catch (Exception e) {
            logger.warn("AltaStata: Failed to get ETag for {}/{}: {}", bucketName, key, e.getMessage());
        }
        return Integer.toHexString(key.hashCode());
    }

    private static String unquoteETag(String eTag) {
        if (eTag == null) {
            return "";
        }
        String normalized = eTag.trim();
        if (normalized.length() >= 2 && normalized.startsWith("\"") && normalized.endsWith("\"")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        return normalized;
    }

    /**
     * Reads the size of one listed version via the versioned-path fast path (no per-key listing).
     * Hits the gateway list-size cache when enabled.
     */
    private long getVersionSize(String bucketName, String key, String versionInfo, long createTime) {
        if (!versionInfo.contains(AltaStataFileSystem.FILE_MARK_SIGN)) {
            return getObjectSize(bucketName, key);
        }
        Long cached = getListSizeCache(key, versionInfo, createTime);
        if (cached != null) {
            return cached;
        }
        try {
            String sizeAttribute = altaStataFS.getFileAttribute(versionInfo, createTime, "size");
            long size = sizeAttribute != null ? Long.parseLong(sizeAttribute) : 0L;
            putListSizeCache(key, versionInfo, size, createTime);
            return size;
        } catch (Exception e) {
            logger.warn("AltaStata: Failed to get size for {}/{}: {}", bucketName, key, e.getMessage());
            return 0L;
        }
    }

    /**
     * Creates an S3ObjectSummary model populated with dummy metadata parameters for rapid rendering.
     *
     * @param key target object key
     * @param latestVersionInfo latest version string
     * @return dummy-populated S3ObjectSummary
     */
    private S3ObjectSummary createSummaryWithDummyMetadata(String key, String latestVersionInfo) {
        long size = 0; // Stub value
        long lastModified = getTimestampFromVersionInfo(latestVersionInfo);
        String eTag = "d41d8cd98f00b204e9800998ecf8427e"; // Stub value (MD5 of empty string), unquoted
        return new S3ObjectSummary(key, lastModified, eTag, size);
    }

    /**
     * Extracts numeric timestamp from a formatted version info string.
     *
     * @param versionInfo target version string
     * @return numeric timestamp or system current time fallback
     */
    private long getTimestampFromVersionInfo(String versionInfo) {
        try {
            if (versionInfo.contains(AltaStataFileSystem.FILE_MARK_SIGN)) {
                String versionPart = versionInfo.substring(
                    versionInfo.lastIndexOf(AltaStataFileSystem.FILE_MARK_SIGN) + AltaStataFileSystem.FILE_MARK_SIGN.length());
                String[] versionParts = versionPart.split("_");
                if (versionParts.length >= 2) {
                    return Long.parseLong(versionParts[1]); // timestamp part
                }
            }
        } catch (Exception e) {
            logger.warn("Could not parse timestamp from version info: {}", versionInfo);
        }
        return System.currentTimeMillis(); // Fallback
    }

    /**
     * Resolves object size in bytes.
     *
     * @param bucketName target bucket name
     * @param key target object key
     * @return object size in bytes
     */
    @Override
    public long getObjectSize(String bucketName, String key) {
        try {
            String versionInfo = findExactLatestVersionInfo(key);
            if (versionInfo == null) {
                return 0L;
            }
            long createTime = getTimestampFromVersionInfo(versionInfo);
            // Young versions always re-read and are never cached (streaming SizePublisher / F-12).
            if (!isSizeCacheEligible(createTime)) {
                String sizeAttribute = altaStataFS.getFileAttribute(versionInfo, createTime, "size");
                return sizeAttribute != null ? Long.parseLong(sizeAttribute) : 0L;
            }
            return getVersionSize(bucketName, key, versionInfo, createTime);
        } catch (Exception e) {
            logger.error("AltaStata: Failed to get object size {}/{}: {}", bucketName, key, e.getMessage(), e);
            return 0L;
        }
    }
    
    /**
     * Checks if the virtual S3 bucket exists in config.
     *
     * @param bucketName target bucket name
     * @return true if bucket exists
     */
    @Override
    public boolean bucketExists(String bucketName) {
        boolean exists = allowedBuckets.contains(bucketName);
        logger.info("AltaStata: Bucket {} exists: {}", bucketName, exists);
        return exists;
    }
    
    /**
     * Checks if the virtual S3 bucket is accessible under current session context.
     *
     * @param bucketName target bucket name
     * @return true if bucket is accessible
     */
    @Override
    public boolean isBucketAccessible(String bucketName) {
        boolean accessible = accessibleBuckets.contains(bucketName);
        logger.info("AltaStata: Bucket {} accessible: {}", bucketName, accessible);
        return accessible;
    }
    
    /**
     * Alias for bucketExists.
     *
     * @param bucketName target bucket name
     * @return true if bucket exists
     */
    @Override
    public boolean doesBucketExist(String bucketName) {
        return bucketExists(bucketName);
    }
    
    /**
     * Checks if the specified object exists in the virtual S3 bucket.
     *
     * @param bucketName target bucket name
     * @param key target object key
     * @return true if object exists
     */
    @Override
    public boolean objectExists(String bucketName, String key) {
        logger.info("AltaStata: Checking if object exists: {}/{}", bucketName, key);
        
        try {
            // Exact-key latest version (not getFileAttribute(key,null) — that can hit a prefix sibling).
            boolean exists = findExactLatestVersionInfo(key) != null;
            logger.info("AltaStata: Object {}/{} exists: {}", bucketName, key, exists);
            return exists;
        } catch (Exception e) {
            logger.error("AltaStata: Error checking object existence {}/{}: {}", bucketName, key, e.getMessage(), e);
            return false;
        }
    }
    
    /**
     * Resolves the last modification timestamp for the specified object.
     *
     * @param bucketName target bucket name
     * @param key target object key
     * @return modification timestamp in epoch milliseconds
     */
    @Override
    public long getObjectLastModified(String bucketName, String key) {
        logger.info("AltaStata: Getting last modified for object: {}/{}", bucketName, key);
        
        try {
            // Use the proper CloudFile API to get the latest version's timestamp
            Long timestamp = getFileLastModified(key);
            if (timestamp != null) {
                logger.debug("AltaStata: Found last modified timestamp {} for {}/{}", timestamp, bucketName, key);
                return timestamp;
            }
            
            // Fallback to current time if file doesn't exist
            logger.debug("AltaStata: Using current time as fallback for {}/{}", bucketName, key);
            return System.currentTimeMillis();
        } catch (Exception e) {
            logger.error("AltaStata: Failed to get last modified for {}/{}: {}", bucketName, key, e.getMessage(), e);
            return System.currentTimeMillis();
        }
    }
    
    /**
     * Resolves the object ETag value.
     *
     * @param bucketName target bucket name
     * @param key target object key
     * @return object ETag hash string
     */
    @Override
    public String getObjectETag(String bucketName, String key) {
        logger.info("AltaStata: Getting ETag for object: {}/{}", bucketName, key);
        
        try {
            // Try to retrieve stored ETag first
            String storedETag = retrieveETag(key);
            if (storedETag != null) {
                return storedETag;
            }
            
            // Fallback: generate simple ETag based on key hash (avoid timestamp lookups that trigger ListBucket)
            // Note: bucketName is not included in the hash since buckets are virtual
            String etag = Integer.toHexString(key.hashCode());
            logger.warn("AltaStata: Generated simple ETag for {}/{}: {}", bucketName, key, etag);
            
            return etag;
        } catch (Exception e) {
            logger.error("AltaStata: Failed to get ETag for {}/{}: {}", bucketName, key, e.getMessage(), e);
            return "d41d8cd98f00b204e9800998ecf8427e"; // MD5 of empty string
        }
    }
    
    /**
     * Lists all allowed S3 bucket names.
     *
     * @return set of S3 bucket names
     */
    @Override
    public Set<String> getBuckets() {
        return new HashSet<>(allowedBuckets);
    }
    
    /**
     * Downloads a specific byte range payload of the given object.
     *
     * @param bucketName target bucket name
     * @param key target object key
     * @param start start range byte index
     * @param end end range byte index
     * @return object range decrypted payload bytes
     */
    @Override
    public byte[] getObjectRange(String bucketName, String key, long start, long end) {
        logger.info("AltaStata: Getting object range for {}/{}: bytes {}-{}", bucketName, key, start, end);
        
        try {
            long rangeLength = end - start + 1;
            if (rangeLength > Integer.MAX_VALUE) {
                throw new RuntimeException("Range too large: " + rangeLength + " bytes");
            }
            String versionInfo = findExactLatestVersionInfo(key);
            if (versionInfo == null) {
                return null;
            }
            long createTime = getTimestampFromVersionInfo(versionInfo);
            byte[] rangeContent = altaStataFS.getBuffer(key, createTime,
                                                      start, defaultParallelChunks, (int) rangeLength);
            
            logger.info("AltaStata: Returning {} bytes for range {}-{}", rangeContent.length, start, end);
            return rangeContent;
        } catch (Exception e) {
            logger.error("AltaStata: Failed to get object range {}/{}: {}", bucketName, key, e.getMessage(), e);
            return null;
        }
    }
    
    /**
     * Determines whether an InvalidAccessKeyId error should be returned for the specified access key.
     *
     * @param accessKey query access key ID
     * @return true if access key is invalid and should be rejected
     */
    @Override
    public boolean shouldReturnInvalidAccessKeyIdError(String accessKey) {
        // Use allowlist approach - only accept known valid access keys
        return !isValidAccessKey(accessKey);
    }
    
    /**
     * Checks if the given access key is supported/valid.
     *
     * @param accessKey query access key ID
     * @return true if access key is valid
     */
    @Override
    public boolean isValidAccessKey(String accessKey) {
        return accessKey != null && !accessKey.isBlank();
    }
    
    @Override
    public boolean validateAwsSignature(String method, String uri, String queryString,
                                      Map<String, String> headers, String body) {
        logger.info("AltaStata: AWS signature validation for method: {}, URI: {}", method, uri);
        // Signature validation is handled at the controller level by AwsGeneralSigV4Validator
        // This service-level method is intentionally permissive for business logic separation
        return true;
    }
    
    /**
     * Validates Authorization header credentials against a specific bucket/key path.
     *
     * @param authHeader Authorization header string value
     * @param bucket target bucket name
     * @param key target key path
     * @return ValidationResult object representing validity details
     */
    @Override
    public ValidationResult validateCredentials(String authHeader, String bucket, String key) {
        logger.info("AltaStata: Validating credentials for bucket={}, key={}", bucket, key);
        
        // Extract access key from Authorization header
        String accessKey = null;
        if (authHeader != null && authHeader.contains("Credential=")) {
            // AWS4-HMAC-SHA256 format: extract from Credential parameter
            String credentialPart = authHeader.substring(authHeader.indexOf("Credential=") + 11);
            accessKey = credentialPart.substring(0, credentialPart.indexOf("/"));
        }
        
        // Check if access key is valid
        if (accessKey == null || !isValidAccessKey(accessKey)) {
            logger.info("AltaStata: Rejecting invalid access key: {}", truncateAccessKey(accessKey));
            return new ValidationResult(ValidationErrorType.InvalidAccessKeyId, 
                "The AWS Access Key Id you provided does not exist in our records.");
        }
        
        logger.info("AltaStata: Credentials validation passed");
        return new ValidationResult(null, null); // Valid
    }


    private static List<String> extraAttributesFor(Map<String, String> metadata) {
        return metadata.isEmpty() ? List.of("eTag") : List.of("eTag", "s3metadata");
    }

    /**
     * Stores the user metadata (when present) and the ETag of a just-written object. They are
     * separate attribute objects in the cloud, so the two writes run in parallel.
     */
    private void storeS3MetadataAndETag(String key, Map<String, String> metadata, String etag) {
        if (metadata.isEmpty()) {
            logger.debug("AltaStata: No metadata to store for key {} (metadata is empty)", key);
            storeCalculatedETag(key, etag);
            return;
        }
        CompletableFuture<Void> metadataWrite =
                CompletableFuture.runAsync(() -> storeS3Metadata(key, metadata), ATTRIBUTE_WRITE_POOL);
        storeCalculatedETag(key, etag);
        metadataWrite.join();
    }

    /**
     * Store S3 user metadata using AltaStata's attribute system
     */
    private void storeS3Metadata(String key, Map<String, String> metadata) {
        try {
            JSONObject jsonMetadata = new JSONObject(metadata);
            String jsonString = jsonMetadata.toString();

            // Store S3 metadata using AltaStata's new attribute system
            altaStataFS.setFileAttribute(key, null, "s3metadata", jsonString);
            
            logger.debug("AltaStata: Stored {} S3 metadata entries for {}", metadata.size(), key);

        } catch (Exception e) {
            logger.warn("AltaStata: Failed to store S3 metadata for {}: {}", key, e.getMessage(), e);
        }
    }

    /**
     * Retrieve S3 user metadata using AltaStata's attribute system
     */
    private Map<String, String> retrieveS3Metadata(String key) {
        try {
            String versionInfo = findExactLatestVersionInfo(key);
            if (versionInfo == null) {
                return new HashMap<>();
            }
            long createTime = getTimestampFromVersionInfo(versionInfo);
            return parseS3Metadata(key, altaStataFS.getFileAttribute(versionInfo, createTime, "s3metadata"));
        } catch (Exception e) {
            logger.warn("AltaStata: Failed to retrieve S3 metadata for {}: {}", key, e.getMessage());
            return new HashMap<>();
        }
    }

    private Map<String, String> parseS3Metadata(String key, String metadataJsonString) {
        Map<String, String> metadata = new HashMap<>();
        if (metadataJsonString == null) {
            return metadata;
        }
        try {
            JSONObject metadataJson = new JSONObject(metadataJsonString);
            for (String jsonKey : metadataJson.keySet()) {
                metadata.put(jsonKey, metadataJson.getString(jsonKey));
            }
            logger.debug("AltaStata: Retrieved {} S3 metadata entries for {}", metadata.size(), key);
        } catch (Exception e) {
            logger.warn("AltaStata: Failed to parse S3 metadata for {}: {}", key, e.getMessage());
        }
        return metadata;
    }

    /**
     * Store calculated ETag using AltaStata's attribute system
     */
    private void storeCalculatedETag(String key, String etag) {
        try {
            altaStataFS.setFileAttribute(key, null, "eTag", etag);
            logger.debug("AltaStata: Stored ETag {} for {}", etag, key);
        } catch (Exception e) {
            logger.warn("AltaStata: Failed to store ETag for {}: {}", key, e.getMessage());
        }
    }

    /**
     * Retrieve ETag using AltaStata's attribute system
     */
    private String retrieveETag(String key) {
        try {
            String versionInfo = findExactLatestVersionInfo(key);
            if (versionInfo == null) {
                return null;
            }
            long createTime = getTimestampFromVersionInfo(versionInfo);
            return altaStataFS.getFileAttribute(versionInfo, createTime, "eTag");
        } catch (Exception e) {
            logger.warn("AltaStata: Failed to retrieve ETag for {}: {}", key, e.getMessage());
            return null;
        }
    }

    /**
     * Get the latest version's create time for a cloud file using VersionAttributes format
     * 
     * @param cloudFilePath The file path on the cloud
     * @return The create time of the latest version, or null if file doesn't exist
     */
    private Long getFileLastModified(String cloudFilePath) {
        try {
            String latestVersionInfo = findExactLatestVersionInfo(cloudFilePath);
            return latestVersionInfo == null ? null : getTimestampFromVersionInfo(latestVersionInfo);
        } catch (Exception e) {
            logger.warn("AltaStata: Failed to get file last modified for {}: {}", cloudFilePath, e.getMessage());
            return null;
        }
    }

    // ==================== OBJECT TAGGING (VIRTUAL SHARE TAGS) ====================

    /**
      * Gets object tagging.
      * @param bucketName bucket name
      * @param key object key
      * @return tagging result
      */
    @Override
    public ObjectTaggingResult getObjectTagging(String bucketName, String key) {
        logger.info("AltaStata: Get object tagging: {}/{}", bucketName, key);

        if (key.endsWith("/")) {
            return ObjectTaggingResult.noSuchKey();
        }
        Optional<LatestVersionInfo> versionInfo = resolveExactLatestVersion(key);
        if (versionInfo.isEmpty()) {
            return ObjectTaggingResult.noSuchKey();
        }

        try {
            // Owner comes from the version mark (same as before); readers from the versioned attr path.
            LatestVersionInfo latest = versionInfo.get();
            String readersAttr = altaStataFS.getFileAttribute(
                    latest.versionInfo, Long.parseLong(latest.createTime), "readers");
            Map<String, String> tags = new LinkedHashMap<>();
            tags.put(ObjectTaggingXml.TAG_OWNER, latest.ownerTag);
            tags.put(ObjectTaggingXml.TAG_READERS, ObjectTaggingXml.readersToWireFormat(readersAttr));
            return ObjectTaggingResult.success(tags);
        } catch (Exception e) {
            logger.error("AltaStata: Failed to get object tagging {}/{}: {}", bucketName, key, e.getMessage(), e);
            return ObjectTaggingResult.internalError(e.getMessage());
        }
    }

    /**
     * Updates object tagging (virtual share configurations).
     *
     * @param bucketName target bucket name
     * @param key target object key
     * @param taggingXml S3 format tagging xml body
     * @return operation result metadata
     */
    @Override
    public ObjectTaggingResult putObjectTagging(String bucketName, String key, String taggingXml) {
        logger.info("AltaStata: Put object tagging: {}/{}", bucketName, key);

        ObjectTaggingXml.ParsedPutTagging parsed = ObjectTaggingXml.parsePutTagging(taggingXml);
        if (!parsed.isOk()) {
            return parsed.getError();
        }

        boolean isPrefix = key.endsWith("/");
        String timeStart = null;
        String timeEnd = null;

        if (isPrefix) {
            if (!hasFilesUnderPrefix(key)) {
                return ObjectTaggingResult.noSuchKey();
            }
        } else {
            Optional<LatestVersionInfo> versionInfo = resolveExactLatestVersion(key);
            if (versionInfo.isEmpty()) {
                return ObjectTaggingResult.noSuchKey();
            }
            timeStart = versionInfo.get().createTime;
            timeEnd = versionInfo.get().createTime;
        }

        try {
            List<CloudFileOperationStatus> results;
            if (ObjectTaggingXml.TAG_READERS_TO_ADD.equals(parsed.getActionKey())) {
                results = altaStataFS.share(key, true, timeStart, timeEnd, parsed.getPrincipals());
            } else {
                results = altaStataFS.revokeReaderAccess(key, true, timeStart, timeEnd, parsed.getPrincipals());
            }
            return mapTaggingOperationResults(results);
        } catch (SecurityException e) {
            logger.warn("AltaStata: Access denied for tagging {}/{}: {}", bucketName, key, e.getMessage());
            return ObjectTaggingResult.accessDenied();
        } catch (Exception e) {
            logger.error("AltaStata: Failed to put object tagging {}/{}: {}", bucketName, key, e.getMessage(), e);
            if (isAccessDeniedMessage(e.getMessage())) {
                return ObjectTaggingResult.accessDenied();
            }
            return ObjectTaggingResult.internalError(e.getMessage());
        }
    }

    /**
     * Maps low-level file operation statuses to a standard ObjectTaggingResult.
     *
     * @param results collection of low-level status objects
     * @return tagging operation result representation
     */
    private ObjectTaggingResult mapTaggingOperationResults(List<CloudFileOperationStatus> results) {
        if (results == null || results.isEmpty()) {
            return ObjectTaggingResult.success();
        }
        for (CloudFileOperationStatus status : results) {
            if (OperationState.ERROR.equals(status.getOperationState())) {
                String err = status.getError();
                if (isAccessDeniedMessage(err)) {
                    return ObjectTaggingResult.accessDenied();
                }
                return ObjectTaggingResult.internalError(err != null ? err : "Operation failed");
            }
        }
        return ObjectTaggingResult.success();
    }

    /**
     * Determines whether an error message indicates an access denied security failure.
     *
     * @param message target exception message
     * @return true if access denied; false otherwise
     */
    private boolean isAccessDeniedMessage(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase();
        return lower.contains("securityexception")
                || lower.contains("signed")
                || lower.contains("owner")
                || lower.contains("custodian")
                || lower.contains("access denied")
                || lower.contains("permission");
    }

    /**
     * Checks if there are any active cloud file versions existing under the given search path prefix.
     *
     * @param prefixKey target path prefix
     * @return true if matches found; false otherwise
     */
    private boolean hasFilesUnderPrefix(String prefixKey) {
        try {
            Iterator<String[]> filesIterator = altaStataFS.listCloudFilesVersions(prefixKey, true, null, null, 1);
            while (filesIterator.hasNext()) {
                String[] versions = filesIterator.next();
                if (versions.length > 0) {
                    return true;
                }
            }
        } catch (Exception e) {
            logger.warn("AltaStata: Failed to list prefix {}: {}", prefixKey, e.getMessage());
        }
        return false;
    }

    /**
     * Resolves the exact creator owner and creation timestamp for the latest active version of an object.
     *
     * @param key target object key
     * @return latest version details representation if found
     */
    private Optional<LatestVersionInfo> resolveExactLatestVersion(String key) {
        try {
            String latestVersionInfo = findExactLatestVersionInfo(key);
            if (latestVersionInfo == null) {
                return Optional.empty();
            }
            String versionPart = latestVersionInfo.substring(
                    latestVersionInfo.lastIndexOf(AltaStataFileSystem.FILE_MARK_SIGN)
                            + AltaStataFileSystem.FILE_MARK_SIGN.length());
            String[] versionParts = versionPart.split("_", 2);
            if (versionParts.length >= 2) {
                return Optional.of(new LatestVersionInfo(latestVersionInfo, versionParts[0], versionParts[1]));
            }
        } catch (Exception e) {
            logger.warn("AltaStata: Failed to resolve latest version for {}: {}", key, e.getMessage());
        }
        return Optional.empty();
    }

    private static final class LatestVersionInfo {
        private final String versionInfo;
        private final String ownerTag;
        private final String createTime;

        private LatestVersionInfo(String versionInfo, String ownerTag, String createTime) {
            this.versionInfo = versionInfo;
            this.ownerTag = ownerTag;
            this.createTime = createTime;
        }
    }
    
    // ==================== MULTIPART UPLOAD OPERATIONS ====================
    
    // Multipart upload manager
    private final MultipartUploadManager multipartManager;
    
    /**
     * Initiates an S3 multipart upload session.
     *
     * @param bucketName target bucket name
     * @param key target object key
     * @param metadata custom user metadata to attach
     * @return unique upload ID string
     */
    @Override
    public String initiateMultipartUpload(String bucketName, String key, Map<String, String> metadata) {
        return multipartManager.initiateMultipartUpload(bucketName, key, metadata);
    }
    

    

    
    @Override
    public String putMultipartPart(String bucketName, String key, String uploadId, 
                                  int partNumber, InputStream content, long contentLength, 
                                  Map<String, String> metadata) {
        return multipartManager.putMultipartPart(bucketName, key, uploadId, partNumber, content, contentLength);
    }
    

    
    @Override
    public String completeMultipartUpload(String bucketName, String key, String uploadId,
                                        List<CompletedPartInfo> parts) {
        String etag = multipartManager.completeMultipartUpload(bucketName, key, uploadId, parts);
        invalidateListSizeCacheForKey(key);
        return etag;
    }
    
    /**
     * Aborts an active S3 multipart upload session, cleaning up temporary parts.
     *
     * @param bucketName target bucket name
     * @param key target object key
     * @param uploadId target upload ID
     */
    @Override
    public void abortMultipartUpload(String bucketName, String key, String uploadId) {
        multipartManager.abortMultipartUpload(bucketName, key, uploadId);
        invalidateListSizeCacheForKey(key);
    }
    
    /**
     * Resolves info about a single uploaded multipart part.
     *
     * @param bucketName target bucket name
     * @param key target object key
     * @param uploadId target upload ID
     * @param partNumber target part sequence number
     * @return part info details
     */
    @Override
    public PartInfo getMultipartPart(String bucketName, String key, String uploadId, int partNumber) {
        return multipartManager.getMultipartPart(bucketName, key, uploadId, partNumber);
    }
    
    /**
     * Lists all uploaded parts for an active multipart session.
     *
     * @param bucketName target bucket name
     * @param key target object key
     * @param uploadId target upload ID
     * @return list of written parts
     */
    @Override
    public List<PartInfo> listMultipartParts(String bucketName, String key, String uploadId) {
        return multipartManager.listMultipartParts(bucketName, key, uploadId);
    }
    
    /**
     * Aborts all in-progress multipart uploads (used when the owning session is evicted).
     */
    @Override
    public void abortAllMultipartUploads() {
        multipartManager.abortAll();
    }

    /**
     * Checks if a multipart session upload ID exists.
     *
     * @param bucketName target bucket name
     * @param key target object key
     * @param uploadId target upload ID
     * @return true if multipart upload session exists
     */
    @Override
    public boolean multipartUploadExists(String bucketName, String key, String uploadId) {
        return multipartManager.multipartUploadExists(bucketName, key, uploadId);
    }

    /**
     * Lists active S3 multipart uploads matching prefix constraints.
     *
     * @param bucketName target S3 bucket name
     * @param prefix filter prefix key path
     * @return list of matching multipart upload summaries
     */
    @Override
    public List<MultipartUploadSummary> listMultipartUploads(String bucketName, String prefix) {
        // TODO: Basic implementation delegates to manager; not E2E controller-tested yet
        return multipartManager.listMultipartUploads(bucketName, prefix);
    }

}
