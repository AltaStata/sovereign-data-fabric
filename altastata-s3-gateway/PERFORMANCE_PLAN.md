# S3 Gateway — performance plan

Goal: the S3 layer should add no noticeable latency on top of direct
`AltaStataFileSystem` calls. The cost is not the S3 protocol itself but redundant
sequential cloud round trips and request serialization inside the gateway.

Branch: `perf/s3-gateway-fewer-cloud-calls`.

## Baseline (warm core cache)

`AltaStataCaches` (Caffeine, 280 MiB per account) caches the ciphertext of object
metadata, `eTag`, `s3metadata`, and chunk 0 of single-chunk files. **Not cached:**
directory listing (`listCloudFiles`), the `size` attribute (always fetched fresh unless
`trustCachedSize`), and missing attributes (no negative cache). Metadata decryption
(RSA/PQC; a network call in HSM mode) runs on every cache hit.

A single `GET /bucket/key` today:

| Call | Listing | `size` from cloud |
|---|---|---|
| `objectExists` in `getObject` | 1 | 1 |
| `objectExists` in `retrieveAndReturnObject` | 1 | 1 |
| `getObjectETag` | 1 | — |
| `getObjectMetadata` | 1 | — |
| `getObjectSize` | 1 | 1 |
| opening `AltaStataChunkedInputStream` | 1 | 1 |
| **Total** | **6** | **4** |

About 10 sequential network requests and about 6 asymmetric decryptions before the first
byte. HEAD is about 8 requests. A ranged GET (boto3 `download_file`, Spark) repeats all of
this for every 8 MB piece.

## Phase 1 — gateway only, low risk (implemented; unit tests pass, not yet measured against a real cloud)

1. **Resolve the object once per request.** New `S3Service.getObjectInfo(bucket, key)`:
   one listing, then the exact latest version, then
   `getFileAttributes(versionedPath, createTime, [size, eTag, s3metadata])`. The versioned
   path takes the core fast path with no second listing, and core reads the attributes in
   parallel. GET, HEAD, and Range use this result instead of five separate calls.
2. **Open the stream on the resolved version:** `snapshotTime = createTime` of that version,
   `trustCachedSize = true` (`size` was just read fresh in the same request).
3. **Listing:** read `size` for each key through the fast path using the version string that
   the listing already returned, instead of a listing per key.
4. **Remove `synchronized`** from `performSignatureValidation`. Every request currently goes
   through one controller-wide lock.
5. **`@ExecuteOn(TaskExecutors.BLOCKING)`** on object GET/HEAD, bucket listing, DELETE, and
   POST, so blocking cloud calls do not occupy the Netty event loop.
6. **Header and signature logs move to `debug`.** Today every header, including
   `Authorization`, is logged at INFO, which is also a security problem.

Expected: GET goes from about 10 network requests to about 2 (listing + `size`), HEAD from
about 8 to about 2.

### Phase 1 risks and how they are handled

| Risk | Mitigation |
|---|---|
| The `getFileAttributes` fast path throws NPE when `createTime == null` (`CloudFile.getBestMatchingVersionAttributes(long)` takes a primitive) | Always pass `createTime` parsed from the version string |
| The old `getFileAttribute(key)` took the **first** prefix-listing result: for `a/b` it could return `a/b.txt` | The new resolver requires an **exact** key match, like `resolveExactLatestVersion`. Behavior changes toward correctness: a missing `a/b` now returns 404 |
| Listing order is not guaranteed (paths may be encrypted), so the exact-key search may scan every file under the prefix | The current stream open (`toList.last`) already does this; for a normal file with no prefix siblings it is one entry. Tracked for Phase 3 |
| Race: a new version appears between resolving and opening the stream | The stream opens at the resolved version's `createTime`, so headers and body now come from the same version (today they can come from different versions) |
| `trustCachedSize=true` when Caffeine evicted the entry | Core then fetches `size` fresh itself, so correctness holds |
| `MockS3ServiceSimple` (test mode) does not implement the new method | The default implementation in `S3Service` builds `ObjectInfo` from the existing abstract methods |
| Removing `synchronized` | `AwsGeneralSigV4Validator` is immutable (only `final` fields) and `issuedCredentialsUserData` is a `ConcurrentHashMap`; there is no shared mutable state |
| ETag format differed between GET (no quotes) and HEAD/Range (quoted) | Found by the E2E run: GET now quotes it too, as S3 does |
| Suffix ranges (`bytes=-N`) returned 400 and an end past EOF was rejected | Found by the E2E run: suffix ranges are supported and the end is clamped to the last byte (RFC 7233) |

