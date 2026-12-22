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

/*
 * Abstract base class for AWS chunked input streams
 * Based on S3Mock implementation
 */
package com.altastata.s3gateway.util;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

public abstract class AbstractAwsInputStream extends InputStream {
    protected static final byte[] CRLF = "\r\n".getBytes(StandardCharsets.UTF_8);
    protected static final byte[] DELIMITER = ";".getBytes(StandardCharsets.UTF_8);
    protected static final byte[] CHECKSUM_HEADER = "x-amz-checksum-".getBytes(StandardCharsets.UTF_8);
    
    protected long readDecodedLength = 0L;
    protected final InputStream source;
    protected long chunkLength = 0L;
    protected String checksum = null;
    protected int chunks = 0;
    
    /**
     * That's the max chunk buffer size used in the AWS implementation.
     */
    private static final int MAX_CHUNK_SIZE = 256 * 1024;
    private final ByteBuffer byteBuffer = ByteBuffer.allocate(MAX_CHUNK_SIZE);
    protected final long decodedLength;

    /**
     * Constructs AbstractAwsInputStream with specified source and length.
     *
     * @param source source input stream
     * @param decodedLength decoded stream length in bytes
     */
    protected AbstractAwsInputStream(InputStream source, long decodedLength) {
        this.source = new BufferedInputStream(source);
        this.decodedLength = decodedLength;
    }

    /**
     * Closes the underlying source input stream.
     *
     * @throws IOException if any I/O errors occur
     */
    @Override
    public void close() throws IOException {
        source.close();
    }

    /**
     * Reads this stream until the byte sequence was found.
     * Unexpected EOF after any bytes have been buffered fails (truncated chunk header).
     *
     * @param endSequence The byte sequence to look for in the stream. The source stream is read
     *     until the last bytes read are equal to this sequence.
     *
     * @return The bytes read <em>before</em> the end sequence started.
     * @throws IOException on unexpected EOF mid-header, or if the buffer overflows
     */
    protected byte[] readUntil(final byte[] endSequence) throws IOException {
        return readUntil(endSequence, false);
    }

    /**
     * Like {@link #readUntil(byte[])}, but optional trailers may end without the delimiter.
     *
     * @param endSequence delimiter to find
     * @param allowEofWithoutMatch when true, EOF returns empty instead of throwing
     */
    protected byte[] readUntil(final byte[] endSequence, boolean allowEofWithoutMatch) throws IOException {
        byteBuffer.clear();
        while (!endsWith(byteBuffer.asReadOnlyBuffer(), endSequence)) {
            var c = source.read();
            if (c < 0) {
                if (byteBuffer.position() == 0 || allowEofWithoutMatch) {
                    return new byte[0];
                }
                throw new IOException("Unexpected EOF while reading chunk header");
            }

            if (!byteBuffer.hasRemaining()) {
                throw new IOException("Chunk header exceeds maximum buffer size");
            }
            var unsigned = (byte) (c & 0xFF);
            byteBuffer.put(unsigned);
        }

        var result = new byte[byteBuffer.position() - endSequence.length];
        byteBuffer.rewind();
        byteBuffer.get(result);
        return result;
    }

    /**
     * Checks if the active ByteBuffer ends with the specified sequence.
     *
     * @param buffer byte buffer to check
     * @param endSequence target byte sequence pattern
     * @return true if matches
     */
    protected boolean endsWith(final ByteBuffer buffer, final byte[] endSequence) {
        var pos = buffer.position();
        if (pos >= endSequence.length) {
            for (var i = 0; i < endSequence.length; i++) {
                if (buffer.get(pos - endSequence.length + i) != endSequence[i]) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    /**
     * Parses chunk length from hex representation.
     *
     * @param hexLengthBytes hex representation bytes
     */
    protected void setChunkLength(byte[] hexLengthBytes) {
        chunkLength = Long.parseLong(new String(hexLengthBytes, StandardCharsets.UTF_8).trim(), 16);
    }

    /**
     * Extracts checksum algorithm and values from headers.
     *
     * @throws IOException if any I/O errors occur
     */
    protected void extractAlgorithmAndChecksum() throws IOException {
        if (checksum == null) {
            // Trailing checksum headers are optional; tolerate EOF without them.
            readUntil(CHECKSUM_HEADER, true);
            var typeAndChecksum = readUntil(CRLF, true);
            var typeAndChecksumString = new String(typeAndChecksum);
            if (!typeAndChecksumString.isBlank()) {
                var split = typeAndChecksumString.split(":");
                if (split.length >= 2) {
                    checksum = split[1];
                }
            }
        }
    }

    /**
     * Opens the next chunk header when {@code chunkLength == 0}.
     *
     * @return {@code true} if decoded payload bytes remain; {@code false} at clean EOF
     * @throws IOException on truncated headers or decoded-length mismatch
     */
    protected abstract boolean openNextChunk() throws IOException;

    /**
     * Bulk read that fills from the underlying buffered source once a chunk is open,
     * instead of issuing one virtual {@link #read()} per byte.
     */
    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        java.util.Objects.checkFromIndexSize(off, len, b.length);
        if (len == 0) {
            return 0;
        }
        if (chunkLength == 0L && !openNextChunk()) {
            return -1;
        }
        int toRead = (int) Math.min(len, chunkLength);
        int n = source.read(b, off, toRead);
        if (n < 0) {
            throw new IOException("Unexpected EOF while reading chunk payload");
        }
        readDecodedLength += n;
        chunkLength -= n;
        return n;
    }

    /**
     * Verifies that the number of decoded bytes matches the declared decoded length.
     * Must be called when the terminal zero-length chunk has been seen.
     *
     * @throws IOException if a decoded length was declared and does not match what was read
     */
    protected void verifyDecodedLengthAtEof() throws IOException {
        if (decodedLength >= 0 && readDecodedLength != decodedLength) {
            throw new IOException("Decoded content length mismatch");
        }
    }

    /**
     * Resolves the extracted checksum string.
     *
     * @return checksum value
     */
    public String getChecksum() {
        return checksum;
    }
}
