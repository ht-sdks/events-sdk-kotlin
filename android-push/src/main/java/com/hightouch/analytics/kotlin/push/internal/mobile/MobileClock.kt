package com.hightouch.analytics.kotlin.push.internal.mobile

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import kotlinx.serialization.Serializable

internal fun interface MobileClock {
    fun now(): Stamp
}

internal class AndroidMobileClock(context: Context) : MobileClock {
    // A process cannot survive a reboot. A missing or inaccessible counter is not a boot ID.
    private val boot by lazy {
        if (Build.VERSION.SDK_INT < 24) null else try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
                .takeIf { it >= 0 }
        } catch (_: RuntimeException) {
            null
        }
    }

    override fun now() = Stamp(System.currentTimeMillis(), SystemClock.elapsedRealtime(), boot)
}

@Serializable
internal data class Stamp(val wall: Long, val elapsed: Long, val boot: Int?) {
    /** Milliseconds since this stamp, or null when the clock went backwards. */
    fun age(now: Stamp): Long? {
        val sameBoot = boot != null && boot == now.boot
        val start = if (sameBoot) elapsed else wall
        val end = if (sameBoot) now.elapsed else now.wall
        if (end < start) return null
        // An overflowing positive difference is older than any supported lifetime.
        return (end - start).takeIf { it >= 0 } ?: Long.MAX_VALUE
    }
}

@Serializable
internal data class Wait(val setAt: Stamp, val duration: Long) {
    init {
        require(duration >= 0)
    }

    /** Persist the new anchor on rollback. Subsequent reads count down from it, not from now. */
    fun rebase(now: Stamp): Wait = if (setAt.age(now) == null) copy(setAt = now) else this

    fun remaining(now: Stamp): Long = (duration - (setAt.age(now) ?: 0L)).coerceAtLeast(0L)
}
