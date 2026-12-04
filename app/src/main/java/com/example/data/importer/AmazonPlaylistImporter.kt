package com.example.data.importer

import android.content.Context
import com.example.core.network.AdaptiveNetworkManager
import com.example.core.network.NetworkTier
import com.example.core.network.OptimizedNetworkStack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.Collections

/**
 * Facade coordinating URL validation, public Amazon Music playlist metadata extraction,
 * adaptive track matching against Spring Music's catalog, and unmatched-track retries.
 */
class AmazonPlaylistImporter(
    private val trackMatcher: PlaylistTrackMatcher
) {

    fun validateUrl(rawUrl: String): AmazonUrlValidationResult {
        return AmazonPlaylistUrlValidator.validate(rawUrl)
    }

    suspend fun resolveAndValidateUrl(
        rawUrl: String,
        httpClient: OkHttpClient = OptimizedNetworkStack.apiClient
    ): AmazonUrlValidationResult {
        return AmazonPlaylistUrlValidator.resolveAndValidate(rawUrl, httpClient)
    }

    suspend fun extractMetadata(
        validatedUrl: AmazonUrlValidationResult.Valid,
        context: Context? = null,
        forceRefresh: Boolean = false,
        fetchUrlOverride: String? = null,
        httpClient: OkHttpClient = OptimizedNetworkStack.apiClient
    ): AmazonExtractionResult {
        return AmazonPlaylistMetadataExtractor.extract(
            validatedUrl = validatedUrl,
            context = context,
            forceRefresh = forceRefresh,
            fetchUrlOverride = fetchUrlOverride,
            httpClient = httpClient
        )
    }

    suspend fun matchSingleTrack(
        track: AmazonExtractedTrack,
        excludedSongIds: Set<String> = emptySet(),
        excludedTitleArtistKeys: Set<String> = emptySet(),
        relaxedPass: Boolean = true
    ): TrackMatchResult {
        return trackMatcher.matchTrack(
            track = track,
            excludedSongIds = excludedSongIds,
            excludedTitleArtistKeys = excludedTitleArtistKeys,
            relaxedPass = relaxedPass
        )
    }

    fun buildCanonicalTrackKey(title: String, artist: String): String {
        return trackMatcher.buildCanonicalTrackKey(title, artist)
    }

    /**
     * Matches any tracks currently in [TrackMatchState.PENDING] (or all tracks if [retryUnmatchedOnly] = false)
     * in original playlist order, deduplicating matched recordings across slots, respecting
     * network speed concurrency limits, and supporting cooperative coroutine cancellation.
     */
    suspend fun matchPlaylistTracks(
        initialResults: List<TrackMatchResult>,
        relaxedPass: Boolean = false,
        onTrackUpdated: suspend (TrackMatchResult, processedCount: Int, totalCount: Int) -> Unit
    ): List<TrackMatchResult> = withContext(Dispatchers.IO) {
        val working = initialResults.toMutableList()
        val dedupMutex = Mutex()
        val seenSongIds = Collections.synchronizedSet(mutableSetOf<String>())
        val seenTitleArtistKeys = Collections.synchronizedSet(mutableSetOf<String>())

        // Seed dedup sets from already-matched tracks (resumed / partial imports)
        for (item in working) {
            if (item.state == TrackMatchState.MATCHED && item.matchedSong != null) {
                seenSongIds.add(item.matchedSong.id)
                seenTitleArtistKeys.add(
                    trackMatcher.buildCanonicalTrackKey(item.matchedSong.title, item.matchedSong.artist)
                )
            }
        }

        val indicesToProcess = working.mapIndexedNotNull { idx, item ->
            when {
                relaxedPass && item.state == TrackMatchState.UNMATCHED -> idx
                !relaxedPass && (item.state == TrackMatchState.PENDING || item.state == TrackMatchState.MATCHING) -> idx
                else -> null
            }
        }

        val concurrency = when (AdaptiveNetworkManager.currentStatus.tier) {
            NetworkTier.OFFLINE -> 1
            NetworkTier.SLOW -> 1
            NetworkTier.NORMAL -> 2
            NetworkTier.FAST -> 4
        }

        var processedSoFar = working.count { it.state == TrackMatchState.MATCHED || (it.state == TrackMatchState.UNMATCHED && !relaxedPass) }

        val batches = indicesToProcess.chunked(concurrency)
        for (batch in batches) {
            coroutineContext.ensureActive()

            val batchResults = coroutineScope {
                batch.map { listIdx ->
                    async(Dispatchers.IO) {
                        coroutineContext.ensureActive()
                        val target = working[listIdx].extractedTrack

                        val (snapshotIds, snapshotKeys) = dedupMutex.withLock {
                            seenSongIds.toSet() to seenTitleArtistKeys.toSet()
                        }

                        var result = trackMatcher.matchTrack(
                            track = target,
                            excludedSongIds = snapshotIds,
                            excludedTitleArtistKeys = snapshotKeys,
                            relaxedPass = relaxedPass
                        )

                        // Serialize dedup claim so two concurrent slots never claim the exact same song
                        val firstCandidate = result.matchedSong
                        if (result.state == TrackMatchState.MATCHED && firstCandidate != null) {
                            var duplicateFound = false
                            dedupMutex.withLock {
                                val key = trackMatcher.buildCanonicalTrackKey(firstCandidate.title, firstCandidate.artist)
                                if (!seenSongIds.add(firstCandidate.id) || !seenTitleArtistKeys.add(key)) {
                                    duplicateFound = true
                                }
                            }
                            if (duplicateFound) {
                                val refreshedSnapshot = dedupMutex.withLock {
                                    seenSongIds.toSet() to seenTitleArtistKeys.toSet()
                                }
                                result = trackMatcher.matchTrack(
                                    track = target,
                                    excludedSongIds = refreshedSnapshot.first,
                                    excludedTitleArtistKeys = refreshedSnapshot.second,
                                    relaxedPass = true
                                )
                                val secondCandidate = result.matchedSong
                                if (result.state == TrackMatchState.MATCHED && secondCandidate != null) {
                                    dedupMutex.withLock {
                                        seenSongIds.add(secondCandidate.id)
                                        seenTitleArtistKeys.add(
                                            trackMatcher.buildCanonicalTrackKey(secondCandidate.title, secondCandidate.artist)
                                        )
                                    }
                                }
                            }
                        }

                        listIdx to result
                    }
                }.awaitAll()
            }

            // Apply results in deterministic original track index order
            for ((idx, res) in batchResults.sortedBy { it.first }) {
                working[idx] = res
                if (!relaxedPass || res.state != TrackMatchState.PENDING) {
                    processedSoFar = working.count {
                        it.state == TrackMatchState.MATCHED || it.state == TrackMatchState.UNMATCHED
                    }
                }
                onTrackUpdated(res, processedSoFar, working.size)
            }
        }

        working.toList()
    }
}
