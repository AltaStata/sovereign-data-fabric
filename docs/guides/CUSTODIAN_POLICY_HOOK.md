# Custodian policy hook

Enterprise Custodian mode (`enterprise-custodian-mode=true`) routes every
share through the org Custodian (`{org}custodian`). While a Custodian
session is running, **core auto-accepts every valid `ADDREADER`** by
default: it grants metadata to the reader and updates the readers ACL.
That keeps Desktop and the
[governance-reference](CONTAINERS.md#governance-reference-enterprise-reference)
PoC working with no extra setup.

Use a **policy hook** when your own Custodian program must allow, deny, or
defer shares (policy graph, CISO approval, audit). The hook sees **metadata
only** (`from`, `reader`, object path, data owner). It never receives
plaintext. Core still verifies signatures and, on allow, performs the
cryptographic grant.

Hook API: `com.altastata.custodian.CustodianPolicyHook` in `altastata-core`
(Java 8).

---

## Default vs hook

| Custodian `*.user.properties` | Behaviour |
|-------------------------------|-----------|
| flag absent or `custodian-policy-hook-enabled=false` | Auto-accept every valid `ADDREADER` (current PoC / Desktop). |
| `custodian-policy-hook-enabled=true` | Auto-accept is off. Each `ADDREADER` goes to the hook. |
| flag `true` and **no hook found** | Custodian session **does not start** (`SecurityException`). Fail closed: shares stay queued until a real hook is present. |

Put the flag on the **Custodian** account properties. Ordinary users do not
evaluate this hook.

Do **not** run a stock auto-accept Custodian (Desktop login as
`{org}custodian`, or the governance-reference container with the flag off)
**in parallel** with a custom hook process. Whichever session drains the
queue first wins.

Owner `SHARE` of metadata **to** the Custodian is unchanged. `REMOVEREADER`
stays auto for now.

---

## Enable a hook

1. Provision Enterprise Custodian mode as usual
   ([ADMIN_TOOL_GUIDE.md](ADMIN_TOOL_GUIDE.md),
   [ENTERPRISE.md](ENTERPRISE.md)).
2. On the Custodian `*user.properties`, set:

```properties
enterprise-custodian-mode=true
custodian-policy-hook-enabled=true
```

3. Supply the hook by **one** of these (first match wins):

| Order | How | When to use |
|-------|-----|-------------|
| 1 | `account.setCustodianPolicyHook(hook)` | Embedded in your JVM. The hook survives `loadAccountProperties`. RSA/PQC: set it before `setPassword`. HSM / HPCS / RCAPI start the event loop at property load — set the hook **before** load, or use (2) or (3). |
| 2 | `custodian-policy-hook=com.example.OrgCustodianPolicyHook` | Fully qualified class with a public no-arg constructor, on the Custodian process classpath. |
| 3 | `META-INF/services/com.altastata.custodian.CustodianPolicyHook` | One implementation class name in that file (ServiceLoader). More than one provider fails closed. |

4. Start **only** your Custodian process (logged in as `{org}custodian`).
   If the hook class is missing, login / event-loop start fails.

Leave `custodian-policy-hook-enabled` unset (or `false`) on Desktop and on
the PoC container.

---

## Implement the hook

```java
package com.example;

import com.altastata.custodian.CustodianAddReaderRequest;
import com.altastata.custodian.CustodianPolicyDecision;
import com.altastata.custodian.CustodianPolicyHook;

public class OrgCustodianPolicyHook implements CustodianPolicyHook {

    @Override
    public CustodianPolicyDecision onAddReader(CustodianAddReaderRequest request) {
        // request.getFrom(), getReader(), getObjectPath(), getDataOwner()
        // Query your graph / approval store. Do not expect file plaintext.
        if (/* policy allows */) {
            return CustodianPolicyDecision.ALLOW;
        }
        if (/* wait for CISO */) {
            return CustodianPolicyDecision.DEFER;
        }
        return CustodianPolicyDecision.DENY;
    }
}
```

| Decision | Core behaviour |
|----------|----------------|
| `ALLOW` | Same grant as auto-accept: metadata to the reader, readers ACL updated. |
| `DENY` | No grant, ACL unchanged. The `ADDREADER` change is consumed (dropped). |
| `DEFER` | No grant. The change **stays queued** and is retried on a later poll. |
| `null` or a thrown exception | Fail closed: no grant. `null` is treated as `DENY`. An exception keeps the change queued for retry. |

Keep `onAddReader` reasonably fast; it runs on the Custodian event loop.
A slow external approval should return `DEFER` and finish out of band.

---

## Minimal custom Custodian process

Your daemon only needs to:

1. Load the Custodian account directory (properties, keys or HSM/RCAPI
   config, `license.jwt`).
2. Enable the flag and register the hook (class name, ServiceLoader, or
   `setCustodianPolicyHook`).
3. Log in (`setPassword` for RSA/PQC; hardware accounts unlock on load).
4. Stay running so the change-queue poller can call the hook.

The [governance-reference](CONTAINERS.md#governance-reference-enterprise-reference)
image is the auto-accept PoC, not this hook. Point a custom image at the
same account-directory mount, add your hook JAR to the classpath, and set
the two properties above.

Tunables: [ACCOUNT_TUNABLES.md](ACCOUNT_TUNABLES.md).
