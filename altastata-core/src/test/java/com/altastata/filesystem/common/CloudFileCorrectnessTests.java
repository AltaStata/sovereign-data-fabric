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

package com.altastata.filesystem.common;

import com.altastata.utils.Account;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Correctness guards for thread-safe timestamp formatting and CloudFile UI serialization
 * (DirectoryList drag/drop) after VersionAttributes.account became a per-instance field.
 */
public class CloudFileCorrectnessTests {

	private static final DateTimeFormatter EXPECTED =
			DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss").withZone(ZoneId.systemDefault());

	@Test
	public void formatTimestamp_matchesLegacyPattern() {
		long epoch = 1_700_000_000_000L;
		assertEquals(EXPECTED.format(Instant.ofEpochMilli(epoch)), CloudFile.formatTimestamp(epoch));
	}

	@Test
	public void serializeCloudFileList_withVersionAttributes_doesNotRequireSerializableAccount() throws Exception {
		Account account = mock(Account.class);
		when(account.MY_USER()).thenReturn("alice");

		CloudFile file = new CloudFile("Public/doc.txt", false);
		file.addVersion(new VersionAttributes(file, 1_700_000_000_000L, account));

		List<CloudFile> original = new ArrayList<>();
		original.add(file);

		ByteArrayOutputStream baos = new ByteArrayOutputStream();
		try (ObjectOutputStream oos = new ObjectOutputStream(baos)) {
			oos.writeObject(original);
		}

		try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(baos.toByteArray()))) {
			@SuppressWarnings("unchecked")
			List<CloudFile> restored = (List<CloudFile>) ois.readObject();
			assertEquals(1, restored.size());
			assertEquals("Public/doc.txt", restored.get(0).getPath());
			assertEquals(1, restored.get(0).getVersions().size());
			VersionAttributes va = restored.get(0).getVersions().first();
			assertEquals("alice", va.getTag());
			assertEquals(1_700_000_000_000L, va.getCreateTime());
			assertNotNull(va.getCloudFile());
		}
	}

	@Test
	public void twoAccounts_keepDistinctTagsOnVersions() {
		Account a1 = mock(Account.class);
		Account a2 = mock(Account.class);
		when(a1.MY_USER()).thenReturn("alice");
		when(a2.MY_USER()).thenReturn("bob");

		CloudFile f1 = new CloudFile("Public/a.txt", false);
		CloudFile f2 = new CloudFile("Public/b.txt", false);
		f1.addVersion(new VersionAttributes(f1, 100L, a1));
		f2.addVersion(new VersionAttributes(f2, 200L, a2));

		assertEquals("alice", f1.getVersions().first().getTag());
		assertEquals("bob", f2.getVersions().first().getTag());
		assertTrue("instance fields must not clobber each other via static state",
				f1.getVersions().first().getTag().equals("alice")
						&& f2.getVersions().first().getTag().equals("bob"));
	}
}
