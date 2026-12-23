# Local Android Mobile API catalog

Debug-only instrumentation host, not a sample for release. No Google Services plugin,
`google-services.json`, test network interceptor in the SDK, or device credential access.
Use the Tier 2 controller (`control.mjs`) for the
[current contract](#external-controller-and-oracle). It drives the public SDK in the
target process. The previous evidence bundle targets an older gateway. A normal
instrumentation invocation without a session skips the driver. That is **not** a catalog run.

## Before running

Use a disposable local backend and API 33+ emulator. The runner clears this application's
data, changes its notification permission, force-stops it for crash tests, writes real
local test data, and changes the local app's policy, grants and keys. Never point it at
shared or production resources. Use throwaway keys and an isolated workspace. Do not
put credentials, raw logs or generated evidence in this checkout.

1. In the backend checkout run `bin/cep-mobile-local`. Start Tilt with profiles `cep` and
   `events`, `LD_FLAG_OVERRIDES='{"cepPushMockSkipDynamo":false}'`, and zero
   background unregistered/invalid mock probabilities. Use local backend
   environment settings for the dispatcher oracle as well. The runner expects control
   Postgres on 5432, CEP Postgres on 5436, Dynamo on 8000, SQS on 9324 and collector on
   7777. Expose the gateway and mock's plain HTTP ports on host loopback.
2. Route a **dedicated** loopback-resolving `*.local.hightouch.dev` TLS name on port 443
   to host `127.0.0.1:9780` (the runner's HTTP fault proxy). Include `/healthz`, accept
   the `:9443` authority, disable upstream retries, and do not log headers or bodies.
   Install the local CA as a user certificate on the emulator. Each enabled launch must pass
   `mobileHealthCheck()` from the app process. Control uses `adb reverse tcp:9779 tcp:9779`,
   TLS uses `9443 → 443`, and analytics uses `7777 → 9781 → collector:7777` so G8 can
   inspect the uncompressed batch. Leave those reverse ports free; the runner manages them.
3. Install both APKs on that emulator:

   ```sh
   ANDROID_SERIAL="$HT_E2E_DEVICE_SERIAL" ./gradlew -PpushE2E \
     :samples:push-e2e-host:installDebug :samples:push-e2e-host:installDebugAndroidTest
   ```

4. Use Node 22+, Python 3, adb, AWS CLI, psql, Tilt, Docker Compose v2, and a backend
   checkout with `@swc-node/register` available from its core directory. Export the
   following variables locally. The harness directory is the **full Tier 2 scripts
   bundle**, not an SDK module.

| Environment variables (all prefixed `HT_E2E_`) | Meaning |
| --- | --- |
| `DISPOSABLE`, `RUN_DIR` | `yes` to allow live work; new, non-existing local output directory per run |
| `BACKEND_CORE`, `HARNESS_DIR` | Absolute paths to `packages/backend/core` and the directory containing `control.mjs` |
| `DEVICE_SERIAL`, `HOST_PACKAGE` | adb serial, `com.hightouch.analytics.kotlin.push.e2e` |
| `BASE_URL`, `GATEWAY_PORT`, `MOCK_PORT` | e.g. `https://android-e2e.local.hightouch.dev:9443/v1/mobile`, gateway HTTP port, mock HTTP port serving `/mock/push` |
| `WORKSPACE_ID`, `APP_ID`, `WRITE_KEY`, `CEP_PASSWORD` | Numeric test workspace, Android mock UUID, local collector write key, CEP login; configure local `htu` login via libpq |
| `KEY_A`, `KEY_B`, `KEY_ROGUE` | Paths to disposable RSA private PEMs. Only A's public key in slot 1 initially. B is for rotation; rogue is never registered |
| `TOPIC_IN`, `TOPIC_OUT`, `TOPIC_DOI`, `TOPIC_UNGRANTED` | Granted opt-in, opt-out and double-opt-in push topic UUIDs and an ungranted topic |
| `IOS_APP_ID`, `TOPIC_IOS_ONLY` | Raw iOS peer sharing the same model, A and `TOPIC_IN`; topic granted only to the peer |
| `OTHER_MODEL_APP_ID` | D9 `mobile_api` peer in the same workspace with key A and `TOPIC_IN` but a different parent model |
| `NO_GUEST_APP_ID`, `NO_GUEST_TOPIC` | D3 Android fixture in a separate workspace without a guest model, with a granted topic |
| `FRESH_APP_ID`, `DISABLED_APP_ID`, `OTHER_REGION_APP_ID`, `LEGACY_APP_ID` | F1 disposable revision-zero Android app, F6 disabled, mismatched-region and legacy fixtures |
| `COMPOSE_FILE`, `COMPOSE_PROJECT`, `CONTAINER_PORT`, `ISOLATED_PORT` | Local Compose entry file and project with `cep-inapp-gateway`, service HTTP port and unused loopback host port for a second instance |
| `LIMIT_REDIS_URL`, `GATEWAY_RESOURCE` | Empty **dedicated local** Redis database reachable from Compose for G4; Tilt gateway log resource for G8 |
| `IMPORT_URL`, `SERVICE_KEY` | `https://cep-consent-center.local.hightouch.dev/api/v1/push-tokens/batch` and local key authorized for imports and subscription batch-get. Set `NODE_EXTRA_CA_CERTS` for local TLS |
| `BATCH_GET_BODY` | D8 one-item JSON template for `/api/v1/subscriptions/batch-get` with literal `"$appId"`, `"$profileId"`, `"$topicId"` placeholders and `includeConsentVersion: true` |
| `IMPORT_BODY`, `ENGAGEMENT_CONTEXT` | H4 one-item JSON import template with `"$appId"`, `"$token"` and optional `"$deviceId"` placeholders; JSON message context from an actual local test execution |

## Commands and interpretation

```sh
node "$HT_E2E_HARNESS_DIR/control.mjs" --list  # offline; no fixture access
node "$HT_E2E_HARNESS_DIR/control.mjs" catalog # or one ID, e.g. G4
```

The Tier 2 catalog has 51 cases (G5 retired). The controller emits redacted JSONL per case and exits nonzero on failure or a blocked
step. F1 and H4 require dashboard/warehouse confirmation in a terminal. Missing fixtures
or confirmation are not passes. H1–H3 retain a dispatcher selection in memory and call
the real backend eligibility function after the SDK mutation; they do not run a campaign
or assert warehouse synchronization. G6 requires actual local mock FCM responses.
Other delivery assertions use dispatcher eligibility unless a mock send is
explicitly recorded. G8 scans host PID logcat, Tilt gateway logs and captured collector
payloads against the run's in-memory probes. G4 and G9 use separate Compose instances,
never a restart of the Tilt gateway. Real Firebase delivery, device restore and reboot
are separate checks outside this synthetic-token host.

Policy mode, key membership and grants are restored on normal exit. Revisions, device,
consent, warehouse and first-time setup fixtures remain disposable. Recreate the isolated
stack after an interruption; verify no `android-e2e-*` container or adb reverse remains.

## External controller and oracle

Use fresh installations. Create fixtures with `registration_method = mobile_api`
and per-app consent salts. Remove shared Mobile digest and consent keys and runtime
rollout overrides from all gateway launchers. A credential from the previous
gateway can return `401 installation_invalid`. Keep a separate `legacy` app for
negative routing tests. Drop the old `mixed` command and disk seeding. A new app
starts as a guest until the host calls `identify`.

`init` accepts `enabled` (default true; false skips health) and `cancel` (logout
immediately on launch). `enabled` and `collection` commands take a boolean `value`.
Inspect `state`, `deletion`, `enabled`, `collection` and the server, not just `user`.
The host doesn't inspect `state.json` or `credential.bin`. `diagnostics` contains
strings, as available: `apiLevel`, `mainProcess`, `safetyWorkAccepted`, `credential`,
`environmentKey`, `baseUrl`, `deviceId`, `phase`, `observedSuffix`, `acknowledgedSuffix`,
`retryFloors`, `stateSeq`, `linkState`, `linkVersion`, `tokenVersion`, `providerStatus`,
`linkVerified`, `inFlight`. Don't infer success from intermediate values or request counts.

| Case | Controller action and required evidence |
| --- | --- |
| A2 | `identify` before `register`. Capture `POST /devices` with `startLinkIntent: true`, key K. Expect `link_pending` at version 0, `intentRequestId = K`, then `PUT /devices/link` with that ID, `expectedLinkVersion: 0` and a new key. No separate `PUT /devices/link-intent`. A raw replay changing the flag with K gets `409 idempotency_conflict`. |
| A2 logout race | Hold or lose the registration reply; call `logout` before the first snapshot. Repeat after restart (resupply the same token) and with an early `401` on state. Probe with K; replay with the same inputs and K on `installation_invalid`. For a committed pending intent require `DELETE /devices/link` with `X-Hightouch-Link-Version: 0` and `X-Hightouch-Cancel-Intent: K`. Confirm server guest at version 1 and a successful `guestRead`. |
| A5, B8, C3, D4 | Token takeover without sign-in, unlink and cancellation start fresh guests. Expect `source: DEFAULT`, opt-out `SUBSCRIBED`, opt-in `UNSUBSCRIBED`, independent of prior choices. Check old owner retirement and inherited provider rejection on takeover. |
| B5, C2 | Failed enforced sign-in leaves `link_pending`, no previous profile delivery, guest marketing `suppressed`, SDK `NotGuest`, raw guest request `409 stale_link`. |
| B9, D2 | Write a default value explicitly: `EXPLICIT`, fresh version, other topics unchanged. Repeat guest logout and rotate token; choices survive and link version stays fixed. |
| B, D5–D8 | Re-identify a user whose link is verified with another JWT: `result: ReusedLink`, no `verified` field; `linkVerified` still describes the original link. Full profile reads independently require verification. Off/warn allow blind writes in both directions. |
| D8–D10 | Use `save` then `slot` for versions. Local reuse gives `NeedsVersion`; server staleness gives `StaleConsent`. `importVersion` takes `consentVersion` and optional `save` for a Consent Center profile version. Test cross-app/model rejection on a shared topic. Never log versions. |
| E, G1–G3, G8 | Drop replies and restart. Check convergence, same-key replay only for unchanged inputs, state reads on conflicts and nondecreasing `stateSeq` per installation. Accept additive response fields. Disable Analytics, queue logout or wipe, then enable without a foreground or token event: work must resume. With only collection off, logout, wipe and unsubscribe remain available. |
| F4 (KT-1), F6 | Force link `503 verification_unavailable`: profile reads must reach the gateway and fail closed. Log out, rotate and read guest consent before link backoff expires. A legacy or disabled app returns `403 mobile_not_enabled`. |
| F5 | After switching from Warn to Enforce with an unverified link, supply a fresh valid JWT through `identify` or `setJwt`. Expect a new link-intent followed by a link, `linkVerified: true` and restored delivery without logout. |
| G4, G5 | Rate-limit `PUT /devices/link-intent` on an account switch. Respect the hold `Retry-After` but allow logout, wipe and unsubscribe on the separate safety budget. Retire G5; current 503s are `policy_unavailable`, `verification_unavailable`, `dependency_unavailable`. |
| H1–H4 | Carry `ht_push_link_version` through marketing selection; suppress stale sessions. Confirm the dispatcher filters by registration method before deduplication. Verify processor receipt of all three ignored legacy token events for Mobile and successful engagement tracking. H4 step 2: batch import returns HTTP 200 with per-item `ok: false, code: mobile_import_disabled` for Mobile; legacy imports still work. |
