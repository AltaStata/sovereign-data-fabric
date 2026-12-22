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

/**
 * Metadata-only view of an {@code ADDREADER} request presented to
 * {@link CustodianPolicyHook}. The hook never receives plaintext file bytes.
 */
public final class CustodianAddReaderRequest {

    private final String from;
    private final String reader;
    private final String objectPath;
    private final String dataOwner;

    /**
     * @param from user who requested the share
     * @param reader user who would receive read access
     * @param objectPath versioned storage object path
     * @param dataOwner owner of the encrypted file data
     */
    public CustodianAddReaderRequest(String from, String reader, String objectPath, String dataOwner) {
        this.from = from;
        this.reader = reader;
        this.objectPath = objectPath;
        this.dataOwner = dataOwner;
    }

    /** User who sent the {@code ADDREADER} change. */
    public String getFrom() {
        return from;
    }

    /** User who would be added as a reader. */
    public String getReader() {
        return reader;
    }

    /** Versioned storage object path of the file being shared. */
    public String getObjectPath() {
        return objectPath;
    }

    /** Data owner of the file (ciphertext stays with this user). */
    public String getDataOwner() {
        return dataOwner;
    }
}
