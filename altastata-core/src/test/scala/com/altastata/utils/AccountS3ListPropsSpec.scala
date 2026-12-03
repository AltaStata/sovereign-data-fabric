/*
 * Copyright (c) 2026 AltaStata Inc. All rights reserved.
 *
 * This software is dual-licensed. It is licensed under the Business Source License 1.1
 * (BSL) for open use and evaluation, with an eventual transition to the Apache 2.0
 * license on the Change Date.
 *
 * PATENT NOTICE: Protected by US Patent No. 10,693,660.
 */

package com.altastata.utils

import org.junit.runner.RunWith
import org.scalatest.funsuite.AnyFunSuite
import org.scalatestplus.junit.JUnitRunner

/** `altastata.s3.list.*` knobs in `*.user.properties` (defaults + overrides). */
@RunWith(classOf[JUnitRunner])
class AccountS3ListPropsSpec extends AnyFunSuite {

  private def accountWithDefaults(): Account = {
    val account = new Account()
    account.addDefaultProps(account.userProps)
    account
  }

  test("addDefaultProps sets altastata.s3.list.* defaults") {
    val account = accountWithDefaults()
    assert(account.userProps.getProperty("altastata.s3.list.fetch-size") === "true")
    assert(account.userProps.getProperty("altastata.s3.list.fetch-size-max-keys") === "2000")
    assert(account.userProps.getProperty("altastata.s3.list.metadata-fetch-threads") === "100")
    assert(account.userProps.getProperty("altastata.s3.list.size-cache-max-entries") === "10000")
    assert(account.userProps.getProperty("cache-ttl-ms") === "0")
    assert(account.s3ListFetchSize)
    assert(account.s3ListFetchSizeMaxKeys === 2000)
    assert(account.s3ListMetadataFetchThreads === 100)
    assert(account.s3ListSizeCacheMaxEntries === 10000L)
    assert(account.cacheTtlMs === 0L)
  }

  test("cacheTtlMs parses override and clamps negative to zero") {
    val account = accountWithDefaults()
    account.userProps.setProperty("cache-ttl-ms", "60000")
    assert(account.cacheTtlMs === 60000L)
    account.userProps.setProperty("cache-ttl-ms", "-1")
    assert(account.cacheTtlMs === 0L)
  }

  test("addDefaultProps does not overwrite existing altastata.s3.list.* values") {
    val account = new Account()
    account.userProps.setProperty("altastata.s3.list.fetch-size", "false")
    account.userProps.setProperty("altastata.s3.list.fetch-size-max-keys", "0")
    account.userProps.setProperty("altastata.s3.list.metadata-fetch-threads", "50")
    account.addDefaultProps(account.userProps)

    assert(!account.s3ListFetchSize)
    assert(account.s3ListFetchSizeMaxKeys === 0)
    assert(account.s3ListMetadataFetchThreads === 50)
  }

  test("getters parse overrides from userProps") {
    val account = accountWithDefaults()
    account.userProps.setProperty("altastata.s3.list.fetch-size", "false")
    account.userProps.setProperty("altastata.s3.list.fetch-size-max-keys", "42")
    account.userProps.setProperty("altastata.s3.list.metadata-fetch-threads", "200")

    assert(!account.s3ListFetchSize)
    assert(account.s3ListFetchSizeMaxKeys === 42)
    assert(account.s3ListMetadataFetchThreads === 200)
  }

  test("invalid values fall back to defaults; threads and max-keys are clamped") {
    val account = new Account()
    account.userProps.setProperty("altastata.s3.list.fetch-size", "not-a-boolean")
    account.userProps.setProperty("altastata.s3.list.fetch-size-max-keys", "nope")
    account.userProps.setProperty("altastata.s3.list.metadata-fetch-threads", "nope")
    assert(account.s3ListFetchSize)
    assert(account.s3ListFetchSizeMaxKeys === 2000)
    assert(account.s3ListMetadataFetchThreads === 100)

    account.userProps.setProperty("altastata.s3.list.fetch-size-max-keys", "-3")
    account.userProps.setProperty("altastata.s3.list.metadata-fetch-threads", "0")
    assert(account.s3ListFetchSizeMaxKeys === 0)
    assert(account.s3ListMetadataFetchThreads === 1)
  }
}
