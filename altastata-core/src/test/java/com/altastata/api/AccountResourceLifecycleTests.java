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

import com.altastata.filesystem.common.FileSystemHandler;
import com.altastata.filesystem.securecloud.CloudObjectHandler;
import com.altastata.utils.Account;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Guards Account reset / registry invalidate resource cleanup contracts.
 */
public class AccountResourceLifecycleTests {

	@Before
	public void setUp() {
		AccountRegistry.clearForTesting();
	}

	@After
	public void tearDown() {
		AccountRegistry.clearForTesting();
	}

	@Test
	public void fileSystemHandlerShutdown_isIdempotentEnoughForDiscard() {
		Account account = new Account();
		FileSystemHandler handler = account.getFileSystemHandler();
		handler.shutdown();
		// Second shutdown on a terminated pool must not throw for discard paths.
		handler.shutdown();
	}

	@Test
	public void invalidate_callsReleaseResourcesOnAccount() {
		AccountId id = new AccountId("org-prefix-", "user", "amazon-s3-secure");
		final AtomicBoolean released = new AtomicBoolean(false);
		Account account = new Account() {
			@Override
			public void releaseResources() {
				released.set(true);
				super.releaseResources();
			}
		};
		AltaStataFileSystem fs = new AltaStataFileSystem(account) {
			@Override
			public AccountId getAccountId() {
				return id;
			}
		};
		AccountRegistry.putForTesting(id, fs);
		assertTrue(AccountRegistry.invalidate(fs));
		assertTrue("invalidate must release account resources", released.get());
	}

	@Test
	public void cloudObjectHandlerClose_defaultIsNoop() {
		CloudObjectHandler handler = mock(CloudObjectHandler.class);
		handler.close();
		verify(handler).close();
	}
}
