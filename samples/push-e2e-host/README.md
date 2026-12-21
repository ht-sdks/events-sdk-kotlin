# Local Android Mobile API catalog

Debug-only instrumentation host, not a sample for release. No Google Services plugin,
`google-services.json`, test network interceptor in the SDK, or device credential access.
The project evidence bundle's `harness/control.mjs` runs the scenarios and drives the public
SDK in the target process. A normal instrumentation invocation without a session skips
the driver. That is **not** a catalog run.

## Before running

Use a disposable local backend and API 33+ emulator. The runner clears this application's
data, changes its notification permission, force-stops it for crash tests, writes real
local test data, and changes the local app's policy, grants and keys. Never point it at
shared or production resources. Use throwaway keys and an isolated workspace. Do not
put credentials, raw logs or generated evidence in this checkout.

1. In the backend checkout run `bin/cep-mobile-local`. Start Tilt with profiles `cep` and
   `events`, `LD_FLAG_OVERRIDES='{"cepMobileJwtSettings":true,"cepPushMockSkipDynamo":false}'`,
   and zero background unregistered/invalid mock probabilities. Use local backend
   environment settings for the dispatcher oracle as well. The runner expects control
   Postgres on 5432, CEP Postgres on 5436, Dynamo on 8000, SQS on 9324 and collector on
   7777. Expose the gateway and mock's plain HTTP ports on host loopback.
2. Route a **dedicated** loopback-resolving `*.local.hightouch.dev` TLS name on port 443
   to host `127.0.0.1:9780` (the runner's HTTP fault proxy). Include `/healthz`, accept
   the `:9443` authority, disable upstream retries, and do not log headers or bodies.
   Install the local CA as a user certificate on the emulator. Each launch must pass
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
   following variables locally. The harness directory is the **full scripts bundle**
   copied from the project's Android E2E evidence, not an SDK module.

| Environment variables (all prefixed `HT_E2E_`) | Meaning |
| --- | --- |
| `DISPOSABLE`, `RUN_DIR` | `yes` to allow live work; new, non-existing local output directory per run |
| `BACKEND_CORE`, `HARNESS_DIR` | Absolute paths to `packages/backend/core` and the evidence bundle's `harness` |
| `DEVICE_SERIAL`, `HOST_PACKAGE` | adb serial, `com.hightouch.analytics.kotlin.push.e2e` |
| `BASE_URL`, `GATEWAY_PORT`, `MOCK_PORT` | e.g. `https://android-e2e.local.hightouch.dev:9443/v1/mobile`, gateway HTTP port, mock HTTP port serving `/mock/push` |
| `WORKSPACE_ID`, `APP_ID`, `WRITE_KEY`, `CEP_PASSWORD` | Numeric test workspace, Android mock UUID, local collector write key, CEP login; configure local `htu` login via libpq |
| `KEY_A`, `KEY_B`, `KEY_ROGUE` | Paths to disposable RSA private PEMs. Only A's public key in slot 1 initially. B is for rotation; rogue is never registered |
| `TOPIC_IN`, `TOPIC_OUT`, `TOPIC_DOI`, `TOPIC_UNGRANTED` | Granted opt-in, opt-out and double-opt-in push topic UUIDs and an ungranted topic |
| `IOS_APP_ID`, `TOPIC_IOS_ONLY` | Raw iOS peer sharing the same model, A and `TOPIC_IN`; topic granted only to the peer |
| `NO_GUEST_APP_ID`, `NO_GUEST_TOPIC` | D3 Android fixture in a separate workspace without a guest model, with a granted topic |
| `FRESH_APP_ID`, `DISABLED_APP_ID`, `OTHER_REGION_APP_ID` | F1 disposable revision-zero Android app, F6 disabled and mismatched-region fixtures |
| `COMPOSE_FILE`, `COMPOSE_PROJECT`, `CONTAINER_PORT`, `ISOLATED_PORT` | Local Compose entry file and project with `cep-inapp-gateway`, service HTTP port and unused loopback host port for a second instance |
| `LIMIT_REDIS_URL`, `GATEWAY_RESOURCE` | Empty **dedicated local** Redis database reachable from Compose for G4; Tilt gateway log resource for G8 |
| `IMPORT_URL`, `SERVICE_KEY`, `ENGAGEMENT_CONTEXT` | H4 local HTTPS Consent Center push import `/batch` URL, local key with `can_ingest_cep_push_tokens`, JSON message context from an actual test execution. Set `NODE_EXTRA_CA_CERTS` for local TLS |

## Commands and interpretation

```sh
node "$HT_E2E_HARNESS_DIR/control.mjs" --list  # offline; no fixture access
node "$HT_E2E_HARNESS_DIR/control.mjs" catalog # or one ID, e.g. G4
# Choose another fresh HT_E2E_RUN_DIR before the independent release gate:
node "$HT_E2E_HARNESS_DIR/control.mjs" mixed
```

The controller emits redacted JSONL per case and exits nonzero on failure or a blocked
step. F1 and H4 require dashboard/warehouse confirmation in a terminal. Missing fixtures
or confirmation are not passes. H1–H3 retain a dispatcher selection in memory and call
the real backend eligibility function after the SDK mutation; they do not run a campaign
or assert warehouse synchronization. G6 and the mixed-row gate require actual local mock
FCM responses. Other delivery assertions use dispatcher eligibility unless a mock send is
explicitly recorded. G8 scans host PID logcat, Tilt gateway logs and captured collector
payloads against the run's in-memory probes. G4, both G5 configurations, and G9 use
separate Compose instances, never a restart of the Tilt gateway.

`mixed` checks token-keyed, UUID-keyed, rotation, no-evidence, restored preferences,
wrong-app and process-death variants. It checks for both rows before releasing cleanup,
then tests the backend's token selection and the mock acknowledgement. Catalog success
does not satisfy this gate. Real Firebase token delivery, device restore and reboot are
separate checks outside this synthetic-token host.

Policy mode, key membership and grants are restored on normal exit. Revisions, device,
consent, warehouse and first-time setup fixtures remain disposable. Recreate the isolated
stack after an interruption; verify no `android-e2e-*` container or adb reverse remains.
