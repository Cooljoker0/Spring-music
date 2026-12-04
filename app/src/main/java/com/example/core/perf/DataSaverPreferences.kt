package com.example.core.perf

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.example.core.network.NetworkTier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ArtworkQualityMode(val label: String, val maxPx: Int) {
    AUTO("Auto (Adaptive)", 500),
    LOW("Low (Fastest / Minimal Data)", 150),
    MEDIUM("Balanced (WebP Medium)", 300),
    HIGH("High (Full Cover Art)", 500);

    companion object {
        fun fromKey(raw: String?): ArtworkQualityMode {
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: AUTO
        }
    }
}

data class DataSaverSettings(
    val dataSaverEnabled: Boolean = false,
    val artworkQuality: ArtworkQualityMode = ArtworkQualityMode.AUTO,
    val disableAutoPreload: Boolean = false,
    val reduceBackgroundSync: Boolean = false,
    val mobileDataStreamingCap: String = "Auto",
    val restrictMobileDataUsage: Boolean = false,
    val imageCacheLimitMb: Int = 64
) {
    fun shouldPreloadAudio(networkTier: NetworkTier, isMetered: Boolean): Boolean {
        if (dataSaverEnabled || disableAutoPreload) return false
        if (networkTier == NetworkTier.OFFLINE || networkTier == NetworkTier.SLOW) return false
        if (restrictMobileDataUsage && isMetered) return false
        return true
    }

    fun shouldAllowBackgroundRefresh(networkTier: NetworkTier, isMetered: Boolean): Boolean {
        if (networkTier == NetworkTier.OFFLINE) return false
        if (restrictMobileDataUsage && isMetered) return false
        if (dataSaverEnabled || reduceBackgroundSync) {
            return networkTier == NetworkTier.FAST && !isMetered
        }
        return true
    }

    fun effectiveStreamingBitrate(
        userPreference: String,
        networkTier: NetworkTier,
        isMetered: Boolean
    ): String {
        if (dataSaverEnabled) return "96kbps"

        if (isMetered && mobileDataStreamingCap != "Auto") {
            return pickLowerBitrate(userPreference, mobileDataStreamingCap)
        }

        val networkAdaptiveCap = when (networkTier) {
            NetworkTier.OFFLINE -> userPreference
            NetworkTier.SLOW -> "96kbps"
            NetworkTier.NORMAL -> if (isMetered && restrictMobileDataUsage) "128kbps" else "160kbps"
            NetworkTier.FAST -> userPreference
        }

        return pickLowerBitrate(userPreference, networkAdaptiveCap)
    }

    private fun pickLowerBitrate(a: String, b: String): String {
        val kbpsA = parseKbps(a)
        val kbpsB = parseKbps(b)
        return if (kbpsA <= kbpsB) a else b
    }

    private fun parseKbps(quality: String): Int {
        return when {
            quality.contains("96") -> 96
            quality.contains("128") -> 128
            quality.contains("160") -> 160
            quality.contains("320") -> 320
            else -> 320
        }
    }
}

object DataSaverPreferences {
    private const val PREFS_NAME = "spring_prefs"
    private const val KEY_DATA_SAVER = "ds_master_enabled"
    private const val KEY_ARTWORK_QUALITY = "ds_artwork_quality"
    private const val KEY_DISABLE_PRELOAD = "ds_disable_preload"
    private const val KEY_REDUCE_BG_SYNC = "ds_reduce_bg_sync"
    private const val KEY_MOBILE_STREAM_CAP = "ds_mobile_stream_cap"
    private const val KEY_RESTRICT_MOBILE = "ds_restrict_mobile_data"
    private const val KEY_IMAGE_CACHE_MB = "ds_image_cache_mb"

    private var prefs: SharedPreferences? = null

    private val _settings = MutableStateFlow(DataSaverSettings())
    val settings: StateFlow<DataSaverSettings> = _settings.asStateFlow()

    val current: DataSaverSettings
        get() = _settings.value

    fun init(context: Context) {
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        _settings.value = readFromPrefs(sp)
    }

    private fun readFromPrefs(sp: SharedPreferences): DataSaverSettings {
        return DataSaverSettings(
            dataSaverEnabled = sp.getBoolean(KEY_DATA_SAVER, false),
            artworkQuality = ArtworkQualityMode.fromKey(sp.getString(KEY_ARTWORK_QUALITY, ArtworkQualityMode.AUTO.name)),
            disableAutoPreload = sp.getBoolean(KEY_DISABLE_PRELOAD, false),
            reduceBackgroundSync = sp.getBoolean(KEY_REDUCE_BG_SYNC, false),
            mobileDataStreamingCap = sp.getString(KEY_MOBILE_STREAM_CAP, "Auto") ?: "Auto",
            restrictMobileDataUsage = sp.getBoolean(KEY_RESTRICT_MOBILE, false),
            imageCacheLimitMb = sp.getInt(KEY_IMAGE_CACHE_MB, 64).coerceIn(16, 256)
        )
    }

    private fun updateAndPersist(transform: (DataSaverSettings) -> DataSaverSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        prefs?.edit {
            putBoolean(KEY_DATA_SAVER, next.dataSaverEnabled)
            putString(KEY_ARTWORK_QUALITY, next.artworkQuality.name)
            putBoolean(KEY_DISABLE_PRELOAD, next.disableAutoPreload)
            putBoolean(KEY_REDUCE_BG_SYNC, next.reduceBackgroundSync)
            putString(KEY_MOBILE_STREAM_CAP, next.mobileDataStreamingCap)
            putBoolean(KEY_RESTRICT_MOBILE, next.restrictMobileDataUsage)
            putInt(KEY_IMAGE_CACHE_MB, next.imageCacheLimitMb)
        }
    }

    fun setDataSaverEnabled(enabled: Boolean) {
        updateAndPersist { cur ->
            if (enabled) {
                cur.copy(
                    dataSaverEnabled = true,
                    artworkQuality = if (cur.artworkQuality == ArtworkQualityMode.HIGH) ArtworkQualityMode.LOW else cur.artworkQuality,
                    disableAutoPreload = true,
                    reduceBackgroundSync = true,
                    mobileDataStreamingCap = if (cur.mobileDataStreamingCap == "Auto" || cur.mobileDataStreamingCap == "320kbps") "96kbps" else cur.mobileDataStreamingCap
                )
            } else {
                cur.copy(dataSaverEnabled = false)
            }
        }
    }

    fun setArtworkQuality(mode: ArtworkQualityMode) {
        updateAndPersist { it.copy(artworkQuality = mode) }
    }

    fun setDisableAutoPreload(disabled: Boolean) {
        updateAndPersist { it.copy(disableAutoPreload = disabled) }
    }

    fun setReduceBackgroundSync(reduced: Boolean) {
        updateAndPersist { it.copy(reduceBackgroundSync = reduced) }
    }

    fun setMobileDataStreamingCap(cap: String) {
        updateAndPersist { it.copy(mobileDataStreamingCap = cap) }
    }

    fun setRestrictMobileDataUsage(restricted: Boolean) {
        updateAndPersist { it.copy(restrictMobileDataUsage = restricted) }
    }

    fun setImageCacheLimitMb(limitMb: Int) {
        updateAndPersist { it.copy(imageCacheLimitMb = limitMb.coerceIn(16, 256)) }
    }
}
