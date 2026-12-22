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
 * Regression: discarding `storeObjectToCloud`'s Try inside an outer Try[Unit] always
 * reported Success even when the cloud write failed (silent share / metadata / checkpoint).
 */
@RunWith(classOf[JUnitRunner])
class StoreObjectFailurePropagationSpec extends AnyFunSuite {

  private object Ops extends SecureCloudOperations {
    override def signString(str: String)(implicit account: Account): String = "test-signature"
    override def encryptArrayWithHSM(array: Array[Byte], keys: String)(implicit account: Account): Array[Byte] = array
  }

  private implicit val ec: ExecutionContext = ExecutionContext.global

  private val storeError = new RuntimeException("simulated store permission denied")

  private def failingAccount(myUser: String = "alice"): Account = {
    val account = mock(classOf[Account], RETURNS_DEEP_STUBS)
    when(account.MY_USER).thenReturn(myUser)
    when(account.CUSTODIAN_USER).thenReturn("custodian")
    when(account.isEncryptNames).thenReturn(false)
    when(account.CATALOG_BUCKET).thenReturn("catalog")
    when(account.CHANGES_BUCKET).thenReturn("changes")
    when(account.DATA_PROPERTIES_BUCKET).thenReturn("dataattributes")
    when(account.QUEUE_NAME).thenReturn("msgqueue")
    when(account.PRIVATE_DATA_DIRECTORY).thenReturn(".altastata/")
    when(account.ACCOUNT_CONTAINER_PREFIX).thenReturn("acct-")
    when(account.userProps).thenReturn(new Properties())
    when(account.caches).thenReturn(new com.altastata.cache.AltaStataCaches(account))
    when(account.cloudObjectHandler.storeObjectToCloud(
      any(classOf[Array[Byte]]), anyString(), anyString(), anyString())(any(classOf[ExecutionContext])))
      .thenReturn(Failure(storeError))
    when(account.cloudObjectHandler.deleteObjectFromCloud(
      anyString(), anyString(), anyString())(any(classOf[ExecutionContext])))
      .thenReturn(Failure(storeError))
    account
  }

  private def sampleMetadata(path: String = "/data/file.bin"): StorageObjectMetadata =
    StorageObjectMetadata(
      metadataVersion = "v1.0",
      fileAttrs = FileAttrs(path, "alice", 1L, "1"),
      encryptionAttrs = EncryptionAttrs("AES-256-GCM", "a2V5", ""),
      storageAttrs = StorageAttrs("alice", "data-locator", false, "alice", "attrs-locator")
    )

  private def hsmUser(name: String): UserMetadata =
    UserMetadata(name, "user", "org", metadataEncryption = Some("HSM"), hsmKeyId = Some("hsm-key-1"))

  test("createCloudFileCheckpoint returns Failure when storeObjectToCloud fails") {
    implicit val account: Account = failingAccount()
    val result = Ops.createCloudFileCheckpoint("/data/file.bin")
    assert(result.isFailure)
    assertSameStoreError(result.failed.get)
  }

  test("shareCloudFileMetadataRequest returns Failure when storeObjectToCloud fails") {
    implicit val account: Account = failingAccount()
    when(account.fileSystemModel.retrieveUserdata("bob")).thenReturn(hsmUser("bob"))

    val result = Ops.shareCloudFileMetadataRequest("bob", sampleMetadata())
    assert(result.isFailure)
    assertSameStoreError(result.failed.get)
  }

  test("deleteSharedCloudFileMetadataRequest returns Failure when storeObjectToCloud fails") {
    implicit val account: Account = failingAccount()
    when(account.fileSystemModel.retrieveUserdata("bob")).thenReturn(hsmUser("bob"))

    val result = Ops.deleteSharedCloudFileMetadataRequest("bob", sampleMetadata())
    assert(result.isFailure)
    assertSameStoreError(result.failed.get)
  }

  test("deleteCloudFileCheckpoint returns Failure when deleteObjectFromCloud fails") {
    implicit val account: Account = failingAccount()
    val result = Ops.deleteCloudFileCheckpoint("/data/file.bin")
    assert(result.isFailure)
    assertSameStoreError(result.failed.get)
  }

  test("deleteCloudFileDataAttribute returns Failure when deleteObjectFromCloud fails") {
    implicit val account: Account = failingAccount()
    val result = Ops.deleteCloudFileDataAttribute(sampleMetadata(), "size")
    assert(result.isFailure)
    assertSameStoreError(result.failed.get)
  }

  test("storeCloudFileMetadata returns Failure when storeObjectToCloud fails") {
    implicit val account: Account = failingAccount()
    val props = new Properties()
    props.setProperty("metadata-encryption", "HSM")
    when(account.userProps).thenReturn(props)
    when(account.fileSystemModel.retrieveUserdata("alice")).thenReturn(hsmUser("alice"))

    val result = Ops.storeCloudFileMetadata(sampleMetadata())
    assert(result.isFailure)
    assertSameStoreError(result.failed.get)
  }

  private def assertSameStoreError(err: Throwable): Unit =
    assert((err eq storeError) || (err.getCause eq storeError), s"unexpected error: $err")
}
