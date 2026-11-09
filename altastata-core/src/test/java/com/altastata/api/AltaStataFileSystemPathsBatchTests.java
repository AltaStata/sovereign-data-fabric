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

package com.altastata.api;

import com.altastata.filesystem.FileSystemModel;
import com.altastata.filesystem.common.CloudFile;
import com.altastata.filesystem.common.VersionAttributes;
import com.altastata.utils.Account;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Arrays;
import java.util.concurrent.ConcurrentSkipListSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class AltaStataFileSystemPathsBatchTests {

    @Test
    public void deletePaths_invokesDeleteCloudFilesOnce() {
        FileSystemModel model = mock(FileSystemModel.class);
        Account account = mock(Account.class);
        when(account.fileSystemModel()).thenReturn(model);

        CloudFile cf1 = cloudFileWithPath("Public/a.pdf");
        CloudFile cf2 = cloudFileWithPath("Public/b.pdf");
        when(model.listCloudFiles(eq("Public/a.pdf"), eq(true), isNull(), isNull(), eq(false)))
                .thenReturn(iteratorOf(cf1));
        when(model.listCloudFiles(eq("Public/b.pdf"), eq(true), isNull(), isNull(), eq(false)))
                .thenReturn(iteratorOf(cf2));
        when(model.deleteCloudFiles(any(CloudFile[].class), any()))
                .thenReturn(new CloudFileOperationStatus[0]);

        AltaStataFileSystem fs = new AltaStataFileSystem(account);
        fs.deletePaths(new String[] {"Public/a.pdf", "Public/b.pdf"}, null, null);

        ArgumentCaptor<CloudFile[]> captor = ArgumentCaptor.forClass(CloudFile[].class);
        verify(model, times(1)).deleteCloudFiles(captor.capture(), any());
        assertEquals(2, captor.getValue().length);
    }

    @Test
    public void sharePaths_invokesShareCloudFilesOnce() {
        FileSystemModel model = mock(FileSystemModel.class);
        Account account = mock(Account.class);
        when(account.fileSystemModel()).thenReturn(model);

        CloudFile cf1 = cloudFileWithPath("Public/a.pdf");
        CloudFile cf2 = cloudFileWithPath("Public/b.pdf");
        when(model.listCloudFiles(eq("Public/a.pdf"), eq(true), isNull(), isNull(), eq(false)))
                .thenReturn(iteratorOf(cf1));
        when(model.listCloudFiles(eq("Public/b.pdf"), eq(true), isNull(), isNull(), eq(false)))
                .thenReturn(iteratorOf(cf2));
        when(model.shareCloudFiles(any(CloudFile[].class), any(String[].class), any()))
                .thenReturn(new CloudFileOperationStatus[0]);

        AltaStataFileSystem fs = new AltaStataFileSystem(account);
        fs.sharePaths(new String[] {"Public/a.pdf", "Public/b.pdf"}, null, null, new String[] {"alice222"});

        verify(model, times(1)).shareCloudFiles(any(CloudFile[].class), any(String[].class), any());
    }

    @Test
    public void revokePaths_invokesRevokeReaderAccessOnce() {
        FileSystemModel model = mock(FileSystemModel.class);
        Account account = mock(Account.class);
        when(account.fileSystemModel()).thenReturn(model);

        CloudFile cf1 = cloudFileWithPath("Public/a.pdf");
        when(model.listCloudFiles(eq("Public/a.pdf"), eq(true), isNull(), isNull(), eq(false)))
                .thenReturn(iteratorOf(cf1));
        when(model.revokeReaderAccess(any(CloudFile[].class), any(String[].class), any()))
                .thenReturn(new CloudFileOperationStatus[0]);

        AltaStataFileSystem fs = new AltaStataFileSystem(account);
        fs.revokePaths(new String[] {"Public/a.pdf"}, null, null, new String[] {"alice222"});

        verify(model, times(1)).revokeReaderAccess(any(CloudFile[].class), any(String[].class), any());
    }

    @Test
    public void deletePaths_emptyOrNullReturnsEmpty() {
        AltaStataFileSystem fs = new AltaStataFileSystem(new Account());
        assertTrue(fs.deletePaths(new String[0], null, null).isEmpty());
        assertTrue(fs.deletePaths(null, null, null).isEmpty());
    }

    @Test
    public void deleteFileVersion_selectsExactPathAndVersionAfterOlderAndSiblingMatches() {
        FileSystemModel model = mock(FileSystemModel.class);
        Account account = mock(Account.class);
        when(account.fileSystemModel()).thenReturn(model);
        when(account.MY_USER()).thenReturn("tag");

        CloudFile older = versionedCloudFile("folder/object", 100L, account);
        CloudFile sibling = versionedCloudFile("folder/object-copy", 123L, account);
        CloudFile exact = versionedCloudFile("folder/object", 100L, account);
        exact.addVersion(new VersionAttributes(exact, 123L, account));
        when(model.listCloudFiles(eq("folder/object"), eq(true), isNull(), isNull(), eq(true)))
                .thenReturn(Arrays.asList(older, sibling, exact).iterator());
        when(model.deleteCloudFiles(any(CloudFile[].class), any()))
                .thenReturn(new CloudFileOperationStatus[0]);

        AltaStataFileSystem fs = new AltaStataFileSystem(account);
        fs.deleteFileVersion("folder/object", 123L);

        ArgumentCaptor<CloudFile[]> files = ArgumentCaptor.forClass(CloudFile[].class);
        ArgumentCaptor<List<Long>> timestamps = ArgumentCaptor.forClass(List.class);
        verify(model).deleteCloudFiles(files.capture(), timestamps.capture());
        assertEquals(1, files.getValue().length);
        assertSame(exact, files.getValue()[0]);
        assertEquals(Collections.singletonList(123L), timestamps.getValue());
    }

    @Test
    public void deleteFileVersion_nullListingReturnsEmpty() {
        FileSystemModel model = mock(FileSystemModel.class);
        Account account = mock(Account.class);
        when(account.fileSystemModel()).thenReturn(model);
        when(model.listCloudFiles(eq("folder/object"), eq(true), isNull(), isNull(), eq(true)))
                .thenReturn(null);

        AltaStataFileSystem fs = new AltaStataFileSystem(account);
        assertTrue(fs.deleteFileVersion("folder/object", 123L).isEmpty());
    }

    @Test
    public void setFileVersionAttribute_targetsExactPathAndVersion() {
        FileSystemModel model = mock(FileSystemModel.class);
        Account account = mock(Account.class);
        when(account.fileSystemModel()).thenReturn(model);
        when(account.MY_USER()).thenReturn("tag");

        CloudFile older = versionedCloudFile("folder/object", 100L, account);
        CloudFile sibling = versionedCloudFile("folder/object-copy", 123L, account);
        CloudFile exact = versionedCloudFile("folder/object", 123L, account);
        when(model.listCloudFiles(eq("folder/object"), eq(true), isNull(), isNull(), eq(true)))
                .thenReturn(Arrays.asList(older, sibling, exact).iterator());

        AltaStataFileSystem fs = new AltaStataFileSystem(account);
        fs.setFileVersionAttribute("folder/object", 123L, "eTag", "value");

        verify(model).setDataAttributeForCloudFile(exact, 123L, "eTag", "value");
    }

    private static CloudFile cloudFileWithPath(String path) {
        CloudFile cf = mock(CloudFile.class);
        when(cf.getPath()).thenReturn(path);
        when(cf.getVersions()).thenReturn(new ConcurrentSkipListSet<>());
        return cf;
    }

    private static CloudFile versionedCloudFile(String path, long timestamp, Account account) {
        CloudFile cloudFile = new CloudFile(path, false);
        cloudFile.addVersion(new VersionAttributes(cloudFile, timestamp, account));
        return cloudFile;
    }

    private static Iterator<CloudFile> iteratorOf(CloudFile cf) {
        return Collections.singletonList(cf).iterator();
    }
}
