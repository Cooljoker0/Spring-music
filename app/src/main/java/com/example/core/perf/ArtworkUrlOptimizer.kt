package com.example.core.perf

import android.content.Context
import android.graphics.Bitmap
import coil.memory.MemoryCache
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Scale
import com.example.core.network.AdaptiveNetworkManager
import com.example.core.network.NetworkStatus
import com.example.core.network.NetworkTier

object ArtworkUrlOptimizer {

    /**
     * Rewrites artwork URLs (JioSaavn CDN and Unsplash) to the minimal crisp resolution required
     * for the target slot size, current [NetworkTier], and [DataSaverPreferences].
     */
    fun optimizeUrl(
        rawUrl: String,
        targetSizeDp: Int = 150,
        networkStatus: NetworkStatus = AdaptiveNetworkManager.currentStatus,
        dataSaver: DataSaverSettings = DataSaverPreferences.current
    ): String {
        val clean = rawUrl.trim().replace("http://", "https://")
        if (clean.isBlank()) return ""
        if (clean.startsWith("file://") ||
            clean.startsWith("content://") ||
            clean.startsWith("android.resource://") ||
            clean.startsWith("/")
        ) {
            return clean
        }

        val effectiveTier = when {
            dataSaver.dataSaverEnabled || dataSaver.artworkQuality == ArtworkQualityMode.LOW -> NetworkTier.SLOW
            dataSaver.artworkQuality == ArtworkQualityMode.HIGH && networkStatus.tier != NetworkTier.OFFLINE -> NetworkTier.FAST
            else -> networkStatus.tier
        }

        val targetJioToken = resolveJioSaavnResolutionToken(
            targetSizeDp = targetSizeDp,
            effectiveTier = effectiveTier,
            artworkQuality = dataSaver.artworkQuality
        )

        var optimized = clean
        if (optimized.contains("saavncdn.com", ignoreCase = true) ||
            optimized.contains("_150x150") ||
            optimized.contains("_500x500") ||
            optimized.contains("_50x50") ||
            optimized.contains("150x150") ||
            optimized.contains("500x500") ||
            optimized.contains("50x50")
        ) {
            optimized = optimized
                .replace("500x500", targetJioToken)
                .replace("150x150", targetJioToken)
                .replace("50x50", targetJioToken)
        }

        if (optimized.contains("images.unsplash.com", ignoreCase = true)) {
            val targetPx = when {
                effectiveTier == NetworkTier.SLOW || dataSaver.artworkQuality == ArtworkQualityMode.LOW -> {
                    if (targetSizeDp <= 80) 140 else 220
                }
                dataSaver.artworkQuality == ArtworkQualityMode.MEDIUM || effectiveTier == NetworkTier.NORMAL -> {
                    if (targetSizeDp <= 80) 180 else if (targetSizeDp <= 180) 320 else 480
                }
                else -> {
                    if (targetSizeDp <= 80) 200 else if (targetSizeDp <= 180) 400 else 640
                }
            }
            val jpegQuality = when {
                effectiveTier == NetworkTier.SLOW || dataSaver.artworkQuality == ArtworkQualityMode.LOW -> 55
                dataSaver.artworkQuality == ArtworkQualityMode.MEDIUM -> 70
                else -> 80
            }
            optimized = removeQueryParam(optimized, "auto")
            optimized = rewriteQueryParam(optimized, "w", targetPx.toString())
            optimized = rewriteQueryParam(optimized, "q", jpegQuality.toString())
            optimized = rewriteQueryParam(optimized, "fm", "webp")
        }

        return optimized
    }

    private fun resolveJioSaavnResolutionToken(
        targetSizeDp: Int,
        effectiveTier: NetworkTier,
        artworkQuality: ArtworkQualityMode
    ): String {
        return when {
            targetSizeDp <= 72 -> {
                if (effectiveTier == NetworkTier.SLOW || artworkQuality == ArtworkQualityMode.LOW) {
                    "50x50"
                } else {
                    "150x150"
                }
            }
            targetSizeDp <= 185 -> {
                when {
                    effectiveTier == NetworkTier.SLOW || artworkQuality == ArtworkQualityMode.LOW -> "150x150"
                    effectiveTier == NetworkTier.NORMAL && artworkQuality == ArtworkQualityMode.AUTO -> "150x150"
                    artworkQuality == ArtworkQualityMode.MEDIUM -> "150x150"
                    else -> "500x500"
                }
            }
            else -> {
                if (effectiveTier == NetworkTier.SLOW || artworkQuality == ArtworkQualityMode.LOW) {
                    "150x150"
                } else {
                    "500x500"
                }
            }
        }
    }

    private fun removeQueryParam(url: String, key: String): String {
        val without = url
            .replace(Regex("""([?&])$key=[^&]*&""")) { mr -> mr.groupValues[1] }
            .replace(Regex("""[?&]$key=[^&]*$"""), "")
        return if (!without.contains("?") && without.contains("&")) {
            without.replaceFirst("&", "?")
        } else {
            without
        }
    }

    private fun rewriteQueryParam(url: String, key: String, value: String): String {
        val regex = Regex("""([?&])$key=[^&]*""")
        return if (regex.containsMatchIn(url)) {
            url.replace(regex) { mr -> "${mr.groupValues[1]}$key=$value" }
        } else {
            val sep = if (url.contains("?")) "&" else "?"
            "$url$sep$key=$value"
        }
    }

    /**
     * Builds a Coil [ImageRequest] with adaptive sizing, RGB_565 decode efficiency,
     * disk/memory caching, and thumbnail-first progressive placeholder support.
     */
    fun buildRequest(
        context: Context,
        rawUrl: String,
        targetSizeDp: Int = 150,
        enableThumbnailPlaceholder: Boolean = targetSizeDp > 180
    ): ImageRequest {
        val netStatus = AdaptiveNetworkManager.currentStatus
        val ds = DataSaverPreferences.current
        val optimizedUrl = optimizeUrl(rawUrl, targetSizeDp, netStatus, ds)
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val px = (targetSizeDp * density).toInt().coerceIn(64, 1024)

        val builder = ImageRequest.Builder(context)
            .data(optimizedUrl)
            .size(px, px)
            .scale(Scale.FILL)
            .bitmapConfig(Bitmap.Config.RGB_565)
            .memoryCachePolicy(CachePolicy.ENABLED)
            .diskCachePolicy(CachePolicy.ENABLED)
            .networkCachePolicy(
                if (netStatus.tier == NetworkTier.OFFLINE) CachePolicy.READ_ONLY else CachePolicy.ENABLED
            )
            .crossfade(if (ds.dataSaverEnabled || netStatus.tier == NetworkTier.SLOW) 0 else 160)

        if (enableThumbnailPlaceholder && rawUrl.isNotBlank()) {
            val thumbUrl = optimizeUrl(rawUrl, targetSizeDp = 64, networkStatus = netStatus, dataSaver = ds)
            if (thumbUrl.isNotBlank() && thumbUrl != optimizedUrl) {
                builder.placeholderMemoryCacheKey(MemoryCache.Key(thumbUrl))
            }
        }

        return builder.build()
    }
}
