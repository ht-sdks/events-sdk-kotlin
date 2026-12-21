# Migrating Android push to `/v1/mobile`

**Unreleased review notes.** The Mobile API isn't part of 0.2.0. These notes
describe the proposed cutover, not approval to enable it. The
[mixed-row dispatch gate](#release-gate-mixed-row-dispatch) must pass first.

## Before you change the configuration

1. Confirm the Android push app UUID, workspace, region, Analytics write key and
   backend JWT policy. Test on a separate install. Use the
   [Mobile integration guide](mobile.md) for the public builder and callbacks.
2. Move warehouse joins off `context.device.token`. A Mobile-bound Analytics
   instance removes it from every event. Use `context.htevents.device_id`
   (`context_htevents_device_id` when flattened) and account for missing IDs
   before an installation is available. CEP `properties.device_id` also uses
   the installation ID, except for [legacy deletion](#legacy-cleanup).
3. Identify the current signed-in user through `HightouchPush` on launch, not
   just at interactive login. Arrange JWT refresh for background starts. Review
   guest topic defaults; legacy preferences aren't migrated.
4. Check your API 21–22 population, secondary processes, collection policy and
   [inbox ID constraints](mobile.md#embedded-messages). A configured Mobile client
   never falls back to legacy `registered` or `disabled` events on unsupported
   devices or on errors.

### One-way cutover

Omitting `mobileRegion` keeps the legacy event path and logs a warning once per
process. Backends requiring Mobile ignore `registered` and `disabled`. Setting a
region replaces those events with acknowledged HTTPS requests. Engagement tracking
still uses Analytics.

**Don't roll back the binary to 0.2.0 or earlier.** It can't revoke an existing
Mobile link. In a Mobile-capable build, removing the region or changing the app
ID or region first requests deletion against the old environment. Until that
finishes, the new environment can't register or accept sign-in
(`Unavailable(DELETION_PENDING)`), and legacy registration and disable events are
held back. Changing back doesn't cancel deletion. Decommissioning clears the
messages cache and preferences; a new environment starts as a guest. Invalid
configuration doesn't trigger deletion.

## What happens on upgrade

The first Mobile installation gets a **new device ID**. Unlike the legacy ID,
it rotates after a wipe, invalidation, reinstall or data clear. Logout and
switching users keep the installation.

| Evidence at first initialization | Push identity |
| --- | --- |
| Existing `hightouch_push_device_id` from 0.2.0 and a valid Analytics user | Seed that user once as a requested sign-in, not a verified link. |
| 0.1.0 or earlier without that file, restored data, missing user or no evidence | Start as a guest. Call `HightouchPush.identify` even if Analytics remembers a user. |

The SDK waits for a provider token for the new registration. A cached token alone
doesn't prove ownership. If sign-in is already requested, registration asks to
pause guest marketing until linking; `startPaused` isn't an app setting. Otherwise
guest eligibility follows topic policy. Heartbeats use the last acknowledged
update, not the time an analytics event was queued.

### Legacy cleanup

Mobile registration alone doesn't remove a legacy device row. After registration
and token acknowledgement the SDK can send a best-effort `CEP Push Token Events`
event with `provider_event_type: deleted` through the original app ID and matching
Analytics write key:

- With the old ID file, target the legacy ID and legacy token (or the acknowledged
  token if no token was cached).
- With only token evidence, omit `device_id` and target **only the acknowledged
  Mobile token**, never a restored token on its own.
- Without evidence or a matching route, don't send a speculative deletion.

This event may reach the warehouse **twice** if the process dies in the five
seconds after the first emission. Enqueueing isn't a delivery receipt. The event
can bypass collection and contains the full FCM token in `properties.token`, not
`context.device.token`. The other legacy deletion case is an explicit `wipeData()`
on API 21–22 with an existing legacy ID file.

## Kotlin and Java compatibility

- The artifact keeps min SDK 21; **Mobile push requires API 23+**, main process
  and unlocked storage. Existing Analytics calls remain separate from push linking.
- Both `initialize` forms, `Builder(appId)`, `register`, `identify(userId[, traits])`,
  `logout`, `wipeData` and notification callbacks keep their signatures. The new
  result-returning `identify` requires a `jwt` argument, even when `null`. Java
  uses a trailing callback. Before initialization or in legacy mode the new result
  APIs report `Unavailable(MOBILE_API_NOT_CONFIGURED)` and `setJwt` is ignored.
- Give overloaded Kotlin callable references an expected type. For example,
  `val builder: (String) -> HightouchPushConfig.Builder = HightouchPushConfig::Builder`.
  For `identify`, use a typed lambda such as `val login: (String) -> Unit = { HightouchPush.identify(it) }`.
- In Mobile mode invalid user IDs are rejected, and a missing JWT can leave a
  sign-in pending. Initialization reads local state. Changing user, logging out,
  wiping or changing collection can synchronously write a small file; Keystore
  and network operations run off the caller thread.
- [Collection off isn't a network kill switch](mobile.md#pause-collection-or-disable-the-sdk).
  Unlink and wipe survive process death and can retry in the background. Observe
  `dataDeletionStatus` for the outcome; returning from `wipeData()` isn't a receipt.

## Release gate: mixed-row dispatch

A legacy and a Mobile row can share one FCM token. If dispatch deduplicates to the
legacy row, it can suppress an eligible Mobile push even after a successful
registration. Client cleanup alone can't establish correctness: delivery can fail,
the token can rotate, or there may be no evidence for cleanup.

Before merging activation or publishing, require a separate end-to-end dispatch
result against the intended backend. Verify that an eligible Mobile recipient gets
one delivery, that an ineligible or retired row can't cause delivery, and that
cleanup doesn't remove another installation's or app's row. Cover:

- token-keyed rows from 0.1.0 and earlier and device-ID-keyed rows from 0.2.0;
- token rotation between legacy and Mobile registration, missing upgrade evidence
  and restored app data;
- cleanup routed to the wrong app ID and process death just after emitting cleanup.

Record pass or fail separately from the standard Mobile scenario suite. Neither a
successful API response nor a passing scenario suite satisfies this gate.

## External documentation review

Proposed Android edits for [hightouchio/docs#376](https://github.com/hightouchio/docs/pull/376)
(reviewed baseline `be8490d7`), for reconciliation before release:

| Page | Changes to carry over |
| --- | --- |
| Android push | Show `HightouchMobileRegion.AWS_US_EAST_1`, API 23+, main-process `Application.onCreate`, custom FCM forwarding and the warehouse field change. Explain `enabled = false` before every initialization for a disabled SDK. |
| Android push and JWT | For a result without a token show `jwt = null`, not omission. Include Java callbacks, `setJwt(userId, jwt)` and the auth handler. `RegistrationRequired` resumes automatically. |
| Consent and JWT | Android supports on-device consent. Pass `version` before `jwt` for profiles and last for guests. Use the displayed subscription's version or `prepareSubscriptionUpdate` for a profile change without display. |
| Android in-app | Confirmed link alone isn't enough: require the acknowledged current token, active provider and header-safe exact user ID. |
