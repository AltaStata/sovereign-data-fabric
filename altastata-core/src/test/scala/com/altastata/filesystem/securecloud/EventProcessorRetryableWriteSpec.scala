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

import com.altastata.filesystem.common.{CloudFile, FileSystemHandler}
import com.altastata.utils.Account
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.{mock, when}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatestplus.junit.JUnitRunner

import java.util
import java.util.Properties
import scala.concurrent.ExecutionContext
import scala.util.{Failure, Success, Try}

/**
 * Custodian change handling surfaces the real cloud error.
 */
@RunWith(classOf[JUnitRunner])
class EventProcessorRetryableWriteSpec extends AnyFunSuite {

  private implicit val ec: ExecutionContext = ExecutionContext.global
  private val writeError =
    new com.altastata.filesystem.StoreCloudObjectException("simulated cloud write failed", null)

  private def account(custodian: Boolean): Account = {
    val account = mock(classOf[Account])
    val handler = mock(classOf[FileSystemHandler])
    val cloudFile = mock(classOf[CloudFile])
    when(account.MY_USER).thenReturn(if (custodian) "orgcustodian" else "alice")
    when(account.CUSTODIAN_USER).thenReturn("orgcustodian")
    when(account.isCustodianMode).thenReturn(custodian)
    when(account.isCustodianPolicyHookEnabled).thenReturn(false)
    when(account.userProps).thenReturn(new Properties())
    when(account.userMsgs).thenReturn(util.Collections.synchronizedList(new util.ArrayList[String]()))
    when(account.getFileSystemHandler()).thenReturn(handler)
    when(handler.parseObjectPathIncludingVersion(anyString())).thenReturn(cloudFile)
    when(handler.findCloudFile(cloudFile)).thenReturn(null)
    when(account.cloudMsgsHandler).thenReturn(mock(classOf[com.altastata.filesystem.securecloud.CloudMsgsHandler]))
    account
  }

  private def sampleMetadata(): StorageObjectMetadata =
    StorageObjectMetadata(
      metadataVersion = "v1.0",
      fileAttrs = FileAttrs("/data/file.bin", "alice", 1L, "1"),
      encryptionAttrs = EncryptionAttrs("AES-256-GCM", "a2V5", ""),
      storageAttrs = StorageAttrs("alice", "data-locator", false, "orgcustodian", "attrs-locator")
    )

  test("SHARE catalog write failure surfaces the real error") {
    implicit val acc: Account = account(custodian = false)
    val processor = new SecureCloudEventProcessor()(acc) {
      override def signString(str: String)(implicit account: Account): String = "test-signature"
      override def retrieveCloudFileDataAttribute(
          storageObjectMetadata: StorageObjectMetadata,
          attributeName: String,
          trustCachedSize: Boolean)(implicit ec: ExecutionContext, account: Account): Try[String] =
        Success("10")
      override def storeCloudFileMetadata(storageObjectMetadata: StorageObjectMetadata)(
          implicit ec: ExecutionContext, account: Account): Try[String] =
        Failure(writeError)
    }

    val err = intercept[com.altastata.filesystem.StoreCloudObjectException] {
      processor.shareEvent("msgqueue/1/SHARE/from=orgcustodian/data/file.bin", "orgcustodian", sampleMetadata())
    }
    assert(err eq writeError)
  }

  test("ADD_READER share write failure surfaces the real error") {
    implicit val acc: Account = account(custodian = true)
    val metadata = sampleMetadata()
    val processor = new SecureCloudEventProcessor()(acc) {
      override def retrieveCloudFileMetadata(userId: String, storageFilePathIncludingVersion: String)(
          implicit ec: ExecutionContext, account: Account): Try[StorageObjectMetadata] =
        Success(metadata)
      override def retrieveCloudFileDataAttribute(
          storageObjectMetadata: StorageObjectMetadata,
          attributeName: String,
          trustCachedSize: Boolean)(implicit ec: ExecutionContext, account: Account): Try[String] =
        Success("alice")
      override def checkIfMetadataIsSignedByMyself(storageObjectMetadata: StorageObjectMetadata)(
          implicit account: Account): Unit = ()
      override def shareCloudFileMetadataRequest(userId: String, storageObjectMetadata: StorageObjectMetadata)(
          implicit ec: ExecutionContext, account: Account): Try[Unit] =
        Failure(writeError)
    }

    val err = intercept[com.altastata.filesystem.StoreCloudObjectException] {
      processor.addReader("msgqueue/1/ADDREADER/from=alice&reader=bob/data/file.bin", "alice", "bob", "/data/file.bin")
    }
    assert(err eq writeError)
  }

