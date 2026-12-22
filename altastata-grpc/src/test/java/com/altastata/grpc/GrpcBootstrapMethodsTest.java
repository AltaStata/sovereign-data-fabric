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

package com.altastata.grpc;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GrpcBootstrapMethodsTest {

    @Test
    void registryContainsExactlyTheFourBootstrapRpcs() {
        assertEquals(Set.of(
                "altastata.v1.AuthService/LoginV2",
                "altastata.v1.AccountSetupService/GenerateKeys",
                "altastata.v1.AccountSetupService/ChangePassword",
                "altastata.v1.AccountSetupService/GetSupportedAccountTypes"
        ), GrpcBootstrapMethods.FULL_METHOD_NAMES);
    }

    @Test
    void isBootstrapMethodMatchesRegistry() {
        for (String method : GrpcBootstrapMethods.FULL_METHOD_NAMES) {
            assertTrue(GrpcBootstrapMethods.isBootstrapMethod(method));
        }
        assertFalse(GrpcBootstrapMethods.isBootstrapMethod("altastata.v1.FileOpsService/CreateFile"));
        assertFalse(GrpcBootstrapMethods.isBootstrapMethod("altastata.v1.AccountSetupService/ExportAccount"));
        assertFalse(GrpcBootstrapMethods.isBootstrapMethod(null));
    }
}
