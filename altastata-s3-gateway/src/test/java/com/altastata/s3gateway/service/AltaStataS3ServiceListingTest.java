/*
 * Copyright (c) 2026 AltaStata Inc. All rights reserved.
 *
 * This software is dual-licensed. It is licensed under the Business Source License 1.1 
 * (BSL) for open use and evaluation, with an eventual transition to the Apache 2.0 
 * license on the Change Date.
 * 
 * PATENT NOTICE: Protected by US Patent No. 10,693,660.
 */

package com.altastata.s3gateway.service;

import com.altastata.api.AltaStataFileSystem;
import com.altastata.s3gateway.util.ListContinuationCodec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Paginated listing with encrypt-names=false: MaxKeys maps to catalog maxFiles early-stop.
 */
class AltaStataS3ServiceListingTest {

    private static final String BUCKET = "altastata-bucket";
    private static final long CREATE_TIME = 1_700_000_000_000L;
    private static final int PAGE_SIZE = 1000; // AltaStataS3Service.FIXED_PAGE_SIZE

    private AltaStataFileSystem fs;
    private AltaStataS3Service service;
    private final List<String> storedKeys = new ArrayList<>();

    @BeforeEach
    void setUp() {
        fs = mock(AltaStataFileSystem.class);
        service = new AltaStataS3Service(fs);
        // encrypt-names=false: catalog returns keys in plaintext path order.
        when(fs.listCloudFilesVersions(eq("data/"), eq(true), any(), any(), any())).thenAnswer(call -> {
            Integer maxFiles = call.getArgument(4);
            List<String[]> listing = new ArrayList<>();
            for (String key : storedKeys) {
                listing.add(new String[] {version(key)});
                if (maxFiles != null && maxFiles > 0 && listing.size() >= maxFiles) {
                    break;
                }
            }
            return listing.iterator();
        });
    }

    private static String version(String key) {
        return key + AltaStataFileSystem.FILE_MARK_SIGN + "tag_" + CREATE_TIME;
    }

    private void store(int count) {
        for (int i = 0; i < count; i++) {
            storedKeys.add(String.format("data/part-%05d.parquet", i));
        }
    }

    private static List<String> keys(S3Service.PaginatedListResult page) {
        return page.getObjects().stream().map(S3Service.S3ObjectSummary::getKey).collect(Collectors.toList());
    }

    @Test
    void allPagesReturnEveryKeyInOrder() {
        store(2 * PAGE_SIZE + 500);

        List<String> listed = new ArrayList<>();
        String token = null;
        int pages = 0;
        do {
            S3Service.PaginatedListResult page = service.listObjectsPaginated(BUCKET, "data/", null, PAGE_SIZE, token);
            listed.addAll(keys(page));
            token = page.isTruncated() ? page.getNextContinuationToken() : null;
            pages++;
        } while (token != null);

        assertEquals(3, pages);
        assertEquals(storedKeys, listed, "every key exactly once, in key order");
        // Each page asks the catalog with maxFiles=PAGE_SIZE+1 (first page) or unlimited skip+take.
        verify(fs, times(3)).listCloudFilesVersions(eq("data/"), eq(true), any(), any(), any());
    }

    @Test
    void aNewListingSeesObjectsAddedAfterAnEarlierListing() {
        store(PAGE_SIZE + 1);
        S3Service.PaginatedListResult first = service.listObjectsPaginated(BUCKET, "data/", null, PAGE_SIZE, null);
        assertTrue(first.isTruncated());

        storedKeys.add("data/zzz-new.parquet");

        S3Service.PaginatedListResult fresh = service.listObjectsPaginated(BUCKET, "data/", null, PAGE_SIZE, null);
        S3Service.PaginatedListResult rest = service.listObjectsPaginated(
                BUCKET, "data/", null, PAGE_SIZE, fresh.getNextContinuationToken());

        assertEquals(List.of(String.format("data/part-%05d.parquet", PAGE_SIZE), "data/zzz-new.parquet"), keys(rest));
        assertFalse(rest.isTruncated());
    }

