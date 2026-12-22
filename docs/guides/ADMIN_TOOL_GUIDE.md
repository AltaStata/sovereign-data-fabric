# AltaStata Admin Tool Installation & Usage Guide

The Admin Tool (`altastata-admin`) provisions storage and wraps credentials
for end users. RSA and PQC users create their own keys
([USER_SETUP_GUIDE.md](USER_SETUP_GUIDE.md)). IBM HSM keys are generated in
HPCS. Utimaco RCAPI keys are created on the HSM host
([RCAPI_SETUP.md](RCAPI_SETUP.md)); Admin needs
only `public.pem`. The end user installs the Admin files (or the Admin kit
zip) and the CISO zip and does not run `cxitool`.

The CLI is the separate
[`altastata` Python package](https://github.com/AltaStata/altastata-python-package).

### How accounts are created

1. **User** creates RSA/PQC keys and sends you the **public key**. For
   `HPCS+RSA` the admin (or HPCS) supplies the public key. For `RCAPI+RSA`,
   CISO runs `setup-rcapi-users.sh` and sends you only `public.pem`.
2. **You** provision the fabric (this guide) and send each user
   `*user.properties`, or the **Admin kit** zip (`*.admin.zip`). Enterprise
   also sends `license.jwt` + `org-ca.pem` as files or inside the zip.
   RCAPI users also receive a separate CISO zip.
3. **User** copies those files, imports the Admin kit, or pastes
   **Account Properties**, then **Save** / **Go**. RCAPI also imports the
   CISO zip.

![AltaStata Admin Tool — manage users, encryption profiles (RSA / HSM / …), and provision AWS, Azure, GCP, IBM, MinIO, Oracle, POSIX](../images/altastata_admin_tool.png)

## 1. Installation

Download the **Admin Tool** installer (`AltaStata-Admin-…`) from
[GitHub Releases](https://github.com/AltaStata/sovereign-data-fabric/releases):

- **Mac (Apple Silicon):** `AltaStata-Admin-*-mac-arm64.dmg`. Intel Mac
  installers are not published; contact us or build from source
  ([DEVELOPERS_GUIDE.md](DEVELOPERS_GUIDE.md)).
- **Windows (x64):** `AltaStata-Admin-*-windows-x64.exe`.
- **Linux (x86_64):** `AltaStata-Admin-*-linux-x86_64.rpm`.
  Supported: Ubuntu 24.04, RHEL 8 / 9 / 10, Rocky Linux 8 / 9 / 10,
  AlmaLinux 8 / 9 / 10. GTK 3 is required. The RPM bundles Eclipse Temurin 17.
  RHEL / Rocky / Alma: `sudo rpm -Uvh AltaStata-Admin-*-linux-x86_64.rpm`.
  Ubuntu 24.04: `sudo rpm -Uvh --nodeps AltaStata-Admin-*-linux-x86_64.rpm`.
  Start with `/opt/AltaStataAdmin/bin/altastata-admin`.

If Gatekeeper / SmartScreen warns: macOS **Privacy & Security → Open Anyway**;
Windows **More info → Run anyway**. Desktop installers bundle a JVM. Services
and Hadoop JARs from Releases need **Java 17+**.

Windows installers are not Authenticode-signed yet. **Smart App Control**
(Windows 11) can block the `.exe` even after SmartScreen’s **Run anyway**.
Until the installers are signed, turn it off and run the installer again:

**Windows Security → App & browser control → Smart App Control settings → Off**.

Turning Smart App Control off usually cannot be undone without resetting
Windows. The same applies to the Desktop UI installer
([USER_SETUP_GUIDE.md](USER_SETUP_GUIDE.md)).

End-user **Desktop UI** installers are separate assets on the same Releases page
(`AltaStata-UI-…`) — see [USER_SETUP_GUIDE.md](USER_SETUP_GUIDE.md).

---

## 2. Community vs Enterprise

One binary, two modes. Who owns vs who governs a file:
**[ENTERPRISE.md](ENTERPRISE.md)** (includes CISO / egress).

| Mode | Admin UI | License JWT | Certificate signing |
|------|----------|-------------|---------------------|
| **Community** | "Use organization license…" unchecked | not required | AltaStata cloud CA (`POST /sign`) — **RSA only**, up to 5 users + 1 custodian |
| **Enterprise / eval** | "Use organization license…" checked | present under `licenses/` | Your **local org CA** (never AltaStata `/sign`) — RSA, PQC, HSM/HPCS/RCAPI per license |

Under the user table:

1. **Use organization license and local CA** — on only if
   `~/.altastata/admin/licenses/altastata-{org}.jwt` exists
   (`useOrganizationLicense` in account JSON).
2. **Enterprise Custodian mode** — same JWT gate. Saved as
   `enterpriseCustodianMode` in account JSON and stamped into ordinary RSA/PQC
   user properties as `enterprise-custodian-mode=true`. `HPCS+RSA`,
   `RCAPI+RSA`, and IBM `HSM` packages are stamped even when this checkbox is
   off. Login then needs `license.jwt` with feature `custodian`. Turning off
   organization license also turns the checkbox off. Amazon CloudHSM and
   Google Cloud KMS (`HSM`) still follow the checkbox.

### Enterprise files (`~/.altastata/admin/` or `$ALTASTATA_HOME/admin/`)

```text
~/.altastata/admin/
├── licenses/
│   └── altastata-{org}.jwt     # required for Enterprise / eval
├── org-ca.pem                  # org CA public key
├── org-ca-private.key          # plaintext org CA private key (optional if .enc is used)
└── org-ca-private.key.enc      # password-encrypted org CA private key (optional)
```

`{org}` is the lowercase organization name in `account.json` (example:
`myorgrsa444` → `altastata-myorgrsa444.jwt`). AltaStata issues the JWT
(seats, expiry, features `pqc` / `hsm` / `hpcs` / `custodian`); it is **not**
inside the installer. Without it, both checkboxes stay off (Community) even if you load a
PQC-oriented account JSON.

Admin prefers `org-ca-private.key.enc` over `.key`. If `.enc` is present,
**Run** asks for the passphrase, decrypts in memory, then signs. Plaintext
`.key` needs no pop-up. After provisioning, send each user `*user.properties`
or the Admin kit zip. Enterprise / eval also sends `license.jwt` and
`org-ca.pem` as files or inside the zip. Keep the org CA **private** key only
on Admin home and the **custodian** account.

Cognito / self-enroll: also copy the org CA private key (or `.enc`) into the
custodian folder so the custodian can sign new-user certificates. Without it,
Cognito enrollment cannot complete on a licensed lake.

```bash
openssl genrsa -out ~/.altastata/admin/org-ca-private.key 4096
chmod 600 ~/.altastata/admin/org-ca-private.key

openssl rsa -in ~/.altastata/admin/org-ca-private.key -aes256 \
  -out ~/.altastata/admin/org-ca-private.key.enc
chmod 600 ~/.altastata/admin/org-ca-private.key.enc
```

Enter the passphrase at the OpenSSL prompt (not on the command line). Admin
asks for the same passphrase on **Run**.

### Community

Own-cloud / internal storage only; not for a customer or partner account
([LICENSE.md](../../LICENSE.md)). RSA, up to **5 users** plus one org
custodian (username ending in `custodian`; does not count toward the 5).
No org CA or HSM.

1. Do **not** place a JWT under `licenses/`.
2. Open Admin → **Open account…** → load `account.rsa.json`.
3. Set **Metadata Encryption** to `RSA` for every user.
4. Paste each user’s **public key** into the table
   ([USER_SETUP_GUIDE.md](USER_SETUP_GUIDE.md)), then provision (§3).

### Enterprise

PQC, HSM/HPCS, local CA, and Custodian mode as granted in the JWT.

1. Install the license kit: `licenses/altastata-{org}.jwt`, `org-ca.pem`, and
   `org-ca-private.key` and/or `.enc`.
2. Open Admin → **Open account…** → load `account.pqc.json` (or your JSON)
   whose org name matches the JWT (`altastata-{org}`).
3. Check **Use organization license and local CA**. Optionally check
   **Enterprise Custodian mode** if the JWT has feature `custodian`.
   `HPCS+RSA`, `RCAPI+RSA`, and IBM `HSM` require a license with `custodian`
   even when the checkbox is off.
4. Set **Metadata Encryption** to `PQC`, `HSM`, `HPCS+RSA`, or `RCAPI+RSA` as
   licensed. Paste the **public key** for RSA, PQC, `HPCS+RSA`, and
   `RCAPI+RSA`. Cloud `HSM` users do not paste a PEM. For RCAPI, paste the
   CISO `public.pem`. UUID and HSM login stay on the HSM host; Admin **Run**
   does not need them.
5. **Run** signs with the local org CA. Missing both private-key files →
   error (no `/sign` fallback). For `.enc`, enter the password on **Run**.

---

## 3. Provisioning Cloud Resources

1. Click a cloud logo (AWS, Azure, Google Cloud, IBM Cloud, MinIO, IBM Fusion, or POSIX).
2. Fill the `key=value` dialog (`#` lines are comments). Admin uses this only for
   the current **Run** — it is not saved on disk.
3. Click **Run**. Cloud backends call **your** provider APIs; POSIX only creates
   directories under `root-prefix`.

Output files: `~/.altastata/admin/properties.{cloud}/` ([§3.2](#32-output-paths)).
Organization name in `account.json` must be **lowercase alphanumeric**; buckets
become `altastata-{org}-…`.

### 3.1 Example dialog parameters (by backend)

Replace placeholder values. Do not commit real secrets to git.

#### AWS

Minimum dialog (add `region` and `kms_region` — required at runtime even though the default dialog shows only the access keys):

```properties
AWSAdminAccessKeyId=AKIA...
AWSAdminSecretKey=...
region=us-east-1
kms_region=us-east-1
# Optional — Cognito self-enroll (Enterprise):
# cognito_region=us-east-1
# Optional — corporate HTTP proxy:
# proxyHost=proxy.example.com
# proxyPort=8080
```

**Admin IAM user** needs permission to create S3 buckets, IAM users, access keys, and policies in your account (typical PoC: `AdministratorAccess` on a dedicated admin user; production: scoped custom policy).

#### Azure

```properties
azureAccount=myorgstorage
# Or full blob endpoint (both work — Admin normalizes bare names):
# azureAccount=https://myorgstorage.blob.core.windows.net
adminStorageConnectionString=DefaultEndpointsProtocol=https;AccountName=myorgstorage;AccountKey=...;EndpointSuffix=core.windows.net
# SAS token validity in years (customer policy; default 10)
sasValidityYears=10
```

**Storage account** needs permission to create containers and queues and to issue account SAS tokens (typical PoC: Storage Account Contributor + access to the account key).

#### Google Cloud (GCP)

Create a service-account JSON key in **your** project. AltaStata does not ship
this file. Store it outside git (`chmod 600`); treat it like a password.

Admin SA roles (minimum): **Storage Admin**, **Pub/Sub Admin**, **Service
Account Admin**, **Service Account Key Admin**, **Project IAM Admin**. Admin
**Run** for Google HSM does not create Cloud KMS keys. The Custodian service
account needs **Cloud KMS Admin** so it can create the key ring, the per-user
keys, and key IAM while handling `ADD_USERDATA`. Admin **Run** does not grant
that role. If Custodian was issued before the first Google HSM user, run
Admin again so the Custodian kit picks up `kms-location` / `kms-key-ring`,
then re-import that Admin kit on the Custodian machine. Keep Custodian
logged in until the HSM user appears in `users-all`. A KMS configuration or
permission error keeps `ADD_USERDATA` queued for retry. Storage + Pub/Sub
alone is not enough — Admin creates per-user service accounts and keys.
**Project IAM Admin** is required for cross-user prefix grants (`objectCreator`
on `changes-*`, `objectViewer` on `chunks-*` / `dataattributes-*` / `catalog-*`).
A later Admin Run re-applies those grants for users already in `users-all`
(idempotent repair after a partial first run).

In the Google dialog set **`credentialsJson`** to that file (works with the
packaged Admin `.exe` / `.dmg` — no shell required):

```properties
credentialsJson=/path/to/your-service-account-key.json
kms_location=us-central1
kms_key_ring=my-key-ring
```

Windows example (backslashes are OK — Admin parses this path without Java
`Properties` escape rules; forward slashes also work):

```properties
credentialsJson=C:\Users\you\altastata\service-account-keys\altastata.json
kms_location=us-east1
kms_key_ring=altastata
```

Fallback: if `credentialsJson` is empty (or points at a missing placeholder
path), Admin tries the process environment variable
`GOOGLE_APPLICATION_CREDENTIALS` (set permanently in the OS, or export in the
same shell that launches Admin).

GCP `project_id` is read from the service-account JSON (no separate dialog
field). `kms_key_ring` is a Cloud KMS ring **you** create when using HSM
(dialog default: `altastata`).

#### IBM Cloud Object Storage

One-time setup: create an admin **service ID** with COS Manager + IAM Identity Administrator + IAM Policy Management Administrator, then generate **HMAC keys** (bucket ops) and a separate **IAM API key** (policy ops). Step-by-step IBM setup guide: `contact@altastata.com`.

Dialog (matches the Admin Tool IBM template):

```properties
# IAM API key from the admin service ID (create service IDs / access groups)
ibm-service-id-api-key=...

# IAM API key for policy operations (user or dedicated policy-admin key)
ibm-policy-api-key=...

# COS S3-compatible endpoint (region-specific)
ibm-cos-endpoint=https://s3.us.cloud-object-storage.appdomain.cloud

# HMAC credentials for bucket create/list (Manager on the COS instance)
ibm-cos-hmac-access-key-id=...
ibm-cos-hmac-secret-access-key=...

# COS service instance CRN
ibm-cos-service-instance-id=crn:v1:bluemix:public:cloud-object-storage:global:a/...:...

# IBM Cloud account ID
ibm-account-id=...
```

#### LocalFS / POSIX (shared filesystem)

One property: an **empty** absolute path every AltaStata client can read and
write. Production: NFS / NAS / file share, same `root-prefix` on every host.
PoC: a local folder is enough (dialog default `{user.home}/altastata-localfs`).

```properties
root-prefix=<absolute-path-to-empty-shared-directory>
```

- Linux NFS: `/mnt/nfs/altastata-lake`
- macOS share: `/Volumes/CorpNAS/altastata-lake`
- Windows mapped drive: `Z:\altastata-lake`
- One-machine PoC: `~/altastata-localfs` or `C:\Data\altastata-localfs`

Admin creates `altastata-{org}-users-all/` under that prefix. Walkthrough:
[§3.3](#33-evaluate-on-local-disk-posix--localfs).

#### MinIO and IBM Fusion (optional)

Same dialog pattern — defaults appear when you click the logo:

```properties
# MinIO
minio-endpoint=http://localhost:9000
minio-access-key=minioadmin
minio-secret-key=minioadmin
```

```properties
# IBM Fusion / NooBaa (OpenShift Data Foundation)
fusion-endpoint=https://s3.openshift-storage.svc
fusion-admin-access-key=...
fusion-admin-secret-key=...
# fusion-disable-ssl-verification=true   # lab / port-forward only
```

After **Run**, MinIO and Fusion also need a per-user bucket/policy step via companion scripts (included with the Enterprise Admin kit or on request from `contact@altastata.com`).

### 3.2 Output paths

After a successful **Run**, send each user their file from:

| Backend | Directory under `~/.altastata/admin/` |
|---------|----------------------------------------|
| AWS | `properties.amazon/` |
| Azure | `properties.azure/` |
| GCP | `properties.google/` |
| IBM COS | `properties.ibm/` |
| LocalFS | `properties.localfs/` |
| MinIO | `properties.minio/` |
| Fusion | `properties.fusion/` |

File name pattern: `altastata-{org}-{username}.user.properties`. Admin also
writes `altastata-{org}-{username}.admin.zip` next to those files. Send the
properties file or the zip. Enterprise / eval also sends `license.jwt` and
`org-ca.pem` as files or inside the zip.

RCAPI: send `*user.properties` or the Admin kit from this directory. CISO sends the user
`altastata-{org}-{username}.rcapi.zip` (`rcapi.properties`, `rcapi-user.key`,
`rcapi-ca.crt`, `rcapi-client.crt`, `rcapi-client.key`). Do not copy HSM
login keys onto the Admin workstation.
See [RCAPI_SETUP.md](RCAPI_SETUP.md).

<a id="321-first-time-org-bootstrap-custodian-login-once"></a>

### 3.2.1 When a custodian session is needed (registration vs share)

Two different needs: **(A) get the user into `users-all`**, and **(B) approve
shares** in Enterprise Custodian mode.

**(A) Registration into `users-all`**

| Path | Who writes `users-all` | Custodian login required? |
|------|------------------------|---------------------------|
| Google (RSA/PQC) / Azure / IBM / MinIO / Fusion / LocalFS / Amazon **RSA·PQC** Admin **Run** | Admin uploads directly | **No** — peers appear after Run |
| **Amazon HSM** and **Google HSM** Admin **Run** | Admin queues `ADD_USERDATA`; custodian creates KMS keys and writes the object | **Yes** — log in as the org custodian (Desktop / any client) until users land in `users-all` |
| **Cognito / self-enroll** (Enterprise) | New user Cognito flow → `ADD_USERDATA`; custodian signs certs and writes metadata | **Yes** — custodian must be online while users enroll (on a licensed org, with the org CA private key — [§2](#2-community-vs-enterprise)) |
| Desktop Account Properties **Save** (always queues `ADD_USERDATA`) | Custodian writes the object if missing | **Yes** only if no `users-all` object yet; otherwise the queued event is redundant |
| AWS **roles** via Admin | Admin queues `ADD_USERDATA` for the role | **Yes** — same as Amazon HSM path |

For HSM and Cognito this is a **required bootstrap step**, not optional: without
a custodian session, Share stays empty / enrollment stalls even though
`*user.properties` exist. Keep the org custodian logged in long enough for the
CHANGES / event loop to drain queued `ADD_USERDATA` into `users-all`.

End users still need local `*user.properties` to log in; that kit alone does not
create the Share-list entry.

**(B) Enterprise Custodian mode (share approval)**

Day-to-day peer share/revoke still needs a standing custodian session (Desktop)
or the headless
[governance-reference](CONTAINERS.md#governance-reference-enterprise-reference)
PoC container (`enterprise-custodian-mode=true` required). That image auto-approves
`ADDREADER`; it is **not** a substitute for (A) unless you are already in
Enterprise Custodian mode with a custodian mount. A custom Custodian can
replace auto-accept with a [policy hook](CUSTODIAN_POLICY_HOOK.md). Community
(`enterprise-custodian-mode` off) does not need a standing session for peer share.

If Share is empty after a **direct-upload** Admin Run (e.g. Google RSA), first
check that store for the non-custodian users — `altastata-{org}-users-all`, or
on AWS `altastata-{org}-users` / `{org}_all/`
([HOWTO.md — Share](HOWTO.md#share)).

<a id="33-evaluate-on-local-disk-posix--localfs"></a>

### 3.3 POSIX / LocalFS

POSIX / LocalFS stores data on a local or shared directory. Encryption, sharing, S3, and Spark work the same as on object
storage. Production often uses a shared NFS/NAS path ([§3.1](#31-example-dialog-parameters-by-backend)).
There is no self-service shortcut: POSIX is provisioned by the Admin Tool like
any other backend.

1. **User** — create keys and copy the public key
   ([USER_SETUP_GUIDE.md](USER_SETUP_GUIDE.md)).
2. **Admin** — Community, load `account.rsa.json`, add the user with that
   public key, click **POSIX**, set `root-prefix` to an **empty** directory,
   **Run**. Organization name must be lowercase.
3. Send `*user.properties` or the Admin kit zip from
   `~/.altastata/admin/properties.localfs/` (`altastata-{org}-{user}.admin.zip`).
   It carries `accounttype=localfs-secure` and the `root-prefix`; no cloud
   credentials appear in it. Enterprise / eval also sends `license.jwt`
   and `org-ca.pem`. The user copies those files, imports the kit, or pastes
   **Account Properties**.
4. Open that account in Desktop UI, Web Console, Java
   ([HOWTO.md](HOWTO.md)), or Scala ([Low-level-Scala-API.md](Low-level-Scala-API.md)).

Community still contacts the AltaStata cloud CA, so the machine needs internet
even though the data never leaves it. Enterprise signs locally with your org CA.
