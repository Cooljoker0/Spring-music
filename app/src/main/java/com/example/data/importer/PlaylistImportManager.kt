package com.example.data.importer

import android.content.Context
import android.util.Log
import com.example.data.local.CachedFeedEntity
import com.example.data.local.SpringDatabase
import com.example.data.model.Playlist
import com.example.data.model.Song
import com.example.data.repository.MusicRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

enum class AmazonImportPhase {
    IDLE,
    VALIDATING,
    EXTRACTING,
    MATCHING,
    READY_PREVIEW,
    PAUSED_OR_CANCELLED,
    COMPLETED,
    ERROR
}

data class AmazonImportSessionState(
    val phase: AmazonImportPhase = AmazonImportPhase.IDLE,
    val rawUrl: String = "",
    val canonicalUrl: String = "",
    val playlistId: String = "",
    val playlistTitle: String = "",
    val playlistCoverUrl: String = "",
    val description: String = "",
    val tracks: List<TrackMatchResult> = emptyList(),
    val currentTrackTitle: String = "",
    val errorMessage: String? = null,
    val infoMessage: String? = null,
    val fromMetadataCache: Boolean = false,
    val createdPlaylist: Playlist? = null,
    val isRetryableError: Boolean = false
) {
    val totalTracks: Int get() = tracks.size
    val matchedCount: Int get() = tracks.count { it.state == TrackMatchState.MATCHED }
    val unmatchedCount: Int get() = tracks.count { it.state == TrackMatchState.UNMATCHED }
    val processedCount: Int
        get() = tracks.count {
            it.state == TrackMatchState.MATCHED || it.state == TrackMatchState.UNMATCHED
        }
    val pendingCount: Int get() = tracks.count { it.state == TrackMatchState.PENDING }
    val progressFraction: Float
        get() = if (totalTracks > 0) (processedCount.toFloat() / totalTracks.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * Stateful coordinator managing the lifecycle of an Amazon Music playlist import:
 * URL validation, public metadata extraction & caching, cancellable/resumable batch matching,
 * preview state, unmatched-track retries, and saving into Spring Music's Library.
 */
class PlaylistImportManager(
    private val context: Context,
    private val importer: AmazonPlaylistImporter,
    private val onPersistPlaylist: suspend (
        title: String,
        description: String,
        coverUrl: String,
        sourceUrl: String,
        songs: List<Song>
    ) -> Playlist
) {

    companion object {
        private const val TAG = "PlaylistImportManager"
        private const val CHECKPOINT_FEED_KEY = "amazon_import:active_checkpoint"
        private const val CHECKPOINT_CATEGORY = "amazon_checkpoint"

        fun createDefault(
            repository: MusicRepository,
            context: Context
        ): PlaylistImportManager {
            val dao = SpringDatabase.getInstance(context).songDao()
            val matcher = PlaylistTrackMatcher(songDao = dao)
            val importer = AmazonPlaylistImporter(trackMatcher = matcher)
            return PlaylistImportManager(
                context = context,
                importer = importer,
                onPersistPlaylist = { title, description, coverUrl, sourceUrl, songs ->
                    repository.saveAmazonImportedPlaylist(
                        title = title,
                        description = description,
                        coverUrl = coverUrl,
                        sourceUrl = sourceUrl,
                        songs = songs
                    )
                }
            )
        }
    }

    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    private val _sessionState = MutableStateFlow(AmazonImportSessionState())
    val sessionState: StateFlow<AmazonImportSessionState> = _sessionState.asStateFlow()

    private val _savedCheckpointSummary = MutableStateFlow<AmazonImportSessionState?>(null)
    val savedCheckpointSummary: StateFlow<AmazonImportSessionState?> = _savedCheckpointSummary.asStateFlow()

    init {
        managerScope.launch {
            loadCheckpointIfPresent()
        }
    }

    fun startImportFromUrl(rawUrl: String, forceRefresh: Boolean = false) {
        val quickValidation = importer.validateUrl(rawUrl)
        if (quickValidation is AmazonUrlValidationResult.Invalid) {
            _sessionState.value = AmazonImportSessionState(
                phase = AmazonImportPhase.ERROR,
                rawUrl = rawUrl.trim(),
                errorMessage = quickValidation.reason,
                isRetryableError = false
            )
            return
        }

        activeJob?.cancel()
        activeJob = managerScope.launch {
            runExtractionAndMatching(rawUrl.trim(), forceRefresh)
        }
    }

    private suspend fun runExtractionAndMatching(rawUrl: String, forceRefresh: Boolean) {
        _sessionState.value = AmazonImportSessionState(
            phase = AmazonImportPhase.VALIDATING,
            rawUrl = rawUrl,
            currentTrackTitle = "Validating Amazon Music link..."
        )

        val resolved = importer.resolveAndValidateUrl(rawUrl)
        if (resolved is AmazonUrlValidationResult.Invalid) {
            _sessionState.value = AmazonImportSessionState(
                phase = AmazonImportPhase.ERROR,
                rawUrl = rawUrl,
                errorMessage = resolved.reason,
                isRetryableError = false
            )
            return
        }
        val valid = resolved as AmazonUrlValidationResult.Valid

        _sessionState.value = _sessionState.value.copy(
            phase = AmazonImportPhase.EXTRACTING,
            canonicalUrl = valid.normalizedUrl,
            playlistId = valid.playlistId,
            currentTrackTitle = "Reading public playlist metadata..."
        )

        when (val extraction = importer.extractMetadata(valid, context = context, forceRefresh = forceRefresh)) {
            is AmazonExtractionResult.Failure -> {
                _sessionState.value = AmazonImportSessionState(
                    phase = AmazonImportPhase.ERROR,
                    rawUrl = rawUrl,
                    canonicalUrl = valid.normalizedUrl,
                    playlistId = valid.playlistId,
                    errorMessage = extraction.reason,
                    isRetryableError = extraction.isRetryable
                )
                return
            }

            is AmazonExtractionResult.MetadataOnlyNoTracks -> {
                _sessionState.value = AmazonImportSessionState(
                    phase = AmazonImportPhase.ERROR,
                    rawUrl = rawUrl,
                    canonicalUrl = extraction.canonicalUrl,
                    playlistId = extraction.playlistId,
                    playlistTitle = extraction.title,
                    playlistCoverUrl = extraction.coverUrl,
                    errorMessage = extraction.reason,
                    isRetryableError = true
                )
                return
            }

            is AmazonExtractionResult.Success -> {
                val extracted = extraction.playlist
                val initialTrackResults = extracted.tracks.map { track ->
                    TrackMatchResult(
                        extractedTrack = track,
                        state = TrackMatchState.PENDING
                    )
                }
                val previewState = AmazonImportSessionState(
                    phase = AmazonImportPhase.MATCHING,
                    rawUrl = rawUrl,
                    canonicalUrl = extracted.canonicalUrl,
                    playlistId = extracted.playlistId,
                    playlistTitle = extracted.title,
                    playlistCoverUrl = extracted.coverUrl,
                    description = extracted.description,
                    tracks = initialTrackResults,
                    currentTrackTitle = initialTrackResults.firstOrNull()?.extractedTrack?.title.orEmpty(),
                    fromMetadataCache = extracted.fromCache
                )
                _sessionState.value = previewState
                persistCheckpoint(previewState)

                runMatchingLoop(previewState, relaxedPass = false)
            }
        }
    }

    private suspend fun runMatchingLoop(
        startState: AmazonImportSessionState,
        relaxedPass: Boolean
    ) {
        try {
            val finalResults = importer.matchPlaylistTracks(
                initialResults = startState.tracks,
                relaxedPass = relaxedPass
            ) { latestResult, processedCount, _ ->
                val current = _sessionState.value
                val updatedList = current.tracks.toMutableList()
                val idx = latestResult.extractedTrack.orderIndex
                if (idx in updatedList.indices) {
                    updatedList[idx] = latestResult
                }
                val updatedState = current.copy(
                    phase = AmazonImportPhase.MATCHING,
                    tracks = updatedList,
                    currentTrackTitle = latestResult.extractedTrack.title
                )
                _sessionState.value = updatedState
                if (processedCount % 3 == 0) {
                    persistCheckpoint(updatedState)
                }
            }

            val completedPreview = _sessionState.value.copy(
                phase = AmazonImportPhase.READY_PREVIEW,
                tracks = finalResults,
                currentTrackTitle = "",
                infoMessage = buildCompletionSummary(finalResults)
            )
            _sessionState.value = completedPreview
            persistCheckpoint(completedPreview)
        } catch (_: CancellationException) {
            val current = _sessionState.value
            val normalizedTracks = current.tracks.map {
                if (it.state == TrackMatchState.MATCHING) it.copy(state = TrackMatchState.PENDING) else it
            }
            val paused = current.copy(
                phase = AmazonImportPhase.PAUSED_OR_CANCELLED,
                tracks = normalizedTracks,
                currentTrackTitle = "",
                infoMessage = "Import paused (${normalizedTracks.count { it.state == TrackMatchState.MATCHED }} matched so far). Tap Resume to continue."
            )
            _sessionState.value = paused
            persistCheckpoint(paused)
        } catch (e: Exception) {
            Log.w(TAG, "Matching failed: ${e.message}")
            val current = _sessionState.value
            val normalizedTracks = current.tracks.map {
                if (it.state == TrackMatchState.MATCHING) it.copy(state = TrackMatchState.PENDING) else it
            }
            val paused = current.copy(
                phase = AmazonImportPhase.PAUSED_OR_CANCELLED,
                tracks = normalizedTracks,
                errorMessage = "Interrupted: ${e.message ?: "Network error"}. Tap Resume to continue.",
                isRetryableError = true
            )
            _sessionState.value = paused
            persistCheckpoint(paused)
        }
    }

    fun pauseOrCancelImport() {
        val current = _sessionState.value
        if (current.phase == AmazonImportPhase.VALIDATING || current.phase == AmazonImportPhase.EXTRACTING) {
            activeJob?.cancel()
            _sessionState.value = AmazonImportSessionState(phase = AmazonImportPhase.IDLE)
            return
        }
        if (current.phase == AmazonImportPhase.MATCHING) {
            activeJob?.cancel()
        }
    }

    fun resumeImport() {
        val savedCheckpoint = _savedCheckpointSummary.value
        val targetState = when {
            _sessionState.value.tracks.isNotEmpty() &&
                (_sessionState.value.phase == AmazonImportPhase.PAUSED_OR_CANCELLED ||
                    _sessionState.value.phase == AmazonImportPhase.ERROR) -> _sessionState.value
            savedCheckpoint != null -> savedCheckpoint
            else -> return
        }

        if (targetState.pendingCount == 0 && targetState.unmatchedCount == 0) {
            _sessionState.value = targetState.copy(phase = AmazonImportPhase.READY_PREVIEW, errorMessage = null)
            return
        }

        activeJob?.cancel()
        activeJob = managerScope.launch {
            val resumed = targetState.copy(
                phase = AmazonImportPhase.MATCHING,
                errorMessage = null,
                infoMessage = "Resuming track matching..."
            )
            _sessionState.value = resumed
            runMatchingLoop(resumed, relaxedPass = false)
        }
    }

    fun retryUnmatchedTracks() {
        val current = _sessionState.value
        if (current.unmatchedCount == 0) return
        activeJob?.cancel()
        activeJob = managerScope.launch {
            val retrying = current.copy(
                phase = AmazonImportPhase.MATCHING,
                errorMessage = null,
                infoMessage = "Retrying ${current.unmatchedCount} unmatched track(s)..."
            )
            _sessionState.value = retrying
            runMatchingLoop(retrying, relaxedPass = true)
        }
    }

    fun retrySingleTrack(orderIndex: Int) {
        val current = _sessionState.value
        if (orderIndex !in current.tracks.indices) return
        val target = current.tracks[orderIndex]
        if (target.state == TrackMatchState.MATCHING) return

        managerScope.launch {
            val marked = current.tracks.toMutableList()
            marked[orderIndex] = target.copy(state = TrackMatchState.MATCHING, failureReason = null)
            _sessionState.value = _sessionState.value.copy(tracks = marked)

            val excludedIds = marked.filter { it.state == TrackMatchState.MATCHED }
                .mapNotNull { it.matchedSong?.id }
                .toSet()

            val excludedKeys = marked.filter { it.state == TrackMatchState.MATCHED }
                .mapNotNull { it.matchedSong }
                .map { importer.buildCanonicalTrackKey(it.title, it.artist) }
                .toSet()

            val retryResult = importer.matchSingleTrack(
                track = target.extractedTrack,
                excludedSongIds = excludedIds,
                excludedTitleArtistKeys = excludedKeys,
                relaxedPass = true
            )

            val latest = _sessionState.value.tracks.toMutableList()
            if (orderIndex in latest.indices) {
                latest[orderIndex] = retryResult
            }
            val nextState = _sessionState.value.copy(
                tracks = latest,
                infoMessage = buildCompletionSummary(latest)
            )
            _sessionState.value = nextState
            persistCheckpoint(nextState)
        }
    }

    suspend fun confirmAndSavePlaylist(): Playlist? = withContext(Dispatchers.IO) {
        val current = _sessionState.value
        val matchedSongs = current.tracks
            .sortedBy { it.extractedTrack.orderIndex }
            .mapNotNull { it.matchedSong }

        if (matchedSongs.isEmpty()) {
            _sessionState.value = current.copy(
                errorMessage = "No matched playable tracks are available to save in this playlist."
            )
            return@withContext null
        }

        val finalCover = current.playlistCoverUrl.ifBlank {
            matchedSongs.firstOrNull { it.coverUrl.isNotBlank() }?.coverUrl.orEmpty()
        }
        val finalTitle = current.playlistTitle.ifBlank { "Amazon Music Playlist" }
        val finalDesc = buildString {
            append("Imported from Amazon Music")
            if (current.canonicalUrl.isNotBlank()) {
                append(" (")
                append(current.canonicalUrl)
                append(")")
            }
        }

        val created = onPersistPlaylist(
            finalTitle,
            finalDesc,
            finalCover,
            current.canonicalUrl,
            matchedSongs
        )

        clearCheckpoint()
        _sessionState.value = current.copy(
            phase = AmazonImportPhase.COMPLETED,
            createdPlaylist = created,
            errorMessage = null
        )
        created
    }

    fun discardSession() {
        activeJob?.cancel()
        _sessionState.value = AmazonImportSessionState(phase = AmazonImportPhase.IDLE)
        managerScope.launch { clearCheckpoint() }
    }

    private fun buildCompletionSummary(results: List<TrackMatchResult>): String {
        val matched = results.count { it.state == TrackMatchState.MATCHED }
        val unmatched = results.count { it.state == TrackMatchState.UNMATCHED }
        return if (unmatched == 0) {
            "All $matched extracted tracks matched accurately."
        } else {
            "$matched of ${results.size} tracks matched • $unmatched unmatched (tap Retry Unmatched to try again)."
        }
    }

    private suspend fun persistCheckpoint(state: AmazonImportSessionState) = withContext(NonCancellable + Dispatchers.IO) {
        runCatching {
            val arr = JSONArray()
            state.tracks.forEach { tr ->
                val obj = JSONObject().apply {
                    put("orderIndex", tr.extractedTrack.orderIndex)
                    put("id", tr.extractedTrack.id)
                    put("title", tr.extractedTrack.title)
                    put("artist", tr.extractedTrack.artist)
                    put("album", tr.extractedTrack.album)
                    put("durationMs", tr.extractedTrack.durationMs)
                    put("coverUrl", tr.extractedTrack.coverUrl)
                    put("state", tr.state.name)
                    put("confidenceScore", tr.confidenceScore)
                    put("matchReason", tr.matchReason)
                    put("failureReason", tr.failureReason.orEmpty())
                    tr.matchedSong?.let { ms ->
                        put(
                            "matchedSong",
                            JSONObject().apply {
                                put("id", ms.id)
                                put("title", ms.title)
                                put("artist", ms.artist)
                                put("album", ms.album)
                                put("coverUrl", ms.coverUrl)
                                put("audioUrl", ms.audioUrl)
                                put("durationMs", ms.durationMs)
                                put("mood", ms.mood)
                                put("sourceEngine", ms.sourceEngine)
                            }
                        )
                    }
                }
                arr.put(obj)
            }

            val root = JSONObject().apply {
                put("rawUrl", state.rawUrl)
                put("canonicalUrl", state.canonicalUrl)
                put("playlistId", state.playlistId)
                put("playlistTitle", state.playlistTitle)
                put("playlistCoverUrl", state.playlistCoverUrl)
                put("description", state.description)
                put("tracks", arr)
            }

            SpringDatabase.getInstance(context).cachedFeedDao().upsertFeed(
                CachedFeedEntity(
                    feedKey = CHECKPOINT_FEED_KEY,
                    category = CHECKPOINT_CATEGORY,
                    songsJson = root.toString(),
                    updatedAt = System.currentTimeMillis()
                )
            )
            _savedCheckpointSummary.value = state.copy(phase = AmazonImportPhase.PAUSED_OR_CANCELLED)
        }.onFailure {
            Log.w(TAG, "Failed saving Amazon import checkpoint: ${it.message}")
        }
    }

    suspend fun loadCheckpointIfPresent() {
        runCatching {
            val entity = SpringDatabase.getInstance(context).cachedFeedDao().getFeed(CHECKPOINT_FEED_KEY) ?: return
            if (entity.songsJson.isBlank() || entity.songsJson == "{}") return
            val root = JSONObject(entity.songsJson)
            val arr = root.optJSONArray("tracks") ?: return
            if (arr.length() == 0) return

            val tracks = (0 until arr.length()).mapNotNull { idx ->
                val o = arr.optJSONObject(idx) ?: return@mapNotNull null
                val extracted = AmazonExtractedTrack(
                    orderIndex = o.optInt("orderIndex", idx),
                    id = o.optString("id"),
                    title = o.optString("title"),
                    artist = o.optString("artist"),
                    album = o.optString("album", "Amazon Music"),
                    durationMs = o.optLong("durationMs", 0L),
                    coverUrl = o.optString("coverUrl")
                )
                val parsedState = runCatching {
                    TrackMatchState.valueOf(o.optString("state", TrackMatchState.PENDING.name))
                }.getOrDefault(TrackMatchState.PENDING).let { st ->
                    if (st == TrackMatchState.MATCHING) TrackMatchState.PENDING else st
                }
                val matchedObj = o.optJSONObject("matchedSong")
                val matchedSong = matchedObj?.let { ms ->
                    Song(
                        id = ms.optString("id"),
                        title = ms.optString("title"),
                        artist = ms.optString("artist"),
                        album = ms.optString("album", "Spring"),
                        coverUrl = ms.optString("coverUrl"),
                        audioUrl = ms.optString("audioUrl"),
                        durationMs = ms.optLong("durationMs", 180_000L),
                        mood = ms.optString("mood", "Amazon Import"),
                        sourceEngine = ms.optString("sourceEngine", "jiosaavn")
                    )
                }
                TrackMatchResult(
                    extractedTrack = extracted,
                    state = parsedState,
                    matchedSong = matchedSong,
                    confidenceScore = o.optDouble("confidenceScore", 0.0),
                    matchReason = o.optString("matchReason"),
                    failureReason = o.optString("failureReason").takeIf { it.isNotBlank() }
                )
            }

            _savedCheckpointSummary.value = AmazonImportSessionState(
                phase = AmazonImportPhase.PAUSED_OR_CANCELLED,
                rawUrl = root.optString("rawUrl"),
                canonicalUrl = root.optString("canonicalUrl"),
                playlistId = root.optString("playlistId"),
                playlistTitle = root.optString("playlistTitle"),
                playlistCoverUrl = root.optString("playlistCoverUrl"),
                description = root.optString("description"),
                tracks = tracks
            )
        }
    }

    private suspend fun clearCheckpoint() {
        _savedCheckpointSummary.value = null
        runCatching {
            SpringDatabase.getInstance(context).cachedFeedDao().upsertFeed(
                CachedFeedEntity(
                    feedKey = CHECKPOINT_FEED_KEY,
                    category = CHECKPOINT_CATEGORY,
                    songsJson = "{}",
                    updatedAt = 0L
                )
            )
        }
    }

}