    @Test
    void tokenOfADeletedKeyContinuesAfterItsCatalogPosition() {
        store(5);

        // Token is absent from the listing. Continuation uses catalog order (key+FILE_MARK),
        // where "...parquet★" sorts after "...parquet.deleted★", so part-00002 is still returned.
        S3Service.PaginatedListResult page = service.listObjectsPaginated(
                BUCKET, "data/", null, PAGE_SIZE, "data/part-00002.parquet.deleted");

        assertEquals(
                List.of("data/part-00002.parquet", "data/part-00003.parquet", "data/part-00004.parquet"),
                keys(page));
    }

    @Test
    void sizesAreReadThroughTheSharedPool() {
        store(3);
        when(fs.getFileAttribute(any(), anyLong(), eq("size"))).thenReturn("42");
        when(fs.getFileAttributes(any(), anyLong(), any())).thenReturn(Map.of("size", "42", "eTag", "etag42"));

        for (int listing = 0; listing < 2; listing++) {
            S3Service.PaginatedListResult page = service.listObjectsPaginated(BUCKET, "data/", null, PAGE_SIZE, null);
            assertEquals(storedKeys, keys(page));
            assertTrue(page.getObjects().stream().allMatch(summary -> summary.getSize() == 42L));
        }
        // ListingTest has no Account size-cache config; both listings miss and use getFileAttributes.
        verify(fs, times(6)).getFileAttributes(any(), eq(CREATE_TIME), any());
    }

    @Test
    void explicitMaxKeysZeroReturnsEmptyPageWithoutCatalogAccess() {
        store(10);
        when(fs.getFileAttribute(any(), anyLong(), eq("size"))).thenReturn("42");
        when(fs.getFileAttributes(any(), anyLong(), any())).thenReturn(Map.of("size", "42", "eTag", "etag42"));

        S3Service.PaginatedListResult page = service.listObjectsPaginated(BUCKET, "data/", null, 0, null);

        assertTrue(page.getObjects().isEmpty());
        assertTrue(page.getCommonPrefixes().isEmpty());
        assertFalse(page.isTruncated());
        assertNull(page.getNextContinuationToken());
        assertEquals(0, page.getMaxKeys());
        verify(fs, times(0)).listCloudFilesVersions(any(), any(Boolean.class), any(), any(), any());
    }

