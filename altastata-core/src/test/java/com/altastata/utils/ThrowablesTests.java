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

package com.altastata.utils;

import org.junit.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.UndeclaredThrowableException;
import java.net.SocketTimeoutException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class ThrowablesTests {

    @Test
    public void invocationTargetExceptionSurfacesRcapiTimeout() {
        SocketTimeoutException timeout = new SocketTimeoutException("Connect timed out");
        IllegalStateException rcapi = new IllegalStateException(
                "RCAPI POST /users/login failed: Connect timed out", timeout);
        InvocationTargetException wrapped = new InvocationTargetException(rcapi);

        assertEquals("RCAPI POST /users/login failed: Connect timed out",
                Throwables.userFacingMessage(wrapped));
        assertSame(rcapi, Throwables.propagate(wrapped));
        assertTrue(Throwables.rootCause(wrapped) instanceof SocketTimeoutException);
    }

    @Test
    public void nestedWrappersAndBlankMessagesStillSurfaceRcapiText() {
        SocketTimeoutException timeout = new SocketTimeoutException("Connect timed out");
        IllegalStateException rcapi = new IllegalStateException(
                "RCAPI POST /users/login failed: Connect timed out", timeout);
        InvocationTargetException inner = new InvocationTargetException(rcapi);
        UndeclaredThrowableException outer = new UndeclaredThrowableException(inner);

        assertEquals("RCAPI POST /users/login failed: Connect timed out",
                Throwables.userFacingMessage(outer));
        assertEquals("RCAPI POST /users/login failed: Connect timed out",
                Throwables.userFacingMessage(new RuntimeException(null, rcapi)));
    }

    @Test
    public void nullAndEmptyErrorsHaveFallbackText() {
        assertEquals("Unknown error", Throwables.userFacingMessage(null));
        assertEquals("IllegalStateException",
                Throwables.userFacingMessage(new IllegalStateException()));
        SecurityException license = new SecurityException("license expired");
        assertEquals("license expired", Throwables.userFacingMessage(license));
        assertSame(license, Throwables.propagate(license));
    }

    @Test
    public void checkedConstructorFailureBecomesMessageBearingRuntime() {
        Exception checked = new Exception("RCAPI host unreachable");
        InvocationTargetException wrapped = new InvocationTargetException(checked);
        RuntimeException propagated = Throwables.propagate(wrapped);
        assertEquals("RCAPI host unreachable", propagated.getMessage());
        assertSame(checked, propagated.getCause());
    }

    @Test
    public void linkageErrorBecomesMessageBearingRuntime() {
        NoClassDefFoundError missing = new NoClassDefFoundError("com.google.cloud.storage.Storage");
        InvocationTargetException wrapped = new InvocationTargetException(missing);
        RuntimeException propagated = Throwables.propagate(wrapped);
        assertEquals("com.google.cloud.storage.Storage", propagated.getMessage());
        assertSame(missing, propagated.getCause());
    }
}
