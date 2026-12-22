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

package com.altastata.custodian;

import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;

/**
 * Resolves a {@link CustodianPolicyHook} when
 * {@code custodian-policy-hook-enabled=true}.
 *
 * <p>Order: programmatic instance, then {@code custodian-policy-hook} class
 * name, then exactly one {@link ServiceLoader} provider. A missing or
 * ambiguous hook is a {@link SecurityException} (fail closed).
 */
public final class CustodianPolicyHooks {

    private CustodianPolicyHooks() {
    }

    /**
     * @param programmatic hook set on the account, or {@code null}
     * @param className value of {@code custodian-policy-hook}, or {@code null}/empty
     * @return a non-null hook
     * @throws SecurityException if no hook can be resolved, more than one
     *     ServiceLoader provider is present, or the configured class is invalid
     */
    public static CustodianPolicyHook resolve(CustodianPolicyHook programmatic, String className) {
        if (programmatic != null) {
            return programmatic;
        }
        if (className != null && className.trim().length() > 0) {
            return instantiate(className.trim());
        }
        return loadFromServiceLoader();
    }

    static CustodianPolicyHook instantiate(String className) {
        try {
            ClassLoader cl = Thread.currentThread().getContextClassLoader();
            if (cl == null) {
                cl = CustodianPolicyHooks.class.getClassLoader();
            }
            Class<?> type = Class.forName(className, true, cl);
            if (!CustodianPolicyHook.class.isAssignableFrom(type)) {
                throw new SecurityException(
                        "custodian-policy-hook class does not implement CustodianPolicyHook: " + className);
            }
            Object instance = type.getDeclaredConstructor().newInstance();
            return (CustodianPolicyHook) instance;
        } catch (SecurityException e) {
            throw e;
        } catch (Exception e) {
            throw new SecurityException("Cannot load custodian-policy-hook " + className + ": " + e.getMessage(), e);
        }
    }

    static CustodianPolicyHook loadFromServiceLoader() {
        ServiceLoader<CustodianPolicyHook> loader = ServiceLoader.load(CustodianPolicyHook.class);
        List<CustodianPolicyHook> found = new ArrayList<CustodianPolicyHook>();
        for (CustodianPolicyHook hook : loader) {
            found.add(hook);
        }
        if (found.isEmpty()) {
            throw new SecurityException(
                    "custodian-policy-hook-enabled=true but no CustodianPolicyHook was found. "
                            + "Set account.setCustodianPolicyHook(...), custodian-policy-hook=<class>, "
                            + "or META-INF/services/com.altastata.custodian.CustodianPolicyHook. "
                            + "The custodian session will not start.");
        }
        if (found.size() > 1) {
            throw new SecurityException(
                    "custodian-policy-hook-enabled=true but " + found.size()
                            + " CustodianPolicyHook ServiceLoader providers were found; provide exactly one.");
        }
        return found.get(0);
    }
}
