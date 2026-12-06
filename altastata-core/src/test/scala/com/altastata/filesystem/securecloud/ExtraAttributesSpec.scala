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

import com.altastata.api.AltaStataFileSystem.OperationState
import com.altastata.api.CloudFileOperationStatus
import com.altastata.filesystem.RetrieveCloudObjectException
import com.altastata.filesystem.common.{CloudFile, VersionAttributes}
import com.altastata.utils.{Account, DataChannel}
import io.circe.generic.auto._
import io.circe.parser.decode
import io.circe.syntax._
import org.junit.runner.RunWith
import org.mockito.Mockito.{RETURNS_DEEP_STUBS, mock, when}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatestplus.junit.JUnitRunner

import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue}
import scala.collection.JavaConverters._
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext}
import scala.util.{Success, Try}

/** `extraAttributes` on catalog metadata: declare at create, skip undeclared cloud GETs. */
@RunWith(classOf[JUnitRunner])
class ExtraAttributesSpec extends AnyFunSuite {

  private val OWNER = "owner"
  private val CUSTODIAN = "custodian"
  private val CREATE_TIME = 1000L
  private val EMPTY_MD5 = "d41d8cd98f00b204e9800998ecf8427e"

  private def newAccount(): Account = {
    val account = mock(classOf[Account], RETURNS_DEEP_STUBS)
    when(account.MY_USER).thenReturn(OWNER)
    when(account.CUSTODIAN_USER).thenReturn(CUSTODIAN)
    when(account.compressPattern).thenReturn("(.*\\.compressed)")
    account
  }

  private class InMemoryModel(implicit account: Account) extends SecureCloudFileSystemModel {
    val catalog = new ConcurrentHashMap[String, StorageObjectMetadata]()
    val attributes = new ConcurrentHashMap[String, String]()
    val attributeGets = new ConcurrentLinkedQueue[String]()
    val events = new ConcurrentLinkedQueue[String]()
    val shared = new ConcurrentLinkedQueue[(String, StorageObjectMetadata)]()

    def put(record: StorageObjectMetadata, values: (String, String)*): Unit = {
      catalog.put(record.getObjectPath, record)
      values.foreach { case (name, value) => attributes.put(attributeKey(record, name), value) }
    }

    def attribute(record: StorageObjectMetadata, name: String): Option[String] =
      Option(attributes.get(attributeKey(record, name)))

    private def attributeKey(record: StorageObjectMetadata, name: String) =
      record.storageAttrs.dataAttributesLocator + "/" + name

    override def retrieveCloudFileMetadata(userId: String, path: String)(implicit ec: ExecutionContext, account: Account): Try[StorageObjectMetadata] =
      Try(Option(catalog.get(path)).map(_.copy()).getOrElse(throw new FileNotFoundException(path)))

    override def storeCloudFileMetadata(record: StorageObjectMetadata)(implicit ec: ExecutionContext, account: Account): Try[String] = Try {
      catalog.put(record.getObjectPath, record.copy())
      events.add("metadata:" + record.getObjectPath)
      record.getObjectPath
    }

    override def deleteCloudFileMetadata(path: String)(implicit ec: ExecutionContext, account: Account): Try[Unit] =
      Try { catalog.remove(path); () }

    override def retrieveCloudFileDataAttribute(record: StorageObjectMetadata, name: String, trustCachedSize: Boolean)(implicit ec: ExecutionContext, account: Account): Try[String] = Try {
      attributeGets.add(name)
      attribute(record, name).getOrElse(
        throw RetrieveCloudObjectException(attributeKey(record, name), new FileNotFoundException(name)))
    }

    override def storeCloudFileDataAttribute(record: StorageObjectMetadata, value: String, name: String)(implicit ec: ExecutionContext, account: Account): Try[Unit] =
      Try { attributes.put(attributeKey(record, name), value); () }

    override def deleteCloudFileDataAttribute(record: StorageObjectMetadata, name: String)(implicit ec: ExecutionContext, account: Account): Try[Unit] =
      Try { attributes.remove(attributeKey(record, name)); () }

    override def signString(str: String)(implicit account: Account): String = "signature"
    override def checkIfMetadataIsSignedByMyself(record: StorageObjectMetadata)(implicit account: Account): Unit = ()
    override def createCloudFileCheckpoint(objectPath: String)(implicit ec: ExecutionContext, account: Account): Try[Unit] = Success(())
    override def deleteCloudFileCheckpoint(objectPath: String)(implicit ec: ExecutionContext, account: Account): Try[Unit] = Success(())
    override def storeCloudFileContent(localSource: DataChannel, record: StorageObjectMetadata)(cloudFile: CloudFile, status: CloudFileOperationStatus)(implicit account: Account): scala.collection.Iterable[Long] = Nil
    override def shareCloudFileMetadataRequest(userId: String, record: StorageObjectMetadata)(implicit ec: ExecutionContext, account: Account): Try[Unit] = Try {
      shared.add((userId, record.copy()))
      events.add("share:" + userId)
      ()
    }
    override def deleteSharedCloudFileMetadataRequest(userId: String, record: StorageObjectMetadata)(implicit ec: ExecutionContext, account: Account): Try[Unit] = Success(())
    override def sendAccessConfigChange(accessManager: String, prefix: String, objectPath: String)(implicit ec: ExecutionContext, account: Account): Unit = ()
  }

