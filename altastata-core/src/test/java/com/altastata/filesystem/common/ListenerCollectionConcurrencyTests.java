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

import com.altastata.api.AltaStataEvent;
import com.altastata.api.AltaStataEventListener;
import com.altastata.api.AltaStataFileSystem.OperationState;
import com.altastata.api.CloudFileOperationStatus;
import com.altastata.utils.Account;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertTrue;

/**
 * Guards CopyOnWrite listener lists: notify while another thread mutates must not CME.
 */
public class ListenerCollectionConcurrencyTests {

	@Test
	public void cloudFile_notifyWhileAdd_doesNotThrow() throws Exception {
		CloudFile file = new CloudFile("Public/doc.txt", false);
		CountDownLatch inNotify = new CountDownLatch(1);
		CountDownLatch added = new CountDownLatch(1);

		file.addOperationStateValueChangeListener(event -> {
			inNotify.countDown();
			try {
				assertTrue(added.await(2, TimeUnit.SECONDS));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});

		Thread mutator = new Thread(() -> {
			try {
				assertTrue(inNotify.await(2, TimeUnit.SECONDS));
				file.addOperationStateValueChangeListener(e -> { });
				added.countDown();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		mutator.start();
		file.setOperationStateValue(OperationState.UPLOADING);
		mutator.join(3000);
		assertTrue(!mutator.isAlive());
	}

	@Test
	public void operationStatus_notifyWhileAdd_doesNotThrow() throws Exception {
		CloudFileOperationStatus status =
				new CloudFileOperationStatus("Public/doc.txt#tag_1", OperationState.NONE);
		CountDownLatch inNotify = new CountDownLatch(1);
		CountDownLatch added = new CountDownLatch(1);
		AtomicInteger seen = new AtomicInteger();

		status.addOperationStateValueChangeListener(event -> {
			seen.incrementAndGet();
			inNotify.countDown();
			try {
				assertTrue(added.await(2, TimeUnit.SECONDS));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});

		Thread mutator = new Thread(() -> {
			try {
				assertTrue(inNotify.await(2, TimeUnit.SECONDS));
				status.addOperationStateValueChangeListener(e -> { });
				added.countDown();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		mutator.start();
		status.setOperationState(OperationState.UPLOADING);
		mutator.join(3000);
		assertTrue(!mutator.isAlive());
		assertTrue(seen.get() >= 1);
	}

	@Test
	public void fileSystemHandler_notifyWhileAdd_doesNotThrow() throws Exception {
		Account account = new Account();
		FileSystemHandler handler = new FileSystemHandler(account);
		CountDownLatch inNotify = new CountDownLatch(1);
		CountDownLatch added = new CountDownLatch(1);

		handler.addAltaStataEventListener(new AltaStataEventListener() {
			@Override
			public void notify(AltaStataEvent event) {
				inNotify.countDown();
				try {
					assertTrue(added.await(2, TimeUnit.SECONDS));
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
		});

		Thread mutator = new Thread(() -> {
			try {
				assertTrue(inNotify.await(2, TimeUnit.SECONDS));
				handler.addAltaStataEventListener(e -> { });
				added.countDown();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		mutator.start();
		handler.fetchAltaStataEvent(new AltaStataEvent("FILE_SHARED", "stub"));
		mutator.join(3000);
		assertTrue(!mutator.isAlive());
	}
}
