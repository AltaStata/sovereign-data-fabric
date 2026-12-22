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

import com.altastata.filesystem.UserMetadata
import com.altastata.utils.Account
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.{RETURNS_DEEP_STUBS, mock, when}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatestplus.junit.JUnitRunner

import java.util.Properties
import scala.concurrent.ExecutionContext
import scala.util.Failure

/**
 * Regression: users-all and custodian catalog writes discarded storeObjectToCloud's Try,
 * so Admin / custodian could report success when the bucket write failed.
 */
@RunWith(classOf[JUnitRunner])
class UserdataStoreFailurePropagationSpec extends AnyFunSuite {

  private val storeError = new RuntimeException("simulated users-all permission denied")

  private def failingAccount(): Account = {
    val account = mock(classOf[Account], RETURNS_DEEP_STUBS)
    when(account.MY_USER).thenReturn("admin")
    when(account.USERS_BUCKET).thenReturn("users")
    when(account.CATALOG_BUCKET).thenReturn("catalog")
    when(account.CHANGES_BUCKET).thenReturn("changes")
    when(account.CUSTODIAN_USER).thenReturn("custodian")
    when(account.QUEUE_NAME).thenReturn("msgqueue")
    val props = new Properties()
    props.setProperty("metadata-encryption", "HSM")
    when(account.userProps).thenReturn(props)
    when(account.cloudObjectHandler.storeObjectToCloud(
      any(classOf[Array[Byte]]), anyString(), anyString(), anyString())(any(classOf[ExecutionContext])))
      .thenReturn(Failure(storeError))
    account
  }

  test("storeUserdata throws when users-all write fails") {
    implicit val account: Account = failingAccount()
    val model = new SecureCloudFileSystemModel()
    val metadata = new UserMetadata("bob", "user", "org")
    val err = intercept[RuntimeException] {
      model.storeUserdata("bob", metadata)
    }
    assert((err eq storeError) || (err.getCause eq storeError), s"unexpected error: $err")
  }

  test("storeUserAttributesForCustodianInCatalog throws when catalog write fails") {
    implicit val account: Account = failingAccount()
    val model = new SecureCloudFileSystemModel()
    val err = intercept[RuntimeException] {
      model.storeUserAttributesForCustodianInCatalog("bob", """{"userName":"bob"}""")
    }
    assert((err eq storeError) || (err.getCause eq storeError), s"unexpected error: $err")
  }
}
