package com.bitperfect.app.ripping.capability

data class DriveProfile(
    val vendor: String,
    val model: String,
    val firmware: String?,

    val preferredReadSize: Int,
    val maxReliableReadSize: Int,

    val supportsStreaming: Boolean,
    val likelyCachesAudio: Boolean,
    val stableLargeReads: Boolean,
    val unstableSeeking: Boolean,

    val retrySuccessRate: Float,
    val overlapInstabilityRate: Float,

    val profileVersion: Int = 2,
    val readAheadCacheSectors: Int = 0,
    val cacheFlushThresholdSectors: Int = 0,
    val c2PointersSupported: Boolean = false,
    val unstableSizes: Set<Int> = emptySet(),
    val readOffsetSamples: Int? = null
) {
    val compositeKey: String
        get() = buildCompositeKey(vendor, model, firmware)

    companion object {
        fun buildCompositeKey(vendorId: String, productId: String, productRevision: String?): String =
            "${vendorId.trim().lowercase()}:${productId.trim().lowercase()}:${productRevision?.trim()?.lowercase() ?: ""}"
    }
}