## Concurrency: what can still make requests wait on each other

After Phase 1 there are no locks shared between requests in the gateway. The
`synchronized` modifiers on `performSignatureValidation`, `AwsGeneralSigV4Validator`
(per access key), and `AwsSigV4Calculator` (static, i.e. one lock for all users) were
removed. None of them guarded shared state: `Mac` is created per call and the validator
has only `final` fields. On Java 17, `@ExecuteOn(BLOCKING)` runs on Micronaut's unbounded
I/O pool, so the gateway itself imposes no thread cap.

The remaining limits are the process-wide pools in core (`OpsExecutors`, one per JVM, shared
by all accounts and by gRPC/Py4J in the same process):

| Pool | Size | Used by the gateway for | Effect under load |
|---|---|---|---|
| `ecFastFileOps` | 200 | parallel attribute reads (`getFileAttributes`) | Above ~200 concurrent attribute reads, requests queue |
| `ecChunkRetrieveOps` | 64, FIFO | streamed GET: 6 chunks per stream per batch | ~10 large downloads run at full width; the rest queue. The SRPT dispatcher (small files first) is only used by bulk download, not by streams |
| `ecChunkStoreOps` | 64 | PUT stream: up to 8 in-flight chunks per stream | ~8 large uploads saturate it |

These caps are deliberate (they bound memory: 64 × 8 MiB) and are not deadlocks. Measure
before raising them.

Known blocking issues that remain:

- **Multipart (fixed).** Previously part N blocked its request thread, holding the part in
  memory, until part N-1 was written, with an unbounded `await()` that abort never woke, so
  abandoned uploads leaked threads and memory forever. Now:
  - an early part is buffered (up to 256 MiB per upload, admitted before the body is read) and
    acknowledged immediately; whichever request delivers the next expected part appends it and
    drains consecutive buffered parts, one writer at a time;
  - abort wakes everything, drops buffered parts, and waits up to 60 s for an in-progress write;
  - buffer waits (10 min) and complete (30 min) are bounded;
  - a gap in part numbers fails `CompleteMultipartUpload` with 400 instead of hanging;
  - re-upload of an already written part with the same size returns its ETag (client retry);
    with a different size it is rejected (the append-only file cannot replace it);
  - a write failure is recorded and returned by later parts and by complete.

  Parts are still **appended** in order through one `AltaStataChunkedOutputStream`, so one upload's
  throughput is bounded by that stream (see Phase 3).
- **Concurrent PUTs to the same key are not coordinated** (core still has no
  cross-writer lock in `AltaStataChunkedOutputStream`). Different keys are independent.

## Phase 2 — gateway, medium risk (implemented; unit tests and the GCP E2E pass, see Verification)

Branch: `perf/s3-gateway-stream-range`. The only core change is the look-ahead limit in item 2.

1. **Stream Range responses.** A ranged GET no longer builds the range in a `byte[]`
   (`getBuffer`). `AltaStataS3Service.getObjectRangeStream` opens the core stream at the range
   start on the version resolved by `getObjectInfo` (`trustCachedSize = true`) and cuts it at
   the range length (`BoundedInputStream`); the controller returns it as a `StreamedFile` with
   206, `Content-Range`, an explicit `Content-Length`, and the same quoted ETag as HEAD. Memory
   per ranged request is the core chunk window instead of the range size, and ranges over
   2 GiB (previously rejected) work. Parsing, suffix ranges, clamping, and 416 are unchanged.
