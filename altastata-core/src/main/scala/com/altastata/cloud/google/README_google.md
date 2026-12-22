# Google Cloud KMS and Storage Configuration

AltaStata supports Google Cloud Storage (GCS) and Google Cloud KMS for data storage and key management.

## Prerequisites
1. **Google Cloud Project**: You need a Google Cloud Project with Billing enabled.
2. **Service Account Credentials**: The AltaStata Admin tool needs a Service Account with the following roles to provision users and buckets:
   - `roles/storage.admin` (to create buckets and assign ACLs)
   - `roles/iam.serviceAccountAdmin` (to create per-user Service Accounts)
   - `roles/iam.serviceAccountKeyAdmin` (to generate keys for those SAs)
   - `roles/resourcemanager.projectIamAdmin` (prefix-based cross-bucket IAM conditions)

   Admin **Run** does not create Cloud KMS keys. For `HSM` users, grant
   `roles/cloudkms.admin` to the Custodian service account so Custodian can
   create the key ring, per-user keys, and key IAM. Admin **Run** does not
   grant that role.

   Set the `GOOGLE_APPLICATION_CREDENTIALS` environment variable pointing to the JSON key of this admin Service Account.

3. **Enable GCP APIs** on the project (one-time):
   - `iam.googleapis.com` (Service Account management)
   - `cloudresourcemanager.googleapis.com` (project-level IAM conditions)

   ```bash
   gcloud services enable iam.googleapis.com cloudresourcemanager.googleapis.com --project=YOUR_PROJECT
   ```

   The admin Service Account must hold the roles above **on the project** — not only your personal `gcloud` user.

## User Provisioning
When you run the AltaStata Admin Tool (see [ADMIN_TOOL_GUIDE.md](../../../../../../../../docs/guides/ADMIN_TOOL_GUIDE.md)), it will:
1. Create a dedicated Google Cloud Service Account for each user (e.g. `as-myorgrsa444-alice222@...`).
2. Generate a JSON key for this Service Account and store it in `credentials=`:
   - **HSM users**: plaintext JSON (no local private key to encrypt with)
   - **RSA/PQC users**: encrypted with the user's public key
3. Properties and Admin kits are written for **new** users. A later Run restamps
   `kms-location` / `kms-key-ring` onto an existing Custodian kit when the org
   first gains a Google HSM user. Re-import that Custodian kit after the restamp.
4. Create 4 specific GCS buckets for each **new** user:
   - `altastata-{org}-chunks-{username}`
   - `altastata-{org}-dataattributes-{username}`
   - `altastata-{org}-catalog-{username}`
   - `altastata-{org}-changes-{username}`
5. Grant IAM in two layers (verified against live GCP):
   - **Bucket-level** (direct binding — own buckets only):
     - Regular users: `roles/storage.objectAdmin` on their 4 buckets (`chunks`, `dataattributes`, `catalog`, `changes`)
     - Custodian: `objectAdmin` on own `dataattributes`, `catalog`, and `changes` only — **no chunks bucket grant**
     - All users: `objectViewer` on `{prefix}users-all`; custodian gets `objectAdmin` on `users-all`
   - **Project-level** (prefix conditions — cross-user, AWS parity):
     - Regular users: `objectCreator` on `{prefix}changes-*`; `objectViewer` on `{prefix}chunks-*`, `dataattributes-*`, `catalog-*`
     - Custodian: `objectAdmin` on `{prefix}catalog-*`, `{prefix}dataattributes-*`, and `{prefix}changes-*`
     - Prefix grants cover future users automatically — no admin re-run needed when a new user is added
6. Per-user SA account IDs are truncated to **30 characters** (GCP limit). Long usernames may differ from the bucket suffix, e.g. user `myorgrsa444custodian` → SA `as-myorgrsa444-myorgrsa444cust@...`.
7. Pub/Sub topics are **not** created (not used for Google at this time).

## Provisioning

Provision GCS buckets and per-user service accounts with the **Admin Tool** — see [ADMIN_TOOL_GUIDE.md](../../../../../../../../docs/guides/ADMIN_TOOL_GUIDE.md). Cloud KMS keys for `HSM` users are created later by Custodian, not by Admin **Run**.

Set `GOOGLE_APPLICATION_CREDENTIALS` to your admin service-account JSON before you run Admin. Optional: `KMS_LOCATION` (default `europe-west1`), `KMS_KEY_RING` (default `altastata`), `GOOGLE_PROJECT_ID`.

Admin runs as the **admin SA** (`GOOGLE_APPLICATION_CREDENTIALS`, e.g. `altastata-storage-admin@...`).
Each user receives a **dedicated SA** (`as-{org}-{user}@...`) stored in their `credentials=` property.

