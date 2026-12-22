package com.hightouch.instrumentation;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import com.hightouch.analytics.kotlin.push.HightouchPushAuthFailure;
import com.hightouch.analytics.kotlin.push.HightouchPushAuthHandler;
import com.hightouch.analytics.kotlin.push.HightouchPushDataDeletionStatus;
import com.hightouch.analytics.kotlin.push.HightouchPushInstallationResetReason;
import com.hightouch.analytics.kotlin.push.HightouchPushJwtError;
import com.hightouch.analytics.kotlin.push.HightouchPushJwtRequestReason;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

@RunWith(AndroidJUnit4.class)
public class PartialHandlerTest {
    @Test
    public void desugaredDefaultsAreCallableFromJava() {
        int[] calls = {0, 0};
        HightouchPushAuthHandler handler = new HightouchPushAuthHandler() {
            @Override
            public void onInstallationReset(HightouchPushInstallationResetReason reason) {
                calls[0]++;
            }
        };
        handler.onInstallationReset(HightouchPushInstallationResetReason.INVALID_CREDENTIAL);
        handler.onJwtRequested("profile", HightouchPushJwtRequestReason.Initial.INSTANCE, jwt -> {
            calls[1]++;
            assertNull(jwt);
        });
        handler.onAuthenticationFailed(new HightouchPushAuthFailure("profile",
                HightouchPushJwtError.MISSING, HightouchPushAuthFailure.Operation.LINK,
                HightouchPushAuthFailure.Disposition.REJECTED, false));
        handler.onDataDeletionStatusChanged(HightouchPushDataDeletionStatus.Pending.INSTANCE);
        assertEquals(1, calls[0]);
        assertEquals(1, calls[1]);
    }
}