2. **Read-ahead (prefetch).** The plan item was written before the sliding window landed in
   core (`c212214d`): the stream already fetches up to `window − 1` chunks ahead for every
   consumer, and the gateway already used a window of 6, so there was nothing to switch on.
   What was missing:
   - the gateway window is now a flag, `altastata.s3.read-ahead-chunks` (default 6, i.e.
     unchanged; 1 disables look-ahead; each chunk in the window is 8 MiB of heap per open stream);
   - a ranged read fetched up to `window − 1` chunks **past the end of the range**: entering the
     last chunk of a 64 MiB Spark range scheduled 5 more chunks (40 MiB) that nobody read. The
     gateway now tells core the range length (`getFileInputStream(..., length)` →
     `AltaStataChunkedInputStream.limitLookAhead`), and look-ahead stops at the last chunk of the
     range. Callers that do not pass a length (full GET, gRPC, Py4J, Hadoop) behave as before.

   Not measured: the over-fetch was found by reading the code, and there is no A/B number for
   either change. Measure the window with one large sequential GET at 1, 6, and 12, and the
   limit by counting chunk fetches for a mid-file range.
3. **PUT attributes.** `s3metadata` and `eTag` are separate attribute objects, so they cannot
   be one write without a core API. They are now written in parallel (metadata on a small
   shared pool, ETag on the request thread; PUT returns after both). This only helps PUTs that
   carry user metadata; without metadata there is one write, as before. Failure handling is
   unchanged (logged, the PUT succeeds).
4. **Listing.**
   - Every page listed the whole prefix **twice**: the "next page" loop passed a key as
     `startAfter`, which core treats as a creation-time filter (AWS) or ignores (GCS, Azure), so
     the second call only repeated the first. The prefix is now listed once per page.
   - With `encrypt-names=false`, S3 `MaxKeys` maps to catalog `listCloudFilesVersions(..., maxFiles)`
     (merged paths). The first page fetches `MaxKeys+1` and stops; continuation skips keys up to
     the token then takes the next page — no full-prefix snapshot in gateway memory.
   - A continuation token whose key was deleted meanwhile continues from its position instead
     of restarting from the first key (which could make a paginating client loop).
   - Size reads use one shared pool (parallelism 200) for all listings in the JVM; per-account
     concurrency is `altastata.s3.list.metadata-fetch-threads` in `*.user.properties` (default 100).
     `altastata.s3.list.fetch-size` / `altastata.s3.list.fetch-size-max-keys` control whether LIST
     does attr GETs. A per-service Caffeine cache (`size-cache-max-entries` 10000, `0` disables;
     no TTL) stores version→size for LIST; `getObjectSize` reuses it only when createTime is
     ≥ 1 day old. Invalidated on PUT, stream PUT, DELETE, multipart complete/abort.
5. **Multipart expiry.** A sweeper (one daemon thread, every minute, holding managers weakly)
   aborts uploads with no part activity: after 1 h when the upload still holds buffered parts
   (it waits for a part that never came and pins up to 256 MiB), otherwise after
   `altastata.s3.multipart-idle-timeout-ms` (default 24 h, the s3a purge age, because Spark
   committers complete uploads only at job commit; 0 disables). Expiry is a normal abort:
   buffered parts are dropped, the stream is closed, and the partial file version is deleted. An
   upload that is completing or has a part being written is never expired; a failed expiry is
   retried by the next sweep.

### Phase 2 caveats

- **boto3:** `download_file` and `upload_file` pass (see Verification). `list_multipart_uploads`
  returns no uploads: the route only recognizes `?uploads=uploads`, and boto3 sends `?uploads`.
  This predates Phase 2 and was not changed.
- **Spark / Trino / Iceberg:** not run. The E2E covers their request shapes (ranges inside a
  chunk, across chunk boundaries, open-ended, suffix, 32 in parallel, a client that aborts
  mid-body) with boto3 only. s3a specifics that are not covered: `If-Match` on ranged GETs,
  the open-ended `bytes=N-` then abort pattern of `fadvise=normal` at scale, and committers.
- **Listing sizes on large pages:** default `altastata.s3.list.fetch-size-max-keys` is now 2000
  (same as the gateway page size), so a full page gets real Size. Pages larger than the prop
  still return Size 0. Listed ETags remain a constant stub — see Further improvements.
- **Test mode with `testkey`:** when the credentials registry is wired (always, in
  `altastata-services`) the in-memory test store is recreated on every request, so a PUT
  followed by a GET returns 404. Found while writing the HTTP test; not changed. The tests use
  issued credentials over a mocked file system instead.

