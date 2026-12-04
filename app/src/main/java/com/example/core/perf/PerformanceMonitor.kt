package com.example.core.perf

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class PerformanceSnapshot(
    val coldStartupMs: Long = 0L,
    val warmStartupMs: Long = 0L,
    val homeDisplayTimeMs: Long = 0L,
    val avgApiLatencyMs: Long = 0L,
    val lastApiLatencyMs: Long = 0L,
    val apiRequestCount: Int = 0,
    val apiCacheHitCount: Int = 0,
    val apiDeduplicatedCount: Int = 0,
    val apiRetryCount: Int = 0,
    val avgArtworkLoadMs: Long = 0L,
    val artworkLoadCount: Int = 0,
    val lastAudioStartLatencyMs: Long = 0L,
    val rebufferCount: Int = 0,
    val recoveredPlaybackErrors: Int = 0,
    val apiBytesDownloaded: Long = 0L,
    val artworkBytesDownloaded: Long = 0L,
    val audioBytesDownloaded: Long = 0L
) {
    val totalBytesConsumed: Long
        get() = apiBytesDownloaded + artworkBytesDownloaded + audioBytesDownloaded

    fun formatBytes(bytes: Long = totalBytesConsumed): String {
        return when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        }
    }
}

object PerformanceMonitor {
    private val processStartMs = AtomicLong(SystemClock.elapsedRealtime())
    private val appCreateStartMs = AtomicLong(0L)
    private val coldStartRecorded = AtomicLong(0L)
    private val lastBackgroundTimestampMs = AtomicLong(0L)

    private val apiLatencyTotalMs = AtomicLong(0L)
    private val apiCount = AtomicInteger(0)
    private val apiCacheHits = AtomicInteger(0)
    private val apiDeduplicated = AtomicInteger(0)
    private val apiRetries = AtomicInteger(0)
    private val lastApiMs = AtomicLong(0L)

    private val artworkLatencyTotalMs = AtomicLong(0L)
    private val artworkCount = AtomicInteger(0)

    private val audioRequestSongId = MutableStateFlow<String?>(null)
    private val audioRequestTimestampMs = AtomicLong(0L)
    private val lastAudioStartMs = AtomicLong(0L)
    private val rebufferTotal = AtomicInteger(0)
    private val recoveredErrorsTotal = AtomicInteger(0)

    private val apiBytes = AtomicLong(0L)
    private val artworkBytes = AtomicLong(0L)
    private val audioBytes = AtomicLong(0L)

    private val coldStartupMsVal = AtomicLong(0L)
    private val warmStartupMsVal = AtomicLong(0L)
    private val homeDisplayMsVal = AtomicLong(0L)

    private val _snapshot = MutableStateFlow(PerformanceSnapshot())
    val snapshot: StateFlow<PerformanceSnapshot> = _snapshot.asStateFlow()

    fun markAppCreateStart() {
        val now = SystemClock.elapsedRealtime()
        appCreateStartMs.set(now)
        if (processStartMs.get() <= 0L) {
            processStartMs.set(now)
        }
    }

    fun markAppCreateEnd() {
        val now = SystemClock.elapsedRealtime()
        val start = appCreateStartMs.get().takeIf { it > 0L } ?: processStartMs.get()
        val elapsed = (now - start).coerceAtLeast(1L)
        if (coldStartupMsVal.get() == 0L) {
            coldStartupMsVal.set(elapsed)
            publish()
        }
    }

    fun markActivityBackgrounded() {
        lastBackgroundTimestampMs.set(SystemClock.elapsedRealtime())
    }

    fun markActivityResumed() {
        val now = SystemClock.elapsedRealtime()
        val bgTime = lastBackgroundTimestampMs.get()
        if (coldStartRecorded.get() == 0L) {
            val cold = (now - processStartMs.get()).coerceAtLeast(1L)
            coldStartRecorded.set(cold)
            coldStartupMsVal.set(cold)
            publish()
        } else if (bgTime > 0L) {
            val warm = (now - bgTime).coerceIn(1L, 10_000L)
            warmStartupMsVal.set(warm)
            lastBackgroundTimestampMs.set(0L)
            publish()
        }
    }

