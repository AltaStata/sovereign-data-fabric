# Apache Iceberg on AltaStata (GCP)

Iceberg is a **table format**. AltaStata is the **encrypted storage** under it.
Compute engines (Spark, Trino, Flink, …) are optional clients — they are not
required for AltaStata itself.

Demos use a Google account such as `~/.altastata/accounts/google.rsa.bob123`.
Object bytes land encrypted in that account’s GCS bucket. Clients never talk to
GCS directly; they use one of the two AltaStata fronts below.

## Architectures

Both paths share the same encryption and GCS backend. They differ only in how
Iceberg (or any lakehouse stack) reaches AltaStata.

```text
                    ┌──────────────┐
                    │   Compute    │  Spark / Trino / …  (optional)
                    │  (Iceberg)   │
                    └──────┬───────┘
           ┌───────────────┴───────────────┐
           │                               │
           ▼                               ▼
  ┌─────────────────┐            ┌─────────────────┐
  │ A. Hadoop FS    │            │ B. S3 API       │
  │ altastata://    │            │ s3a:// → :9876  │
  │ (in-process jar)│            │ (Services JVM)  │
  └────────┬────────┘            └────────┬────────┘
           │                               │
           └───────────────┬───────────────┘
                           ▼
                  ┌─────────────────┐
                  │  AltaStata core │  encrypt / chunk / catalog
                  └────────┬────────┘
                           ▼
                  ┌─────────────────┐
                  │   GCS bucket    │  account’s cloud storage
                  └─────────────────┘
```

| | **A. `altastata://` (Hadoop jar)** | **B. S3 gateway (`s3a://`)** |
|--|--|--|
| Client API | Hadoop `FileSystem` | S3-compatible REST |
| Process | AltaStata code in the client JVM | `altastata-services` (S3 `:9876` + gRPC `:9877`) |
| Auth | Account dir + password in Hadoop conf | gRPC `LoginV2` → `IssueCredentials` → AWS keys |
| Best for | Any stack that talks **Hadoop FS** (Iceberg `HadoopCatalog`, Spark, …) | Any stack that talks **S3** (Iceberg/`s3a`, Trino, boto3, …) |
| Typical cost | Lower latency (no HTTP hop) | ~1.4–2× slower on small Iceberg benches (extra hop + S3A rename) |
| Example | [`IcebergHadoopCatalogTest`](../../altastata-examples/src/spark/scala/com/altastata/spark/hadoop/IcebergHadoopCatalogTest.scala) | [`IcebergS3GatewayTest`](../../altastata-examples/src/spark/scala/com/altastata/spark/hadoop/IcebergS3GatewayTest.scala) |

What matters is the **bottom interface**, not the top engine: path A requires a Hadoop
`FileSystem` client; path B requires an S3 client. Spark is only one example of either.

Shared heavier workload (same steps on both fronts):
[`IcebergBenchWorkload`](../../altastata-examples/src/spark/scala/com/altastata/spark/hadoop/IcebergBenchWorkload.scala)
(`-Diceberg.bench.rows=…`, `files`, `payloadBytes`).

Classic Apache HDFS is **not** required. Path A is AltaStata’s Hadoop FS; path B
is AltaStata’s S3 gateway. Iceberg `HadoopCatalog` works on both.

---

## A. Spark + Iceberg over `altastata://`

No Services sidecar. Wire the AltaStata Hadoop FS and point the warehouse at
`altastata:///…`.

```bash
./gradlew :altastata-examples:runSparkExample \
  -PmainClass=com.altastata.spark.hadoop.IcebergHadoopCatalogTest \
  -PappArgs='your-password'
```

Illustrative Spark conf:

```text
spark.sql.catalog.local                  = org.apache.iceberg.spark.SparkCatalog
spark.sql.catalog.local.type             = hadoop
spark.sql.catalog.local.warehouse        = altastata:///iceberg-warehouse
spark.hadoop.fs.altastata.impl           = org.apache.hadoop.fs.altastata.AltaStataHadoopFileSystem
spark.hadoop.altastata.account.home      = ~/.altastata/accounts/google.rsa.bob123
spark.hadoop.altastata.account.password  = …
```

---

## B. S3 gateway + Iceberg (`s3a://`)

### 1. Start Services (S3 + gRPC)

```bash
./gradlew :altastata-services:run \
  -Daltastata.services.s3gateway.enabled=true \
  -Daltastata.services.grpc.enabled=true
```

