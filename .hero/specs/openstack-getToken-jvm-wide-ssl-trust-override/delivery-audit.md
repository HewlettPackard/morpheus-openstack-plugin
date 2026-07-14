# Delivery audit — openstack-gettoken-jvm-wide-ssl-trust-override

**Audited:** `git -C /Users/christia/code/morpheus-openstack-plugin diff` (working tree at `09aa327`) plus `git status --short` for untracked files
**Verdict:** SHIP
**Surface:** noteworthy

## Acceptance criteria
- [✓] Remove JVM-wide `SSLUtility.trustAllHostnames()` / `trustAllHttpsCertificates()` calls from `getToken()` — diff removes the only `getToken()` trust-all block; current method goes straight from `includeProject` to request-body construction in `src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy:3443-3481`.
- [✓] Remove dead `static ignoreSsl = true` field — field is absent from `src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy:34-38`; added test also checks `declaredFields` for absence in `src/test/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtilitySpec.groovy:7-16`.
- [✓] No regression to `callApi()` scoped SSL behavior — `callApi()` still passes `ignoreSSL: true` in `HttpApiClient.RequestOptions` at `src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy:3677-3678`; diff does not touch this method.
- [✓] `getStorageToken()` left untouched — no diff hunk touches `getStorageToken()`; current method remains at `src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy:3376-3398`.
- [✓] Build/compile passes — `./gradlew clean compileGroovy` completed successfully in this audit run.
- [~] Full `./gradlew test` passes — blocked in this audit run because `:compileTestGroovy` fails before test execution on unresolved `com.morpheusdata.core.cloud.MorpheusComputeZonePoolService` imports in untouched specs `src/test/groovy/com/morpheusdata/openstack/plugin/OpenstackCloudProviderSpec.groovy:5` and `src/test/groovy/com/morpheusdata/openstack/plugin/OpenstackOptionSourceProviderSpec.groovy:5`.

## Changes
- [✓] `src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy` — diff removes the dead `ignoreSsl` field and the `getToken()` JVM-wide SSL override block; `callApi()` remains unchanged.
- [✓] `src/test/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtilitySpec.groovy` — new Spock test asserts the class no longer declares `ignoreSsl` and the source file no longer contains `SSLUtility`.

## Open items (if any)
- Full `./gradlew test` passes — BLOCKED — `:compileTestGroovy` fails on unresolved `MorpheusComputeZonePoolService` imports in two pre-existing test files before any tests run — concrete.

## Audit notes
- The blocked test claim is legitimate in this environment: both `./gradlew compileTestGroovy` and `./gradlew test` fail with the same unresolved import in two untouched spec files, while `./gradlew clean compileGroovy` succeeds.
- The new regression test is present but weak: it is source-text/reflection based, does not execute `getToken()`, does not verify zero `SSLUtility` invocations dynamically, and does not assert that `callApi()` still sends `ignoreSSL: true` as suggested in the spec's Test Plan.
- Working-tree scope includes an unrelated `.envrc` deletion outside the spec's named files; it is not part of the claimed OpenStack SSL fix.
