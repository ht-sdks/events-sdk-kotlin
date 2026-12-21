package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushConsentVersion as Version
import com.hightouch.analytics.kotlin.push.HightouchPushConsentVersionReason as Reason
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileClock
import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlinx.coroutines.sync.Mutex

/** No raw versions, JWTs or installation credentials in the registry. Engine-thread confined. */
internal class ConsentVersions(private val clock: MobileClock) {
    private val owner = Any()
    private val slots = WeakHashMap<Key, WeakReference<Slot>>()

    internal data class Key(val environment: String, val guest: Boolean, val id: String, val topic: String) {
        override fun toString() = "ConsentKey"
    }

    internal class Slot(val key: Key) {
        val mutex = Mutex()
        var revision = 0L
    }

    fun slot(snapshot: ConsentSnapshot, profile: String?, topic: String): Slot {
        val id = profile ?: requireNotNull(snapshot.credential).deviceId
        val key = Key(snapshot.environment.key, profile == null, id, topic)
        return slots[key]?.get() ?: Slot(key).also {
            // Replace the weak key too: the live slot keeps that exact key alive.
            slots.remove(key)
            slots[key] = WeakReference(it)
        }
    }

    private class Binding(
        val owner: Any,
        val slot: Slot,
        snapshot: ConsentSnapshot,
        val issued: Stamp,
    ) {
        val epoch = snapshot.identityEpoch
        val session = snapshot.sessionId
        val generation = snapshot.installationGeneration ?: snapshot.credential?.generation
        val link = snapshot.guestLinkVersion
        var revision = slot.revision
        var consumed = false
    }

    fun issue(raw: String, snapshot: ConsentSnapshot, slot: Slot): Version =
        Version(raw, Binding(owner, slot, snapshot, clock.now()))

    /**
     * Check at submission and again while holding the topic mutex at transport handoff. Only
     * the latter advances the slot revision. A definitive pre-commit failure releases just
     * this choice for re-use; other screens that predate handoff stay invalidated.
     */
    fun check(version: Version?, snapshot: ConsentSnapshot, slot: Slot, start: Boolean = false): Reason? {
        if (version == null || version.rawValue.isEmpty()) return Reason.MISSING
        val binding = if (version.binding == null) {
            if (slot.key.guest) return Reason.MISMATCHED
            external(version) { Binding(owner, slot, snapshot, clock.now()) }
        } else version.binding as Binding
        if (binding.slot.key != slot.key) return Reason.MISMATCHED
        if (binding.owner !== owner || binding.epoch != snapshot.identityEpoch ||
            binding.session != snapshot.sessionId ||
            (slot.key.guest && (binding.link != snapshot.guestLinkVersion ||
                binding.generation != (snapshot.installationGeneration ?: snapshot.credential?.generation)))
        ) return Reason.INVALIDATED
        if (binding.consumed) return Reason.ALREADY_USED
        if (binding.revision != slot.revision) return Reason.INVALIDATED
        val age = binding.issued.age(clock.now())
        if (age == null || age < 0L || age >= 86_400_000L) return Reason.EXPIRED
        if (start) binding.revision = ++slot.revision
        return null
    }

    fun consume(version: Version) {
        val binding = version.binding as? Binding ?: external(version) { error("Missing version binding") }
        binding.consumed = true
    }

    private companion object {
        // External handles are immutable and compare by value. Use weak *identity* keys so
        // the same object cannot be rebound on reinitialize, and two imports are independent.
        val imports = mutableListOf<Pair<WeakReference<Version>, Binding>>()

        fun external(version: Version, create: () -> Binding): Binding = synchronized(imports) {
            val iterator = imports.iterator()
            while (iterator.hasNext()) {
                val (ref, binding) = iterator.next()
                val handle = ref.get()
                if (handle == null) iterator.remove()
                else if (handle === version) return binding
            }
            create().also { imports.add(WeakReference(version) to it) }
        }
    }
}
