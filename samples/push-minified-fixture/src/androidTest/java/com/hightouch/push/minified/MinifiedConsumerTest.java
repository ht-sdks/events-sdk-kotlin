package com.hightouch.push.minified;

import android.app.Instrumentation;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.fail;

@RunWith(AndroidJUnit4.class)
public class MinifiedConsumerTest {
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context context = instrumentation.getTargetContext();

    @Test
    public void workerConstructedFromPersistedName() {
        // Keep the name out of the R8 input: it must survive an upgrade from an older APK.
        Consumer.constructWorker(context,
                "com.hightouch.analytics.kotlin.push.internal.mobile.MobileSafetyWorker");
    }

    @Test
    public void mobileInCustomProcessAndLegacyPlatformNotification() throws IOException {
        Consumer.exercise(context);
        if (Build.VERSION.SDK_INT >= 23) return;

        // getActiveNotifications() was only added in API 23. Verify a real post, not just
        // handleMessageReceived's "claimed" response (also true for suppressed messages).
        try {
            long deadline = SystemClock.elapsedRealtime() + 5000;
            do {
                ParcelFileDescriptor fd = instrumentation.getUiAutomation()
                        .executeShellCommand("dumpsys notification");
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        new ParcelFileDescriptor.AutoCloseInputStream(fd)))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.contains(context.getPackageName()) && line.contains("ht-minified-smoke")) return;
                    }
                }
                SystemClock.sleep(100);
            } while (SystemClock.elapsedRealtime() < deadline);
            fail("No notification posted");
        } finally {
            ((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE))
                    .cancel("ht-minified-smoke", 100);
        }
    }
}
