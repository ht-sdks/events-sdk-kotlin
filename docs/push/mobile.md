# Android Mobile API preview

**Unreleased.** These examples describe the opt-in API under review, not the 0.2.0
artifact. Test on a separate installation first. [Cutover is one-way](migration.md);
production rollout requires a passing mixed-row dispatch test.

## Configure the Android app

Complete the [Firebase and manifest setup](integration.md) first. Use the Hightouch
**Android push app UUID** (not your package name, Firebase app ID or iOS app ID) and
the app's region. Initialize in `Application.onCreate` in the main process, after
unlock. FCM or WorkManager can start the process without an Activity.

```kotlin
import com.hightouch.analytics.kotlin.push.*

val config = HightouchPushConfig.Builder(androidAppId, HightouchMobileRegion.AWS_US_EAST_1)
    .setAuthHandler(authHandler) // optional; see below
    .build()
HightouchPush.initialize(this, writeKey, config)
```

`HightouchPushConfig.Builder(androidAppId).setMobileRegion(region)` is equivalent.
Use `HightouchMobileRegion.AWS_US_EAST_1` or `HightouchMobileRegion.AWS_US_EAST_2`.
The region routes `/v1/mobile` independently of Analytics `apiHost`, request factories
and the messages host. An unknown region or malformed app UUID gives
`Unavailable(INVALID_CONFIGURATION)`; it doesn't switch to legacy registration.