  private def record(path: String, extras: Option[List[String]]): StorageObjectMetadata =
    StorageObjectMetadata(
      metadataVersion = "v1.0",
      metadataSignature = Some("signature"),
      fileAttrs = FileAttrs(path, OWNER, CREATE_TIME, CREATE_TIME.toString),
      encryptionAttrs = EncryptionAttrs("AES-256-GCM", "a2V5", ""),
      storageAttrs = StorageAttrs(OWNER, "data-locator", false, OWNER, "attributes/" + path),
      extraAttributes = extras
    )

  private def cloudFile(path: String)(implicit account: Account): CloudFile = {
    val file = new CloudFile(path, false)
    file.addVersion(new VersionAttributes(file, CREATE_TIME, account))
    file
  }

  private def read(model: InMemoryModel, file: CloudFile, names: String*) =
    model.getDataAttributesForCloudFile(file, CREATE_TIME, names.asJava)

  test("old metadata without the field decodes as None") {
    val oldJson =
      """{"metadataVersion":"v1.0","metadataSignature":"signature",
        |"fileAttrs":{"filePath":"data/file.bin","tag":"owner","createdTime":1000,"version":"1000"},
        |"encryptionAttrs":{"encryptionAlgorithm":"AES-256-GCM","encryptedAESKey":"a2V5","encryptedAESIV":""},
        |"storageAttrs":{"dataOwner":"owner","dataLocator":"data-locator","isCompressed":false,
        |"accessManager":"owner","dataAttributesLocator":"attributes/data/file.bin"},
        |"authorityAttrs":null}""".stripMargin
    assert(decode[StorageObjectMetadata](oldJson).toOption.get.extraAttributes === None)
  }

  test("None: extras are stubs, not fetched from cloud") {
    implicit val account: Account = newAccount()
    val model = new InMemoryModel
    model.put(record("data/file.bin", None), "size" -> "5", "readers" -> OWNER, "eTag" -> "abc")

    val values = read(model, cloudFile("data/file.bin"), "size", "eTag")
    assert(values.get("size") === "5")
    assert(values.get("eTag") === EMPTY_MD5)
    assert(model.attributeGets.asScala.toList === List("size"))
  }

  test("Some(list): only listed extras are fetched") {
    implicit val account: Account = newAccount()
    val model = new InMemoryModel
    model.put(record("data/file.bin", Some(List("eTag"))), "size" -> "5", "eTag" -> "abc", "s3metadata" -> "{}")

    val values = read(model, cloudFile("data/file.bin"), "size", "eTag", "s3metadata")
    assert(values.get("eTag") === "abc")
    assert(values.get("s3metadata") === null)
    assert(model.attributeGets.asScala.toSet === Set("size", "eTag"))
  }

  test("set rejects undeclared extras; declared stores without catalog rewrite") {
    implicit val account: Account = newAccount()
    val model = new InMemoryModel
    val file = record("data/file.bin", Some(List("eTag")))
    model.put(file, "size" -> "5", "readers" -> OWNER)

    intercept[IllegalArgumentException](
      model.setDataAttributeForCloudFile(cloudFile("data/file.bin"), CREATE_TIME, "s3metadata", "{}"))
    model.setDataAttributeForCloudFile(cloudFile("data/file.bin"), CREATE_TIME, "eTag", "abc")
    assert(model.attribute(file, "eTag") === Some("abc"))
    assert(!model.events.asScala.exists(_.startsWith("metadata:")))
  }

  test("create stores the list once before custodian share") {
    implicit val account: Account = newAccount()
    val model = new InMemoryModel
    val file = cloudFile("s3/object.bin")

    val status = model.storeByteBufferToCloudFile(
      ByteBuffer.wrap("hello".getBytes("UTF-8")), file, true, java.util.Arrays.asList("eTag"))

    assert(status.getOperationState === OperationState.DONE)
    val stored = model.catalog.get(file.getLastCloudObjectPathIncludingVersion)
    assert(stored.extraAttributes === Some(List("eTag")))
    assert(model.events.asScala.toList === List("metadata:" + stored.getObjectPath, "share:" + CUSTODIAN))
    assert(model.shared.asScala.head._2.extraAttributes === Some(List("eTag")))
  }

  test("rename keeps the list and copies listed attrs only") {
    implicit val account: Account = newAccount()
    val model = new InMemoryModel
    val oldRecord = record("old/file.bin", Some(List("eTag")))
    model.put(oldRecord, "size" -> "5", "readers" -> OWNER, "eTag" -> "abc")

    val status = Await.result(
      model.renameCloudFileVersionsFuture("old", "new", null)(cloudFile("old/file.bin")), 30.seconds).head

    assert(status.getOperationState === OperationState.DONE, s"error: ${status.getError}")
    val renamed = model.catalog.get(record("new/file.bin", None).getObjectPath)
    assert(renamed.extraAttributes === Some(List("eTag")))
    assert(model.attribute(renamed, "eTag") === Some("abc"))
  }

  test("whole-object delete removes only known attrs") {
    implicit val account: Account = newAccount()
    implicit val ec: ExecutionContext = ExecutionContext.global
    val model = new InMemoryModel
    val declared = record("data/declared.bin", Some(List("eTag")))
    model.put(declared, "size" -> "5", "readers" -> OWNER, "eTag" -> "abc", "s3metadata" -> "{}")

    model.deleteKnownCloudFileDataAttributes(declared)

    assert(model.knownDataAttributes(declared) === List("size", "readers", "eTag"))
    assert(model.attribute(declared, "eTag").isEmpty)
    assert(model.attribute(declared, "s3metadata") === Some("{}"))
  }
}
