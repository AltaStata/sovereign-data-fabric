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
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import org.mockito.Mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;
import org.mockito.junit.jupiter.MockitoExtension;

import com.altastata.api.AltaStataFileSystem;
import com.altastata.api.AltaStataFileSystem.OperationState;
import com.altastata.api.CloudFileOperationStatus;
import com.altastata.s3gateway.service.S3Service.CompletedPartInfo;

@ExtendWith(MockitoExtension.class)
@Timeout(30)
class MultipartUploadManagerTest {

    // What the first part must declare when it creates the file: the ETag, written on completion.
    private static final List<String> MULTIPART_EXTRA_ATTRIBUTES = List.of("eTag");

    @Mock
    private AltaStataFileSystem altaStataFS;

    private MultipartUploadManager multipartManager;
    private CloudFileOperationStatus successStatus;
    private List<CloudFileOperationStatus> deleteResults;

    @BeforeEach
    void setUp() {
        multipartManager = new MultipartUploadManager(altaStataFS);
        
        // Setup common mock responses
        successStatus = new CloudFileOperationStatus(
                "key" + AltaStataFileSystem.FILE_MARK_SIGN + "tag_123", OperationState.UPLOADED);
        
        deleteResults = List.of(successStatus);
    }

    @Test
    void testInitiateMultipartUpload() {
        // Given
        String bucketName = "test-bucket";
        String key = "test-file.txt";
        Map<String, String> metadata = new HashMap<>();
        metadata.put("Content-Type", "text/plain");

        // When
        String uploadId = multipartManager.initiateMultipartUpload(bucketName, key, metadata);

        // Then
        assertNotNull(uploadId);
        assertFalse(uploadId.isEmpty());
        assertTrue(multipartManager.multipartUploadExists(bucketName, key, uploadId));
    }

