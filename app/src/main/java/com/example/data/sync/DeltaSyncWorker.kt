package com.example.data.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.SpringApplication
import com.example.core.network.AdaptiveNetworkManager
import com.example.core.network.NetworkTier
import com.example.core.perf.DataSaverPreferences
import com.example.data.local.PendingSyncMutationEntity
import com.example.data.local.SpringDatabase
import com.example.data.local.UserPlaylistEntity
import com.example.data.model.Song
import org.json.JSONObject

/**
 * Background WorkManager worker that performs delta-only synchronization:
 * - Processes only changed local records from `pending_sync_mutations`.
 * - Refreshes stale home feeds/recommendations only when network conditions & Data Saver allow.
 * - Retries failed records via WorkManager exponential backoff when connectivity returns.
 */
class DeltaSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        const val TAG = "DeltaSyncWorker"
        const val KEY_FORCE_DELTA_ONLY = "delta_only"
        private const val MAX_RETRY_ATTEMPTS = 8
    }

    override suspend fun doWork(): Result {
        val db = SpringDatabase.getInstance(applicationContext)
        val feedDao = db.cachedFeedDao()
        val playlistDao = db.playlistDao()
        val app = applicationContext as? SpringApplication
        val firestore = app?.firestoreSyncManager

        val netStatus = AdaptiveNetworkManager.currentStatus
        val dataSaver = DataSaverPreferences.current

        if (!netStatus.isConnected || netStatus.tier == NetworkTier.OFFLINE) {
            Log.d(TAG, "Device offline; deferring delta sync until connectivity returns.")
            return Result.retry()
        }

        if (dataSaver.restrictMobileDataUsage && netStatus.isMetered) {
            Log.d(TAG, "Metered connection restricted by Data Saver; retrying later.")
            return Result.retry()
        }

        val pendingMutations = feedDao.getPendingMutations()
        var anyFailed = false

        for (mutation in pendingMutations) {
            val synced = processMutation(mutation, firestore, playlistDao)
            if (synced) {
                feedDao.deleteMutation(mutation.entityKey)
            } else {
                if (mutation.retryCount >= MAX_RETRY_ATTEMPTS) {
                    Log.w(TAG, "Dropping exhausted sync mutation ${mutation.entityKey}")
                    feedDao.deleteMutation(mutation.entityKey)
                } else {
                    feedDao.incrementRetry(mutation.entityKey)
                    anyFailed = true
                }
            }
        }

        // Purge expired search caches older than 48 hours to keep Room lean
        val cutoff = System.currentTimeMillis() - 48L * 60L * 60L * 1000L
        runCatching { feedDao.clearExpiredSearches(cutoff) }

        val deltaOnly = inputData.getBoolean(KEY_FORCE_DELTA_ONLY, false)
        if (!deltaOnly && dataSaver.shouldAllowBackgroundRefresh(netStatus.tier, netStatus.isMetered)) {
            app?.repository?.let { repo ->
                runCatching { repo.loadTopChartsIfNeeded() }
                runCatching { repo.loadNewReleasesIfNeeded() }
            }
        }

        return if (anyFailed) Result.retry() else Result.success()
    }

    private suspend fun processMutation(
        mutation: PendingSyncMutationEntity,
        firestore: com.example.data.firestore.FirestoreSyncManager?,
        playlistDao: com.example.data.local.PlaylistDao
    ): Boolean {
        if (firestore == null) return true
        return runCatching {
            val payload = JSONObject(mutation.payloadJson)
            when (mutation.entityType) {
                "playlist_upsert" -> {
                    val playlistId = payload.optString("id")
                    val localEntity: UserPlaylistEntity? = playlistDao.getPlaylistById(playlistId)
                    if (localEntity == null) {
                        true
                    } else {
                        firestore.savePlaylist(localEntity)
                    }
                }
                "playlist_delete" -> {
                    val playlistId = payload.optString("id")
                    firestore.deletePlaylist(playlistId)
                }
                "liked_upsert", "liked_delete" -> {
                    val song = Song(
                        id = payload.optString("id"),
                        title = payload.optString("title"),
                        artist = payload.optString("artist"),
                        album = payload.optString("album", "Spring"),
                        coverUrl = payload.optString("coverUrl"),
                        audioUrl = payload.optString("audioUrl"),
                        durationMs = payload.optLong("durationMs", 180000L),
                        mood = payload.optString("mood", "Spring")
                    )
                    val isLiked = mutation.entityType == "liked_upsert"
                    firestore.syncLikedSong(song, isLiked)
                }
                else -> true
            }
        }.getOrDefault(false)
    }
}
