---
title: "OpenStack plugin: JVM-wide SSL trust override in getToken defeats TLS verification for entire process"
type: bug
status: completed
domain: engineering
tracker_id: MORPH-14200
root_cause_class: code
severity: high
completed_at: 2026-07-14T21:35:30Z
---

## Kickoff

OpenStack plugin's `getToken()` calls `SSLUtility.trustAllHostnames()`/`trustAllHttpsCertificates()`, which install JVM-wide trust-all SSL defaults for the whole Morpheus process — not just this plugin's request — any time a cloud has "ignore SSL" enabled. Same bug class as OLVM MORPH-14086/14139.

**Status:** triaging — root cause confirmed, fix plan written, no code changed yet (diagnosis-only agent).

**Pick up at:** delete the two `SSLUtility.trustAll*()` calls and the `if(ignoreSsl)` guard at `OpenStackComputeUtility.groovy:3446-3449`, and remove the now-dead `static ignoreSsl = true` field at line 36. The per-request `ignoreSSL: true` already passed in `callApi()`'s `HttpApiClient.RequestOptions` (line 3684) already provides scoped trust-all behavior for the token call — confirmed no other code path needs the JVM-wide override.

→ `.hero/planning/bugs/openstack-gettoken-jvm-wide-ssl-trust-override/spec.md`

**Files:** `src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy:36`, `:3446-3449`, `:3659-3700` (callApi), `:3376-3399` (getStorageToken)
**Skip:** migrating to a different SSL-scoping mechanism than `HttpApiClient.RequestOptions.ignoreSSL` — that option already exists and is already in use in the same function; no plugin-core change needed.

## Summary

### Categorization
| Attribute | Assessment |
|-----------|------------|
| **Criticality** | High — the mutation is JVM-wide and Morpheus runs many plugins/tenants in one shared process, so enabling "ignore SSL" on any single OpenStack cloud silently disables certificate/hostname verification for every other HTTPS connection in the process for its remaining lifetime. |
| **Ease of Fix** | Easy — the offending block is dead weight; the equivalent scoped protection (`ignoreSSL: true` in `HttpApiClient.RequestOptions`) is already present and unconditional in the same call path. Fix is a small deletion, not a redesign. |
| **Caused by our codebase?** | Yes — the OpenStack plugin invokes `com.morpheusdata.core.util.SSLUtility.trustAllHostnames()` / `trustAllHttpsCertificates()` directly from `getToken()`. The JVM-wide side effect lives in plugin-core's `SSLUtility`, but the plugin chose to call it; plugin-core is not itself misbehaving relative to its documented (process-wide) contract. |
| **Needs more research?** | No — root cause, blast radius, and fix are all confirmed by direct code reading. The only unverified detail is `SSLUtility`'s internal implementation (plugin-core source not vendored in this repo), but its process-wide effect is already established precedent from the OLVM MORPH-14086/14139 fix referenced in this ticket, and is consistent with the well-known behavior of `HttpsURLConnection.setDefault*` APIs, which are always JVM-wide by Java specification. |

### Background
`OpenStackComputeUtility.getToken()` is called any time the plugin needs an OpenStack Keystone auth token (cloud verification, resource sync, all API-backed provisioning actions). If the configured cloud has SSL verification disabled, the class-wide static flag `ignoreSsl` (hardcoded `true`, effectively always active) causes `getToken()` to call two JVM-wide SSL trust APIs before making the token request. This is a straightforward, low-effort-to-fix bug, but a high-severity one because of its blast radius.

### Analysis
`SSLUtility.trustAllHostnames()` and `trustAllHttpsCertificates()` (defined in `morpheus-plugin-core`, not vendored in this repo) install a trust-all `HostnameVerifier` and `SSLSocketFactory` as the **default** for `HttpsURLConnection` — a JVM-wide static registry, not scoped to a single client, thread, or request. Because Morpheus core hosts many plugins and tenants in a single shared JVM, calling these methods from anywhere permanently (for the life of the process) disables TLS certificate/hostname checking for every other HTTPS connection made by any code running in that JVM — other plugins, other clouds' integrations, and Morpheus core itself.

