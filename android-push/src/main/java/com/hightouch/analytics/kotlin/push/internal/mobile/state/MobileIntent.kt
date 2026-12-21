package com.hightouch.analytics.kotlin.push.internal.mobile.state

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import java.util.UUID
import kotlinx.serialization.Serializable

private val writeKeyHashPattern = Regex("[0-9a-f]{64}")

internal enum class SessionOrigin { HOST, MIGRATED_FROM_LEGACY }

@Serializable
internal data class Session(
    val id: String,
    val userId: String,
    val setAtRevision: Long,
    val origin: SessionOrigin = SessionOrigin.HOST
) {
    override fun toString() = "Session([redacted])"
}

internal enum class MigrationSeed { SEEDED, NO_EVIDENCE, NO_USER }

@Serializable
internal data class Migration(
    val legacyDeviceId: String?,
    val legacyToken: String?,
    val appIdOriginal: String,
    val writeKeyHash: String,
    val seed: MigrationSeed,
    val looksRestored: Boolean
) {
    override fun toString() = "Migration([redacted])"
}

/** Caller-owned journal. Engine invalidation advances a floor in the record, never this file. */
@Serializable
internal data class MobileIntent(
    val environment: MobileEnvironment,
    val revision: Long = 1,
    val session: Session? = null,
    val logoutRevision: Long = 0,
    val wipeRevision: Long = 0,
    val collectionOffRevision: Long = 0,
    val decommission: Boolean = false,
    val migration: Migration? = null,
    val v: Int = 1
) {
    fun effectiveSession(sessionFloor: Long = 0): Session? =
        session?.takeIf { it.setAtRevision > maxOf(sessionFloor, logoutRevision, wipeRevision) }

    fun identify(userId: String, sessionFloor: Long = 0): MobileIntent {
        require(MobileValidation.userId(userId))
        if (effectiveSession(sessionFloor)?.userId == userId) return this
        return copy(
            revision = revision + 1,
            session = Session(UUID.randomUUID().toString(), userId, revision + 1)
        )
    }

    fun logout(): MobileIntent =
        copy(revision = revision + 1, session = null, logoutRevision = revision + 1)

    fun wipe(): MobileIntent = copy(
        revision = revision + 1,
        session = null,
        wipeRevision = revision + 1,
        collectionOffRevision = revision + 1
    )

    fun collection(enabled: Boolean): MobileIntent {
        if (enabled == (collectionOffRevision == 0L)) return this
        return copy(revision = revision + 1, collectionOffRevision = if (enabled) 0 else revision + 1)
    }

    fun leaving(): MobileIntent =
        if (decommission) this else copy(revision = revision + 1, decommission = true)

    fun valid(key: String): Boolean {
        if (v != 1 || !environment.valid() || environment.key != key) return false
        if (revision !in 1 until Long.MAX_VALUE ||
            logoutRevision !in 0..revision || wipeRevision !in 0..revision ||
            collectionOffRevision !in 0..revision
        ) return false
        if (session != null) {
            if (session.setAtRevision !in 1..revision || !MobileValidation.userId(session.userId)) return false
            if (!MobileValidation.lowercaseUuid(session.id)) return false
            if (session.origin == SessionOrigin.MIGRATED_FROM_LEGACY && migration?.seed != MigrationSeed.SEEDED) {
                return false
            }
        }
        if (migration != null) {
            if (!migration.appIdOriginal.equals(environment.appId, ignoreCase = true) ||
                !writeKeyHashPattern.matches(migration.writeKeyHash) || migration.legacyDeviceId?.isBlank() == true ||
                migration.legacyToken?.let { !MobileValidation.token(it) } == true ||
                (migration.legacyDeviceId == null) != (migration.seed == MigrationSeed.NO_EVIDENCE) ||
                (migration.looksRestored && (migration.legacyDeviceId != null || migration.legacyToken == null))
            ) return false
        }
        return true
    }

    override fun toString() = "MobileIntent(revision=$revision, [redacted])"
}
