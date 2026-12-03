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

import com.altastata.api.AltaStataFileSystem;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;

public final class GrpcServiceUtil {
    /**
     * Private constructor to prevent instantiation of static helper class.
     */
    private GrpcServiceUtil() {}

    /**
     * Body for a unary RPC that needs the authenticated {@link AltaStataFileSystem}.
     *
     * @param <T> response message type
     */
    @FunctionalInterface
    public interface FileSystemRpcAction<T> {
        /**
         * @param fs authenticated filesystem
         * @return response to send, or {@code null} when the action already wrote to the observer
         */
        T run(AltaStataFileSystem fs) throws Exception;
    }

    /**
     * Body for a unary RPC that needs only the authenticated {@link Session}.
     *
     * @param <T> response message type
     */
    @FunctionalInterface
    public interface SessionRpcAction<T> {
        /**
         * @param session authenticated session
         * @return response to send, or {@code null} when the action already wrote to the observer
         */
        T run(Session session) throws Exception;
    }

    /**
     * Resolves {@link #currentFileSystem()}, runs {@code action}, and maps unexpected
     * failures to {@link Status#INTERNAL}. {@link StatusRuntimeException} passes through.
     *
     * <p>When {@code action} returns non-null, this helper sends {@code onNext} +
     * {@code onCompleted}. Return {@code null} only when the action already completed
     * the observer (rare; prefer returning a message).
     *
     * @param responseObserver unary response observer
     * @param errorPrefix prefix for INTERNAL descriptions (e.g. {@code "Create file failed"})
     * @param action RPC body
     * @param <T> response type
     */
    public static <T> void runWithFileSystem(
            StreamObserver<T> responseObserver,
            String errorPrefix,
            FileSystemRpcAction<T> action) {
        AltaStataFileSystem fs;
        try {
            fs = currentFileSystem();
        } catch (Exception e) {
            responseObserver.onError(e);
            return;
        }
        try {
            T result = action.run(fs);
            if (result != null) {
                responseObserver.onNext(result);
                responseObserver.onCompleted();
            }
        } catch (StatusRuntimeException e) {
            responseObserver.onError(e);
        } catch (Exception e) {
            responseObserver.onError(Status.INTERNAL
                    .withDescription(errorPrefix + ": " + e.getMessage())
                    .asRuntimeException());
        }
    }

    /**
     * Resolves {@link #currentSession()}, runs {@code action}, and maps unexpected
     * failures to {@link Status#INTERNAL}. {@link StatusRuntimeException} passes through.
     *
     * @param responseObserver unary response observer
     * @param errorPrefix prefix for INTERNAL descriptions
     * @param action RPC body
     * @param <T> response type
     */
    public static <T> void runWithSession(
            StreamObserver<T> responseObserver,
            String errorPrefix,
            SessionRpcAction<T> action) {
        Session session;
        try {
            session = currentSession();
        } catch (Exception e) {
            responseObserver.onError(e);
            return;
        }
        try {
            T result = action.run(session);
            if (result != null) {
                responseObserver.onNext(result);
                responseObserver.onCompleted();
            }
        } catch (StatusRuntimeException e) {
            responseObserver.onError(e);
        } catch (Exception e) {
            responseObserver.onError(Status.INTERNAL
                    .withDescription(errorPrefix + ": " + e.getMessage())
                    .asRuntimeException());
        }
    }
    /**
     * Resolves the current GrpcUserData on the active gRPC Context, throwing unauthenticated if missing.
     *
     * @return current authenticated user data
     */
    public static GrpcUserData currentUserData() {
        GrpcUserData userData = GrpcGatewayAuthContext.USER_DATA.get(Context.current());
        if (userData == null) {
            throw unauthenticated("No authenticated user context");
        }
        return userData;
    }

    /**
     * Resolves the current AltaStataFileSystem context instance, throwing a failed precondition if missing.
     *
     * @return current active filesystem
     */
    public static AltaStataFileSystem currentFileSystem() {
        GrpcUserData userData = currentUserData();
        AltaStataFileSystem fs = userData.getAltaStataFileSystem();
        if (fs == null) {
            throw failedPrecondition("User is not initialized. Call setPassword first.");
        }
        return fs;
    }

    /**
     * Resolves the current Session context instance, throwing unauthenticated if missing.
     *
     * @return current active session
     */
    public static Session currentSession() {
        Session session = GrpcGatewayAuthContext.SESSION.get(Context.current());
        if (session == null) {
            throw unauthenticated("No authenticated session context");
        }
        return session;
    }

    /**
     * Builds a standard gRPC StatusRuntimeException for unauthenticated errors.
     *
     * @param message error description
     * @return unauthenticated exception
     */
    public static StatusRuntimeException unauthenticated(String message) {
        return Status.UNAUTHENTICATED.withDescription(message).asRuntimeException();
    }

    /**
     * Builds a standard gRPC StatusRuntimeException for failed preconditions.
     *
     * @param message error description
     * @return failed precondition exception
     */
    public static StatusRuntimeException failedPrecondition(String message) {
        return Status.FAILED_PRECONDITION.withDescription(message).asRuntimeException();
    }

    /**
     * Builds a standard gRPC StatusRuntimeException for permission denied.
     *
     * @param message error description
     * @return permission denied exception
     */
    public static StatusRuntimeException permissionDenied(String message) {
        return Status.PERMISSION_DENIED.withDescription(message).asRuntimeException();
    }

    /**
     * Normalizes and validates path syntax constraints to block directory traversals or redundant slashes.
     *
     * @param path target path to check
     */
    public static void validatePath(String path) {
        if (path != null && (path.contains("..") || path.contains("//") || path.contains("./"))) {
            throw Status.INVALID_ARGUMENT.withDescription("Invalid path structure").asRuntimeException();
        }
    }
}