## Phase 3 — core, needs a security-model decision (deferred: no core changes for now)

- **Negative cache** for missing attributes. Most objects have no `s3metadata`, so every GET
  gets a 404 from the cloud and logs an ERROR.
  **Preferred fix (implemented):** declare written extras on catalog metadata via
  `StorageObjectMetadata.extraAttributes` so readers do not probe missing `eTag` /
  `s3metadata`. Negative cache remains a possible fallback only for legacy
  `extraAttributes = None`.
- **Cache decrypted `StorageObjectMetadata`** with a short TTL. The cache intentionally holds
  only ciphertext today, so this needs agreement.
- **Short-lived (1–2 s) listing cache** per prefix.
- **Truly parallel multipart.** Chunks are encrypted independently
  (`storeChunk(plaintext, metadata, chunkId)`), so order is only needed to know each chunk's index.
  When the part size is a multiple of 8 MiB (boto3 and AWS CLI default to 8 MiB, Spark s3a to 64 MiB),
  part N starts at chunk `(N-1) × partSize / 8 MiB`, so parts could be encrypted and stored in
  parallel as they arrive, and `size` written once at complete. Needs a core API (open a version,
  store chunk at index, finalize size), plus a fallback to the sequential path for non-uniform part sizes.
- **Synchronous `size` write per chunk (done in core, `SizePublisher`).** It used to be written
  synchronously before every 8 MiB chunk was handed off, and *before* that chunk was stored, so
  after a crash `size` could point up to 8 in-flight chunks (64 MiB) past the stored data. Now:
  - `size` is the end of the longest run of chunk stores that have all completed, so it never
    covers data that is not stored; after a crash the file reads as a shorter, complete prefix;
  - it is written in the background, at most one write in flight, always the latest value, and at
    least `altastata.stream.sizePublishIntervalMs` (100 ms) apart; after a failure (e.g. a GCS 429)
    the interval doubles, up to `altastata.stream.sizePublishMaxIntervalMs` (1 s);
  - `sync()`/`hflush()`/`hsync()` and `close()` wait for the in-flight write, then write
    synchronously and throw on failure (previously a failed `size` write was ignored);
    ordinary `OutputStream.flush()` only waits for already-submitted full chunks and does not
    persist or publish the current partial chunk.

  Result on GCS (`google.rsa.bob123`), Snowflake 5 GB `putObject`: 420 s to 127 s (11.7 to
  38.7 MiB/s). The file is zeros with a `.txt` name, so it compresses and this measures per-chunk
  overhead, not network bandwidth. Incompressible 40 MiB via boto3 stayed at about 6.5 to 7 MiB/s
  (network-bound). Tests: `SizePublisherSpec` (offline) and `SecureCloudStreamITSpec` on GCS
  (9/9, incl. append and empty file).
- Raise `cache-size-bytes` for the gateway process (280 MiB is about 35 files of 8 MiB).

## Further improvements (after Phase 2), for Iceberg / Trino / Spark

Not implemented. Ordered by expected impact for the effort; the numbers are from the Phase 2
E2E run on GCS (one laptop, see Verification).

**Measure first.** There is no per-request accounting today, so the ranking below rests on
single timings and on reading the code. Before building any of it:

1. Count per S3 request: cloud calls, bytes fetched from the cloud against bytes returned to
   the client, and time to first byte split into resolve and first chunk.
2. Run one real scan (Trino or Spark over an Iceberg table on GCS) and record the request mix:
   HEAD/GET/LIST counts, the range-size histogram, and how many ranges fall in the same chunk.
   The ratio of bytes fetched to bytes served decides between items 3 and 5.

