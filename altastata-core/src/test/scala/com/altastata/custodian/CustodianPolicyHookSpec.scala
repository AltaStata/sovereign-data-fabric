/*
 * Copyright (c) 2026 AltaStata Inc. All rights reserved.
 *
 * This software is dual-licensed. It is licensed under the Business Source License 1.1
 * (BSL) for open use and evaluation, with an eventual transition to the Apache 2.0
 * license on the Change Date.
 *
 * PATENT NOTICE: Protected by US Patent No. 10,693,660.
 */

package com.altastata.custodian

import com.altastata.filesystem.securecloud.RetryableChangeException
import com.altastata.utils.Account
import org.junit.runner.RunWith
import org.scalatest.funsuite.AnyFunSuite
import org.scalatestplus.junit.JUnitRunner

@RunWith(classOf[JUnitRunner])
class CustodianPolicyHookSpec extends AnyFunSuite {

  private def accountWithDefaults(): Account = {
    val account = new Account()
    account.addDefaultProps(account.userProps)
    account
  }

  private def custodianAccount(hookEnabled: Boolean): Account = {
    val account = accountWithDefaults()
    account.userProps.setProperty("myuser", "orgcustodian")
    account.userProps.setProperty("acccontainer-prefix", "altastata-org-")
    account.userProps.setProperty("accounttype", "amazon-s3-secure")
    account.userProps.setProperty("metadata-encryption", "RSA")
    account.userProps.setProperty("enterprise-custodian-mode", "true")
    account.userProps.setProperty("custodian-policy-hook-enabled", hookEnabled.toString)
    account.userProps.setProperty("sqs-interval", "0")
    account
  }

  test("addDefaultProps leaves custodian-policy-hook-enabled off") {
    val account = accountWithDefaults()
    assert(account.userProps.getProperty("custodian-policy-hook-enabled") === "false")
    assert(!account.isCustodianPolicyHookEnabled)
  }

  test("flag off keeps auto-accept ALLOW without a hook") {
    val account = custodianAccount(hookEnabled = false)
    assert(account.requiresCustodianPolicyHook === false)
    val decision = CustodianAddReaderPolicy.decide(account, "alice", "bob", "docs/a.txtAS_MARK_v1", "alice")
    assert(decision === CustodianPolicyDecision.ALLOW)
  }

  test("flag on with no hook fails closed") {
    val account = custodianAccount(hookEnabled = true)
    assert(account.requiresCustodianPolicyHook)
    val ex = intercept[SecurityException] {
      account.startEventLoop()
    }
    assert(ex.getMessage.contains("no CustodianPolicyHook"))
  }

  test("explicit class name loads the hook") {
    val account = custodianAccount(hookEnabled = true)
    account.userProps.setProperty("custodian-policy-hook", classOf[AllowAllCustodianPolicyHook].getName)
    account.startEventLoop()
    val decision = CustodianAddReaderPolicy.decide(account, "alice", "bob", "docs/a.txtAS_MARK_v1", "alice")
    assert(decision === CustodianPolicyDecision.ALLOW)
  }

  test("programmatic hook wins over missing class") {
    val account = custodianAccount(hookEnabled = true)
    account.setCustodianPolicyHook(new DenyAllCustodianPolicyHook)
    account.ensureCustodianPolicyHookReady()
    val decision = CustodianAddReaderPolicy.decide(account, "alice", "bob", "docs/a.txtAS_MARK_v1", "alice")
    assert(decision === CustodianPolicyDecision.DENY)
  }

  test("programmatic hook survives loadUserProperties") {
    val account = new Account()
    account.setCustodianPolicyHook(new DenyAllCustodianPolicyHook)
    account.loadUserProperties(
      """acccontainer-prefix=altastata-org-
        |myuser=orgcustodian
        |accounttype=amazon-s3-secure
        |metadata-encryption=RSA
        |custodian-policy-hook-enabled=true
        |sqs-interval=0
        |""".stripMargin)
    account.ensureCustodianPolicyHookReady()
    val decision = CustodianAddReaderPolicy.decide(account, "alice", "bob", "docs/a.txtAS_MARK_v1", "alice")
    assert(decision === CustodianPolicyDecision.DENY)
  }

  test("DEFER keeps the change retryable") {
    val account = custodianAccount(hookEnabled = true)
    account.setCustodianPolicyHook(new DeferCustodianPolicyHook)
    intercept[RetryableChangeException] {
      CustodianAddReaderPolicy.decide(account, "alice", "bob", "docs/a.txtAS_MARK_v1", "alice")
    }
  }

  test("hook exception keeps the change retryable and does not ALLOW") {
    val account = custodianAccount(hookEnabled = true)
    account.setCustodianPolicyHook(new ThrowingCustodianPolicyHook)
    intercept[RetryableChangeException] {
      CustodianAddReaderPolicy.decide(account, "alice", "bob", "docs/a.txtAS_MARK_v1", "alice")
    }
  }

  test("null hook decision is DENY") {
    val account = custodianAccount(hookEnabled = true)
    account.setCustodianPolicyHook(new NullCustodianPolicyHook)
    val decision = CustodianAddReaderPolicy.decide(account, "alice", "bob", "docs/a.txtAS_MARK_v1", "alice")
    assert(decision === CustodianPolicyDecision.DENY)
  }

  test("class that does not implement the hook fails closed") {
    val ex = intercept[SecurityException] {
      CustodianPolicyHooks.instantiate("java.lang.String")
    }
    assert(ex.getMessage.contains("does not implement"))
  }

  test("ordinary user with the flag on does not require a hook to start") {
    val account = custodianAccount(hookEnabled = true)
    account.userProps.setProperty("myuser", "alice")
    assert(!account.requiresCustodianPolicyHook)
    account.startEventLoop()
  }
}

class AllowAllCustodianPolicyHook extends CustodianPolicyHook {
  override def onAddReader(request: CustodianAddReaderRequest): CustodianPolicyDecision =
    CustodianPolicyDecision.ALLOW
}

class DenyAllCustodianPolicyHook extends CustodianPolicyHook {
  override def onAddReader(request: CustodianAddReaderRequest): CustodianPolicyDecision =
    CustodianPolicyDecision.DENY
}

class DeferCustodianPolicyHook extends CustodianPolicyHook {
  override def onAddReader(request: CustodianAddReaderRequest): CustodianPolicyDecision =
    CustodianPolicyDecision.DEFER
}

class ThrowingCustodianPolicyHook extends CustodianPolicyHook {
  override def onAddReader(request: CustodianAddReaderRequest): CustodianPolicyDecision =
    throw new RuntimeException("policy backend unavailable")
}

class NullCustodianPolicyHook extends CustodianPolicyHook {
  override def onAddReader(request: CustodianAddReaderRequest): CustodianPolicyDecision = null
}
