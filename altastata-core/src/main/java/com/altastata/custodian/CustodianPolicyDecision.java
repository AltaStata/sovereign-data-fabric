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

package com.altastata.custodian;

/**
 * Outcome of a {@link CustodianPolicyHook} evaluation for one {@code ADDREADER}
 * request. The hook never performs the cryptographic grant; core does that only
 * on {@link #ALLOW}.
 */
public enum CustodianPolicyDecision {
    /** Grant metadata to the reader and update the readers ACL. */
    ALLOW,
    /** Refuse the share. The change is consumed; the ACL is left unchanged. */
    DENY,
    /**
     * Leave the {@code ADDREADER} change queued for a later poll
     * (for example while an out-of-band approval is pending).
     */
    DEFER
}
