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

package com.altastata.s3gateway.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class S3XmlUtilsTest {

    @Test
    void escapeXmlHandlesNullAndSpecialChars() {
        assertEquals("", S3XmlUtils.escapeXml(null));
        assertEquals("&amp;&lt;&gt;&quot;&apos;", S3XmlUtils.escapeXml("&<>\"'"));
    }

    @Test
    void secureBuilderRejectsDoctype() throws Exception {
        String xml = "<!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><a>&xxe;</a>";
        var builder = S3XmlUtils.newSecureDocumentBuilder();
        assertThrows(Exception.class, () ->
                builder.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void secureBuilderParsesSimpleXml() throws Exception {
        String xml = "<Tagging><TagSet><Tag><Key>a</Key><Value>b</Value></Tag></TagSet></Tagging>";
        var doc = S3XmlUtils.newSecureDocumentBuilder()
                .parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        assertNotNull(doc.getDocumentElement());
        assertEquals("Tagging", doc.getDocumentElement().getTagName());
    }
}
