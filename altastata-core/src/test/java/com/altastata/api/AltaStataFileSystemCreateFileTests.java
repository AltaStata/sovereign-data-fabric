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
import com.altastata.filesystem.common.FileSystemHandler;
import com.altastata.utils.Account;
import org.junit.Before;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class AltaStataFileSystemCreateFileTests {

    private static final String PATH = "folder/object";
    private static final byte[] CONTENT = "hello".getBytes();

    private FileSystemModel model;
    private CloudFile cloudFile;
    private CloudFileOperationStatus status;
    private AltaStataFileSystem fs;

    @Before
    public void setUp() {
        model = mock(FileSystemModel.class);
        FileSystemHandler handler = mock(FileSystemHandler.class);
        cloudFile = new CloudFile(PATH, false);
        status = new CloudFileOperationStatus(PATH, AltaStataFileSystem.OperationState.UPLOADING);

        Account account = mock(Account.class);
        when(account.fileSystemModel()).thenReturn(model);
        when(account.getFileSystemHandler()).thenReturn(handler);
        when(handler.createCloudFileVersion(eq(PATH), eq(false), anyLong())).thenReturn(cloudFile);
        when(model.storeByteBufferToCloudFile(any(ByteBuffer.class), eq(cloudFile), eq(true), any()))
                .thenReturn(status);

        fs = new AltaStataFileSystem(account);
    }

    @Test
    public void createFile_withoutListPassesNullExtras() {
        assertSame(status, fs.createFile(PATH, CONTENT));
        verify(model).storeByteBufferToCloudFile(any(ByteBuffer.class), eq(cloudFile), eq(true), isNull());
    }

    @Test
    public void createFile_passesExtraAttributesToTheModel() {
        List<String> extras = Arrays.asList("eTag", "s3metadata");
        assertSame(status, fs.createFile(PATH, CONTENT, extras));
        verify(model).storeByteBufferToCloudFile(any(ByteBuffer.class), eq(cloudFile), eq(true), eq(extras));
    }
}
