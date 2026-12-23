package com.hightouch.analytics.kotlin.push

internal enum class MobileRegion(val wireValue: String) {
    US_EAST_1("aws-us-east-1"),
    US_EAST_2("aws-us-east-2"),
}

/** The hosting region of a Hightouch push app. More regions may be added. */
class HightouchMobileRegion private constructor(val rawValue: String) {
    // Preserve unknown input: only an absent region selects legacy registration.
    @get:JvmSynthetic
    internal val supported = MobileRegion.entries.firstOrNull { it.wireValue == rawValue }

    override fun equals(other: Any?): Boolean =
        other is HightouchMobileRegion && rawValue == other.rawValue

    override fun hashCode(): Int = rawValue.hashCode()

    override fun toString(): String = "HightouchMobileRegion"

    companion object {
        @JvmField val AWS_US_EAST_1 = HightouchMobileRegion(MobileRegion.US_EAST_1.wireValue)
        @JvmField val AWS_US_EAST_2 = HightouchMobileRegion(MobileRegion.US_EAST_2.wireValue)

        /** Preserves the exact value. An unsupported region is rejected at initialization. */
        @JvmStatic
        fun fromRawValue(rawValue: String): HightouchMobileRegion = HightouchMobileRegion(rawValue)
    }
}
