# Android push sample: local Mobile QA

Use a debug build on an emulator with Google APIs or a USB device. The sample uses
real FCM tokens. Use a mock **Android** push app created with
`registration_method = mobile_api`, test profiles and test keys only. Start with
fresh app data against the current gateway. A legacy app returns `403 mobile_not_enabled`.
The sample's Mobile URL override, diagnostics and health check are internal QA APIs.

## Connect the device

1. On the development machine, run `bin/cep-mobile-local` in the backend checkout.
   Start Tilt with `-l cep -l events` and
   `LD_FLAG_OVERRIDES='{"cepPushMockSkipDynamo":false}'`.
   Install the local gateway CA as a **user CA** on the device. On API 24+ only
   debuggable builds add user CAs to the trust anchors; API 23 trusts them by default.
   No certificates or signing keys belong in this app.
2. Run the Swift sample's [test-token-server.mjs](https://github.com/ht-sdks/events-sdk-swift/blob/b27cb9b0e4a5f038dac56c0a8dafb4b4bf01e447/Examples/apps/PushTestApp/test-token-server.mjs)
   on the development machine. Set `QA_APP_ID` to the Android app UUID, `QA_USERS`
   to a JSON array of exact test profile IDs, `QA_RSA_KEY_PATH` to the test private
   key and `QA_KID` to the configured key ID. This fixture has no authentication;
   keep it on loopback. Skip this step and leave the JWT URL blank to disable the handler.
3. Forward all three ports:

   ```sh
   adb reverse tcp:9443 tcp:443
   adb reverse tcp:7777 tcp:7777
   adb reverse tcp:9098 tcp:9098
   ```

4. Set these values in **Settings** or in the repository root's gitignored
   `local.properties` before building `:samples:kotlin-android-push-app:installDebug`.
   Settings override the build defaults; **Reset to local.properties** removes those
   overrides. Use the Android app's actual region.

   ```properties
   hightouch.writeKey=<test write key>
   hightouch.appId=<Android app UUID>
   hightouch.apiHost=localhost:7777/v1
   hightouch.mobileRegion=aws-us-east-1
   hightouch.mobileBaseUrl=https://cep-inapp-gateway.local.hightouch.dev:9443/v1/mobile
   hightouch.messagesHost=cep-inapp-gateway.local.hightouch.dev:9443
   hightouch.jwtUrl=http://localhost:9098/push/jwt
   ```

5. Tap **Check gateway**. Expect `200` from `/healthz` using the SDK's own HTTP
   client. The gateway name resolves to loopback; `adb reverse` forwards the port,
   not DNS or trust. A browser check is not equivalent. For `404` or `421`, add
   `cep-inapp-gateway.local.hightouch.dev:9443` to the TLS terminator's site.
   Mobile always uses HTTPS. Only the local collector and test JWT server use HTTP.

## Exercise the API

- A new Mobile app starts as a guest, even with a previous Analytics sign-in.
  This QA app uses **Log in** to simulate the host's explicit `identify` call.
  In a real app, identify on launch when the host has a signed-in session.
  If you identify before FCM registration, expect registration directly in
  `link_pending`, then a link without another link-intent request.
- **Refresh same** resubmits the current token; **Register
  custom token** calls `register` with a replacement. The mock provider rejects
  FCM tokens containing `unregistered`. A later real FCM refresh can replace the test token.
- **Log in** with an exact profile ID, including any surrounding spaces. **Fetch JWT**
  posts `{userId, appId}` to the endpoint and fills the ID and masked JWT from
  `{pkid, jwt}`. Alternatively enter a test JWT or leave it blank. While configured,
  the handler may fetch a JWT even for an empty field. Repeat under each server
  verification setting. Inspect **Last result** and **Link state** separately.
  Repeat with the same verified ID and a different JWT: `ReusedLink` doesn't verify
  the replacement. For an unverified link, switch to Enforce and supply a fresh
  valid JWT through **Switch user** (same ID) or **Set JWT**. Expect a new, verified link.
- **Switch user** calls identify directly. Try **Set JWT**, **Log out** (also as
  a guest), and **Wipe data**. Watch link state and deletion status for completion;
  a cleared requested user doesn't mean the server has unlinked yet.
- In **Subscription consent**, choose guest or profile, enter a lowercase topic UUID,
  then read (or prepare a profile update). Subscribe or unsubscribe with that displayed
  version. **Replay previous version** tests local single-use enforcement. To test
  server `409 stale_consent`, change the same choice from a second client between
  read and write. Re-read after a stale result; the sample never silently retries.
  After logout from a link or cancellation, read an opt-out topic as guest:
  expect `SUBSCRIBED (DEFAULT)` even if the profile opted out. Unsubscribe as
  guest, log out again, and confirm `UNSUBSCRIBED (EXPLICIT)` is preserved.
- For deterministic token timing, lost responses, rate limits and gateway
  assertions, use the [instrumentation host](../push-e2e-host/README.md).

Use a **legacy app ID** with both Mobile region and base URL blank to exercise
legacy push. Changing environments can retire the previous Mobile installation
in the background.
