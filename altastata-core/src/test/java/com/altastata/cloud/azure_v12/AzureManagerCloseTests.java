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

package com.altastata.cloud.azure_v12;

import com.altastata.utils.Account;
import org.junit.Test;

import static org.junit.Assert.assertTrue;

/**
 * Azure close clears account-scoped SAS map (shared HTTP pools stay process-wide).
 */
public class AzureManagerCloseTests {

	@Test
	public void azureManagerClose_clearsSasMap() {
		Account account = new Account();
		account.userProps().setProperty("azure-account", "https://example.blob.core.windows.net");
		AzureManager manager = new AzureManager(account);
		manager.SASs().put("sas-container", "token-value");
		assertTrue(manager.SASs().nonEmpty());
		manager.close();
		assertTrue(manager.SASs().isEmpty());
	}

	@Test
	public void azureCloudObjectHandlerClose_clearsManagerSas() {
		Account account = new Account();
		account.userProps().setProperty("azure-account", "https://example.blob.core.windows.net");
		AzureCloudObjectHandler handler = new AzureCloudObjectHandler(account);
		handler.azureManager().SASs().put("sas-container", "token-value");
		assertTrue(handler.azureManager().SASs().nonEmpty());
		handler.close();
		assertTrue(handler.azureManager().SASs().isEmpty());
	}
}