  test("ADD_READER missing reader certificate is an error") {
    implicit val acc: Account = account(custodian = true)
    val metadata = sampleMetadata()
    val missingCert = new SecurityException("Cannot share with 'bob': no signed user certificate yet")
    val processor = new SecureCloudEventProcessor()(acc) {
      override def retrieveCloudFileMetadata(userId: String, storageFilePathIncludingVersion: String)(
          implicit ec: ExecutionContext, account: Account): Try[StorageObjectMetadata] =
        Success(metadata)
      override def retrieveCloudFileDataAttribute(
          storageObjectMetadata: StorageObjectMetadata,
          attributeName: String,
          trustCachedSize: Boolean)(implicit ec: ExecutionContext, account: Account): Try[String] =
        Success("alice")
      override def checkIfMetadataIsSignedByMyself(storageObjectMetadata: StorageObjectMetadata)(
          implicit account: Account): Unit = ()
      override def shareCloudFileMetadataRequest(userId: String, storageObjectMetadata: StorageObjectMetadata)(
          implicit ec: ExecutionContext, account: Account): Try[Unit] =
        Failure(missingCert)
    }

    val err = intercept[SecurityException] {
      processor.addReader("msgqueue/1/ADDREADER/from=alice&reader=bob/data/file.bin", "alice", "bob", "/data/file.bin")
    }
    assert(err eq missingCert)
  }

  test("ADD_READER missing reader userdata is an error") {
    implicit val acc: Account = account(custodian = true)
    val metadata = sampleMetadata()
    val missing = new RuntimeException("Cannot find metadata for user: bob")
    val processor = new SecureCloudEventProcessor()(acc) {
      override def retrieveCloudFileMetadata(userId: String, storageFilePathIncludingVersion: String)(
          implicit ec: ExecutionContext, account: Account): Try[StorageObjectMetadata] =
        Success(metadata)
      override def retrieveCloudFileDataAttribute(
          storageObjectMetadata: StorageObjectMetadata,
          attributeName: String,
          trustCachedSize: Boolean)(implicit ec: ExecutionContext, account: Account): Try[String] =
        Success("alice")
      override def checkIfMetadataIsSignedByMyself(storageObjectMetadata: StorageObjectMetadata)(
          implicit account: Account): Unit = ()
      override def shareCloudFileMetadataRequest(userId: String, storageObjectMetadata: StorageObjectMetadata)(
          implicit ec: ExecutionContext, account: Account): Try[Unit] =
        Failure(missing)
    }

    val err = intercept[RuntimeException] {
      processor.addReader("msgqueue/1/ADDREADER/from=alice&reader=bob/data/file.bin", "alice", "bob", "/data/file.bin")
    }
    assert(err eq missing)
  }

  test("custodian revoke finishes ACL when the reader cannot be notified") {
    implicit val acc: Account = account(custodian = true)
    val metadata = sampleMetadata()
    val missing = new RuntimeException("Cannot find metadata for user: bob")
    var aclWritten = false
    val processor = new SecureCloudEventProcessor()(acc) {
      override def retrieveCloudFileMetadata(userId: String, storageFilePathIncludingVersion: String)(
          implicit ec: ExecutionContext, account: Account): Try[StorageObjectMetadata] =
        Success(metadata)
      override def deleteCloudFileMetadataFromUserCatalog(userId: String, storageFilePathIncludingVersion: String)(
          implicit ec: ExecutionContext, account: Account): Try[Unit] =
        Success(())
      override def deleteSharedCloudFileMetadataRequest(userId: String, storageObjectMetadata: StorageObjectMetadata)(
          implicit ec: ExecutionContext, account: Account): Try[Unit] =
        Failure(missing)
      override def retrieveCloudFileDataAttribute(
          storageObjectMetadata: StorageObjectMetadata,
          attributeName: String,
          trustCachedSize: Boolean)(implicit ec: ExecutionContext, account: Account): Try[String] =
        Success("bob")
      override def storeCloudFileDataAttribute(
          storageObjectMetadata: StorageObjectMetadata,
          dataAttribute: String,
          attributeName: String)(implicit ec: ExecutionContext, account: Account): Try[Unit] = {
        aclWritten = true
        Success(())
      }
    }

    processor.removeReader("msgqueue/1/REMOVEREADER/from=alice&reader=bob/data/file.bin", "alice", "bob", "/data/file.bin")
    assert(aclWritten)
  }

  test("ADD_READER readers ACL write failure surfaces the real error") {
    implicit val acc: Account = account(custodian = false)
    val metadata = sampleMetadata()
    val processor = new SecureCloudEventProcessor()(acc) {
      override def retrieveCloudFileMetadata(userId: String, storageFilePathIncludingVersion: String)(
          implicit ec: ExecutionContext, account: Account): Try[StorageObjectMetadata] =
        Success(metadata)
      override def retrieveCloudFileDataAttribute(
          storageObjectMetadata: StorageObjectMetadata,
          attributeName: String,
          trustCachedSize: Boolean)(implicit ec: ExecutionContext, account: Account): Try[String] =
        Success("alice")
      override def storeCloudFileDataAttribute(
          storageObjectMetadata: StorageObjectMetadata,
          dataAttribute: String,
          attributeName: String)(implicit ec: ExecutionContext, account: Account): Try[Unit] =
        Failure(writeError)
    }

    val err = intercept[com.altastata.filesystem.StoreCloudObjectException] {
      processor.addReader("msgqueue/1/ADDREADER/from=alice&reader=bob/data/file.bin", "alice", "bob", "/data/file.bin")
    }
    assert(err eq writeError)
  }
}