    @Test
    void catalogFailurePropagatesInsteadOfEmptySuccessPage() {
        when(fs.listCloudFilesVersions(eq("data/"), eq(true), any(), any(), any()))
                .thenThrow(new RuntimeException("catalog unavailable"));

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> service.listObjectsPaginated(BUCKET, "data/", null, 10, null));
        assertTrue(thrown.getMessage().contains("Failed to list objects"));
        assertNotNull(thrown.getCause());
    }

    @Test
    void smallMaxKeysStopsCatalogEarlyAndFetchesOnlyThoseSizes() {
        store(50);
        when(fs.getFileAttribute(any(), anyLong(), eq("size"))).thenReturn("42");
        when(fs.getFileAttributes(any(), anyLong(), any())).thenReturn(Map.of("size", "42", "eTag", "etag42"));

        S3Service.PaginatedListResult page = service.listObjectsPaginated(BUCKET, "data/", null, 2, null);

        assertEquals(2, page.getObjects().size());
        assertEquals(2, page.getMaxKeys());
        assertTrue(page.isTruncated());
        assertEquals(ListContinuationCodec.encode("data/part-00001.parquet"), page.getNextContinuationToken());
        assertEquals(List.of("data/part-00000.parquet", "data/part-00001.parquet"), keys(page));
        assertTrue(page.getObjects().stream().allMatch(summary -> summary.getSize() == 42L));
        verify(fs, times(2)).getFileAttributes(any(), eq(CREATE_TIME), any());

        ArgumentCaptor<Integer> maxFiles = ArgumentCaptor.forClass(Integer.class);
        verify(fs, times(1)).listCloudFilesVersions(eq("data/"), eq(true), any(), any(), maxFiles.capture());
        assertEquals(3, maxFiles.getValue().intValue(), "MaxKeys=2 fetches 3 catalog files to detect truncation");

        S3Service.PaginatedListResult next = service.listObjectsPaginated(
                BUCKET, "data/", null, 2, page.getNextContinuationToken());
        assertEquals(List.of("data/part-00002.parquet", "data/part-00003.parquet"), keys(next));
        // Continuation skip+take: catalog maxFiles is null (skip before limit).
        verify(fs, times(2)).listCloudFilesVersions(eq("data/"), eq(true), any(), any(), any());
        // Two pages x two keys; no size-cache Account in this test → getFileAttributes each time.
        verify(fs, times(4)).getFileAttributes(any(), eq(CREATE_TIME), any());
    }

    @Test
    void maxKeysAbovePageCapIsClamped() {
        store(PAGE_SIZE + 10);
        when(fs.getFileAttribute(any(), anyLong(), eq("size"))).thenReturn("1");
        when(fs.getFileAttributes(any(), anyLong(), any())).thenReturn(Map.of("size", "1", "eTag", "etag1"));

        S3Service.PaginatedListResult page = service.listObjectsPaginated(BUCKET, "data/", null, 50_000, null);

        assertEquals(PAGE_SIZE, page.getObjects().size());
        assertEquals(PAGE_SIZE, page.getMaxKeys());
        assertTrue(page.isTruncated());

        ArgumentCaptor<Integer> maxFiles = ArgumentCaptor.forClass(Integer.class);
        verify(fs).listCloudFilesVersions(eq("data/"), eq(true), any(), any(), maxFiles.capture());
        assertEquals(PAGE_SIZE + 1, maxFiles.getValue().intValue());
    }

    @Test
    void prefixFilePairPaginatesInCatalogOrderWithoutLosingShorterKey() {
        // Catalog order (path+FILE_MARK): file.bak before file. Pages follow that order;
        // continuation compares with FILE_MARK so the shorter key is not dropped.
        List<String> catalogOrder = List.of("data/file.bak", "data/file", "data/zzz");
        when(fs.listCloudFilesVersions(eq("data/"), eq(true), any(), any(), any())).thenAnswer(call -> {
            Integer maxFiles = call.getArgument(4);
            List<String[]> listing = new ArrayList<>();
            for (String key : catalogOrder) {
                listing.add(new String[] {version(key)});
                if (maxFiles != null && maxFiles > 0 && listing.size() >= maxFiles) {
                    break;
                }
            }
            return listing.iterator();
        });

        S3Service.PaginatedListResult first = service.listObjectsPaginated(BUCKET, "data/", null, 1, null);
        assertEquals(List.of("data/file.bak"), keys(first));
        assertTrue(first.isTruncated());
        assertEquals(ListContinuationCodec.encode("data/file.bak"), first.getNextContinuationToken());

        S3Service.PaginatedListResult rest = service.listObjectsPaginated(
                BUCKET, "data/", null, 10, first.getNextContinuationToken());
        assertEquals(List.of("data/file", "data/zzz"), keys(rest));
        assertFalse(rest.isTruncated());
    }

    @Test
    void legacyRawContinuationTokenStillAccepted() {
        store(5);
        when(fs.getFileAttribute(any(), anyLong(), eq("size"))).thenReturn("1");
        when(fs.getFileAttributes(any(), anyLong(), any())).thenReturn(Map.of("size", "1", "eTag", "etag1"));

        S3Service.PaginatedListResult next = service.listObjectsPaginated(
                BUCKET, "data/", null, 2, "data/part-00001.parquet");
        assertEquals(List.of("data/part-00002.parquet", "data/part-00003.parquet"), keys(next));
    }

    @Test
    void multiSuffixPrefixKeyIsNotLostWhenMaxKeysWindowEndsAmongLongerSiblings() {
        // Regression: lex sort + lex skip dropped "data/file" when MaxKeys=1 took only file.a/file.b.
        List<String> catalogOrder = List.of("data/file.a", "data/file.b", "data/file", "data/zzz");
        when(fs.listCloudFilesVersions(eq("data/"), eq(true), any(), any(), any())).thenAnswer(call -> {
            Integer maxFiles = call.getArgument(4);
            List<String[]> listing = new ArrayList<>();
            for (String key : catalogOrder) {
                listing.add(new String[] {version(key)});
                if (maxFiles != null && maxFiles > 0 && listing.size() >= maxFiles) {
                    break;
                }
            }
            return listing.iterator();
        });

        List<String> listed = new ArrayList<>();
        String token = null;
        do {
            S3Service.PaginatedListResult page = service.listObjectsPaginated(BUCKET, "data/", null, 1, token);
            listed.addAll(keys(page));
            token = page.isTruncated() ? page.getNextContinuationToken() : null;
        } while (token != null);

        assertEquals(catalogOrder, listed, "every catalog key exactly once, in catalog order");
    }

    @Test
    void delimiterSlashUsesNonRecursiveCatalogAndHonorsMaxKeys() {
        // delimiter="/" → includeSubdirectories=false (one-level browse).
        List<String[]> oneLevel = List.of(
                new String[] {"data/subdir"}, // directory marker (no FILE_MARK)
                new String[] {version("data/a.txt")},
                new String[] {version("data/b.txt")},
                new String[] {version("data/c.txt")},
                new String[] {"data/otherdir"});
        when(fs.listCloudFilesVersions(eq("data/"), eq(false), any(), any(), any())).thenAnswer(call -> {
            Integer maxFiles = call.getArgument(4);
            List<String[]> listing = new ArrayList<>();
            for (String[] row : oneLevel) {
                listing.add(row);
                if (maxFiles != null && maxFiles > 0 && listing.size() >= maxFiles) {
                    break;
                }
            }
            return listing.iterator();
        });

        S3Service.PaginatedListResult page = service.listObjectsPaginated(BUCKET, "data/", "/", 2, null);

        ArgumentCaptor<Integer> maxFiles = ArgumentCaptor.forClass(Integer.class);
        verify(fs).listCloudFilesVersions(eq("data/"), eq(false), any(), any(), maxFiles.capture());
        assertEquals(3, maxFiles.getValue().intValue());

        assertEquals(2, page.getMaxKeys());
        assertTrue(page.isTruncated());
        assertEquals(List.of("data/subdir/"), page.getCommonPrefixes());
        assertEquals(List.of("data/a.txt"), keys(page));
        assertEquals(ListContinuationCodec.encode("data/a.txt"), page.getNextContinuationToken());
    }

    @Test
    void delimiterSlashDirectoryOnlyPageContinuesWithToken() {
        // Many partition folders, no files: must truncate with a continuation token (not silently drop).
        List<String[]> dirsOnly = List.of(
                new String[] {"data/part-00000"},
                new String[] {"data/part-00001"},
                new String[] {"data/part-00002"},
                new String[] {"data/part-00003"});
        when(fs.listCloudFilesVersions(eq("data/"), eq(false), any(), any(), any())).thenAnswer(call -> {
            Integer maxFiles = call.getArgument(4);
            List<String[]> listing = new ArrayList<>();
            for (String[] row : dirsOnly) {
                listing.add(row);
                if (maxFiles != null && maxFiles > 0 && listing.size() >= maxFiles) {
                    break;
                }
            }
            return listing.iterator();
        });

        S3Service.PaginatedListResult first = service.listObjectsPaginated(BUCKET, "data/", "/", 2, null);
        assertEquals(List.of("data/part-00000/", "data/part-00001/"), first.getCommonPrefixes());
        assertTrue(first.getObjects().isEmpty());
        assertTrue(first.isTruncated());
        assertEquals(ListContinuationCodec.encode("data/part-00001/"), first.getNextContinuationToken());

        when(fs.listCloudFilesVersions(eq("data/"), eq(false), any(), any(), any())).thenAnswer(call -> {
            // Second page: gateway skips keys <= token inside listPrefix; return full catalog.
            return dirsOnly.iterator();
        });

        S3Service.PaginatedListResult rest = service.listObjectsPaginated(
                BUCKET, "data/", "/", 2, first.getNextContinuationToken());
        assertEquals(List.of("data/part-00002/", "data/part-00003/"), rest.getCommonPrefixes());
        assertFalse(rest.isTruncated());
        assertNull(rest.getNextContinuationToken());
    }
}
