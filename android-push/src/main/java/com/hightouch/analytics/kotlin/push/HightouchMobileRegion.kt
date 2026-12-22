package com.hightouch.analytics.kotlin.push

/** The hosting region of a Hightouch push app. More regions may be added. */
class HightouchMobileRegion private constructor(val rawValue: String) {
    override fun equals(other: Any?): Boolean =
        other is HightouchMobileRegion && rawValue == other.rawValue

    override fun hashCode(): Int = rawValue.hashCode()

    override fun toString(): String = "HightouchMobileRegion"

    companion object {
        @JvmField val AWS_US_EAST_1 = HightouchMobileRegion("aws-us-east-1")
        @JvmField val AWS_US_EAST_2 = HightouchMobileRegion("aws-us-east-2")

        /** Preserves the exact value. An unsupported region is rejected at initialization. */
        @JvmStatic
        fun fromRawValue(rawValue: String): HightouchMobileRegion = HightouchMobileRegion(rawValue)
    }
}
