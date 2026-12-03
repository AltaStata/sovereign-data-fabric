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

import java.util.Set;

/**
 * Single registry of gRPC methods that may run without a Bearer session.
 *
 * <p>Keep this list tight: export/delete and other maintenance RPCs must stay
 * session-gated. Drift here is a security bug.
 */
public final class GrpcBootstrapMethods {
    /**
     * Full method names ({@code package.Service/Method}) that skip auth.
     */
    public static final Set<String> FULL_METHOD_NAMES = Set.of(
            "altastata.v1.AuthService/LoginV2",
            "altastata.v1.AccountSetupService/GenerateKeys",
            "altastata.v1.AccountSetupService/ChangePassword",
            "altastata.v1.AccountSetupService/GetSupportedAccountTypes"
    );

    private GrpcBootstrapMethods() {}

    /**
     * @param fullMethodName full gRPC method path
     * @return true when the method is public bootstrap
     */
    public static boolean isBootstrapMethod(String fullMethodName) {
        return fullMethodName != null && FULL_METHOD_NAMES.contains(fullMethodName);
    }
}
