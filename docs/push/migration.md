# Migrating Android push to `/v1/mobile`

**Unreleased review notes.** The Mobile API isn't part of 0.2.0. The registration
method is fixed when a Hightouch push app is created. **Create a new `mobile_api`
push app for Android.** You don't need a new Android package or Firebase project.

| Push app | Configuration | Registration |
| --- | --- | --- |
| Existing `legacy` app | Original app ID, no `mobileRegion` | Analytics token events. Mobile requests fail with `403 mobile_not_enabled`. |
| New `mobile_api` app | New app ID and its `mobileRegion` | HTTPS. All legacy token events, including `deleted`, are ignored. Engagement still uses Analytics. |

## Before you change the configuration

1. Configure the new app's Firebase credentials, topic grants, verification keys
   and policy. Confirm the workspace, region and Analytics write key. Update the JWT
   audience to `hightouch:app:<new Android app UUID>`. Test on a separate install
   using the [Mobile integration guide](mobile.md).
2. Move warehouse joins off `context.device.token`. A Mobile-bound Analytics
   instance removes it from every event. Use `context.htevents.device_id`
   (`context_htevents_device_id` when flattened) and account for missing IDs
   before an installation is available. CEP `properties.device_id` also uses
   the installation ID.
3. Identify the current signed-in user through `HightouchPush` on launch, not
   just at interactive login. Arrange JWT refresh for background starts. Review
   [guest topic defaults](mobile.md#logout-and-deletion); legacy preferences aren't migrated.
4. Check your API 21–22 population, secondary processes, collection policy and
   [inbox ID constraints](mobile.md#embedded-messages). A configured Mobile client
   never falls back to legacy `registered` or `disabled` events on unsupported
   devices or on errors.
5. Plan which app each campaign targets during rollout. The dispatcher filters
   registrations by method before deduplication, but the new app can't delete
   registrations under the old app ID. Don't assume targeting both apps will
   produce only one notification. An old binary can't revoke a Mobile link.

## What happens on upgrade

The first Mobile installation starts as a guest with a **new device ID**, even
if Analytics remembers a user and a legacy device ID or token exists. If the host
has an authenticated session, call `HightouchPush.identify` immediately after
initialization. If the sign-in arrives before registration, the SDK registers
directly in `link_pending`. Otherwise the device is eligible for guest marketing
according to topic defaults until sign-in starts. Registration requires a current
provider token. It doesn't send a legacy deletion event.

Logout and account switches keep the installation. A wipe, invalidation, reinstall
or data clear requires a new installation. Changing app ID or region starts a
separate environment; the SDK requests deletion of the old Mobile installation
in the background. New registration and legacy token events don't wait for that
deletion. Old and new registrations may briefly coexist.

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

## External documentation review

Proposed Android edits for [hightouchio/docs#376](https://github.com/hightouchio/docs/pull/376)
(reviewed baseline `be8490d7`), for reconciliation before release:

| Page | Changes to carry over |
| --- | --- |
| Android push | Show a new `mobile_api` app, `HightouchMobileRegion.AWS_US_EAST_1`, API 23+, main-process `Application.onCreate`, custom FCM forwarding and the warehouse field change. Explain `enabled = false` before every initialization for a disabled SDK. |
| Android push and JWT | Identify on launch. For a result without a token show `jwt = null`, not omission. Include Java callbacks, `setJwt(userId, jwt)` and the auth handler. `RegistrationRequired` resumes automatically; `ReusedLink` doesn't verify a new token. |
| Consent and JWT | Explain guest defaults after logout. Pass `version` before `jwt` for profiles and last for guests. Use the displayed subscription's version or `prepareSubscriptionUpdate` for a profile change without display. |
| Android in-app | Confirmed link alone isn't enough: require the acknowledged current token, active provider and header-safe exact user ID. |
