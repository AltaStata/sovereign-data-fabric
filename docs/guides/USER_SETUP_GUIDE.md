# AltaStata End-User Account Setup

Create keys (RCAPI: skip local key creation), send the **public key** to
your org admin, then install the Admin files next to your keys.
Admin sends `*user.properties` (Enterprise also `license.jwt` /
`org-ca.pem`) or an Admin kit zip. RCAPI users also install a CISO zip
([RCAPI_SETUP.md](RCAPI_SETUP.md)).
The same account folder works for Python, Java, Scala, S3, and gRPC.
The private key never leaves your machine.
Admins: **[ADMIN_TOOL_GUIDE.md](ADMIN_TOOL_GUIDE.md)**.
Python CLI:
[Python USER_SETUP_GUIDE](https://github.com/AltaStata/altastata-python-package/blob/main/docs/guides/USER_SETUP_GUIDE.md).

## Typical flow

1. **You** — keys via [Desktop UI](#desktop-ui-altastata-ui) or
   [Python CLI](#create-account-via-python-cli) (one account folder for Java,
   Scala, S3, gRPC, Python); send the **public key** to the admin.
   RCAPI: wait for CISO `public.pem` to reach Admin; do not generate keys locally.
2. **Admin** — provisions storage; sends you `*user.properties`, or the
   Admin kit zip `altastata-{org}-{username}.admin.zip`, from
   `~/.altastata/admin/properties.<cloud>/` ([ADMIN_TOOL_GUIDE §3.2](ADMIN_TOOL_GUIDE.md#32-output-paths)).
   Enterprise / eval also sends `license.jwt` and `org-ca.pem` as files or
   inside the zip.
3. **You** — copy those files into the account folder, paste
   `*user.properties` in Desktop **Account Properties**, or **Import Admin kit**.
   The properties field stays editable. RCAPI: also install the CISO zip.
   Then **Save** and **Go**.

## Where files live

```text
~/.altastata/
├── accounts/<name>/              # you: keys, *.user.properties, license.jwt, org-ca.pem
│                                 # RCAPI also: rcapi.properties + rcapi-*.crt/key
├── application/logs/             # Desktop UI logs (bug reports)
└── services/logs/                # bundled gateway — Python pip, gRPC/S3 (bug reports)
```

The account **folder name** is yours to choose. The zip file name is only a
delivery label.

Org admins: after **Run**, Admin kit zips and
`altastata-{org}-{username}.user.properties` files are under
`~/.altastata/admin/properties.<cloud>/` (e.g. `properties.amazon/`,
`properties.localfs/`) — [ADMIN_TOOL_GUIDE §3.2](ADMIN_TOOL_GUIDE.md#32-output-paths).

Bug reports: attach redacted lines from the log folder for the client you use
([SUPPORT.md](../../SUPPORT.md)).

## Desktop UI (`altastata-ui`)

### 1. Create the account

1. Download `AltaStata-UI-…` from
   [Releases](https://github.com/AltaStata/sovereign-data-fabric/releases)
   and launch it:
   - **macOS (Apple Silicon):** `AltaStata-UI-*-mac-arm64.dmg`
   - **Windows (x64):** `AltaStata-UI-*-windows-x64.exe`
   - **Linux (x86_64):** `AltaStata-UI-*-linux-x86_64.rpm`
     Supported: Ubuntu 24.04, RHEL 8 / 9 / 10, Rocky Linux 8 / 9 / 10,
     AlmaLinux 8 / 9 / 10. GTK 3 is required. The RPM bundles Eclipse Temurin 17.
   If macOS Gatekeeper or Windows SmartScreen warns: **Open Anyway** /
   **More info → Run anyway**. Windows installers are not Authenticode-signed
   yet. If **Smart App Control** (Windows 11) blocks the app, turn it off
   (**Windows Security → App & browser control → Smart App Control settings →
   Off**) and run the installer again. That switch usually cannot be turned
   back on without resetting Windows. Same workaround for the Admin installer
   ([ADMIN_TOOL_GUIDE.md](ADMIN_TOOL_GUIDE.md)).
   On RHEL / Rocky / Alma: `sudo rpm -Uvh AltaStata-UI-*-linux-x86_64.rpm`.
   The package needs `xdg-utils`.
   On Ubuntu 24.04 the package is still an RPM: install `rpm`, then
   `sudo rpm -Uvh --nodeps AltaStata-UI-*-linux-x86_64.rpm`. The app lands in
   `/opt/AltaStataUI`; start it with `/opt/AltaStataUI/bin/altastata-ui`.
   A desktop shortcut is created when the system menu directory is writable.
2. **Create Account** / **Setup** → **Account Name** (e.g. `amazon.rsa.bob456`
   under `~/.altastata/accounts/`).
3. **Key protection**: RSA, PQC, HPCS, HSM, or RCAPI.
   RSA/PQC: passphrase → **OK**. HPCS/HSM/RCAPI: **OK** (no local passphrase).

PQC: Kyber / Dilithium key files. HPCS: `hpcs-privkey.blob`, `hpcs.marker`.
RCAPI after both kits: `*.user.properties`, `rcapi.properties`,
`rcapi-user.key`, `rcapi-ca.crt`, `rcapi-client.crt`, `rcapi-client.key`,
plus `license.jwt` and `org-ca.pem`.

<img src="../images/user-setup-create-account.png" alt="Create account — name, key protection, passphrase" width="320" />

### 2. Send your public key to the admin

Account dialog → **Public Key** (copies to clipboard) → send to admin. Never
send the private key. RCAPI: CISO sends Admin `public.pem`; you do not export
an HSM private key.

<img src="../images/user-setup-account-dialog.png" alt="Account configuration — Import Admin kit, Public Key, editable Account Properties" width="320" />

### 3. Install the Admin kit

**Import Admin kit** unpacks `*.user.properties`, and for Enterprise
`license.jwt` and `org-ca.pem`, into the account folder, then loads
`*user.properties` into **Account Properties**. Existing `*.user.properties`
in that folder are replaced. You can edit and **Save**. Copying or pasting
`*user.properties` still works. For Enterprise, copy `license.jwt` and
`org-ca.pem` beside the keys when Admin sent those files instead of the zip.
License and org CA stay files beside the keys.

RCAPI: also **Import RCAPI package** (CISO zip). Import order does not matter.
If **Save** finds no CISO files yet, properties are stored and Desktop asks
for the CISO zip. After that import, **Save** is available again.

Then use [HOWTO.md](HOWTO.md) or any client (Java, S3, Python).

**`users-all` vs local kit.** Share lists come from objects in
`altastata-{org}-users-all` (on AWS: bucket `altastata-{org}-users`, prefix
`{org}_all/`). Your local `*user.properties` are required to log in; they do
not by themselves put you on someone else’s Share dropdown. On **Amazon HSM**,
**Google HSM**, and **Cognito / self-enroll**, registration goes through
`ADD_USERDATA` — keep the org custodian logged in long enough for the CHANGES
loop to write those objects
(see [ADMIN_TOOL_GUIDE §3.2.1](ADMIN_TOOL_GUIDE.md#321-first-time-org-bootstrap-custodian-login-once)).
Direct-upload Admin Runs (Google RSA/PQC, Azure, IBM, MinIO, Fusion,
LocalFS, Amazon RSA/PQC) already write `users-all`.

Optional tunables after setup: [ACCOUNT_TUNABLES.md](ACCOUNT_TUNABLES.md).

## Create account via Python CLI

Keys, Admin files, and the CISO zip:
[Python USER_SETUP_GUIDE](https://github.com/AltaStata/altastata-python-package/blob/main/docs/guides/USER_SETUP_GUIDE.md).
The account folder is the same as for Desktop, Java, S3, and gRPC.

## Security notes

- Never share private keys or commit account folders / passwords to git.
- Passphrase at every login (RSA/PQC); empty for HPCS/HSM/RCAPI.
- `GenerateKeys` needs a local-mode gateway (or explicit allow) on hosted setups.

## Related docs

| Document | Audience |
|----------|----------|
| [HOWTO.md](HOWTO.md) | Upload, download, share — Desktop, Console, Java, S3 |
| [ACCOUNT_TUNABLES.md](ACCOUNT_TUNABLES.md) | Optional `*.user.properties` / S3 `-D` knobs |
| [Low-level-Scala-API.md](Low-level-Scala-API.md) | Scala `CloudFile` API |
| [ADMIN_TOOL_GUIDE.md](ADMIN_TOOL_GUIDE.md) | Org admin |
| [ENTERPRISE.md](ENTERPRISE.md) | Custodian, PQC, HSM/HPCS/RCAPI |
| [Python USER_SETUP_GUIDE](https://github.com/AltaStata/altastata-python-package/blob/main/docs/guides/USER_SETUP_GUIDE.md) | CLI / SDK key creation |
