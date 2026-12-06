package com.bitperfect.app.ripping.capability

import android.content.Context
import com.bitperfect.core.services.DriveOffsetRepository
import com.bitperfect.core.utils.AppLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

interface DriveProfileRepository {
    fun getProfile(driveId: String): DriveProfile?
    fun getProfile(vendorId: String, productId: String, productRevision: String?): DriveProfile? =
        getProfile(DriveProfile.buildCompositeKey(vendorId, productId, productRevision))
    fun saveProfile(profile: DriveProfile)
    fun getProfileCount(): Int = 0
    fun clearAllProfiles(): Int = 0
}

class DefaultDriveProfileRepository(
    private val context: Context,
    private val driveOffsetRepository: DriveOffsetRepository? = null
) : DriveProfileRepository {

    private val directory: File by lazy {
        File(context.filesDir, "drive_profiles").apply {
            if (!exists()) {
                mkdirs()
            }
        }
    }

    override fun getProfile(driveId: String): DriveProfile? {
        val normalizedKey = normalizeKeyOrPath(driveId)
        val compositeFile = File(directory, "${toSafeFilename(normalizedKey)}.json")
        val legacyFile = File(directory, "$driveId.json")
        val file = when {
            compositeFile.exists() -> compositeFile
            legacyFile.exists() -> legacyFile
            else -> return null
        }

        return try {
            val jsonText = file.readText()
            val json = JSONObject(jsonText)

            val unstableSizes = mutableSetOf<Int>()
            val unstableArr = json.optJSONArray("unstableSizes")
            if (unstableArr != null) {
                for (idx in 0 until unstableArr.length()) {
                    unstableSizes.add(unstableArr.optInt(idx))
                }
            }

            val vendor = json.getString("vendor")
            val model = json.getString("model")
            val firmware = if (json.has("firmware") && !json.isNull("firmware")) json.getString("firmware") else null

            val offsetFromPrefsOrRepo = resolveDriveOffset(vendor, model, firmware)
            val savedOffset = if (json.has("readOffsetSamples") && !json.isNull("readOffsetSamples")) {
                json.getInt("readOffsetSamples")
            } else {
                null
            }

            val profile = DriveProfile(
                vendor = vendor,
                model = model,
                firmware = firmware,
                preferredReadSize = json.getInt("preferredReadSize"),
                maxReliableReadSize = json.getInt("maxReliableReadSize"),
                supportsStreaming = json.getBoolean("supportsStreaming"),
                likelyCachesAudio = json.getBoolean("likelyCachesAudio"),
                stableLargeReads = json.getBoolean("stableLargeReads"),
                unstableSeeking = json.getBoolean("unstableSeeking"),
                retrySuccessRate = json.getDouble("retrySuccessRate").toFloat(),
                overlapInstabilityRate = json.getDouble("overlapInstabilityRate").toFloat(),
                profileVersion = json.optInt("profileVersion", 1),
                readAheadCacheSectors = json.optInt("readAheadCacheSectors", 0),
                cacheFlushThresholdSectors = json.optInt("cacheFlushThresholdSectors", 0),
                c2PointersSupported = json.optBoolean("c2PointersSupported", false),
                unstableSizes = unstableSizes,
                readOffsetSamples = offsetFromPrefsOrRepo ?: savedOffset
            )

            AppLogger.d(
                TAG,
                "Loaded existing drive profile\nprofileVersion=${profile.profileVersion}\ndriveId=${profile.compositeKey}"
            )
            profile
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to load profile for $driveId", e)
            null
        }
    }

    override fun getProfile(vendorId: String, productId: String, productRevision: String?): DriveProfile? {
        val compositeKey = DriveProfile.buildCompositeKey(vendorId, productId, productRevision)
        getProfile(compositeKey)?.let { return it }

        val legacyKey = listOfNotNull(vendorId, productId, productRevision)
            .joinToString("_")
            .lowercase()
            .replace(" ", "")
        return getProfile(legacyKey)
    }

    override fun saveProfile(profile: DriveProfile) {
        val compositeKey = profile.compositeKey
        val resolvedOffset = profile.readOffsetSamples ?: resolveDriveOffset(profile.vendor, profile.model, profile.firmware)
        val file = File(directory, "${toSafeFilename(compositeKey)}.json")
        try {
            val unstableArr = JSONArray().apply {
                profile.unstableSizes.sorted().forEach { put(it) }
            }
            val json = JSONObject().apply {
                put("driveKey", compositeKey)
                put("vendor", profile.vendor)
                put("model", profile.model)
                put("firmware", profile.firmware)
                put("preferredReadSize", profile.preferredReadSize)
                put("maxReliableReadSize", profile.maxReliableReadSize)
                put("supportsStreaming", profile.supportsStreaming)
                put("likelyCachesAudio", profile.likelyCachesAudio)
                put("stableLargeReads", profile.stableLargeReads)
                put("unstableSeeking", profile.unstableSeeking)
                // Use Double for NaN support in JSON if needed, or simply standard float value
                put("retrySuccessRate", profile.retrySuccessRate.toDouble())
                put("overlapInstabilityRate", profile.overlapInstabilityRate.toDouble())
                put("profileVersion", profile.profileVersion)
                put("readAheadCacheSectors", profile.readAheadCacheSectors)
                put("cacheFlushThresholdSectors", profile.cacheFlushThresholdSectors)
                put("c2PointersSupported", profile.c2PointersSupported)
                put("unstableSizes", unstableArr)
                if (resolvedOffset != null) {
                    put("readOffsetSamples", resolvedOffset)
                } else {
                    put("readOffsetSamples", JSONObject.NULL)
                }
            }

            file.writeText(json.toString(2))
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to save profile for $compositeKey", e)
        }
    }

    override fun getProfileCount(): Int =
        directory.listFiles { file -> file.isFile && file.name.endsWith(".json") }?.size ?: 0

    override fun clearAllProfiles(): Int {
        val files = directory.listFiles { file -> file.isFile && file.name.endsWith(".json") }
            ?: return 0
        var deletedCount = 0
        for (file in files) {
            if (file.delete()) {
                deletedCount++
            }
        }
        AppLogger.d(TAG, "Cleared $deletedCount cached drive profile(s)")
        return deletedCount
    }

    private fun resolveDriveOffset(vendor: String, model: String, firmware: String?): Int? {
        driveOffsetRepository?.findOffset(vendor, model, firmware)?.offset?.let { return it }
        return try {
            val prefs = context.getSharedPreferences("calibrated_offsets_prefs", Context.MODE_PRIVATE)
            val composite = DriveOffsetRepository.buildCompositeKey(vendor, model, firmware)
            val legacy = "${vendor.trim().lowercase()}_${model.trim().lowercase()}"
            when {
                !firmware.isNullOrBlank() && prefs.contains(composite) -> prefs.getInt(composite, 0)
                prefs.contains(legacy) -> prefs.getInt(legacy, 0)
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizeKeyOrPath(rawKey: String): String {
        val parts = rawKey.split(":")
        return if (parts.size == 3) {
            DriveProfile.buildCompositeKey(parts[0], parts[1], parts[2])
        } else {
            rawKey.trim().lowercase()
        }
    }

    private fun toSafeFilename(key: String): String =
        key.replace("/", "%2F").replace("\\", "%5C")

    companion object {
        private const val TAG = "DriveProfileRepository"
    }
}
