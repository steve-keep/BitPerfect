package com.bitperfect.core.services

import android.content.Context
import com.bitperfect.core.utils.AppLogger
import android.util.Log
import com.bitperfect.core.models.DriveOffset
import com.bitperfect.core.models.DriveOffsetsResponse
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.http.ContentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import java.io.File

class DriveOffsetRepository private constructor(
    private val context: Context,
    clientOverride: HttpClient?,
    @Suppress("UNUSED_PARAMETER") marker: Unit
) {
    constructor(context: Context) : this(context, null, Unit)

    internal constructor(context: Context, client: HttpClient) : this(context, client, Unit)

    private val TAG = "DriveOffsetRepository"
    private val CACHE_FILE_NAME = "drive_offsets_cache.json"
    private val OFFSETS_URL = "https://raw.githubusercontent.com/steve-keep/BitPerfect/refs/heads/main/data/drive-offsets.json"

    private val json = Json { ignoreUnknownKeys = true }

    private val client: HttpClient = clientOverride ?: HttpClient(OkHttp) {
        install(ContentNegotiation) {
            json(json)
            json(json, contentType = ContentType.Text.Plain)
        }
    }

    private val _offsets = MutableStateFlow<List<DriveOffset>?>(null)
    val offsets: StateFlow<List<DriveOffset>?> = _offsets.asStateFlow()

    private val _generatedAt = MutableStateFlow<String?>(null)
    val generatedAt: StateFlow<String?> = _generatedAt.asStateFlow()

    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    private val _offsetRevision = MutableStateFlow(0)
    val offsetRevision: StateFlow<Int> = _offsetRevision.asStateFlow()

    suspend fun initialize() {
        withContext(Dispatchers.IO) {
            try {
                loadFromCache()
                if (_offsets.value != null) {
                    _isLoaded.value = true
                }
                fetchAndCache()
            } finally {
                _isLoaded.value = true
            }
        }
    }

    private fun loadFromCache() {
        try {
            val cacheFile = File(context.cacheDir, CACHE_FILE_NAME)
            if (cacheFile.exists()) {
                val jsonString = cacheFile.readText()
                val response: DriveOffsetsResponse = json.decodeFromString(jsonString)
                _offsets.value = response.drives
                _generatedAt.value = response.generated_at
                AppLogger.d(TAG, "Loaded ${_offsets.value?.size} offsets from cache")
            } else {
                AppLogger.d(TAG, "Cache file not found")
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error loading from cache: ${Log.getStackTraceString(e)}")
        }
    }

    private suspend fun fetchAndCache() {
        try {
            AppLogger.d(TAG, "Fetching offsets from network...")
            val response: DriveOffsetsResponse = client.get(OFFSETS_URL).body()
            _offsets.value = response.drives
            _generatedAt.value = response.generated_at

            // Save to cache
            val cacheFile = File(context.cacheDir, CACHE_FILE_NAME)
            val jsonString = json.encodeToString(response)
            cacheFile.writeText(jsonString)
            AppLogger.d(TAG, "Successfully fetched and cached ${_offsets.value?.size} offsets")
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error fetching from network: ${Log.getStackTraceString(e)}")
        }
    }

    fun saveCalibratedOffset(vendor: String, product: String, offset: Int) {
        saveCalibratedOffset(vendor, product, revision = null, offset = offset)
    }

    fun saveCalibratedOffset(vendor: String, product: String, revision: String?, offset: Int) {
        val prefs = context.getSharedPreferences("calibrated_offsets_prefs", Context.MODE_PRIVATE)
        val normalizedVendor = vendor.trim().lowercase()
        val normalizedProduct = product.trim().lowercase()
        val legacyKey = "${normalizedVendor}_${normalizedProduct}"
        val compositeKey = buildCompositeKey(vendor, product, revision)

        val editor = prefs.edit().putInt(legacyKey, offset)
        if (!revision.isNullOrBlank()) {
            editor.putInt(compositeKey, offset)
        }
        editor.apply()

        // Notify observers even when _offsets is null (offline) or structurally unchanged
        _offsetRevision.value = _offsetRevision.value + 1
        _offsets.value = _offsets.value?.toList()
        AppLogger.d(TAG, "Saved calibrated offset $offset for drive $compositeKey (legacy=$legacyKey)")
    }

    fun findOffset(vendor: String, product: String): DriveOffset? =
        findOffset(vendor, product, revision = null)

    fun findOffset(vendor: String, product: String, revision: String?): DriveOffset? {
        val normalizedVendor = vendor.trim().lowercase()
        val normalizedProduct = product.trim().lowercase()
        val legacyKey = "${normalizedVendor}_${normalizedProduct}"
        val compositeKey = buildCompositeKey(vendor, product, revision)

        // Check SharedPreferences first: composite key (if revision present), then legacy key
        val prefs = context.getSharedPreferences("calibrated_offsets_prefs", Context.MODE_PRIVATE)
        val matchedPrefKey = when {
            !revision.isNullOrBlank() && prefs.contains(compositeKey) -> compositeKey
            prefs.contains(legacyKey) -> legacyKey
            else -> null
        }
        if (matchedPrefKey != null) {
            val savedOffset = prefs.getInt(matchedPrefKey, 0)
            return DriveOffset(
                drive = "$vendor $product",
                vendor = vendor,
                product = product,
                offset = savedOffset,
                submissions = 0,
                agreement = 0
            )
        }

        // Fallback to network cache
        val currentOffsets = _offsets.value ?: return null
        return currentOffsets.find {
            it.vendor.trim().lowercase() == normalizedVendor &&
            it.product.trim().lowercase() == normalizedProduct
        }
    }

    companion object {
        fun buildCompositeKey(vendor: String, product: String, revision: String?): String =
            "${vendor.trim().lowercase()}:${product.trim().lowercase()}:${revision?.trim()?.lowercase() ?: ""}"
    }
}
