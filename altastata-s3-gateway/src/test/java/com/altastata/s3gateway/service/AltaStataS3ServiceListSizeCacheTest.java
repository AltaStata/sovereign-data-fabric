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
import com.altastata.api.AltaStataFileSystem.OperationState;
import com.altastata.api.CloudFileOperationStatus;
import com.altastata.utils.Account;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Gateway LIST size cache: version→size, invalidate-on-write; getObjectSize skips cache if young.
 */
class AltaStataS3ServiceListSizeCacheTest {

    private static final String BUCKET = "altastata-bucket";
    private static final long CREATE_TIME = 1_700_000_000_000L;

    private AltaStataFileSystem fs;
    private Account account;
    private AltaStataS3Service service;
    private final List<String> storedKeys = new ArrayList<>();

    @BeforeEach
    void setUp() {
        account = new Account();
        account.addDefaultProps(account.userProps());

        fs = mock(AltaStataFileSystem.class);
        when(fs.getAccount()).thenReturn(account);
        service = new AltaStataS3Service(fs);
        storedKeys.clear();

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
        when(fs.getFileAttribute(any(), anyLong(), eq("size"))).thenReturn("42");
        when(fs.getFileAttributes(any(), anyLong(), any())).thenReturn(Map.of("size", "42", "eTag", "etag42"));
        when(fs.getFileAttribute(any(), anyLong(), eq("eTag"))).thenReturn("etag42");
    }

    private static String version(String key) {
        return version(key, CREATE_TIME);
    }

    private static String version(String key, long createTime) {
        return key + AltaStataFileSystem.FILE_MARK_SIGN + "tag_" + createTime;
    }

    private void store(int count) {
        for (int i = 0; i < count; i++) {
            storedKeys.add(String.format("data/part-%05d.parquet", i));
        }
    }

    private S3Service.PaginatedListResult list() {
        return service.listObjectsPaginated(BUCKET, "data/", null, 1000, null);
    }

    @Test
    void secondListingHitsSizeCache() {
        store(3);

        assertTrue(list().getObjects().stream().allMatch(s -> s.getSize() == 42L));
        assertTrue(list().getObjects().stream().allMatch(s -> s.getSize() == 42L));

        // First LIST: getFileAttributes(size,eTag) x3; second LIST: size cache hit + getFileAttribute(eTag) x3
        verify(fs, times(3)).getFileAttributes(any(), eq(CREATE_TIME), any());
        verify(fs, times(3)).getFileAttribute(any(), eq(CREATE_TIME), eq("eTag"));
    }

    @Test
    void maxEntriesZeroDisablesCache() {
        account.userProps().setProperty("altastata.s3.list.size-cache-max-entries", "0");
        store(2);

        list();
        list();

        // Cache disabled: every LIST key uses getFileAttributes (2 listings x 2 keys)
        verify(fs, times(4)).getFileAttributes(any(), eq(CREATE_TIME), any());
    }

    @Test
    void putObjectInvalidatesCachedSizeForKey() {
        String key = "data/part-00000.parquet";
        storedKeys.add(key);

        list();
        verify(fs, times(1)).getFileAttributes(any(), eq(CREATE_TIME), any());

        CloudFileOperationStatus ok = mock(CloudFileOperationStatus.class);
        when(ok.getOperationState()).thenReturn(OperationState.DONE);
        when(fs.createFile(eq(key), any(byte[].class), any())).thenReturn(ok);

        assertTrue(service.putObject(BUCKET, key, new byte[] {1, 2, 3}, Map.of()));

        when(fs.getFileAttributes(any(), anyLong(), any())).thenReturn(Map.of("size", "99", "eTag", "etag99"));
        S3Service.PaginatedListResult page = list();
        assertEquals(99L, page.getObjects().get(0).getSize());
        verify(fs, times(2)).getFileAttributes(any(), anyLong(), any());
    }

