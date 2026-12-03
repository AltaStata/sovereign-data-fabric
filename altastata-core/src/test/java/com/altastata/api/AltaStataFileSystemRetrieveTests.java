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
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Guards {@link AltaStataFileSystem#retrieve} version selection when snapshotTime is null
 * (latest) vs an explicit epoch.
 */
public class AltaStataFileSystemRetrieveTests {

	@Test
	public void retrieve_nullSnapshotTime_selectsLatestVersion() {
		FileSystemModel model = mock(FileSystemModel.class);
		Account account = mock(Account.class);
		when(account.fileSystemModel()).thenReturn(model);
		when(account.MY_USER()).thenReturn("tag");

		CloudFile file = new CloudFile("Public/doc.txt", false);
		file.addVersion(new VersionAttributes(file, 100L, account));
		file.addVersion(new VersionAttributes(file, 300L, account));
		file.addVersion(new VersionAttributes(file, 200L, account));

		when(model.listCloudFiles(eq("Public/doc.txt/"), eq(false), isNull(), isNull(), eq(true)))
				.thenReturn(Collections.singletonList(file).iterator());
		when(model.retrieveCloudFilesToLocalDirectory(
				any(CloudFile[].class), eq("/tmp/out"), any(List.class), eq(false), eq(true), eq(false)))
				.thenReturn(new CloudFileOperationStatus[0]);

		AltaStataFileSystem fs = new AltaStataFileSystem(account);
		fs.retrieve("/tmp/out", "Public/doc.txt", false, null, false, true);

		ArgumentCaptor<CloudFile[]> files = ArgumentCaptor.forClass(CloudFile[].class);
		ArgumentCaptor<List> timestamps = ArgumentCaptor.forClass(List.class);
		verify(model).retrieveCloudFilesToLocalDirectory(
				files.capture(), eq("/tmp/out"), timestamps.capture(), eq(false), eq(true), eq(false));

		assertEquals(1, files.getValue().length);
		assertEquals(1, files.getValue()[0].getVersions().size());
		assertEquals(300L, files.getValue()[0].getVersions().first().getCreateTime());
		assertEquals(Collections.singletonList(300L), timestamps.getValue());
	}

	@Test
	public void retrieve_explicitSnapshot_selectsNearestAtOrBefore() {
		FileSystemModel model = mock(FileSystemModel.class);
		Account account = mock(Account.class);
		when(account.fileSystemModel()).thenReturn(model);
		when(account.MY_USER()).thenReturn("tag");

		CloudFile file = new CloudFile("Public/doc.txt", false);
		file.addVersion(new VersionAttributes(file, 100L, account));
		file.addVersion(new VersionAttributes(file, 200L, account));
		file.addVersion(new VersionAttributes(file, 300L, account));

		when(model.listCloudFiles(eq("Public/doc.txt/"), eq(false), isNull(), isNull(), eq(true)))
				.thenReturn(Collections.singletonList(file).iterator());
		when(model.retrieveCloudFilesToLocalDirectory(
				any(CloudFile[].class), eq("/tmp/out"), any(List.class), anyBoolean(), anyBoolean(), anyBoolean()))
				.thenReturn(new CloudFileOperationStatus[0]);

		AltaStataFileSystem fs = new AltaStataFileSystem(account);
		fs.retrieve("/tmp/out", "Public/doc.txt", false, 250L, false, true);

		ArgumentCaptor<List> timestamps = ArgumentCaptor.forClass(List.class);
		verify(model).retrieveCloudFilesToLocalDirectory(
				any(CloudFile[].class), eq("/tmp/out"), timestamps.capture(), eq(false), eq(true), eq(false));
		assertEquals(Collections.singletonList(200L), timestamps.getValue());
	}

	@Test
	public void retrieve_noMatchingVersion_returnsEmpty() {
		FileSystemModel model = mock(FileSystemModel.class);
		Account account = mock(Account.class);
		when(account.fileSystemModel()).thenReturn(model);
		when(account.MY_USER()).thenReturn("tag");

		CloudFile file = new CloudFile("Public/doc.txt", false);
		file.addVersion(new VersionAttributes(file, 500L, account));

		when(model.listCloudFiles(eq("Public/doc.txt/"), eq(false), isNull(), isNull(), eq(true)))
				.thenReturn(Collections.singletonList(file).iterator());

		AltaStataFileSystem fs = new AltaStataFileSystem(account);
		assertTrue(fs.retrieve("/tmp/out", "Public/doc.txt", false, 100L, false, true).isEmpty());
	}
}
