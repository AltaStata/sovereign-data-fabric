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
 * Organization policy for Enterprise Custodian {@code ADDREADER} shares.
 *
 * <p>Default core behaviour auto-accepts every valid share while a custodian
 * session is running. Set {@code custodian-policy-hook-enabled=true} on the
 * custodian account to turn auto-accept off and route each request through an
 * implementation of this interface.
 *
 * <p>The hook decides allow / deny / defer. Core still verifies signatures and,
 * on {@link CustodianPolicyDecision#ALLOW}, grants metadata. Implementations
 * must not expect plaintext file content.
 *
 * <p>See {@code docs/guides/CUSTODIAN_POLICY_HOOK.md}.
 */
public interface CustodianPolicyHook {

    /**
     * Evaluates one share request. Returning {@code null} is treated as
     * {@link CustodianPolicyDecision#DENY} (fail closed).
     *
     * @param request metadata-only share request
     * @return the policy decision
     */
    CustodianPolicyDecision onAddReader(CustodianAddReaderRequest request);
}
