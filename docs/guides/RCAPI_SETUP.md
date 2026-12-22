# RCAPI / Utimaco HSM user setup

Same pattern as MinIO: **AltaStata Admin configures the org**, then an
out-of-process script on the HSM host creates the per-user secrets.
The script and its `utimaco-pub-to-pem.py` helper ship with the Enterprise
Admin kit, or are available on request from `contact@altastata.com`.
Host tools: `jq`, `python3` with `cryptography`, `openssl`, `csadm`, and
`cxitool`.

CISO (HSM operator) is not the AltaStata Custodian account.

## Why a separate script?

RCAPI 2.3.3 does not return the RSA modulus. Public keys must be exported
with `cxitool` on the HSM host. The login credential is also created there.

Admin never receives the login key or `rcapi-client.key`.

## Flow

1. In **AltaStataAdmin** (on the Admin workstation), create users with
   `metadataEncryption = RCAPI+RSA`.
   - Leave **Public key** empty until CISO sends `public.pem`.
   - Admin **Run** needs only `public.pem`. UUID, HSM user, and the host
     login-key name stay on the HSM host; Admin **Run** does not read them.
2. Save `~/.altastata/admin/account.json` on the Admin workstation.
3. Copy `account.json` to the **HSM / RCAPI host** and run the script there
   (`csadm`, `cxitool`, RCAPI mTLS):

```bash
# On HSM host — point at the copied account.json
export ACCOUNT_JSON_FILE=$HOME/.altastata/admin/account.json
export OUTPUT_DIR=$HOME/.altastata/admin/rcapi-bundles
export RCAPI_BASE_URL=https://127.0.0.1:8443
export RCAPI_CA_CERT=$HOME/rcapi/certs/ca.crt
export RCAPI_CLIENT_CERT=$HOME/rcapi/certs/client.crt
export RCAPI_CLIENT_KEY=$HOME/rcapi/certs/client.key

./setup-rcapi-users.sh
```

4. CISO sends **Admin only** `public.pem` from
   `~/.altastata/admin/rcapi-bundles/<altastataUser>/`. Paste it into
   **Public key**. Do not copy `rcapi-user.key` or `rcapi-client.key` to
   the Admin workstation.

   CISO folder (keep on the HSM host):
   - `public.pem` (for Admin)
   - `rcapi.properties` (`rcapi-base-url`, `rcapi-username`, `rcapi-key-uuid`)
   - `rcapi-user.key`, `rcapi-ca.crt`, `rcapi-client.crt`, `rcapi-client.key`
   - `altastata-{org}-{user}.rcapi.zip` (the user kit)
   - `manifest.json`

5. On the Admin workstation: **Run**. Send the user `*user.properties`, or
   the Admin kit zip (`altastata-{org}-{user}.admin.zip`). Enterprise also
   sends `license.jwt` + `org-ca.pem` as files or inside the zip.
6. CISO sends the user the CISO zip on a separate channel.
7. User: create the account folder, install the Admin files and the CISO zip,
   then log in. Desktop steps: [USER_SETUP_GUIDE.md](USER_SETUP_GUIDE.md).
   Python: [Python USER_SETUP_GUIDE](https://github.com/AltaStata/altastata-python-package/blob/main/docs/guides/USER_SETUP_GUIDE.md).
   Import order does not matter.

## Environment

| Variable | Default (GCP PoC simulator) |
|---|---|
| `ACCOUNT_JSON_FILE` | `~/.altastata/admin/account.json` |
| `OUTPUT_DIR` | `~/.altastata/admin/rcapi-bundles` |
| `UPDATE_ACCOUNT_JSON` | `1` (writes `rcapiUsername`, the host login-key file name, UUID, and PEM back into the CISO copy of `account.json`). The user CISO zip still uses the standard name `rcapi-user.key`. |
| `RSA_BITS` | `4096` |
| `UTIMACO_ADMIN_DIR` | Simulator `Administration` directory with `csadm` and `cxitool` |
| `CSADM` | `$UTIMACO_ADMIN_DIR/csadm` |
| `ADMIN_KEY` | `$UTIMACO_ADMIN_DIR/key/ADMIN_SIM.key` |
| `RCAPI_CXITOOL` | `$UTIMACO_ADMIN_DIR/cxitool` |
| `RCAPI_HSM_DEVICE` | `3001@127.0.0.1` |
| `RCAPI_BASE_URL` | `https://127.0.0.1:8443` |
| `RCAPI_CA_CERT` | `~/rcapi/certs/ca.crt` |
| `RCAPI_CLIENT_CERT` | `~/rcapi/certs/client.crt` |
| `RCAPI_CLIENT_KEY` | `~/rcapi/certs/client.key` |
| `RCAPI_KEYS_DIR` | `~/rcapi/keys` |

`RCAPI_BASE_URL` is **not** required in the Admin environment. It lives in
the CISO zip.

## Verify from a source build

After the bundle is on a machine that can reach RCAPI:

```bash
export RCAPI_BUNDLE_DIR=$HOME/.altastata/admin/rcapi-bundles/<user>
export RCAPI_BASE_URL=https://127.0.0.1:8443          # or https://<rcapi-host>:8443
export RCAPI_TLS_INSECURE_HOSTNAME=true                # PoC if URL is an IP / bad SAN

./gradlew :altastata-core:test --tests com.altastata.cloud.utimaco.RcapiLiveBundleTests

# Or standalone main (clear PASS/FAIL)
./gradlew :altastata-core:rcapiBundleVerify -PrcapiBundleDir="$RCAPI_BUNDLE_DIR"
```

The test encrypts with `public.pem` (OAEP SHA-256), decrypts via
`RcapiKeyManager`, then signs in the HSM and verifies with the same PEM.
Runtime needs TLS 1.3 (Java 11+, or Java 8u261+).

## Security

CISO zips contain HSM login keys. Treat them like passwords: do not commit;
do not send them to Admin.