| # | Improvement | Evidence | Impact | Risk |
|---|---|---|---|---|
| 1 | **Real `Last-Modified`** on GET, HEAD and Range: the version's creation time, which `ObjectInfo` already carries, instead of the time of the request | HEAD returned the request time, 3 s later than the listing's time for the same object | Medium: anything that validates by modification time sees every object as changed on every request | Low, gateway only, a few lines |
| 2 | ~~**Honor `max-keys`**~~ **done** — page size is `min(MaxKeys, FIXED_PAGE_SIZE)`; Size attr GETs only for keys on that page | Was: `MaxKeys=2` on a 1100-key prefix took 10.9 s and returned all keys | High for Spark and Hadoop clients | Shipped |
| 3 | **Share fetched chunks between requests**: a bounded cache of chunk ciphertext keyed by version and chunk id (`AltaStataCaches` holds only chunk 0 of single-chunk files), and one fetch for concurrent readers of the same chunk | Each ranged GET downloads and decrypts whole 8 MiB chunks: three ranges in the same chunk (8 bytes, 64 KiB, 1 MiB) took 0.96, 0.72 and 0.67 s; 32 parallel reads of about 300 KiB from one 40 MiB object took 8.7 s | Highest for Parquet and ORC: footer length, footer and column chunks hit the same chunks | Medium, core: memory budget (280 MiB is 35 chunks); stays ciphertext-only |
| 4 | **Correct ETags in listings** (sizes: default max-keys now matches page size 2000): every listed ETag is still a constant | Read from the code, not reproduced | High where plans come from listings (Spark and Hive tables, Iceberg `add_files` and orphan cleanup); Iceberg scans use manifest sizes | Low, but costs item 5 |
| 5 | **No cloud read per listed key**: carry `size` in the listing (core) or cache it per version in the gateway | 1100 size reads took 9.5 to 16.5 s of a 10.4 to 17.9 s listing | High for LIST-heavy planning | Medium: a version's size changes while it is appended |
| 6 | **Resolve an object once per burst, not per request**: a 1 to 2 s cache of the resolved `ObjectInfo` per key, dropped on PUT, DELETE, copy and multipart complete; `s3metadata`/`eTag` 404s addressed by `extraAttributes`, not negative cache | HEAD takes 0.2 s; every ranged GET repeats the listing and attribute reads; 83 `s3metadata` 404s in the run | High for many small ranged reads | Medium: ObjectInfo cache has staleness against writers outside the gateway; extras list is implemented (Phase 3 design) |
| 7 | **Look-ahead that follows the reader**: start an open-ended `bytes=N-` read with 1 to 2 chunks and grow, cancel in-flight fetches on close, and serve the chunk a reader waits on before look-ahead chunks in `ecChunkRetrieveOps` | Read from the code: an open-ended GET starts a 6-chunk window (48 MiB) even if the client reads a few KB and aborts, as s3a does in sequential mode | Medium to high under mixed load | Medium, core |
| 8 | **Request logging to DEBUG** | The E2E run wrote 64,000 log lines at the default level, with every response's headers and text body | Medium at high request rates; also keeps key names out of logs | Low |
| 9 | **Multipart state per account**, not per access key; recognize `?uploads` | Uploads live with the access key that started them, so a `CompleteMultipartUpload` sent with another issued key fails; boto3 `list_multipart_uploads` returns nothing | Correctness for S3A committers (Iceberg does not use them) | Low to medium |
| 10 | **Conditional requests** (`If-Match`, `If-None-Match`, `If-Range`, `If-Modified-Since`) | Not handled in the controller | Low to medium | Low |

Until item 7 exists, s3a clients should use the random read policy
(`fs.s3a.experimental.input.fadvise=random`), which sends bounded ranges, so the Phase 2
look-ahead limit applies.

## Verification

- `./gradlew :altastata-s3-gateway:test`
- E2E against `google.rsa.bob123` (bucket `altastata-bucket`, since production mode only allows
  that one), run via `altastata-services` with gRPC-issued credentials. It passed 9/9:
  - HEAD and GET consistency (size, ETag, metadata);
  - range, suffix range, and an end past EOF;
  - 404 for a missing key next to a prefix sibling;
  - listing sizes;
  - copy, then delete, then 404;
  - four multipart parts sent in reverse order in parallel: parts 2–4 acknowledged in 0.0 s,
    SHA-256 of the result matches;
  - abort, after which later parts are rejected;
  - boto3 `upload_file`/`download_file` of 40 MiB with 8 concurrent parts;
  - 16 parallel GETs (about 1 s versus 3.4 s for 8 sequential).
