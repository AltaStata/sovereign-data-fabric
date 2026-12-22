# Account and S3 gateway properties

Optional knobs live in the account `*.user.properties` file (same file the
admin sends you), or as JVM `-D` flags on the Services process that hosts the
S3 gateway. Identity / cloud credentials in that file are provisioned by the
Admin Tool — do not invent them by hand. This page covers **tunables** you may
set after setup.

Where the file lives: [USER_SETUP_GUIDE.md](USER_SETUP_GUIDE.md).

## `*.user.properties` tunables

These are applied when properties load (`Account.addDefaultProps` fills missing
keys). Defaults below match the runtime if the key is absent.

| Property | Default | Meaning |
|----------|---------|---------|
| `compresstypes` | `.*.(txt\|csv\|parquet)` | Regex of names compressed before encryption on upload. |
| `delete-previous-on-upload` | `false` | Delete the previous version when uploading a new one. |
| `encrypt-names` | `false` | Obfuscate logical path/file names in the cloud. |
| `sqs-interval` | `5` | Change-queue poll interval in **seconds**. |
| `password-timeout-interval` | `900` | Cached passphrase lifetime in **seconds**. |
| `password-source` | `ui` | How the passphrase is obtained (`ui`, etc.). |
| `enterprise-custodian-mode` | `false` | Enterprise Custodian mode — see [ENTERPRISE.md](ENTERPRISE.md). HPCS and RCAPI accounts are always stamped `true`. |
| `custodian-policy-hook-enabled` | `false` | On the Custodian account: `true` turns off `ADDREADER` auto-accept and requires a [policy hook](CUSTODIAN_POLICY_HOOK.md). Missing hook fails closed. |
| `custodian-policy-hook` | _(unset)_ | Fully qualified `CustodianPolicyHook` class when the flag is `true`. Optional if you use `setCustodianPolicyHook` or ServiceLoader. |
| `cache-size-bytes` | `293601280` (280 MiB) | In-process ciphertext cache budget (metadata, small-file ciphertext, encrypted attributes). See [Ciphertext / metadata cache](#ciphertext--metadata-cache) below. |
| `cache-ttl-ms` | `0` | How long a ciphertext cache entry may be reused after write. `0` = size eviction only (default). See [Ciphertext / metadata cache](#ciphertext--metadata-cache) below. |
| `generate-uuid-for-datalocator` | `true` | Use a UUID object key for data locators. |
| `generate-uuid-for-dataattributes-path` | `false` | When `false`, data-attribute objects use the same path as the data object (default). |

Admin-generated keys (`myuser`, `accounttype`, bucket prefixes, KMS, regions,
…) stay as provisioned — see [ADMIN_TOOL_GUIDE.md](ADMIN_TOOL_GUIDE.md).

### Ciphertext / metadata cache

This is the **per-account** in-process cache (`AltaStataCaches`): encrypted catalog
metadata, single-chunk small-file ciphertext, and encrypted attributes (`size`,
`eTag`, …). Values are the same ciphertext as in the cloud; decryption still uses
account keys on each use. One account’s cache is isolated from another’s.

| Default | Why we chose it | Tradeoffs |
|---------|-----------------|-----------|
| **`cache-size-bytes` = 280 MiB** | Enough for typical desktop / Services working sets (many small metadata blobs + some small files) without dominating a 2–4 GiB JVM heap next to HTTP pools and upload buffers. | **Higher** → fewer cloud GETs, more RAM; on multi-account JVMs each logged-in account gets its own budget. **Lower** → more catalog/attr round-trips under LIST and repeated opens. |
| **`cache-ttl-ms` = 0** (size eviction only) | Common case is one process per user: revoke / delete already drops the entry via `EVENT_DELETE` / invalidate, so a wall-clock TTL is redundant. | **0** trusts change-queue invalidate; if **several processes** share one user and one of them misses `EVENT_DELETE`, stale ciphertext can linger until size eviction. Set e.g. `900000` (15 min) in that multi-process case — **tradeoff:** more cold misses / re-fetch after TTL even when nothing changed. |

Not a substitute for access control: a revoked reader without keys still cannot decrypt.
It only avoids re-downloading ciphertext the process already held.

## S3 gateway JVM flags (`-D`, Services process)

These are **not** in `*.user.properties`. Pass them when starting
`altastata-services` (or set them before the gateway classes load).

| System property | Default | Meaning |
|-----------------|---------|---------|
| `altastata.s3.read-ahead-chunks` | `6` | Streaming GET look-ahead window (chunks). `1` disables look-ahead. |
| `altastata.s3.multipart-idle-timeout-ms` | `86400000` (24 h) | Abort idle multipart uploads with no buffered parts after this many ms. `0` disables. Uploads still holding buffered parts expire after 1 h of inactivity. |
| `altastata.s3.accept-test-signatures` | unset | Test-only: relax signature checks. Never enable in production. |

```bash
java -Daltastata.services.s3gateway.enabled=true \
     -Daltastata.s3.read-ahead-chunks=6 \
     -jar altastata-services-YYYY.MM.DD-uber.jar
```

LIST pagination uses catalog `maxFiles` (`encrypt-names=false`: path order). Client S3
`MaxKeys` maps to that early-stop; continuation skips keys up to the token then takes the
next page. The old in-memory listing-snapshot TTL flag is gone.

## Optional: S3 LIST Size (`*.user.properties`)

Cloud `ListObjects` / `ListObjectsV2` do not return AltaStata plaintext Size.
When Size is on, the gateway fetches each object’s size attribute. Defaults are
fine for most accounts; change these only if LIST Size is too slow or you want
names-only listings. Set them on the **logged-in account** that issued the
temporary S3 credentials, then re-login / restart Services so the file is
reloaded.

| Property | Default | Meaning |
|----------|---------|---------|
| `altastata.s3.list.fetch-size` | `true` | When `false`, LIST returns Size `0` (names only; no attr GETs). |
| `altastata.s3.list.fetch-size-max-keys` | `2000` | If the page has more keys than this, skip Size attr GETs (Size `0`). Default matches the gateway page size so a full page still gets real Size. `0` disables Size fetch entirely. |
| `altastata.s3.list.metadata-fetch-threads` | `100` | Max concurrent Size attr reads for one listing. |
| `altastata.s3.list.size-cache-max-entries` | `10000` | Cap on cached object→Size (no wall-clock TTL). `0` disables. Invalidated on PUT/DELETE/multipart. Only versions with `createTime` ≥ **1 day** are stored/served (avoids sticky mid-write SizePublisher values). |

### S3 LIST size cache (vs ciphertext cache)

These are **different** caches:

| | Ciphertext / metadata (`cache-*`) | LIST size (`altastata.s3.list.size-cache-*`) |
|--|-----------------------------------|-----------------------------------------------|
| **Where** | Core `Account` / SDK path | S3 gateway process |
| **What** | Encrypted blobs (metadata, attrs, small chunk 0) | Decrypted **Size** number for LIST/HEAD |
| **Eviction** | Byte budget (+ optional TTL) | Entry count; write paths invalidate the key |
| **Freshness** | Invalidate on delete/revoke (+ optional TTL) | Age gate (≥ 1 day) + invalidate on PUT/DELETE/multipart |

| Default | Why we chose it | Tradeoffs |
|---------|-----------------|-----------|
| **`fetch-size` = true** | S3 clients and UIs expect a real Size column. | **false** → fast names-only LIST, but clients see Size `0` (breaks tools that sort/filter by size). |
| **`fetch-size-max-keys` = 2000** | Matches the gateway LIST page size so a full page still gets Size; larger ad-hoc pages skip expensive attr fan-out. | **Lower** → more pages return Size `0`. **`0`** → never fetch Size. |
| **`metadata-fetch-threads` = 100** | Parallel attr GETs keep a 2k-key page interactive without opening unbounded cloud connections. | **Higher** → faster LIST under load, more pressure on cloud HTTP pools and rate limits. **Lower** → safer for small accounts / strict quotas, slower LIST. |
| **`size-cache-max-entries` = 10000** | Covers several full LIST pages of hot keys with tiny heap cost (numbers + version strings, not ciphertext). | **Higher** → better hit rate on huge buckets, more heap. **`0`** → always re-fetch Size (correct, slower). No TTL: stale Size after an external rewrite is avoided by **invalidate on write** and by not caching versions younger than **1 day** (streaming uploads can publish growing Size). **Tradeoff of the 1-day gate:** young objects always pay an attr GET on LIST/HEAD until they age in; old objects may keep a Size until the next write invalidate if something outside the gateway changed Size without going through PUT/DELETE. |

## Related

| Document | Notes |
|----------|--------|
| [HOWTO.md](HOWTO.md) | Day-to-day S3 list / copy against the gateway |
| [altastata-s3-gateway/README.md](../../altastata-s3-gateway/README.md) | Gateway auth and ports |
| [USER_SETUP_GUIDE.md](USER_SETUP_GUIDE.md) | Install `*.user.properties` or the Admin kit |
| Source of truth for defaults | `Account.scala` (`addDefaultProps` / getters) |