- S3 REST: `http://127.0.0.1:9876` (use **`127.0.0.1`**, not `localhost`)
- gRPC / Console: `http://127.0.0.1:9877` — log in with **`google.rsa.bob123`**
  (or another `google.rsa.*` account), then issue S3 credentials
- Gateway bucket name: `altastata-bucket` (virtual; data lands in the GCP account’s GCS bucket)

Credential details: [HOWTO.md](../../docs/guides/HOWTO.md) § S3 gateway — credentials,
[README.md](../README.md).

```bash
export AWS_ACCESS_KEY_ID=...
export AWS_SECRET_ACCESS_KEY=...
aws s3 ls s3://altastata-bucket/ --endpoint-url http://127.0.0.1:9876
```

### 2. Spark + Iceberg over `s3a://`

```bash
./gradlew :altastata-examples:runSparkExample \
  -PmainClass=com.altastata.spark.hadoop.IcebergS3GatewayTest \
  -PappArgs='your-password'
```

Or `spark-sql` with Iceberg + Hadoop AWS:

```bash
spark-sql \
  --packages org.apache.iceberg:iceberg-spark-runtime-3.5_2.12:1.7.2,org.apache.hadoop:hadoop-aws:3.3.4 \
  --conf spark.sql.extensions=org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions \
  --conf spark.sql.catalog.lake=org.apache.iceberg.spark.SparkCatalog \
  --conf spark.sql.catalog.lake.type=hadoop \
  --conf spark.sql.catalog.lake.warehouse=s3a://altastata-bucket/iceberg-warehouse/ \
  --conf spark.hadoop.fs.s3a.endpoint=http://127.0.0.1:9876 \
  --conf spark.hadoop.fs.s3a.path.style.access=true \
  --conf spark.hadoop.fs.s3a.access.key=$AWS_ACCESS_KEY_ID \
  --conf spark.hadoop.fs.s3a.secret.key=$AWS_SECRET_ACCESS_KEY \
  --conf spark.hadoop.fs.s3a.aws.credentials.provider=org.apache.hadoop.fs.s3a.SimpleAWSCredentialsProvider \
  --conf spark.hadoop.fs.s3a.connection.ssl.enabled=false \
  --conf spark.hadoop.fs.s3a.experimental.input.fadvise=random
```

```sql
CREATE NAMESPACE IF NOT EXISTS lake.demo;
CREATE TABLE IF NOT EXISTS lake.demo.events (
  id BIGINT, event STRING, ts TIMESTAMP
) USING iceberg;
INSERT INTO lake.demo.events VALUES (1, 'login', TIMESTAMP '2026-12-01 10:00:00');
SELECT * FROM lake.demo.events;
```

`fadvise=random` helps Parquet/Iceberg ranged reads until gateway look-ahead
improves ([PERFORMANCE_PLAN.md](../PERFORMANCE_PLAN.md)).

HadoopCatalog commits use S3A **rename** (copy + delete). The gateway’s
`DeleteObject` must be **single-key** (no prefix wipe): S3A deletes fake
directory markers such as `…/metadata/` after writing children; a recursive
delete would remove the just-written metadata file and fail the commit.

### 3. Trino (Iceberg connector)

Point the Iceberg catalog’s S3 filesystem at the gateway (path-style, issued keys):

```properties
# etc/catalog/iceberg.properties (illustrative)
connector.name=iceberg
iceberg.catalog.type=hadoop
hive.s3.endpoint=http://127.0.0.1:9876
hive.s3.path-style-access=true
hive.s3.aws-access-key=${ENV:AWS_ACCESS_KEY_ID}
hive.s3.aws-secret-key=${ENV:AWS_SECRET_ACCESS_KEY}
hive.s3.ssl.enabled=false
# warehouse / catalog URI as required by your Trino + Hadoop catalog setup
```

Trino can also use connector-side Parquet footer / metadata caches
(`iceberg.parquet-footer-cache` and related settings) to cut repeated ranged
reads over the gateway. Full Trino/Iceberg E2E against this gateway is not yet
part of the automated suite.

---

## Known gaps

From [PERFORMANCE_PLAN.md](../PERFORMANCE_PLAN.md): listing ETags, some multipart /
`s3a` committer paths, and production scan timings vs native object stores are
still evolving. For demos, create/append/select (or `IcebergBenchWorkload`) is
enough to validate either architecture.
