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

import org.junit.runner.RunWith
import org.scalatest.funsuite.AnyFunSuite
import org.scalatestplus.junit.JUnitRunner

import java.util.Properties

@RunWith(classOf[JUnitRunner])
class PassthroughUserCreatingHandlerSpec extends AnyFunSuite {

  test("passes properties through unchanged for google-secure") {
    val props = new Properties()
    props.setProperty("accounttype", "google-secure")
    props.setProperty("credentials", "{\"type\":\"service_account\"}")

    val out = new PassthroughUserCreatingHandler(props).enhanceUserPropertiesIfNeeded(null)
    assert(out eq props)
    assert(out.getProperty("accounttype") == "google-secure")
    assert(out.getProperty("credentials").contains("service_account"))
  }
}