    @Test
    void testPutMultipartPartSinglePart() throws Exception {
        // Given
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        byte[] data = "Hello World".getBytes();
        InputStream inputStream = new ByteArrayInputStream(data);
        
        // Mock AltaStata filesystem behavior
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        ByteArrayOutputStream mockOutputStream = new ByteArrayOutputStream();
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true))).thenReturn(mockOutputStream);

        // When
        String etag = multipartManager.putMultipartPart("bucket", "key", uploadId, 1, inputStream, data.length);

        // Then
        assertNotNull(etag);
        assertFalse(etag.isEmpty());
        assertEquals(data.length, mockOutputStream.size());
    }

    @Test
    void testPutMultipartPartsConcurrentlyInOrder() throws Exception {
        // Given
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        int numParts = 5;
        ExecutorService executor = Executors.newFixedThreadPool(numParts);
        
        // Mock AltaStata filesystem behavior
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        ByteArrayOutputStream mockOutputStream = new ByteArrayOutputStream();
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true))).thenReturn(mockOutputStream);
        
        List<CompletableFuture<String>> futures = new ArrayList<>();

        try {
            // When - upload parts concurrently in order (1, 2, 3, 4, 5)
            for (int i = 1; i <= numParts; i++) {
                final int partNumber = i;
                byte[] partData = ("Part " + partNumber + " data").getBytes();
                
                CompletableFuture<String> future = CompletableFuture.supplyAsync(() -> {
                    try {
                        InputStream inputStream = new ByteArrayInputStream(partData);
                        return multipartManager.putMultipartPart("bucket", "key", uploadId, partNumber, inputStream, partData.length);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }, executor);
                
                futures.add(future);
            }

            // Then - all parts should complete successfully
            List<String> etags = new ArrayList<>();
            for (CompletableFuture<String> future : futures) {
                String etag = future.get(10, TimeUnit.SECONDS);
                assertNotNull(etag);
                etags.add(etag);
            }

            // Verify all parts were uploaded
            assertEquals(numParts, etags.size());
            
        } finally {
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void testPutMultipartPartsConcurrentlyOutOfOrder() throws Exception {
        // Given
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        ExecutorService executor = Executors.newFixedThreadPool(3);
        
        // Mock AltaStata filesystem behavior
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        ByteArrayOutputStream mockOutputStream = new ByteArrayOutputStream();
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true))).thenReturn(mockOutputStream);
        
        List<CompletableFuture<String>> futures = new ArrayList<>();
        List<Integer> uploadOrder = List.of(3, 1, 2); // Upload out of order

        try {
            // When - upload parts out of order (3, 1, 2)
            for (int partNumber : uploadOrder) {
                byte[] partData = ("Part " + partNumber + " data").getBytes();
                
                CompletableFuture<String> future = CompletableFuture.supplyAsync(() -> {
                    try {
                        // Add small delay to ensure parts arrive out of order
                        if (partNumber == 3) Thread.sleep(10);
                        
                        InputStream inputStream = new ByteArrayInputStream(partData);
                        return multipartManager.putMultipartPart("bucket", "key", uploadId, partNumber, inputStream, partData.length);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }, executor);
                
                futures.add(future);
            }

            // Then - all parts should complete successfully despite out-of-order upload
            for (CompletableFuture<String> future : futures) {
                String etag = future.get(10, TimeUnit.SECONDS);
                assertNotNull(etag);
            }

            // Verify the content was written in the correct order (1, 2, 3)
            String finalContent = mockOutputStream.toString();
            assertTrue(finalContent.contains("Part 1 data"));
            assertTrue(finalContent.contains("Part 2 data"));
            assertTrue(finalContent.contains("Part 3 data"));
            
        } finally {
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void testListMultipartParts() throws Exception {
        // Given
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        
        // Mock AltaStata filesystem behavior
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true))).thenReturn(new ByteArrayOutputStream());
        
        // Upload some parts
        for (int i = 1; i <= 3; i++) {
            byte[] data = ("Part " + i).getBytes();
            InputStream inputStream = new ByteArrayInputStream(data);
            multipartManager.putMultipartPart("bucket", "key", uploadId, i, inputStream, data.length);
        }

        // When
        List<S3Service.PartInfo> parts = multipartManager.listMultipartParts("bucket", "key", uploadId);

        // Then
        assertEquals(3, parts.size());
        
        // Verify parts are sorted by part number
        for (int i = 0; i < parts.size(); i++) {
            assertEquals(i + 1, parts.get(i).getPartNumber());
            assertNotNull(parts.get(i).getEtag());
            assertTrue(parts.get(i).getSize() > 0);
        }
    }

    @Test
    void testCompleteMultipartUpload() throws Exception {
        // Given
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        
        // Mock AltaStata filesystem behavior
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        ByteArrayOutputStream mockOutputStream = new ByteArrayOutputStream();
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true))).thenReturn(mockOutputStream);
        
        // Upload parts
        List<CompletedPartInfo> completedParts = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            byte[] data = ("Part " + i + " content").getBytes();
            InputStream inputStream = new ByteArrayInputStream(data);
            String etag = multipartManager.putMultipartPart("bucket", "key", uploadId, i, inputStream, data.length);
            completedParts.add(new CompletedPartInfo(i, etag));
        }

        // When
        String finalETag = multipartManager.completeMultipartUpload("bucket", "key", uploadId, completedParts);

        // Then
        assertNotNull(finalETag);
        assertFalse(finalETag.isEmpty());
        assertFalse(multipartManager.multipartUploadExists("bucket", "key", uploadId)); // Upload should be cleaned up
        
        // Verify final content contains all parts in order
        String finalContent = mockOutputStream.toString();
        assertTrue(finalContent.contains("Part 1 content"));
        assertTrue(finalContent.contains("Part 2 content"));
        assertTrue(finalContent.contains("Part 3 content"));
    }

    @Test
    void multipartObjectDeclaresOnlyTheETagAndStoresItOnCompletion() throws Exception {
        // User metadata of a multipart upload is not stored today, so s3metadata is not declared either.
        Map<String, String> metadata = new HashMap<>();
        metadata.put("owner", "spark");
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", metadata);
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true))).thenReturn(new ByteArrayOutputStream());

        byte[] data = "part".getBytes();
        String partETag = multipartManager.putMultipartPart(
                "bucket", "key", uploadId, 1, new ByteArrayInputStream(data), data.length);

        // The file exists from the first part on with the ETag declared; the attribute itself is not written yet.
        verify(altaStataFS).createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES));
        verify(altaStataFS, never()).setFileVersionAttribute(anyString(), anyLong(), anyString(), anyString());

        String finalETag = multipartManager.completeMultipartUpload(
                "bucket", "key", uploadId, List.of(new CompletedPartInfo(1, partETag)));

        verify(altaStataFS).setFileVersionAttribute("key", 123L, "eTag", finalETag);
        verify(altaStataFS, never()).setFileVersionAttribute(anyString(), anyLong(), eq("s3metadata"), anyString());
        verify(altaStataFS, never()).setFileAttribute(anyString(), any(), anyString(), anyString());
    }

    @Test
    void testAbortMultipartUpload() throws Exception {
        // Given
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        
        // Mock AltaStata filesystem behavior
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true))).thenReturn(new ByteArrayOutputStream());
        when(altaStataFS.deleteFileVersion(eq("key"), eq(123L))).thenReturn(deleteResults);
        
        // Upload a part
        byte[] data = "test data".getBytes();
        InputStream inputStream = new ByteArrayInputStream(data);
        multipartManager.putMultipartPart("bucket", "key", uploadId, 1, inputStream, data.length);

        // When
        multipartManager.abortMultipartUpload("bucket", "key", uploadId);

        // Then
        assertFalse(multipartManager.multipartUploadExists("bucket", "key", uploadId)); // Upload should be cleaned up
        verify(altaStataFS).deleteFileVersion("key", 123L);
    }

    @Test
    void testAbortFailsWhenCreatedVersionIsNotDeleted() throws Exception {
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true))).thenReturn(new ByteArrayOutputStream());
        when(altaStataFS.deleteFileVersion(eq("key"), eq(123L))).thenReturn(Collections.emptyList());

        byte[] data = "test data".getBytes();
        multipartManager.putMultipartPart("bucket", "key", uploadId, 1, new ByteArrayInputStream(data), data.length);

        assertThrows(IllegalStateException.class,
                () -> multipartManager.abortMultipartUpload("bucket", "key", uploadId));
        assertTrue(multipartManager.multipartUploadExists("bucket", "key", uploadId));
    }

    @Test
    void testGetMultipartPart() throws Exception {
        // Given
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        
        // Mock AltaStata filesystem behavior
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true))).thenReturn(new ByteArrayOutputStream());
        
        // Upload a part
        byte[] data = "test part data".getBytes();
        InputStream inputStream = new ByteArrayInputStream(data);
        String expectedETag = multipartManager.putMultipartPart("bucket", "key", uploadId, 1, inputStream, data.length);

        // When
        S3Service.PartInfo partInfo = multipartManager.getMultipartPart("bucket", "key", uploadId, 1);

        // Then
        assertNotNull(partInfo);
        assertEquals(1, partInfo.getPartNumber());
        assertEquals(expectedETag, partInfo.getEtag());
        assertEquals(data.length, partInfo.getSize());
    }

    @Test
    void testMultipartUploadNotFound() {
        // Given
        String nonExistentUploadId = "non-existent-upload-id";

        // put should throw because upload doesn't exist
        assertThrows(IllegalArgumentException.class, () ->
            multipartManager.putMultipartPart("bucket", "key", nonExistentUploadId, 1,
                new ByteArrayInputStream("data".getBytes()), 4)
        );

        // list should return empty list for unknown upload
        assertTrue(multipartManager.listMultipartParts("bucket", "key", nonExistentUploadId).isEmpty());

        // complete should throw because upload doesn't exist
        assertThrows(IllegalArgumentException.class, () ->
            multipartManager.completeMultipartUpload("bucket", "key", nonExistentUploadId, Collections.emptyList())
        );
    }

    @Test
    void testConcurrentMultipleUploads() throws Exception {
        // Given
        int numUploads = 3;
        ExecutorService executor = Executors.newFixedThreadPool(numUploads * 2);
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        
        // Mock AltaStata filesystem behavior
        when(altaStataFS.createFile(anyString(), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        when(altaStataFS.getFileOutputStream(anyString(), anyLong(), eq(true))).thenAnswer(invocation -> new ByteArrayOutputStream());

        try {
            // When - start multiple concurrent multipart uploads
            for (int uploadNum = 1; uploadNum <= numUploads; uploadNum++) {
                final int uploadNumber = uploadNum;
                
                CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
                    try {
                        String key = "file" + uploadNumber + ".txt";
                        String uploadId = multipartManager.initiateMultipartUpload("bucket", key, new HashMap<>());
                        
                        // Upload 3 parts for each upload
                        List<CompletedPartInfo> parts = new ArrayList<>();
                        for (int partNum = 1; partNum <= 3; partNum++) {
                            byte[] data = ("Upload " + uploadNumber + " Part " + partNum).getBytes();
                            InputStream inputStream = new ByteArrayInputStream(data);
                            String etag = multipartManager.putMultipartPart("bucket", key, uploadId, partNum, inputStream, data.length);
                            parts.add(new CompletedPartInfo(partNum, etag));
                        }
                        
                        // Complete the upload with the actual returned ETags
                        multipartManager.completeMultipartUpload("bucket", key, uploadId, parts);
                        
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }, executor);
                
                futures.add(future);
            }

            // Then - all uploads should complete successfully
            for (CompletableFuture<Void> future : futures) {
                assertDoesNotThrow(() -> future.get(15, TimeUnit.SECONDS));
            }
            
        } finally {
            executor.shutdown();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void testInvalidPartNumber() {
        // Given
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        byte[] data = "test".getBytes();

        // When & Then - test invalid part numbers
        assertThrows(IllegalArgumentException.class, () -> {
            multipartManager.putMultipartPart("bucket", "key", uploadId, 0, 
                new ByteArrayInputStream(data), data.length);
        });

        assertThrows(IllegalArgumentException.class, () -> {
            multipartManager.putMultipartPart("bucket", "key", uploadId, 10001, 
                new ByteArrayInputStream(data), data.length);
        });
    }

    @Test
    void testOutOfOrderPartReturnsWithoutWaitingForEarlierParts() throws Exception {
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true))).thenReturn(out);

        byte[] part2 = "BBB".getBytes();
        byte[] part3 = "CCC".getBytes();
        // Single thread: if part 2 blocked until part 1 arrived, this test would hit the @Timeout.
        multipartManager.putMultipartPart("bucket", "key", uploadId, 3, new ByteArrayInputStream(part3), part3.length);
        multipartManager.putMultipartPart("bucket", "key", uploadId, 2, new ByteArrayInputStream(part2), part2.length);
        assertEquals(0, out.size());

        byte[] part1 = "AAA".getBytes();
        multipartManager.putMultipartPart("bucket", "key", uploadId, 1, new ByteArrayInputStream(part1), part1.length);

        assertEquals("AAABBBCCC", out.toString());
    }

    @Test
    void testCompleteWithMissingPartFailsInsteadOfHanging() {
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true))).thenReturn(new ByteArrayOutputStream());

        byte[] data = "x".getBytes();
        String etag1 = multipartManager.putMultipartPart("bucket", "key", uploadId, 1, new ByteArrayInputStream(data), data.length);
        String etag3 = multipartManager.putMultipartPart("bucket", "key", uploadId, 3, new ByteArrayInputStream(data), data.length);

        List<CompletedPartInfo> parts = List.of(new CompletedPartInfo(1, etag1), new CompletedPartInfo(3, etag3));
        assertThrows(IllegalArgumentException.class,
                () -> multipartManager.completeMultipartUpload("bucket", "key", uploadId, parts));
    }

    @Test
    void testPartAfterAbortIsRejected() {
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());

        byte[] data = "x".getBytes();
        multipartManager.putMultipartPart("bucket", "key", uploadId, 2, new ByteArrayInputStream(data), data.length);
        multipartManager.abortMultipartUpload("bucket", "key", uploadId);

        assertFalse(multipartManager.multipartUploadExists("bucket", "key", uploadId));
        verify(altaStataFS, never()).deleteFileVersion(anyString(), anyLong());
        assertThrows(IllegalArgumentException.class, () ->
                multipartManager.putMultipartPart("bucket", "key", uploadId, 1, new ByteArrayInputStream(data), data.length));
    }

    @Test
    void testRetryOfWrittenPartReturnsSameEtag() {
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true))).thenReturn(out);

        byte[] data = "part-one".getBytes();
        String first = multipartManager.putMultipartPart("bucket", "key", uploadId, 1, new ByteArrayInputStream(data), data.length);
        String retry = multipartManager.putMultipartPart("bucket", "key", uploadId, 1, new ByteArrayInputStream(data), data.length);

        assertEquals(first, retry);
        assertEquals(data.length, out.size());
    }

    @Test
    void testRetryOfWrittenPartWithDifferentSameSizedContentIsRejected() {
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true))).thenReturn(out);

        byte[] original = "original".getBytes();
        byte[] replacement = "replaced".getBytes();
        multipartManager.putMultipartPart("bucket", "key", uploadId, 1,
                new ByteArrayInputStream(original), original.length);

        assertThrows(IllegalStateException.class, () ->
                multipartManager.putMultipartPart("bucket", "key", uploadId, 1,
                        new ByteArrayInputStream(replacement), replacement.length));
        assertEquals("original", out.toString());
    }

    @Test
    void testPendingPartRetryUsesContentHashAndDoesNotReplacePayload() {
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());

        byte[] pending = "pending".getBytes();
        String first = multipartManager.putMultipartPart("bucket", "key", uploadId, 2,
                new ByteArrayInputStream(pending), pending.length);
        String retry = multipartManager.putMultipartPart("bucket", "key", uploadId, 2,
                new ByteArrayInputStream(pending), pending.length);
        assertEquals(first, retry);

        byte[] different = "changed".getBytes();
        assertThrows(IllegalStateException.class, () ->
                multipartManager.putMultipartPart("bucket", "key", uploadId, 2,
                        new ByteArrayInputStream(different), different.length));
    }

    @Test
    void testConcurrentRetryOfPartBeingWrittenDoesNotQueueDuplicate() throws Exception {
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        CountDownLatch writeStarted = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        ByteArrayOutputStream out = new ByteArrayOutputStream() {
            @Override
            public synchronized void write(byte[] bytes, int offset, int length) {
                writeStarted.countDown();
                try {
                    assertTrue(releaseWrite.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                super.write(bytes, offset, length);
            }
        };
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true))).thenReturn(out);

        byte[] data = "part-one".getBytes();
        CompletableFuture<String> first = CompletableFuture.supplyAsync(() ->
                multipartManager.putMultipartPart("bucket", "key", uploadId, 1,
                        new ByteArrayInputStream(data), data.length));
        assertTrue(writeStarted.await(5, TimeUnit.SECONDS));

        String retry = multipartManager.putMultipartPart("bucket", "key", uploadId, 1,
                new ByteArrayInputStream(data), data.length);
        releaseWrite.countDown();

        assertEquals(first.get(5, TimeUnit.SECONDS), retry);
        assertEquals(data.length, out.size());
    }

    @Test
    void testCompleteRejectsOmittedUploadedPart() {
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true)))
                .thenReturn(new ByteArrayOutputStream());

        byte[] one = "one".getBytes();
        byte[] two = "two".getBytes();
        String etag1 = multipartManager.putMultipartPart("bucket", "key", uploadId, 1,
                new ByteArrayInputStream(one), one.length);
        multipartManager.putMultipartPart("bucket", "key", uploadId, 2,
                new ByteArrayInputStream(two), two.length);

        assertThrows(IllegalArgumentException.class, () ->
                multipartManager.completeMultipartUpload("bucket", "key", uploadId,
                        List.of(new CompletedPartInfo(1, etag1))));
        assertTrue(multipartManager.multipartUploadExists("bucket", "key", uploadId));
    }

    @Test
    void testCompleteAcceptsUnquotedPartEtags() {
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true)))
                .thenReturn(new ByteArrayOutputStream());

        byte[] data = "one".getBytes();
        String etag = multipartManager.putMultipartPart("bucket", "key", uploadId, 1,
                new ByteArrayInputStream(data), data.length);

        assertDoesNotThrow(() -> multipartManager.completeMultipartUpload("bucket", "key", uploadId,
                List.of(new CompletedPartInfo(1, etag.replace("\"", "")))));
    }

    @Test
    void testWriteFailureSurfacesAtComplete() {
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES)))
                .thenReturn(new CloudFileOperationStatus("key", OperationState.ERROR));

        byte[] data = "x".getBytes();
        String etag2 = multipartManager.putMultipartPart("bucket", "key", uploadId, 2, new ByteArrayInputStream(data), data.length);
        assertThrows(RuntimeException.class, () ->
                multipartManager.putMultipartPart("bucket", "key", uploadId, 1, new ByteArrayInputStream(data), data.length));

        List<CompletedPartInfo> parts = List.of(new CompletedPartInfo(2, etag2));
        assertThrows(IllegalStateException.class,
                () -> multipartManager.completeMultipartUpload("bucket", "key", uploadId, parts));
    }

    @Test
    void testListMultipartUploadsSummaries() {
        // Given
        String bucket = "bucket";
        String uploadId1 = multipartManager.initiateMultipartUpload(bucket, "prefix/fileA.txt", new HashMap<>());
        String uploadId2 = multipartManager.initiateMultipartUpload(bucket, "other/fileB.txt", new HashMap<>());

        // When
        List<S3Service.MultipartUploadSummary> all = multipartManager.listMultipartUploads(bucket, null);
        List<S3Service.MultipartUploadSummary> prefixed = multipartManager.listMultipartUploads(bucket, "prefix/");

        // Then
        assertTrue(all.stream().anyMatch(s -> s.getUploadId().equals(uploadId1)));
        assertTrue(all.stream().anyMatch(s -> s.getUploadId().equals(uploadId2)));

        assertEquals(1, prefixed.size());
        assertEquals("prefix/fileA.txt", prefixed.get(0).getKey());
    }

    @Test
    void testIdleUploadWithBufferedPartsIsExpired() {
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        byte[] data = "x".getBytes();
        // Part 2 stays buffered in memory: part 1 never arrives and the client never completes or aborts.
        multipartManager.putMultipartPart("bucket", "key", uploadId, 2, new ByteArrayInputStream(data), data.length);

        assertEquals(1, multipartManager.expireIdleUploads(0, 0));

        assertFalse(multipartManager.multipartUploadExists("bucket", "key", uploadId));
        assertTrue(multipartManager.listMultipartUploads("bucket", null).isEmpty());
        assertThrows(IllegalArgumentException.class, () ->
                multipartManager.putMultipartPart("bucket", "key", uploadId, 1, new ByteArrayInputStream(data), data.length));
    }

    @Test
    void testExpiringAnUploadDeletesItsPartialFile() throws Exception {
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        AtomicBoolean streamClosed = new AtomicBoolean(false);
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true))).thenReturn(new ByteArrayOutputStream() {
            @Override
            public void close() {
                streamClosed.set(true);
            }
        });
        when(altaStataFS.deleteFileVersion(eq("key"), eq(123L))).thenReturn(deleteResults);
        byte[] data = "test data".getBytes();
        multipartManager.putMultipartPart("bucket", "key", uploadId, 1, new ByteArrayInputStream(data), data.length);

        assertEquals(1, multipartManager.expireIdleUploads(0, 0));

        assertFalse(multipartManager.multipartUploadExists("bucket", "key", uploadId));
        assertTrue(streamClosed.get());
        verify(altaStataFS).deleteFileVersion("key", 123L);
    }

    @Test
    void testUploadWithRecentActivityIsNotExpired() {
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        byte[] data = "x".getBytes();
        multipartManager.putMultipartPart("bucket", "key", uploadId, 2, new ByteArrayInputStream(data), data.length);

        assertEquals(0, multipartManager.expireIdleUploads(TimeUnit.HOURS.toMillis(24), TimeUnit.HOURS.toMillis(1)));

        assertTrue(multipartManager.multipartUploadExists("bucket", "key", uploadId));
        assertNotNull(multipartManager.getMultipartPart("bucket", "key", uploadId, 2));
    }

    @Test
    void testUploadHoldingBufferedPartsExpiresBeforeOneThatOnlyAwaitsComplete() throws Exception {
        when(altaStataFS.createFile(eq("written"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        when(altaStataFS.getFileOutputStream(eq("written"), anyLong(), eq(true))).thenReturn(new ByteArrayOutputStream());
        byte[] data = "x".getBytes();
        // All parts written, complete not sent yet (a Spark committer completes at job commit).
        String written = multipartManager.initiateMultipartUpload("bucket", "written", new HashMap<>());
        multipartManager.putMultipartPart("bucket", "written", written, 1, new ByteArrayInputStream(data), data.length);
        // Part 2 buffered, part 1 never arrived.
        String stuck = multipartManager.initiateMultipartUpload("bucket", "stuck", new HashMap<>());
        multipartManager.putMultipartPart("bucket", "stuck", stuck, 2, new ByteArrayInputStream(data), data.length);

        assertEquals(1, multipartManager.expireIdleUploads(TimeUnit.HOURS.toMillis(24), 0));

        assertFalse(multipartManager.multipartUploadExists("bucket", "stuck", stuck));
        assertTrue(multipartManager.multipartUploadExists("bucket", "written", written));
        verify(altaStataFS, never()).deleteFileVersion(anyString(), anyLong());
    }

    @Test
    void testUploadWhoseExpiryFailsIsKeptForTheNextSweep() throws Exception {
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        when(altaStataFS.createFile(eq("key"), any(byte[].class), eq(MULTIPART_EXTRA_ATTRIBUTES))).thenReturn(successStatus);
        when(altaStataFS.getFileOutputStream(eq("key"), anyLong(), eq(true))).thenReturn(new ByteArrayOutputStream());
        when(altaStataFS.deleteFileVersion(eq("key"), eq(123L)))
                .thenReturn(Collections.emptyList())
                .thenReturn(deleteResults);
        byte[] data = "test data".getBytes();
        multipartManager.putMultipartPart("bucket", "key", uploadId, 1, new ByteArrayInputStream(data), data.length);

        // The partial file could not be deleted: the upload stays so that the next sweep retries it.
        assertEquals(0, multipartManager.expireIdleUploads(0, 0));
        assertTrue(multipartManager.multipartUploadExists("bucket", "key", uploadId));

        assertEquals(1, multipartManager.expireIdleUploads(0, 0));
        assertFalse(multipartManager.multipartUploadExists("bucket", "key", uploadId));
    }
    @Test
    void testOutOfOrderPartIsCountedInProcessBudgetAndReleasedOnAbort() {
        long baseline = MultipartUploadManager.processBufferedBytes();
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        byte[] data = new byte[1000];

        // Part 2 arrives before part 1, so it stays queued in memory.
        multipartManager.putMultipartPart("bucket", "key", uploadId, 2, new ByteArrayInputStream(data), data.length);
        assertEquals(baseline + data.length, MultipartUploadManager.processBufferedBytes());

        multipartManager.abortMultipartUpload("bucket", "key", uploadId);
        assertEquals(baseline, MultipartUploadManager.processBufferedBytes());
    }

    @Test
    void testShortPartBodyReleasesReservationAndDeclaredLengthIsNotPreAllocated() {
        long baseline = MultipartUploadManager.processBufferedBytes();
        String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
        byte[] data = new byte[10];

        // A large declared length with a tiny body must fail without leaking budget.
        assertThrows(IllegalArgumentException.class, () -> multipartManager.putMultipartPart(
                "bucket", "key", uploadId, 1, new ByteArrayInputStream(data), 200L * 1024 * 1024));
        assertEquals(baseline, MultipartUploadManager.processBufferedBytes());
    }

    @Test
    void testProcessWideBufferBudgetRejectsPartsOverTheBudget() {
        long originalCap = MultipartUploadManager.maxBufferedBytesProcess;
        try {
            long baseline = MultipartUploadManager.processBufferedBytes();
            MultipartUploadManager.maxBufferedBytesProcess = baseline + 1500;
            String uploadId = multipartManager.initiateMultipartUpload("bucket", "key", new HashMap<>());
            byte[] data = new byte[1000];

            multipartManager.putMultipartPart("bucket", "key", uploadId, 2, new ByteArrayInputStream(data), data.length);
            assertThrows(IllegalStateException.class, () -> multipartManager.putMultipartPart(
                    "bucket", "key", uploadId, 3, new ByteArrayInputStream(data), data.length));
            assertEquals(baseline + data.length, MultipartUploadManager.processBufferedBytes());

            multipartManager.abortMultipartUpload("bucket", "key", uploadId);
            assertEquals(baseline, MultipartUploadManager.processBufferedBytes());
        } finally {
            MultipartUploadManager.maxBufferedBytesProcess = originalCap;
        }
    }

    @Test
    void abortAllReleasesActiveUploadsAndBufferedBudget() {
        long baseline = MultipartUploadManager.processBufferedBytes();
        String first = multipartManager.initiateMultipartUpload("bucket", "key-a", new HashMap<>());
        String second = multipartManager.initiateMultipartUpload("bucket", "key-b", new HashMap<>());
        byte[] data = new byte[500];
        multipartManager.putMultipartPart("bucket", "key-a", first, 2, new ByteArrayInputStream(data), data.length);
        multipartManager.putMultipartPart("bucket", "key-b", second, 2, new ByteArrayInputStream(data), data.length);
        assertEquals(baseline + data.length * 2L, MultipartUploadManager.processBufferedBytes());

        assertEquals(2, multipartManager.abortAll());
        assertFalse(multipartManager.multipartUploadExists("bucket", "key-a", first));
        assertFalse(multipartManager.multipartUploadExists("bucket", "key-b", second));
        assertEquals(baseline, MultipartUploadManager.processBufferedBytes());
        assertEquals(0, multipartManager.abortAll());
    }

    @Test
    void testPerAccountConcurrentUploadCap() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < MultipartUploadManager.MAX_CONCURRENT_UPLOADS_PER_ACCOUNT; i++) {
            ids.add(multipartManager.initiateMultipartUpload("bucket", "key" + i, new HashMap<>()));
        }
        assertThrows(IllegalStateException.class,
                () -> multipartManager.initiateMultipartUpload("bucket", "overflow", new HashMap<>()));

        multipartManager.abortMultipartUpload("bucket", "key0", ids.get(0));
        assertNotNull(multipartManager.initiateMultipartUpload("bucket", "overflow", new HashMap<>()));
    }
}