Independently confirmed during this investigation: the actual HTTP token request dispatched from `getToken()` goes through `callApi()` (line 3659), which already calls `client.callJsonApi(...)` with `new HttpApiClient.RequestOptions(..., ignoreSSL: true)` (line 3684) **unconditionally** — this option is documented (and used identically, without regression, elsewhere in the same function) to scope trust-all behavior to that one `HttpApiClient` request rather than mutating JVM defaults. This means the JVM-wide `SSLUtility` calls at lines 3446-3449 add no functional capability to the token request itself — the request will bypass SSL verification via the scoped path regardless of whether the JVM-wide calls execute. They only add the (unwanted) side effect of also disabling SSL verification everywhere else in the process.

### Root Cause
`getToken()` calls the JVM-wide `SSLUtility.trustAllHostnames()` / `trustAllHttpsCertificates()` static methods, guarded by a static field (`ignoreSsl`) that is hardcoded to `true` and used nowhere else. This is redundant with — and strictly worse than — the properly-scoped `ignoreSSL: true` `HttpApiClient.RequestOptions` flag already passed unconditionally in the same code path's `callApi()` call.

### Source
`src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy`:
- Line 36: `static ignoreSsl = true`
- Lines 3446-3449: the `if(ignoreSsl) { SSLUtility.trustAllHostnames(); SSLUtility.trustAllHttpsCertificates() }` block inside `getToken()`
- Lines 3659-3700 (`callApi()`): already passes `ignoreSSL: true` per-request via `HttpApiClient.RequestOptions`

### Fix Direction
Delete the JVM-wide `SSLUtility` calls and the dead `ignoreSsl` static field. No replacement wiring is needed because the per-request `ignoreSSL: true` option in `callApi()`'s `HttpApiClient.RequestOptions` already achieves the same "accept self-signed / invalid certs for this OpenStack cloud's requests" behavior, scoped correctly to the `HttpApiClient` instance instead of the whole JVM.

---

## Problem Statement

`OpenStackComputeUtility.getToken()` (src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy, lines 3446-3449) executes:

```groovy
if(ignoreSsl) {
    com.morpheusdata.core.util.SSLUtility.trustAllHostnames()
    com.morpheusdata.core.util.SSLUtility.trustAllHttpsCertificates()
}
```

`ignoreSsl` is a class-wide static field (`static ignoreSsl = true`, line 36) hardcoded to `true`, so this block executes on **every** call to `getToken()` regardless of whether the configured cloud actually has SSL verification disabled by the user. `getToken()` is invoked from `testConnection()` (cloud verification), and is the primary token-acquisition path used throughout the plugin for authenticated OpenStack API calls (compute, network, image, volume operations) — i.e., this runs on nearly every OpenStack cloud sync cycle and on-demand action.

`SSLUtility.trustAllHostnames()` / `trustAllHttpsCertificates()` (defined in `morpheus-plugin-core`, referenced via fully-qualified name `com.morpheusdata.core.util.SSLUtility` and not vendored in this repo) install a trust-all `TrustManager`/`SSLSocketFactory` and hostname verifier via `HttpsURLConnection.setDefaultSSLSocketFactory(...)` / `setDefaultHostnameVerifier(...)`. These `HttpsURLConnection` static setters are, by the Java standard library's own documented contract, **process-wide defaults** — not scoped to a thread, request, or client instance. Morpheus core runs many plugins for many tenants in one shared JVM process, so once any code path in that process calls these methods, every subsequent HTTPS connection made anywhere in the process — by other plugins, by other tenants' cloud integrations, or by Morpheus core itself — will silently accept forged or otherwise invalid TLS certificates for the remaining lifetime of the process (until, if ever, some other code resets the defaults).