Mobile requires Android 6.0 (API 23) or later and the main process. On API 21–22
or in secondary processes, expect `Unavailable(UNSUPPORTED_PLATFORM)`. There's no
Direct Boot support. Keep push identity calls and your
[FCM service](integration.md#host-app-firebasemessagingservice) in the main process.

The SDK registers from a current Firebase token, not a restored preference. Forward
`onNewToken` to `HightouchFirebaseMessagingService.handleTokenRefresh` if you own the
service. If you call `HightouchPush.register(token)` yourself, supply the unchanged
token from Firebase, never a cached copy. The SDK doesn't call `deleteToken()`.
The installation credential is wrapped with an Android Keystore key and stored in
`noBackupFilesDir`. It authenticates the installation, not the user.

## Identify the signed-in user

Use the exact profile ID (`pkid`) as both the push user ID and the JWT subject.
Have your authenticated backend issue a compact JWT (at most 4,096 bytes) for
audience `hightouch:app:<Android app UUID>`. Keep signing keys on the server.
The SDK doesn't contact your backend or choose the verification policy.

```kotlin
// Inside a coroutine. Use jwt = null for a result without a per-call token.
val result = HightouchPush.identify(userId = pkid, jwt = jwt)
```

```java
// Java: trailing callback, delivered on the main thread.
HightouchPush.identify(pkid, jwt, result -> {
    // Inspect HightouchPushIdentifyResult and HightouchPush.getLinkState().
});
```

`identify(pkid)` and `identify(pkid, traits)` still return `Unit` (Java `void`),
even inside a coroutine. Both also update Analytics. Calling `analytics.identify`,
`alias` or `reset` directly doesn't change the push link. To switch accounts, call
`HightouchPush.identify` with the new ID. Empty, whitespace-only or control-character
IDs are rejected before changing either identity.

`HightouchPush.userId` is the requested user. Check `HightouchPush.linkState` for
confirmation. The result describes the first outcome, not the end of every retry:

| Result | What to do |
| --- | --- |
| `Linked(verified, warning)` | The link succeeded. Verification off can yield `verified = false`; a warning means the server accepted an unverified link. A new JWT passed explicitly to `identify` can re-verify it. |
| `RegistrationRequired` | The SDK keeps the sign-in and links after registration. Don't loop on `identify`. |
| `AuthenticationFailed(error)` | Check the exact subject and audience. Supply a fresh JWT. When verification is enforced, a rejected link stays pending with marketing paused, not guest. |
| `Deferred(reason)` | Check collection, storage and pending work. The SDK retains the request; `storage` means it hasn't been persisted yet. |
| `Unavailable(reason)` | No Mobile sign-in was recorded. Resolve the cause and identify again. |
| `Superseded` | A newer request replaced this one; ignore the old result. |

### Supply or refresh a JWT

Pass it per call, or call `HightouchPush.setJwt(userId, jwt)` **after** identifying
that user. The setter accepts only the exact current user. JWTs are session-scoped
and memory-only. A switch, logout, wipe, installation change or process exit clears
them. Don't log them or put them in analytics traits.

For recovery after a cold start, pass an application-scoped `HightouchPushAuthHandler`
to the builder. The SDK holds it strongly and calls it on the main thread. For example,
with your own application coroutine scope and suspending backend client:

```kotlin
val authHandler = object : HightouchPushAuthHandler {
    override fun onJwtRequested(
        userId: String,
        reason: HightouchPushJwtRequestReason,
        callback: HightouchPushJwtCallback,
    ) {
        appScope.launch {
            val token = runCatching { api.fetchPushJwt(userId) }.getOrNull()
            callback.onJwt(token)
        }
    }
}
```

Answer once, from any thread, within 10 seconds. Return `null` if you can't authorize
that user. The SDK can ask initially, near expiry or after rejection. Supply a new
token after rejection. `onAuthenticationFailed` distinguishes `REJECTED` from
`ACCEPTED_WITH_WARNING` for the specific link, subscription read or update; a warning
isn't a reason to repeat a completed write.

## Read and update topic consent

Use a lowercase topic UUID. For a profile, `getSubscription` requires a verified
JWT even if link verification is off. For a confirmed guest, use the guest APIs
without a JWT. Don't fall back to guest on a profile error. In these coroutine
examples, `awaitUserChoice` is your UI: it displays the subscription and returns
the new status only when the user confirms, or `null` on cancel.

```kotlin
val result = HightouchPush.getSubscription(pkid, topicId, jwt)
if (result is HightouchPushSubscriptionResult.Loaded) {
    val displayed = result.subscription
    val status = awaitUserChoice(displayed)
    if (status != null) {
        val saved = HightouchPush.updateSubscription(pkid, topicId, status, displayed.version, jwt)
    }
}
```

```kotlin
val result = HightouchPush.getGuestSubscription(topicId)
if (result is HightouchPushSubscriptionResult.Loaded) {
    val displayed = result.subscription
    val status = awaitUserChoice(displayed)
    if (status != null) {
        val saved = HightouchPush.updateGuestSubscription(topicId, status, displayed.version)
    }
}
```

- `status` is `HightouchPushSubscriptionStatus.SUBSCRIBED` or `UNSUBSCRIBED`.
  Every write needs the opaque version of the choice shown. For a profile change
  without displaying a value, call `prepareSubscriptionUpdate(pkid, topicId, jwt)`
  and use `Prepared.version`. Preparation and profile writes follow the app's write
  policy. A Consent Center profile version can also be passed via
  `HightouchPushConsentVersion.fromExternal(value)`, never for a guest.
- Versions are single-use, scoped to the subject, topic, environment and session,
  and expire after 24 hours. For `NeedsVersion` or `StaleConsent`, reload and let
  the user confirm again. `Saved` includes the updated subscription;
  `SavedUnverified` is complete without a current value. For `Indeterminate`, check
  `current` or re-read when allowed; don't blindly replay. Re-read after process death.
- Kotlin callers can use suspending functions. Java can pass a trailing callback to each method; profile
  methods also have callback overloads without `jwt`. Guest calls return `NotGuest`
  if the installation isn't a confirmed guest.

## Pause collection or disable the SDK

Use [the collection switch](integration.md#6-data-collection-optional) to pause
registration, token updates, linking, inbox sync, profile reads for display and
subscribing. It doesn't revoke an existing registration. With collection off, the
SDK can still unlink, cancel a pending link, wipe, retire an old environment and
unsubscribe, including necessary state checks, guest reads and profile preparation.
The [legacy deletion event](migration.md#legacy-cleanup) can also bypass collection.

To stop all Mobile sends, including deletion, create your own Analytics instance
and set `enabled` **before** push initialization on **every process start**:

```kotlin
analytics.enabled = false
HightouchPush.initialize(analytics, config)
```

This flag isn't persisted. The write-key overload creates Analytics internally,
too late for this switch. Pending unlink and deletion work waits for re-enable.

## Logout and deletion

`HightouchPush.logout()` resets the local user and requests unlink, keeping the
installation. `HightouchPush.wipeData()` also turns collection off and requests
deletion of the installation. Neither call waits for the network. The SDK revisits
pending work on launch and foreground; WorkManager retries in the background on a
best-effort basis.

Check `HightouchPush.dataDeletionStatus` or `onDataDeletionStatusChanged`. `Pending`
isn't confirmation. `Confirmed` includes local cleanup when nothing was registered;
`NoServerRecord` means no live record was found, not proof of deletion by this call.
Handle `Failed(reason)` and `Unavailable(reason)` separately. A wipe doesn't erase
queued or delivered analytics events or the local messages cache.

To resume after a wipe, re-enable collection and identify the signed-in user again.
After wipe or installation invalidation, registration requires a new observation
from Firebase and uses a new installation ID. The SDK doesn't replay the former
user or consent choices. Handle `onInstallationReset` to restore a current sign-in.

## Embedded messages

If configured, the inbox uses the push session, not Analytics identity. Sync requires
a confirmed link, the current FCM token acknowledged by Hightouch, an active provider
status and an ID that survives the gateway header exactly: printable ASCII, with no
leading or trailing spaces. Other IDs can link but won't sync; don't trim them to
force a match. Logout and wipe remove access to the previous user's inbox immediately.
