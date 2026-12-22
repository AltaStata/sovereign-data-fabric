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

package com.altastata.custodian

import com.altastata.filesystem.securecloud.RetryableChangeException
import com.altastata.utils.Account
import org.slf4j.LoggerFactory

/**
 * Maps Enterprise Custodian {@code ADDREADER} handling to auto-accept or a
 * {@link CustodianPolicyHook}. Used by {@code SecureCloudEventProcessor}.
 */
object CustodianAddReaderPolicy {

  private val logger = LoggerFactory.getLogger(getClass)

  /**
   * Default (flag off): {@link CustodianPolicyDecision#ALLOW} so existing
   * auto-accept stays in place. Flag on: the resolved hook decides.
   * A missing hook, a {@code null} decision, or {@code DENY} fails closed.
   * {@code DEFER} and hook exceptions keep the change queued.
   */
  def decide(account: Account, from: String, reader: String, objectPath: String, dataOwner: String): CustodianPolicyDecision = {
    if (!account.isCustodianPolicyHookEnabled) {
      CustodianPolicyDecision.ALLOW
    } else {
      val hook = account.resolvedCustodianPolicyHook
      val request = new CustodianAddReaderRequest(from, reader, objectPath, dataOwner)
      val decision =
        try {
          hook.onAddReader(request)
        } catch {
          case e: Exception =>
            val msg = s"CustodianPolicyHook failed for ADDREADER from=${from} reader=${reader} file=${objectPath}; the change was kept and will be retried."
            logger.warn(msg, e)
            throw new RetryableChangeException(msg, e)
        }
      if (decision == null) {
        logger.warn(s"CustodianPolicyHook returned null for ADDREADER from=${from} reader=${reader} file=${objectPath}; treating as DENY")
        CustodianPolicyDecision.DENY
      } else if (decision == CustodianPolicyDecision.DEFER) {
        val msg = s"CustodianPolicyHook deferred ADDREADER from=${from} reader=${reader} file=${objectPath}; the change was kept and will be retried."
        logger.info(msg)
        throw new RetryableChangeException(msg, null)
      } else {
        decision
      }
    }
  }
}