| Resource | Tool / API | When it runs |
|----------|-----------|--------------|
| **Service Account** | Java SDK `google-iam-admin` → `IAMClient.createServiceAccount()` | **New users** (create if missing) |
| **SA JSON key** | Java SDK `IAMClient.createServiceAccountKey()` | **New users** / when no usable key; existing reuse `credentials=` from on-disk properties |
| **GCS buckets** (4 per user + `users-all`) | Java SDK `google-cloud-storage` → `storage.create()` | **New users only** |
| **Bucket IAM** (user SA → bucket) | Java SDK `Storage.getIamPolicy()` / `setIamPolicy()` | Every admin run (**new** + **reconcile existing**) |
| **Project IAM** (prefix conditions) | Java SDK `google-cloud-resourcemanager` → `ProjectsClient.setIamPolicy()` | Every admin run (**new** + **reconcile existing**) |
| **KMS KeyRing** | Java SDK `google-cloud-kms` | Custodian `ADD_USERDATA` |
| **KMS keys** (`-encrypt`, `-sign`) | Java SDK `kms.createCryptoKey()` | Custodian `ADD_USERDATA` |
| **KMS IAM** | Java SDK `kms.setIamPolicy()` | Custodian `ADD_USERDATA` |
| **User metadata** in `users-all` | AltaStata core `SecureCloudFileSystemModel.storeUserdata()` | **New users only** |
| **Properties files** | Local Java `Properties.store()` | **New users**, plus Custodian KMS restamp (`~/.altastata/admin/properties.google/`) |

All provisioning runs via the **Java SDK** — the `gcloud` CLI is **not** required for the Admin Tool.

**Credentials flow:**

```
GOOGLE_APPLICATION_CREDENTIALS = admin SA (altastata-storage-admin)
         ↓
   Admin Tool provisions resources
         ↓
   Per-user SA + JSON key → credentials= in user properties
         ↓
   User runtime authenticates with their own SA
```

**New vs existing users:**

- **Existing users** (already in `users-all`): Admin **re-applies** bucket + project IAM (`ensureBucketAccessForExistingUsers`, idempotent) so a partial first run (e.g. missing Project IAM Admin) can be repaired on a later Run. Does **not** recreate buckets, rotate SA keys, rewrite properties, or re-upload `users-all` metadata.
- **New users**: Admin creates the SA and buckets, writes properties, and applies IAM. RSA/PQC metadata is uploaded to `users-all`. HSM metadata is queued as `ADD_USERDATA`; Custodian creates the KMS keys and writes `users-all`.
- Bucket/project IAM is applied after the per-user SA exists and has propagated (retries handle GCP lag).

## HSM (Cloud KMS) Integration
If a user is configured to use `HSM` as their metadata encryption type (instead of RSA or PQC), the system will use **Google Cloud KMS**.
While Custodian handles `ADD_USERDATA`, `GoogleKmsManager` will:
1. Verify/create a KeyRing specified in `kms-key-ring` and `kms-location`.
2. Create two Symmetric Encryption keys:
   - `{username}-encrypt`: Used for encrypting data.
   - `{username}-sign`: Used for signing data.
3. Grant **Separation of Duties** IAM roles:
   - The user's Service Account gets `roles/cloudkms.cryptoKeyEncrypterDecrypter` on both keys.
   - `allAuthenticatedUsers` gets `roles/cloudkms.cryptoKeyEncrypter` on the `encrypt` key (so others can share data with the user).
   - `allAuthenticatedUsers` gets `roles/cloudkms.cryptoKeyDecrypter` on the `sign` key (so others can verify the user's signature).

## User Properties File
The generated `altastata-{org}-{username}.user.properties` file will be stored in `~/.altastata/admin/properties.google/`.
For HSM users, this file will contain the unencrypted `credentials` JSON (since there is no RSA/PQC key to encrypt it) and the `kms-location` / `kms-key-ring` properties.

Properties files are written for **new users** (and when Admin must mint a new SA key). Admin also writes `altastata-{org}-{username}.admin.zip` beside them. To use an account in the UI, tests, or client apps, copy `.user.properties` from `properties.google/` into the account folder under `~/.altastata/accounts/`, or import that Admin kit. Enterprise also needs `license.jwt` and `org-ca.pem` from the same directory or from the zip.

```bash
# Example: bob123 RSA account
cp ~/.altastata/admin/properties.google/altastata-myorgrsa444-bob123.user.properties \
   ~/.altastata/accounts/google.rsa.bob123/
```

The `private.key` in the account folder stays in place. Stale credentials after teardown/recreate cause `Invalid JWT Signature` at runtime.

Account folder naming: `google.{rsa|pqc}.{hsm.}{username}` (e.g. `google.rsa.hsm.bob123` for HSM).

## Teardown (optional)

To tear down a test org, delete the GCS buckets, service accounts, and KMS keys with `gcloud`, then re-run the Admin Tool and import the new Admin kit (or copy fresh `.user.properties`) into each account folder under `~/.altastata/accounts/`. Google HSM users appear in `users-all` only after the Custodian session handles `ADD_USERDATA`.

### Example Configuration Properties
```properties
accounttype=google-secure
myuser=bob123
google-project=my-gcp-project-123
kms-location=europe-west1
kms-key-ring=altastata
credentials={ "type": "service_account", "project_id": "...", ... }
```
