/*
 * Copyright (c) 2026 AltaStata Inc. All rights reserved.
 *
 * This software is dual-licensed. It is licensed under the Business Source License 1.1
 * (BSL) for open use and evaluation, with an eventual transition to the Apache 2.0
 * license on the Change Date.
 *
 * PATENT NOTICE: Protected by US Patent No. 10,693,660.
 */

package com.altastata.s3gateway.service;

import com.altastata.api.AltaStataFileSystem;
import com.altastata.utils.Account;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Map;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * LIST Size knobs from account {@code *.user.properties}, plus a mocked latency bench
 * for {@code altastata.s3.list.metadata-fetch-threads}.
 */
class AltaStataS3ServiceListSizeConfigTest {

    private static final Logger logger = LoggerFactory.getLogger(AltaStataS3ServiceListSizeConfigTest.class);

    private static final String BUCKET = "altastata-bucket";
    private static final long CREATE_TIME = 1_700_000_000_000L;
    private static final int KEY_COUNT = 100;
    private static final long ATTR_LATENCY_MS = 10L;

    private AltaStataFileSystem fs;
    private Account account;
    private AltaStataS3Service service;
    private final List<String> storedKeys = new ArrayList<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger maxInFlight = new AtomicInteger();

    @BeforeEach
    void setUp() {
        account = new Account();
        account.addDefaultProps(account.userProps());
        // Measure attr-GET parallelism; size-cache would hide repeat fetches.
        account.userProps().setProperty("altastata.s3.list.size-cache-max-entries", "0");
        fs = mock(AltaStataFileSystem.class);
        when(fs.getAccount()).thenReturn(account);
        service = new AltaStataS3Service(fs);
        storedKeys.clear();
        inFlight.set(0);
        maxInFlight.set(0);

        when(fs.listCloudFilesVersions(eq("data/"), eq(true), any(), any(), any())).thenAnswer(call -> {
            Integer maxFiles = call.getArgument(4);
            List<String[]> listing = new ArrayList<>();
            for (String key : storedKeys) {
                listing.add(new String[] {version(key)});
                if (maxFiles != null && maxFiles > 0 && listing.size() >= maxFiles) {
                    break;
                }
            }
            return listing.iterator();
        });
    }

    private static String version(String key) {
        return key + AltaStataFileSystem.FILE_MARK_SIGN + "tag_" + CREATE_TIME;
    }

    private void store(int count) {
        for (int i = 0; i < count; i++) {
            storedKeys.add(String.format("data/part-%05d.parquet", i));
        }
    }

    private void stubSizeReads(long latencyMs) {
        when(fs.getFileAttributes(any(), anyLong(), any())).thenAnswer(invocation -> {
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            try {
                if (latencyMs > 0) {
                    Thread.sleep(latencyMs);
                }
                return Map.of("size", "42", "eTag", "etag42");
            } finally {
                inFlight.decrementAndGet();
            }
        });
        when(fs.getFileAttribute(any(), anyLong(), eq("size"))).thenReturn("42");
    }

    private S3Service.PaginatedListResult list() {
        return service.listObjectsPaginated(BUCKET, "data/", null, 1000, null);
    }

    private static List<Long> sizes(S3Service.PaginatedListResult page) {
        return page.getObjects().stream().map(S3Service.S3ObjectSummary::getSize).collect(Collectors.toList());
    }

    @Test
    void fetchSizeFalseSkipsAttrGetsAndReturnsZero() {
        store(5);
        account.userProps().setProperty("altastata.s3.list.fetch-size", "false");
        stubSizeReads(0);

        S3Service.PaginatedListResult page = list();

        assertEquals(5, page.getObjects().size());
        assertTrue(sizes(page).stream().allMatch(size -> size == 0L));
        verify(fs, never()).getFileAttributes(any(), anyLong(), any());
    }

    @Test
    void fetchSizeMaxKeysZeroSkipsAttrGets() {
        store(5);
        account.userProps().setProperty("altastata.s3.list.fetch-size-max-keys", "0");
        stubSizeReads(0);

        S3Service.PaginatedListResult page = list();

        assertTrue(sizes(page).stream().allMatch(size -> size == 0L));
        verify(fs, never()).getFileAttributes(any(), anyLong(), any());
    }

    @Test
    void pageOverMaxKeysSkipsAttrGets() {
        store(10);
        account.userProps().setProperty("altastata.s3.list.fetch-size-max-keys", "5");
        stubSizeReads(0);

        S3Service.PaginatedListResult page = list();

        assertEquals(10, page.getObjects().size());
        assertTrue(sizes(page).stream().allMatch(size -> size == 0L));
        verify(fs, never()).getFileAttributes(any(), anyLong(), any());
    }

    @Test
    void fetchSizeTrueReadsAccountConfiguredSizes() {
        store(4);
        account.userProps().setProperty("altastata.s3.list.fetch-size", "true");
        account.userProps().setProperty("altastata.s3.list.fetch-size-max-keys", "2000");
        stubSizeReads(0);

        S3Service.PaginatedListResult page = list();

        assertTrue(sizes(page).stream().allMatch(size -> size == 42L));
        verify(fs, times(4)).getFileAttributes(any(), eq(CREATE_TIME), any());
    }

