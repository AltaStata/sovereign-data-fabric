/*
 * Copyright (c) 2026 AltaStata Inc. All rights reserved.
 *
 * This software is dual-licensed. It is licensed under the Business Source License 1.1
 * (BSL) for open use and evaluation, with an eventual transition to the Apache 2.0
 * license on the Change Date.
 *
 * PATENT NOTICE: Protected by US Patent No. 10,693,660.
 */

package com.altastata.mcp.tools;

import com.altastata.api.AltaStataFileSystem;
import com.altastata.mcp.policy.McpPolicy;
import com.altastata.mcp.policy.McpPolicyConfig;
import com.altastata.mcp.session.McpAccountSession;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class McpToolRegistryMaxFilesTest {

    private AltaStataFileSystem fs;
    private McpToolRegistry registry;

    @BeforeEach
    void setUp() {
        fs = mock(AltaStataFileSystem.class);
        McpAccountSession session = mock(McpAccountSession.class);
        when(session.requireFileSystem()).thenReturn(fs);
        McpPolicyConfig config = new McpPolicyConfig();
        config.setEnabledTools(List.of("list_files", "list_versions"));
        config.setMaxReadBytes(1024);
        registry = new McpToolRegistry(new McpPolicy(config), session);
    }

    private McpServerFeatures.SyncToolSpecification tool(String name) {
        return registry.enabledTools().stream()
                .filter(spec -> name.equals(spec.tool().name()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing tool " + name));
    }

    @Test
    void listVersionsSchemaAdvertisesMaxFiles() {
        String schema = String.valueOf(tool("list_versions").tool().inputSchema());
        assertTrue(schema.contains("max_files"), schema);
    }

    @Test
    void listFilesSchemaAdvertisesMaxFiles() {
        String schema = String.valueOf(tool("list_files").tool().inputSchema());
        assertTrue(schema.contains("max_files"), schema);
    }

    @Test
    void listVersionsPassesPositiveMaxFilesToFileSystem() {
        when(fs.listCloudFilesVersions(eq("Public/"), eq(true), isNull(), isNull(), eq(2)))
                .thenReturn(Collections.singletonList(
                        new String[] {"Public/a.txt\u2739tag_1", "Public/a.txt\u2739tag_2"}).iterator());

        McpSchema.CallToolResult result = tool("list_versions").call().apply(
                null,
                Map.of(
                        "path_prefix", "Public/",
                        "recursive", true,
                        "max_files", 2));

        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        verify(fs).listCloudFilesVersions(eq("Public/"), eq(true), isNull(), isNull(), eq(2));
        assertTrue(result.content().toString().contains("Public/a.txt"), String.valueOf(result.content()));
    }

    @Test
    void listVersionsTreatsMissingMaxFilesAsUnlimited() {
        when(fs.listCloudFilesVersions(eq("Public/"), eq(true), isNull(), isNull(), isNull()))
                .thenReturn(Collections.emptyIterator());

        McpSchema.CallToolResult result = tool("list_versions").call().apply(
                null,
                Map.of("path_prefix", "Public/"));

        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        ArgumentCaptor<Integer> maxFiles = ArgumentCaptor.forClass(Integer.class);
        verify(fs).listCloudFilesVersions(eq("Public/"), eq(true), isNull(), isNull(), maxFiles.capture());
        assertEquals(null, maxFiles.getValue());
    }

    @Test
    void listFilesPassesMaxFilesToFileSystem() {
        when(fs.listCloudFilesVersions(eq("Public/"), eq(true), isNull(), isNull(), eq(1)))
                .thenReturn(Collections.singletonList(new String[] {"Public/only.txt\u2739tag_1"}).iterator());

        McpSchema.CallToolResult result = tool("list_files").call().apply(
                null,
                Map.of(
                        "root", "Public/",
                        "recursive", true,
                        "max_files", 1));

        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        verify(fs).listCloudFilesVersions(eq("Public/"), eq(true), isNull(), isNull(), eq(1));
    }
}
