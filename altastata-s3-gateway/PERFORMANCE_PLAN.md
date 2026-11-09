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

## Phase 2 — gateway, medium risk

- **Stream Range responses:** `StreamedFile` over `getFileInputStream(start)` with a length
  limit instead of building the range in a `byte[]`. Needs checking with boto3, Spark, and
  Snowflake.
- **Prefetch in `AltaStataChunkedInputStream`** (currently disabled): enable behind a flag
  for the gateway, where the consumer is a network socket; measure on large files.
- **PUT:** write `storeS3Metadata` and `storeCalculatedETag` in parallel, or as one write.
- **Listing:** stop re-reading the whole prefix for every page (O(N²) under pagination today);
  use a shared pool instead of `new ForkJoinPool` per request.
- Multipart: expire uploads that are never completed or aborted (they keep buffered parts in memory).

## Phase 3 — core, needs a security-model decision (deferred: no core changes for now)

- **Negative cache** for missing attributes. Most objects have no `s3metadata`, so every GET
  gets a 404 from the cloud and logs an ERROR.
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
