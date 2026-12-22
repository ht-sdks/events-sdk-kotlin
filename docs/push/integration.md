# Integration

Firebase setup, notification display and callback forwarding apply to both registration
paths. The lifecycle examples here use **legacy registration** (no `mobileRegion`).
For push apps created with `registration_method = mobile_api`, see the
[unreleased Mobile API](mobile.md) and [migration notes](migration.md). The Mobile
APIs aren't in 0.2.0. Adding a region to an existing legacy app won't convert it.

## 1. Add the dependency

```groovy
dependencies {
    implementation "com.hightouch.analytics.kotlin:android-push:<version>"
}
```

This pulls in the Hightouch Analytics Android SDK, Firebase Cloud Messaging, and WorkManager
(used to fetch notification images off the FCM thread — auto-initialized, no setup required).

## 2. Set up Firebase

The SDK delivers pushes over FCM, so your app needs Firebase Cloud Messaging configured:

1. Add your app to a Firebase project and download `google-services.json` into the app module.
2. Apply the Google Services Gradle plugin.
3. Provide the matching FCM service-account credentials to Hightouch (server side).

No `FirebaseMessagingService` of your own is required — the SDK registers one (see
[Host-app FirebaseMessagingService](#host-app-firebasemessagingservice) if you already have one).

## 3. Declare a notification icon

A small icon is required to display notifications. Declare it once in your `AndroidManifest.xml`:

```xml
<application>
    <meta-data
        android:name="com.hightouch.push.default_notification_icon"
        android:resource="@drawable/ic_notification" />
</application>
```

The icon is resolved in this order: manifest meta-data (above) →
`HightouchPushConfig.Builder.setSmallIconResId(...)` → your app's launcher icon. If none resolve,
notifications are skipped and a warning is logged.

## 4. Initialize

Call `initialize` once in `Application.onCreate`, choosing one overload. For Mobile,
use the [region-specific config](mobile.md#configure-the-android-app) with either overload.

```kotlin
// (a) The SDK creates and owns an Analytics instance:
HightouchPush.initialize(
    context = this,
    writeKey = "YOUR_WRITE_KEY",
    config = HightouchPushConfig.Builder("YOUR_APP_ID").build(),
)

// (b) Reuse an Analytics instance your app already has:
HightouchPush.initialize(analytics = existingAnalytics, config = config)
```

See [Handlers & deep links](handlers-and-deep-links.md) for the `HightouchPushConfig` options.

## 5. Token & user lifecycle

In legacy mode:

| Call | When | Effect |
|---|---|---|
| _(automatic)_ | FCM issues/rotates a token | The SDK persists it and fires a `registered` token event |
| `HightouchPush.identify("user-123")` | User logs in | Sends a `registered` event with the user ID |
| `HightouchPush.logout()` | User logs out | Fires a `disabled` token event and resets analytics |

To record user traits, pass them to `identify` (e.g.
`HightouchPush.identify("user-123", buildJsonObject { put("email", "a@b.com") })`). Use this in
place of `analytics.identify`, which would skip the token re-association.

Read-only state: `HightouchPush.userId`, `HightouchPush.anonymousId`, `HightouchPush.fcmToken`.

## 6. Data collection (optional)

The switches are shared. The network effects below describe legacy mode only.
In Mobile mode, [logout, deletion and unsubscribe can still run with collection off](mobile.md#pause-collection-or-disable-the-sdk).

By default the SDK collects data as soon as it is initialized. If your app asks the user for
permission first, start with collection off and turn it on when the user agrees:

```kotlin
// Collect nothing until the app says so:
val config = HightouchPushConfig.Builder("YOUR_APP_ID")
    .setDataCollectionEnabledByDefault(false)
    .build()

// When the user answers, or changes their answer:
HightouchPush.setDataCollectionEnabled(true)   // or false
```

- The choice is stored on the device. On later launches it wins over the config default, so
  calling `setDataCollectionEnabled` only when the answer changes is enough. Calling it on every
  launch with the current answer is also fine.
- While collection is off, the SDK stops collecting ordinary events and fetching embedded
  messages. Events queued earlier can still upload, and `wipeData()` can request deletion.
- `identify`, `logout` and the FCM token are still recorded locally while off. Turning collection
  on registers the token for the current user.
- Turning collection off does not remove the push registration Hightouch already holds for the
  device.
- With overload (b) of `initialize`, set `dataCollectionEnabledByDefault = false` on the
  `Analytics` configuration too. `initialize` throws if only the push config turns it off, because
  the `Analytics` instance may already have collected events.

`HightouchPush.isDataCollectionEnabled` returns the current value.

### Deleting the device's data

In **legacy mode**:

```kotlin
HightouchPush.wipeData()
```

`wipeData()` turns data collection off, asks Hightouch to delete the record it holds for this
device, and logs the user out locally (the same local reset as `logout`).

- Use `wipeData()` when the user asks for their data to be removed. Use
  `setDataCollectionEnabled(false)` when you only want to pause collection: it keeps the user
  and sends nothing.
- To resume later, call `setDataCollectionEnabled(true)` and then `identify`.
- The request is sent with the next upload. That can take up to about 30 seconds, or until the
  next launch if the app is closed first.
- It does not delete events already delivered to your warehouse.
- It does not delete in-app messages cached on the device.
- It does not change the legacy device ID. In [Mobile mode](mobile.md#logout-and-deletion),
  a wipe retires the installation ID and you can observe `dataDeletionStatus`.

## Notification permission (Android 13+)

On Android 13 (API 33) and above, posting notifications requires the runtime
`POST_NOTIFICATIONS` permission. **The SDK does not request it** — your app owns that UX. If it
isn't granted, the SDK silently skips display (it still claims the message). Example:

```kotlin
if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_CODE)
}
```

### Reporting the permission to Hightouch

Every legacy `registered` and `disabled` token event carries `os_notification_permission`: `authorized`
when notifications are enabled for the app, `denied` when they are not. Android cannot tell "never
asked" from "said no", so a device on Android 13+ that has not answered the prompt yet reports
`denied`. Hightouch does not send visible pushes to `denied` devices; silent pushes still go out.

When the permission changes, legacy mode queues a `registered` event for the next analytics batch.
Mobile mode updates the installation's token metadata over HTTPS instead.
It checks:

- whenever an activity resumes, which includes the moment the permission dialog closes;
- when a Hightouch push arrives, even if the user hasn't reopened the app since changing Settings.

To check as soon as your own permission request returns, call:

```kotlin
HightouchPush.refreshNotificationPermission()
```

This doesn't force an upload. In legacy mode it does nothing before `initialize` or before
the FCM token is known, and queues an event only if the permission changed or the heartbeat is due.

## Host-app FirebaseMessagingService

The SDK registers its own `HightouchFirebaseMessagingService` at `android:priority="-1"`, so if
your app **also** declares a `FirebaseMessagingService`, yours wins. Run it in your main
process and forward both callbacks, including `onNewToken` with the unchanged FCM token:

```kotlin
class MyFirebaseService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        HightouchFirebaseMessagingService.handleTokenRefresh(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        // Returns false if the message isn't a Hightouch push — handle it yourself then.
        if (!HightouchFirebaseMessagingService.handleMessageReceived(this, message)) {
            // ... your own handling ...
        }
    }
}
```
