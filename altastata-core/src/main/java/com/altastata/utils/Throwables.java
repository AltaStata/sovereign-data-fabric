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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.UndeclaredThrowableException;

/**
 * Unwraps reflective wrappers so login / UI can show the real RCAPI or cloud error.
 * {@link InvocationTargetException#getMessage()} is typically {@code null}.
 */
public final class Throwables {

    private Throwables() {
    }

    public static Throwable rootCause(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 16) {
            Throwable next = current.getCause();
            if (next == null || next == current) {
                return current;
            }
            current = next;
            depth++;
        }
        return error;
    }

    public static String userFacingMessage(Throwable error) {
        if (error == null) {
            return "Unknown error";
        }
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 16) {
            String message = current.getMessage();
            boolean wrapper = current instanceof InvocationTargetException
                    || current instanceof UndeclaredThrowableException;
            if (!wrapper && message != null && !message.trim().isEmpty()) {
                return message;
            }
            Throwable next = current.getCause();
            if (next == null || next == current) {
                break;
            }
            current = next;
            depth++;
        }
        Throwable root = rootCause(error);
        return root.getClass().getSimpleName();
    }

    public static RuntimeException propagate(Throwable error) {
        Throwable cause = error;
        if ((error instanceof InvocationTargetException
                || error instanceof UndeclaredThrowableException)
                && error.getCause() != null) {
            cause = error.getCause();
        }
        if (cause instanceof RuntimeException) {
            return (RuntimeException) cause;
        }
        if (cause instanceof Error) {
            if (cause instanceof LinkageError) {
                return new IllegalStateException(userFacingMessage(cause), cause);
            }
            throw (Error) cause;
        }
        String message = userFacingMessage(cause);
        return new IllegalStateException(message, cause);
    }
}