- Snowflake S3Compat suite (`SNOWFLAKE_S3COMPAT_TESTS.md`, test mode, `google.rsa.bob123`) passed
  all 9 `S3CompatApiTest` cases, including the full `putObject` with a 5 GB single PUT (about
  7.5 min, about 12 MiB/s). `listObjectsV2` over 1100 objects takes 31 s, which is the pagination
  cost in Phase 2. During the 5 GB PUT, GCS returned 429 ("rate limit for object mutation") on the
  per-chunk `size` rewrite (retried successfully), which confirms the Phase 3 item. The suite's
  teardown uses `listVersions`, which the gateway does not support, so objects under
  `test-suite/ops/` have to be deleted by hand afterwards.
- Manual timing: `aws s3api head-object` / `get-object` on a small and a large file before
  and after (time to first byte, MB/s), and `aws s3 ls` on a directory of about 1000 files.

### Phase 2 verification (2026-11-11, working tree of `perf/s3-gateway-stream-range`)

Offline:

- `./gradlew :altastata-s3-gateway:test`: 89 tests in 15 classes pass. New: range responses
  built by the controller and over real HTTP on an embedded server (closed, open, suffix,
  suffix longer than the object, end past EOF, 416, 404, ETag and size equal to HEAD and full
  GET), the range stream (cut at the range end, closes the core stream, length passed to core),
  listing (one prefix listing for all pages, a new listing is fresh, deleted-key token), PUT
  attributes written concurrently, multipart expiry.
- `./gradlew :altastata-core:test --tests '*SecureCloudChunkingSpec'`: 15 pass (3 new, for the
  look-ahead limit).

On GCS, account `google.rsa.bob123`, gateway started from this tree:

```bash
./gradlew :altastata-services:run -Daltastata.services.s3gateway.enabled=true \
  -Daltastata.services.grpc.enabled=true -Daltastata.services.py4j.enabled=false \
  -Daltastata.test.mode=true
```

- **boto3, 14/14** (credentials from the Python wheel, `AltaStataFunctions.boto3_s3()`; objects
  under `altastata-bucket/e2e-phase2/<run>/`, deleted at the end):
  PUT with user metadata then HEAD and GET agree; ranges on a 20-byte object (closed, open,
  suffix, suffix longer than the object, end past EOF) return 206 with the right
  `Content-Range`, length and ETag; start past EOF is 416; a ranged GET of a missing key next to
  a prefix sibling is 404; `upload_file` of 40 MiB + 12345 bytes of random data (8 MiB parts,
  8 concurrent); `download_file` of it (ranged GETs, 8 concurrent, SHA-256 equal, 13.4 MiB/s);
  full streamed GET (SHA-256 equal, first byte after 1.7 s, 15.2 MiB/s); ranges on that
  6-chunk object inside one chunk, across a chunk boundary, exactly one chunk, unaligned over 3
  and over all 6 chunks, the tail chunk, a 1 MiB suffix, and an end past EOF; four ranged GETs
  closed by the client after one byte, then a normal read; 32 parallel ranged GETs (8.7 s);
  `list_objects_v2` with a paginator and with a delimiter (keys, sizes, common prefix); four
  multipart parts sent in reverse order in parallel; abort, after which a part is rejected; copy,
  delete, 404.
- **Snowflake S3Compat suite, 9/9** (`mvn test -Dtest=S3CompatApiTest`, setup as in
  `SNOWFLAKE_S3COMPAT_TESTS.md`): 225 s in total, `putObject` (with the 5 GB PUT) 157 s,
  `listObjectsV2` over 1100 objects 28 s (31 s before; the prefix listing takes about 1 s and
  the 1100 size reads 9.5 to 16.5 s per listing).
- **Core stream IT on GCS, 9/9**
  (`RUN_AZURE_IT=1 ALTASTATA_IT_ACCOUNT=google.rsa.bob123 ./gradlew :altastata-core:test --tests '*SecureCloudStreamITSpec'`):
  mid-file start asserts `available()` equals remaining bytes from the start position
  (not the whole file length), matching `InputStream.available()` and the stream since `c212214d`.
- The gateway log of the run has no errors other than the known `s3metadata` 404s (Phase 3,
  83 of them) and the part upload that the abort test expects to be rejected.

Not run: Spark, Trino, Iceberg, the AWS CLI timings above, and any A/B timing against the
branch before Phase 2. Throughput figures are from one laptop run and include the network.

