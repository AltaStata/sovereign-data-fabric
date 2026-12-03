/*
 * Copyright (c) 2026 AltaStata Inc. All rights reserved.
 *
 * This software is dual-licensed. It is licensed under the Business Source License 1.1
 * (BSL) for open use and evaluation, with an eventual transition to the Apache 2.0
 * license on the Change Date.
 *
 * PATENT NOTICE: Protected by US Patent No. 10,693,660.
 */

package com.altastata.grpc;

import com.altastata.api.AltaStataFileSystem;
import com.altastata.grpc.proto.ListVersionsRequest;
import com.altastata.grpc.proto.VersionEntry;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FileOpsGrpcServiceListVersionsMaxFilesTest {

    @Test
    void listVersions_passesPositiveMaxFilesToFileSystem() {
        AltaStataFileSystem fs = mock(AltaStataFileSystem.class);
        when(fs.listCloudFilesVersions(eq("Public/"), eq(true), isNull(), isNull(), eq(Integer.valueOf(3))))
                .thenReturn(Collections.singletonList(
                        new String[] {"Public/a.txt\u2739tag_1", "Public/a.txt\u2739tag_2"}).iterator());

        FileOpsGrpcService service = new FileOpsGrpcService(mock(UploadRegistry.class));
        ListVersionsRequest request = ListVersionsRequest.newBuilder()
                .setCloudPathPrefix("Public/")
                .setIncludingSubdirectories(true)
                .setMaxFiles(3)
                .build();

        @SuppressWarnings("unchecked")
        StreamObserver<VersionEntry> observer = mock(StreamObserver.class);

        try (MockedStatic<GrpcServiceUtil> util = mockStatic(GrpcServiceUtil.class)) {
            util.when(GrpcServiceUtil::currentFileSystem).thenReturn(fs);
            service.listVersions(request, observer);
        }

        verify(fs).listCloudFilesVersions(eq("Public/"), eq(true), isNull(), isNull(), eq(Integer.valueOf(3)));
        ArgumentCaptor<VersionEntry> entryCaptor = ArgumentCaptor.forClass(VersionEntry.class);
        verify(observer).onNext(entryCaptor.capture());
        verify(observer).onCompleted();
        List<String> versions = entryCaptor.getValue().getVersionsList();
        assertEquals(2, versions.size());
        assertEquals("Public/a.txt\u2739tag_1", versions.get(0));
    }

    @Test
    void listVersions_treatsZeroMaxFilesAsUnlimited() {
        AltaStataFileSystem fs = mock(AltaStataFileSystem.class);
        when(fs.listCloudFilesVersions(eq("Public/"), eq(true), isNull(), isNull(), isNull()))
                .thenReturn(Collections.emptyIterator());

        FileOpsGrpcService service = new FileOpsGrpcService(mock(UploadRegistry.class));
        ListVersionsRequest request = ListVersionsRequest.newBuilder()
                .setCloudPathPrefix("Public/")
                .setIncludingSubdirectories(true)
                .setMaxFiles(0)
                .build();

        @SuppressWarnings("unchecked")
        StreamObserver<VersionEntry> observer = mock(StreamObserver.class);

        try (MockedStatic<GrpcServiceUtil> util = mockStatic(GrpcServiceUtil.class)) {
            util.when(GrpcServiceUtil::currentFileSystem).thenReturn(fs);
            service.listVersions(request, observer);
        }

        verify(fs).listCloudFilesVersions(eq("Public/"), eq(true), isNull(), isNull(), isNull());
        verify(observer).onCompleted();
    }
}
