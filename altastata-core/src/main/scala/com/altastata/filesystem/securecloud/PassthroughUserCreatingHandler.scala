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

package com.altastata.filesystem.securecloud

import java.security.PublicKey
import java.util.Properties

/**
 * No-op enhancer for admin-provisioned clouds (GCP, Azure, LocalFS, …).
 *
 * Desktop UI Save only needs to persist Admin-generated {@code *.user.properties};
 * unlike AWS, there are no plaintext access keys to wrap at enrollment time.
 */
class PassthroughUserCreatingHandler(properties: Properties) extends CloudUserCreatingHandler {

  override def enhanceUserPropertiesIfNeeded(publicKey: PublicKey): Properties = properties
}