    fun markHomeDisplayed() {
        if (homeDisplayMsVal.get() > 0L) return
        val now = SystemClock.elapsedRealtime()
        val base = processStartMs.get().takeIf { it > 0L } ?: appCreateStartMs.get()
        val elapsed = (now - base).coerceAtLeast(1L)
        homeDisplayMsVal.set(elapsed)
        publish()
    }

    fun recordApiCall(durationMs: Long, fromCache: Boolean, bytesDownloaded: Long = 0L) {
        val safeDur = durationMs.coerceAtLeast(0L)
        apiCount.incrementAndGet()
        apiLatencyTotalMs.addAndGet(safeDur)
        lastApiMs.set(safeDur)
        if (fromCache) {
            apiCacheHits.incrementAndGet()
        } else if (bytesDownloaded > 0L) {
            apiBytes.addAndGet(bytesDownloaded)
        }
        publish()
    }

    fun recordDeduplicatedRequest() {
        apiDeduplicated.incrementAndGet()
        publish()
    }

    fun recordRetry() {
        apiRetries.incrementAndGet()
        publish()
    }

    fun recordArtworkLoad(durationMs: Long, bytesDownloaded: Long = 0L) {
        artworkCount.incrementAndGet()
        artworkLatencyTotalMs.addAndGet(durationMs.coerceAtLeast(0L))
        if (bytesDownloaded > 0L) {
            artworkBytes.addAndGet(bytesDownloaded)
        }
        publish()
    }

    fun markAudioPlayRequested(songId: String) {
        audioRequestSongId.value = songId
        audioRequestTimestampMs.set(SystemClock.elapsedRealtime())
    }

    fun markAudioFirstFrameReady(songId: String?) {
        val start = audioRequestTimestampMs.get()
        if (start <= 0L) return
        val targetId = audioRequestSongId.value
        if (songId == null || targetId == null || songId == targetId) {
            val latency = (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
            lastAudioStartMs.set(latency)
            audioRequestTimestampMs.set(0L)
            publish()
        }
    }

    fun recordRebuffer() {
        rebufferTotal.incrementAndGet()
        publish()
    }

    fun recordPlaybackRecovery() {
        recoveredErrorsTotal.incrementAndGet()
        publish()
    }

    fun recordAudioBytes(bytes: Long) {
        if (bytes > 0L) {
            audioBytes.addAndGet(bytes)
            publish()
        }
    }

    fun resetSessionStats() {
        apiLatencyTotalMs.set(0L)
        apiCount.set(0)
        apiCacheHits.set(0)
        apiDeduplicated.set(0)
        apiRetries.set(0)
        lastApiMs.set(0L)
        artworkLatencyTotalMs.set(0L)
        artworkCount.set(0)
        lastAudioStartMs.set(0L)
        rebufferTotal.set(0)
        recoveredErrorsTotal.set(0)
        apiBytes.set(0L)
        artworkBytes.set(0L)
        audioBytes.set(0L)
        publish()
    }

    private fun publish() {
        val totalApis = apiCount.get()
        val totalArt = artworkCount.get()
        _snapshot.value = PerformanceSnapshot(
            coldStartupMs = coldStartupMsVal.get(),
            warmStartupMs = warmStartupMsVal.get(),
            homeDisplayTimeMs = homeDisplayMsVal.get(),
            avgApiLatencyMs = if (totalApis > 0) apiLatencyTotalMs.get() / totalApis else 0L,
            lastApiLatencyMs = lastApiMs.get(),
            apiRequestCount = totalApis,
            apiCacheHitCount = apiCacheHits.get(),
            apiDeduplicatedCount = apiDeduplicated.get(),
            apiRetryCount = apiRetries.get(),
            avgArtworkLoadMs = if (totalArt > 0) artworkLatencyTotalMs.get() / totalArt else 0L,
            artworkLoadCount = totalArt,
            lastAudioStartLatencyMs = lastAudioStartMs.get(),
            rebufferCount = rebufferTotal.get(),
            recoveredPlaybackErrors = recoveredErrorsTotal.get(),
            apiBytesDownloaded = apiBytes.get(),
            artworkBytesDownloaded = artworkBytes.get(),
            audioBytesDownloaded = audioBytes.get()
        )
    }
}