    @Test
    void getObjectInfoWarmsListSizeCache() {
        String key = "data/part-00000.parquet";
        storedKeys.add(key);
        when(fs.listCloudFilesVersions(eq(key), eq(true), any(), any())).thenAnswer(call ->
                List.<String[]>of(new String[] {version(key)}).iterator());
        when(fs.getFileAttributes(eq(version(key)), eq(CREATE_TIME), any())).thenReturn(
                Map.of("size", "7", "eTag", "abc", "s3metadata", "{}"));

        assertEquals(7L, service.getObjectInfo(BUCKET, key).getSize());
        assertEquals(7L, list().getObjects().get(0).getSize());

        verify(fs, times(0)).getFileAttribute(any(), anyLong(), eq("size"));
        // getObjectInfo: getFileAttributes once; LIST uses size cache + eTag getFileAttribute
        verify(fs, times(1)).getFileAttributes(eq(version(key)), eq(CREATE_TIME), any());
        verify(fs, times(1)).getFileAttribute(eq(version(key)), eq(CREATE_TIME), eq("eTag"));
    }

    @Test
    void getObjectSizeUsesCacheWhenVersionIsOld() {
        String key = "data/part-00000.parquet";
        storedKeys.add(key);
        when(fs.listCloudFilesVersions(eq(key), eq(true), any(), any())).thenAnswer(call ->
                List.<String[]>of(new String[] {version(key)}).iterator());

        list(); // warms size cache via getFileAttributes
        assertEquals(42L, service.getObjectSize(BUCKET, key));
        verify(fs, times(1)).getFileAttributes(any(), eq(CREATE_TIME), any());
        verify(fs, times(0)).getFileAttribute(any(), eq(CREATE_TIME), eq("size"));
    }

    @Test
    void getObjectSizeSkipsCacheWhenVersionIsRecent() {
        long recent = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1);
        String key = "data/part-00000.parquet";
        when(fs.listCloudFilesVersions(eq(key), eq(true), any(), any())).thenAnswer(call ->
                List.<String[]>of(new String[] {version(key, recent)}).iterator());
        when(fs.getFileAttribute(eq(version(key, recent)), eq(recent), eq("size"))).thenReturn("7");

        // Young versions always re-read; each call refreshes the LIST cache.
        assertEquals(7L, service.getObjectSize(BUCKET, key));
        when(fs.getFileAttribute(eq(version(key, recent)), eq(recent), eq("size"))).thenReturn("8");
        assertEquals(8L, service.getObjectSize(BUCKET, key));

        verify(fs, times(2)).getFileAttribute(eq(version(key, recent)), eq(recent), eq("size"));
    }

    @Test
    void recentVersionsAreNotCachedForListOrHead() {
        long recent = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1);
        String key = "data/part-00000.parquet";
        storedKeys.add(key);
        when(fs.listCloudFilesVersions(eq("data/"), eq(true), any(), any(), any())).thenAnswer(call ->
                List.<String[]>of(new String[] {version(key, recent)}).iterator());
        when(fs.listCloudFilesVersions(eq(key), eq(true), any(), any())).thenAnswer(call ->
                List.<String[]>of(new String[] {version(key, recent)}).iterator());
        when(fs.getFileAttribute(eq(version(key, recent)), eq(recent), eq("size"))).thenReturn("7");
        when(fs.getFileAttributes(eq(version(key, recent)), eq(recent), any())).thenReturn(
                Map.of("size", "7", "eTag", "etag7"));

        assertEquals(7L, service.getObjectSize(BUCKET, key));
        assertEquals(7L, list().getObjects().get(0).getSize());

        // F-12: young versions never enter the size cache — HEAD uses getFileAttribute(size), LIST uses getFileAttributes.
        verify(fs, times(1)).getFileAttribute(eq(version(key, recent)), eq(recent), eq("size"));
        verify(fs, times(1)).getFileAttributes(eq(version(key, recent)), eq(recent), any());
    }

    @Test
    void listDoesNotServeCachedSizeForYoungVersion() {
        long recent = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1);
        String key = "data/part-00000.parquet";
        storedKeys.add(key);
        when(fs.listCloudFilesVersions(eq("data/"), eq(true), any(), any(), any())).thenAnswer(call ->
                List.<String[]>of(new String[] {version(key, recent)}).iterator());
        when(fs.getFileAttributes(eq(version(key, recent)), eq(recent), any()))
                .thenReturn(Map.of("size", "7", "eTag", "etag7"))
                .thenReturn(Map.of("size", "8", "eTag", "etag8"));

        assertEquals(7L, list().getObjects().get(0).getSize());
        assertEquals(8L, list().getObjects().get(0).getSize());
        verify(fs, times(2)).getFileAttributes(eq(version(key, recent)), eq(recent), any());
    }
}
