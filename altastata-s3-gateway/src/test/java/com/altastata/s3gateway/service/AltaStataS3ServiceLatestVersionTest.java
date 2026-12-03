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

import com.altastata.api.AltaStataFileSystem;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * HEAD/GET must resolve the newest exact-key version. Each list row may carry several versions;
 * always pick the newest timestamp — returning the first string sticks on the oldest PUT.
 */
class AltaStataS3ServiceLatestVersionTest {

    private static final String BUCKET = "test-bucket";
    private static final String KEY = "test-suite/ops/PUT_OBJECT_TEST/src/main/resources/test2.json";
    private static final long OLD_TIME = 1_700_000_000_000L;
    private static final long NEW_TIME = 1_700_000_000_999L;

    private AltaStataFileSystem fs;
    private AltaStataS3Service service;

    @BeforeEach
    void setUp() {
        fs = mock(AltaStataFileSystem.class);
        service = new AltaStataS3Service(fs);
    }

    private static String version(String key, long createTime) {
        return key + AltaStataFileSystem.FILE_MARK_SIGN + "bob123_" + createTime;
    }

    @Test
    void getObjectInfoUsesNewestVersionWhenListingIsUnmergedOldestFirst() {
        String oldVersion = version(KEY, OLD_TIME);
        String newVersion = version(KEY, NEW_TIME);
        String sibling = version(KEY + ".bak", NEW_TIME + 1);

        when(fs.listCloudFilesVersions(eq(KEY), eq(true), any(), any())).thenReturn(
                Arrays.asList(
                        new String[] {oldVersion},
                        new String[] {sibling},
                        new String[] {newVersion}).iterator());

        when(fs.getFileAttributes(eq(oldVersion), eq(OLD_TIME), any())).thenReturn(
                Map.of("size", "42", "eTag", "d41d8cd98f00b204e9800998ecf8427e"));
        when(fs.getFileAttributes(eq(newVersion), eq(NEW_TIME), any())).thenReturn(
                Map.of("size", "15", "eTag", "6b4c862298148dfb2dad2478e0ee9f4e",
                        "s3metadata", "{\"user\":\"sf\"}"));

        S3Service.ObjectInfo info = service.getObjectInfo(BUCKET, KEY);

        assertNotNull(info);
        assertEquals(15L, info.getSize());
        assertEquals("6b4c862298148dfb2dad2478e0ee9f4e", info.getETag());
        assertEquals("sf", info.getMetadata().get("user"));
        assertEquals(NEW_TIME, info.getVersionCreateTime());
    }

    @Test
    void getObjectInfoPicksMaxCreateTimeInsideAMergedVersionArray() {
        String oldVersion = version(KEY, OLD_TIME);
        String newVersion = version(KEY, NEW_TIME);

        when(fs.listCloudFilesVersions(eq(KEY), eq(true), any(), any())).thenReturn(
                List.<String[]>of(new String[] {oldVersion, newVersion}).iterator());
        when(fs.getFileAttributes(eq(newVersion), eq(NEW_TIME), any())).thenReturn(
                Map.of("size", "6", "eTag", "abcdef", "s3metadata", "{\"user\":\"sf2\"}"));

        S3Service.ObjectInfo info = service.getObjectInfo(BUCKET, KEY);

        assertNotNull(info);
        assertEquals(6L, info.getSize());
        assertEquals("sf2", info.getMetadata().get("user"));
        assertEquals(NEW_TIME, info.getVersionCreateTime());
    }

    @Test
    void objectExistsAndGetObjectSizeUseNewestExactKeyVersion() {
        String oldVersion = version(KEY, OLD_TIME);
        String newVersion = version(KEY, NEW_TIME);
        String sibling = version(KEY + ".bak", NEW_TIME + 1);

        // Fresh iterator per call — objectExists and getObjectSize each list once.
        when(fs.listCloudFilesVersions(eq(KEY), eq(true), any(), any())).thenAnswer(inv ->
                Arrays.asList(
                        new String[] {oldVersion},
                        new String[] {sibling},
                        new String[] {newVersion}).iterator());
        when(fs.getFileAttribute(eq(newVersion), eq(NEW_TIME), eq("size"))).thenReturn("15");

        assertEquals(true, service.objectExists(BUCKET, KEY));
        assertEquals(15L, service.getObjectSize(BUCKET, KEY));
    }
}