    @Test
    void defaultMaxKeysAllowsFullGatewayPage() {
        // FIXED_PAGE_SIZE is 1000; default fetch-size-max-keys must be >= that or Size is 0.
        store(10);
        account.userProps().remove("altastata.s3.list.fetch-size-max-keys");
        account.addDefaultProps(account.userProps());
        assertEquals(2000, account.s3ListFetchSizeMaxKeys());
        stubSizeReads(0);

        S3Service.PaginatedListResult page = list();

        assertTrue(sizes(page).stream().allMatch(size -> size == 42L));
        verify(fs, times(10)).getFileAttributes(any(), eq(CREATE_TIME), any());
    }

    @Test
    void metadataFetchThreadsCapsConcurrentAttrReads() throws Exception {
        store(40);
        account.userProps().setProperty("altastata.s3.list.metadata-fetch-threads", "3");
        stubSizeReads(20);

        list();

        assertTrue(maxInFlight.get() <= 3,
                "max in-flight size reads was " + maxInFlight.get() + ", expected <= 3");
        assertTrue(maxInFlight.get() >= 2,
                "expected parallelism to exceed 1, saw maxInFlight=" + maxInFlight.get());
    }

    /**
     * Mocked attr latency bench: wall time should drop as threads rise, and skip-size
     * should be near-instant vs any fetch-size path.
     */
    @Test
    void listSizeFetchPerformanceByThreadCount() {
        store(KEY_COUNT);

        long skipMs = timeListing("fetch-size=false", () -> {
            account.userProps().setProperty("altastata.s3.list.fetch-size", "false");
            account.userProps().setProperty("altastata.s3.list.metadata-fetch-threads", "1");
            stubSizeReads(ATTR_LATENCY_MS);
            S3Service.PaginatedListResult page = list();
            assertTrue(sizes(page).stream().allMatch(size -> size == 0L));
            verify(fs, never()).getFileAttributes(any(), anyLong(), any());
        });

        long oneThreadMs = timeListing("threads=1", () -> {
            resetSizeStubState();
            account.userProps().setProperty("altastata.s3.list.fetch-size", "true");
            account.userProps().setProperty("altastata.s3.list.fetch-size-max-keys", "2000");
            account.userProps().setProperty("altastata.s3.list.metadata-fetch-threads", "1");
            stubSizeReads(ATTR_LATENCY_MS);
            S3Service.PaginatedListResult page = list();
            assertTrue(sizes(page).stream().allMatch(size -> size == 42L));
            assertEquals(1, maxInFlight.get());
        });

        long twentyThreadsMs = timeListing("threads=20", () -> {
            resetSizeStubState();
            account.userProps().setProperty("altastata.s3.list.metadata-fetch-threads", "20");
            stubSizeReads(ATTR_LATENCY_MS);
            S3Service.PaginatedListResult page = list();
            assertTrue(sizes(page).stream().allMatch(size -> size == 42L));
            assertTrue(maxInFlight.get() <= 20);
            assertTrue(maxInFlight.get() >= 10, "maxInFlight=" + maxInFlight.get());
        });

        long hundredThreadsMs = timeListing("threads=100", () -> {
            resetSizeStubState();
            account.userProps().setProperty("altastata.s3.list.metadata-fetch-threads", "100");
            stubSizeReads(ATTR_LATENCY_MS);
            S3Service.PaginatedListResult page = list();
            assertTrue(sizes(page).stream().allMatch(size -> size == 42L));
            assertTrue(maxInFlight.get() <= 100);
            assertTrue(maxInFlight.get() >= 40, "maxInFlight=" + maxInFlight.get());
        });

        String summary = String.format(
                "LIST size bench (%d keys, %dms mocked attr latency): skip=%dms, threads1=%dms, threads20=%dms, threads100=%dms",
                KEY_COUNT, ATTR_LATENCY_MS, skipMs, oneThreadMs, twentyThreadsMs, hundredThreadsMs);
        logger.info(summary);
        System.out.println(summary);

        // Sequential lower bound ≈ N * latency; 20-wide should beat that by a wide margin.
        assertTrue(oneThreadMs >= KEY_COUNT * ATTR_LATENCY_MS * 0.8,
                "threads=1 too fast for sequential mock: " + oneThreadMs + "ms");
        assertTrue(twentyThreadsMs * 5 < oneThreadMs,
                "threads=20 should be much faster than threads=1: " + summary);
        assertTrue(hundredThreadsMs <= twentyThreadsMs * 1.5 + 50,
                "threads=100 should not be slower than threads=20: " + summary);
        assertTrue(skipMs * 20 < oneThreadMs,
                "fetch-size=false should dwarf attr-fetch cost: " + summary);
    }

    private void resetSizeStubState() {
        inFlight.set(0);
        maxInFlight.set(0);
        org.mockito.Mockito.reset(fs);
        when(fs.getAccount()).thenReturn(account);
        when(fs.listCloudFilesVersions(eq("data/"), eq(true), any(), any(), any())).thenAnswer(call -> {
            Integer maxFiles = call.getArgument(4);
            List<String[]> listing = new ArrayList<>();
            for (String key : storedKeys) {
                listing.add(new String[] {version(key)});
                if (maxFiles != null && maxFiles > 0 && listing.size() >= maxFiles) {
                    break;
                }
            }
            return listing.iterator();
        });
    }

    private long timeListing(String label, Runnable action) {
        long start = System.nanoTime();
        action.run();
        long ms = (System.nanoTime() - start) / 1_000_000L;
        logger.info("LIST size config timing [{}]: {}ms (maxInFlight={})", label, ms, maxInFlight.get());
        return ms;
    }
}