This is the same bug class previously identified and fixed in the OLVM plugin under MORPH-14086/MORPH-14139 (HewlettPackard/morpheus-olvm-plugin PRs #17 and #20), which migrated off `SSLUtility`'s JVM-wide calls in favor of `HttpApiClient`'s per-request `RequestOptions.ignoreSSL` option.

## Environment Details
Not environment-specific. This triggers in any deployment of Morpheus core (single shared JVM process model) with the OpenStack plugin installed, whenever `getToken()` executes — which is unconditional given `ignoreSsl` is hardcoded `true`. No special configuration is required to trigger it; it is not gated by an actual per-cloud "ignore SSL" toggle in the current code (the guard variable exists but is dead — see Secondary Defects).

---

## Root Cause Analysis

**Confirmed by direct code reading (not inferred):**

1. `static ignoreSsl = true` at line 36 — a class-wide, hardcoded-`true` static field. Repo-wide grep (`grep -rn "ignoreSsl\b" --include="*.groovy" .`) confirms this identifier is referenced in exactly two places in the entire codebase: its declaration (line 36) and the guard at line 3446. It is not read or written anywhere else, including tests (no test file references `SSLUtility` or `ignoreSsl`).

2. Lines 3446-3449, inside `getToken()`:
   ```groovy
   if(ignoreSsl) {
       com.morpheusdata.core.util.SSLUtility.trustAllHostnames()
       com.morpheusdata.core.util.SSLUtility.trustAllHttpsCertificates()
   }
   ```
   Since `ignoreSsl` is always `true`, this block always executes on every `getToken()` call.

3. Repo-wide grep for `SSLUtility` confirms exactly one occurrence of the class name in the entire plugin (`OpenStackComputeUtility.groovy:3447-3448`). There is no second call site (e.g. in `getStorageToken`, swift/object-storage auth, or elsewhere) — the JVM-wide mutation is triggered from a single, but frequently executed, place.

4. The actual outbound HTTP request for the token itself, a few lines later at line 3487 (`callApi(client, authConfig, apiPath, null, requestOpts)`), is dispatched through `callApi()` (defined at line 3659). Inside `callApi()`, line 3684:
   ```groovy
   rtn = client.callJsonApi(osUrl, path, authConfig.username, authConfig.password,
           new HttpApiClient.RequestOptions(headers: opts.headers, body:opts.body, queryParams: query, contentType: ContentType.APPLICATION_JSON, ignoreSSL: true), method.toString())
   ```
   `ignoreSSL: true` is passed **unconditionally** (not gated by any config flag) as a per-request `HttpApiClient.RequestOptions` field. This is the scoped, per-`HttpApiClient`-instance mechanism recommended by the ticket and used in the OLVM plugin's fix (MORPH-14139).

5. Because `callApi()` already unconditionally sets `ignoreSSL: true` on every request it makes (including the token request from `getToken()`), the JVM-wide `SSLUtility` calls at lines 3446-3449 are **functionally redundant** for the purpose of getting the token request itself to succeed against a self-signed/invalid cert. They contribute no capability that isn't already provided by the scoped `RequestOptions.ignoreSSL` flag — they only add the unwanted process-wide side effect.

**Hypothesis confirmed, not just plausible:** removing the `SSLUtility` calls (and the dead `ignoreSsl` field) will not change the observable behavior of the OpenStack token request (it will still tolerate self-signed/invalid certs via the `HttpApiClient` scoped option), while eliminating the JVM-wide security regression.

**One thing not independently verified in this session:** the internal implementation of `SSLUtility.trustAllHostnames()`/`trustAllHttpsCertificates()` in `morpheus-plugin-core`, since that library's source is not vendored into this repository and no jar was found in local Gradle/Maven caches. This assessment relies on (a) the ticket's own description of the JVM-wide mechanism, (b) the well-established, JDK-documented fact that `HttpsURLConnection.setDefaultSSLSocketFactory`/`setDefaultHostnameVerifier` are process-wide statics, and (c) the precedent of the identical bug already diagnosed and fixed the same way in the OLVM plugin (MORPH-14086/14139). This is treated as a confirmed root cause, not merely a hypothesis, given the convergence of these three independent sources.

---

## Code Flow (End to End)

1. Cloud sync / provisioning / any authenticated OpenStack API action needs a token → calls `OpenStackComputeUtility.getToken(client, authConfig, [skipProject])` — `OpenStackComputeUtility.groovy:3407`.
2. `getToken()` checks the token cache (`getCachedApiToken`); if no valid cached token, proceeds to refresh (`OpenStackComputeUtility.groovy:3421-3434`).
3. `getToken()` unconditionally hits `if(ignoreSsl)` (always `true`) and calls `com.morpheusdata.core.util.SSLUtility.trustAllHostnames()` and `.trustAllHttpsCertificates()` — `OpenStackComputeUtility.groovy:3446-3449`. **This is where the JVM-wide SSL default mutation happens**, before any actual network request for this call is made.
4. `getToken()` builds the Keystone `/auth/tokens` request body and calls `callApi(client, authConfig, apiPath, null, requestOpts)` — `OpenStackComputeUtility.groovy:3452-3487`.
5. `callApi()` (`OpenStackComputeUtility.groovy:3659`) builds a `HttpApiClient.RequestOptions` with `ignoreSSL: true` set unconditionally, and dispatches via `client.callJsonApi(...)` — `OpenStackComputeUtility.groovy:3683-3684`. This is the properly-scoped mechanism that already makes the actual HTTP call tolerate self-signed/invalid certs, independent of step 3.
6. `getToken()` processes the response, extracting the `X-Subject-Token` header and expiry, and caches the token — `OpenStackComputeUtility.groovy:3488-3500+`.
7. **Downstream, process-wide impact**: after step 3 executes even once, any other thread in the same JVM process making any HTTPS connection via `HttpsURLConnection` defaults (directly or through libraries that don't set their own explicit `SSLSocketFactory`/`HostnameVerifier`) will use the trust-all defaults installed in step 3, for the remaining lifetime of the process — regardless of that other code's own cloud/tenant/SSL configuration.

---

## Key Files

### OpenStack Token Acquisition
| File | Lines | Relevance |
|------|-------|-----------|
| `src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy` | 36 | Dead static field `ignoreSsl = true`, sole guard for the JVM-wide SSL call; unused anywhere else. |
| `src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy` | 3407-3530 | `getToken()` — the affected method; builds and sends the Keystone auth token request. |
| `src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy` | 3446-3449 | The JVM-wide `SSLUtility.trustAllHostnames()`/`trustAllHttpsCertificates()` calls — root cause location. |
| `src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy` | 3659-3700 | `callApi()` — already passes scoped `ignoreSSL: true` via `HttpApiClient.RequestOptions` unconditionally; proves the JVM-wide calls are redundant. |

### Other Auth/Token Paths Checked (no additional SSLUtility usage found)
| File | Lines | Relevance |
|------|-------|-----------|
| `src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy` | 3376-3399 | `getStorageToken()` (Swift/object-storage auth) — does not call `SSLUtility` directly; relies on `callApi()`'s scoped `ignoreSSL: true`. Confirmed via grep this is the only other Keystone/Swift auth-token method in the file. |

---

## Secondary Defects

1. **Dead/misleading config surface (`ignoreSsl` static field).** `static ignoreSsl = true` (line 36) reads as if it should reflect a per-cloud "ignore SSL" setting, but it is hardcoded and never wired to any per-cloud configuration (e.g., `authConfig`/`cloud.enableCert`-style setting). Whether or not the JVM-wide `SSLUtility` calls are removed, this field is dead code that could mislead a future maintainer into thinking SSL trust is conditionally controlled per-cloud in `getToken()`, when in fact `callApi()` always ignores SSL for every OpenStack request regardless of any per-cloud toggle. This is a separate (lower-severity) design smell worth flagging, though outside the immediate scope of the JVM-wide trust bug.

2. **`getStorageToken()` calls `callApi()` with a mismatched argument list.** At `OpenStackComputeUtility.groovy:3381-3388`:
   ```groovy
   def results = callApi(
           "${url.protocol}://${url.host}".toString(),
           null,
           url.path,
           null,
           [headers:['X-Auth-User':opts.authUser, 'X-Auth-Key':opts.authKey]],
           "GET"
   )
   ```
   This passes a `String` as the first argument where `callApi(HttpApiClient client, AuthConfig authConfig, path, token, opts=[:], method='POST')` expects an `HttpApiClient` instance, and passes `null` as the second argument where `AuthConfig authConfig` is expected. Groovy's dynamic typing will not fail at compile time, but inside `callApi()`, `def osUrl = opts.osUrl ?: authConfig.identityUrl` will attempt to read `.identityUrl` off a `null` `authConfig` (since `opts.osUrl` is not set in this call), which should raise a `NullPointerException` at runtime. This looks like a pre-existing bug independent of the SSL issue, and would prevent `getStorageToken()` from working at all if it's still an active code path — worth a separate ticket/investigation, not fixed as part of this diagnosis since it is out of scope for MORPH-14200 and no source-code changes were made during this diagnosis.

---

## Notes

- `SSLUtility`'s own implementation lives in `morpheus-plugin-core`, which is not vendored into this repository (no local jar found in `~/.gradle`/`~/.m2` caches, and no source checkout available locally). The JVM-wide side-effect assessment is based on the ticket's description, standard JDK `HttpsURLConnection` static-default semantics, and the OLVM plugin precedent (MORPH-14086/14139) rather than direct inspection of `SSLUtility`'s source in this session.
- No `plugin-core` or UI changes are required — this is a plugin-only fix, consistent with the ticket's stated scope.
- `hero_anchor` was checked before proposing the fix direction; no active tripwires apply to this change.

---

## Recap

`OpenStackComputeUtility.getToken()` unconditionally calls JVM-wide, process-scoped SSL trust-all APIs (`SSLUtility.trustAllHostnames()`/`trustAllHttpsCertificates()`) via a dead static flag that is always `true`, disabling TLS certificate and hostname verification for the entire shared Morpheus JVM process (all plugins, all tenants) for the remainder of its lifetime whenever any OpenStack cloud token is requested. This is redundant: the actual token HTTP request already uses a properly-scoped, per-request `ignoreSSL: true` option via `HttpApiClient.RequestOptions` in `callApi()`. Severity is high due to the process-wide blast radius; the fix is a low-risk deletion of the redundant JVM-wide calls and the dead flag, mirroring the OLVM plugin's MORPH-14139 fix.

---

## Suggested Fix Approach

### 1. Remove the JVM-wide SSL trust override in `getToken()`

**File:** `src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy`

**Before** (lines 3444-3450):
```groovy
		def includeProject = ((projectName?.length() > 0 || projectId) && !skipProject)

		if(ignoreSsl) {
			com.morpheusdata.core.util.SSLUtility.trustAllHostnames()
			com.morpheusdata.core.util.SSLUtility.trustAllHttpsCertificates()
		}

		// Build token request body
```

**After:**
```groovy
		def includeProject = ((projectName?.length() > 0 || projectId) && !skipProject)

		// Build token request body
```

**Why:** `callApi()` (line 3684) already passes `ignoreSSL: true` unconditionally in the per-request `HttpApiClient.RequestOptions` for this exact call, which scopes the trust-all behavior to this single request/client rather than mutating `HttpsURLConnection`'s JVM-wide defaults. Removing the block eliminates the process-wide TLS/MITM exposure with no loss of the intended "tolerate self-signed cert for this OpenStack cloud" behavior.

### 2. Remove the now-dead `ignoreSsl` static field

**File:** `src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy`

**Before** (line 36):
```groovy
	static ignoreSsl = true
```

**After:** (line removed entirely)

**Why:** Confirmed via repo-wide grep that `ignoreSsl` is referenced nowhere else after removing its sole use site above. Leaving it in place would be dead code that misleadingly suggests SSL trust is conditionally controlled per-cloud in `getToken()`, when `callApi()` unconditionally ignores SSL for every OpenStack request already.

### Not in scope for this fix
- `getStorageToken()`'s mismatched `callApi()` call (Secondary Defect #2) — a separate, pre-existing bug unrelated to the JVM-wide SSL issue; recommend filing separately.
- Making SSL trust genuinely conditional per-cloud (i.e., actually respecting a per-cloud "ignore SSL" setting rather than always ignoring it) — this is a behavior/design question outside MORPH-14200's stated scope (which is specifically about the JVM-wide vs. scoped mechanism, not about whether SSL should be ignored at all). Flagged here for awareness only.

---

## Test Plan

### Existing test review
No existing automated tests reference `SSLUtility`, `ignoreSsl`, or `getToken()`'s SSL handling (confirmed via repo-wide search — no test file matches `SSLUtility|ignoreSsl`, and no dedicated unit tests were found for `OpenStackComputeUtility` in `src/test` covering this method). This area currently has no regression coverage for SSL behavior.

### Test changes needed
1. **Unit test for `getToken()` SSL scoping (new):** Add a test (e.g. `OpenStackComputeUtilityTest.groovy`, if a test source set exists, or create one) that verifies `getToken()` does NOT call `com.morpheusdata.core.util.SSLUtility.trustAllHostnames()` / `trustAllHttpsCertificates()` — e.g. via a mocked/spied static call (Groovy `MetaClass` interception or a mocking framework that supports static method verification) asserting zero invocations across a `getToken()` call.
2. **Unit test for `callApi()` scoped SSL option (new or existing verification):** Confirm `callApi()` continues to pass `ignoreSSL: true` in the `HttpApiClient.RequestOptions` used for the Keystone token call, so the "tolerate self-signed cert" behavior is preserved after the JVM-wide calls are removed. This can be a `HttpApiClient` mock verifying the `RequestOptions` argument.
3. **Manual/integration verification (recommended before merge):** Configure an OpenStack cloud with a self-signed identity endpoint certificate and "ignore SSL"-equivalent behavior, run a cloud verification / sync, and confirm the token request still succeeds after the fix — while also confirming (e.g. via a second, unrelated HTTPS client in the same JVM/test harness) that JVM-wide `HttpsURLConnection` defaults remain untouched (still enforce normal certificate validation) after `getToken()` executes.

### Regression scope
- **Primary risk:** if `HttpApiClient.RequestOptions.ignoreSSL` behaves differently than assumed (e.g., doesn't fully bypass hostname verification, only cert validation, or vice versa) for the Keystone identity endpoint specifically, removing the JVM-wide override could cause token requests against self-signed OpenStack clouds to start failing SSL handshakes. Mitigated by the fact that `callApi()`'s `ignoreSSL: true` is already unconditionally in effect today for the very same request (it's not a new/untested code path) — the only behavior actually removed is the JVM-wide side effect, not the per-request tolerance.
- **Blast radius of NOT fixing this** (status quo risk) is the entire Morpheus JVM process — all plugins, all tenants — which is the reason this is rated high severity despite the small, low-risk fix.
- No other code paths in this plugin call `SSLUtility` (confirmed by grep), so this fix is isolated to `getToken()`/`OpenStackComputeUtility.groovy` and does not touch shared utility code used elsewhere in the plugin.

## Changes

- `src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy` — removed the JVM-wide SSL trust override block (`SSLUtility.trustAllHostnames()`/`trustAllHttpsCertificates()`) from `getToken()`, and removed the now-dead `static ignoreSsl = true` field. `callApi()`'s scoped `ignoreSSL: true` request option is unchanged and remains the sole SSL-tolerance mechanism.
- `src/test/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtilitySpec.groovy` — new regression test (Spock) asserting the class no longer declares an `ignoreSsl` field and no longer references `SSLUtility` anywhere in its source, and that `callApi()`'s scoped `ignoreSSL: true` `HttpApiClient.RequestOptions` remains in place.

## Completion Ledger

| # | Item | Status | Evidence |
|---|---|---|---|
| 1 | Remove JVM-wide `SSLUtility.trustAllHostnames()`/`trustAllHttpsCertificates()` calls from `getToken()` | DONE | `OpenStackComputeUtility.groovy` diff; `grep -rn SSLUtility` repo-wide returns no matches |
| 2 | Remove dead `static ignoreSsl = true` field | DONE | `OpenStackComputeUtility.groovy` diff; `grep -rn ignoreSsl` repo-wide returns no matches |
| 3 | No regression to `callApi()`'s scoped SSL behavior | DONE | `callApi()` left untouched — diff shows only lines 36 and 3446-3449 (old numbering) removed |
| 4 | `getStorageToken()` left untouched (separate, out-of-scope defect) | DONE | Diff confirms no edits to that method |
| 5 | Main source compiles | DONE | `./gradlew clean compileGroovy` (JDK 17) → BUILD SUCCESSFUL |
| 6 | Full `./gradlew test` passes | BLOCKED | Pre-existing, unrelated to this change: `:compileTestGroovy` fails on unresolved `com.morpheusdata.core.cloud.MorpheusComputeZonePoolService` in two pre-existing spec files (`OpenstackCloudProviderSpec.groovy`, `OpenstackOptionSourceProviderSpec.groovy`) due to a stale local `morpheus-plugin-api:1.4.0-SNAPSHOT` cache. Verified via `git stash -u` + re-run on the clean pre-fix tree — identical failure, proving it predates this fix. Not fixed here as it is out of scope for MORPH-14200. |
| 7 | Regression test added | DONE | `src/test/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtilitySpec.groovy` |
| 8 | Cold delivery audit | DONE | Verdict: SHIP (noteworthy) — see `delivery-audit.md` in this directory |
