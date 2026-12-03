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

package com.altastata.s3gateway.controller;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.altastata.s3gateway.service.S3Service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class S3ControllerMultipartXmlTest {

    private final S3Controller controller = new S3Controller();

    @Test
    void parsesOneLineNamespacedCompleteRequest() {
        String xml = """
                <CompleteMultipartUpload xmlns="http://s3.amazonaws.com/doc/2006-03-01/"><Part><PartNumber>1</PartNumber><ETag>"one"</ETag></Part><Part><PartNumber>2</PartNumber><ETag>"two"</ETag></Part></CompleteMultipartUpload>
                """;

        List<S3Service.CompletedPartInfo> parts = controller.parseCompleteMultipartRequest(xml);

        assertEquals(2, parts.size());
        assertEquals(1, parts.get(0).getPartNumber());
        assertEquals("\"one\"", parts.get(0).getEtag());
        assertEquals(2, parts.get(1).getPartNumber());
        assertEquals("\"two\"", parts.get(1).getEtag());
    }

    @Test
    void rejectsDoctypeAndMissingParts() {
        assertThrows(IllegalArgumentException.class, () -> controller.parseCompleteMultipartRequest(
                "<!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]>"
                        + "<CompleteMultipartUpload><Part><PartNumber>1</PartNumber><ETag>&e;</ETag></Part>"
                        + "</CompleteMultipartUpload>"));
        assertThrows(IllegalArgumentException.class, () -> controller.parseCompleteMultipartRequest(
                "<CompleteMultipartUpload/>"));
    }
}
