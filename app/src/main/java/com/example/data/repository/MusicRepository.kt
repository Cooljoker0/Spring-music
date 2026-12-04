package com.example.data.repository

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.example.auth.AuthManager
import com.example.data.importer.AmazonPlaylistUrlValidator
import com.example.data.importer.PlaylistImportManager
import com.example.data.local.MediaCacheManager
import com.example.data.local.PlaylistDao
import com.example.data.local.SavedSongEntity
import com.example.data.local.SongDao
import com.example.data.local.UserPlaylistEntity
import com.example.data.model.AudioQuality
import com.example.data.model.Playlist
import com.example.data.model.Song
import com.example.data.network.JioSaavnDirectEngine
import com.example.data.network.JukeboxClient
import com.example.data.network.NetworkClient
import com.example.data.network.PresetCatalog
import com.example.data.network.SpotifyImporter
import com.example.data.network.SpotifySearchEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

import com.example.core.network.AdaptiveNetworkManager
import com.example.core.network.NetworkTier
import com.example.core.perf.DataSaverPreferences
import com.example.core.perf.MusicLanguagePreferences
import com.example.data.firestore.FirestoreSyncManager
import com.example.data.local.CachedFeedEntity
import com.example.data.local.PendingSyncMutationEntity
import com.example.data.local.SpringDatabase
import com.example.data.recommendation.FeedbackType
import com.example.data.recommendation.RecommendationEngine
import com.example.data.recommendation.RecommendationSectionsState
import com.example.data.sync.DeltaSyncScheduler
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flatMapLatest

data class PlaylistImportStatus(
    val isImporting: Boolean = false,
    val playlistName: String = "",
    val currentTrack: Int = 0,
    val totalTracks: Int = 0,
    val trackTitle: String = "",
    val errorMessage: String? = null,
    val completedPlaylist: Playlist? = null
)

data class PagedSearchResult(
    val songs: List<Song>,
    val page: Int,
    val hasMore: Boolean,
    val fromCache: Boolean = false
)

class MusicRepository(
    private val songDao: SongDao,
    private val playlistDao: PlaylistDao,
    private val context: Context,
    private val firestoreSyncManager: FirestoreSyncManager? = null
) {
    companion object {
        private const val FEED_KEY_TOP_CHARTS = "top_charts"
        private const val FEED_KEY_NEW_RELEASES = "new_releases"
        private const val FEED_TTL_NORMAL_MS = 3L * 60L * 60L * 1000L
        private const val FEED_TTL_SAVER_MS = 12L * 60L * 60L * 1000L

        private fun topChartsFeedKey(langs: Set<String> = MusicLanguagePreferences.current): String {
            val sig = MusicLanguagePreferences.selectionSignature(langs)
            return if (sig == "all") FEED_KEY_TOP_CHARTS else "${FEED_KEY_TOP_CHARTS}_$sig"
        }

        private fun newReleasesFeedKey(langs: Set<String> = MusicLanguagePreferences.current): String {
            val sig = MusicLanguagePreferences.selectionSignature(langs)
            return if (sig == "all") FEED_KEY_NEW_RELEASES else "${FEED_KEY_NEW_RELEASES}_$sig"
        }

        fun parseSongsJsonStatic(jsonStr: String): List<Song> {
            if (jsonStr.isBlank()) return emptyList()
            val list = mutableListOf<Song>()
            try {
                val array = JSONArray(jsonStr)
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    list.add(
                        Song(
                            id = obj.optString("id"),
                            title = obj.optString("title"),
                            artist = obj.optString("artist"),
                            album = obj.optString("album", "Spring"),
                            coverUrl = obj.optString("coverUrl"),
                            audioUrl = obj.optString("audioUrl"),
                            durationMs = obj.optLong("durationMs", 180000L),
                            mood = obj.optString("mood", "Spring"),
                            language = obj.optString("language", ""),
                            sourceEngine = obj.optString("sourceEngine", "spring_import"),
                            spotifyId = obj.optString("spotifyId", "").takeIf { it.isNotBlank() },
                            isDownloaded = obj.optBoolean("isDownloaded", false),
                            localFilePath = obj.optString("localFilePath", "").takeIf { it.isNotBlank() }
                        )
                    )
                }
            } catch (_: Exception) {}
            return list
        }
    }

    private val repositoryScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val cachedFeedDao by lazy { SpringDatabase.getInstance(context).cachedFeedDao() }

    val recommendationEngine: RecommendationEngine by lazy {
        val db = SpringDatabase.getInstance(context)
        RecommendationEngine(
            recommendationDao = db.recommendationDao(),
            songDao = songDao,
            playlistDao = playlistDao,
            context = context
        )
    }

    val recommendationsState: StateFlow<RecommendationSectionsState>
        get() = recommendationEngine.recommendationsState

    val similarSongsState: StateFlow<List<Song>>
        get() = recommendationEngine.similarSongsState

    val isPersonalizationEnabled: StateFlow<Boolean>
        get() = recommendationEngine.isPersonalizationEnabled

    val listeningHistoryFlow: kotlinx.coroutines.flow.Flow<List<com.example.data.local.SongPlayHistoryEntity>>
        get() = recommendationEngine.recommendationDao.getRecentPlaysFlow()

    val feedbackListFlow: kotlinx.coroutines.flow.Flow<List<com.example.data.local.RecommendationFeedbackEntity>>
        get() = recommendationEngine.recommendationDao.getAllFeedbackFlow()

    val pendingSyncCountFlow: Flow<Int>
        get() = cachedFeedDao.observePendingMutationCount()

    val sharedPlaylistsState: StateFlow<List<Playlist>>
        get() = firestoreSyncManager?.sharedPlaylists ?: MutableStateFlow(emptyList())

    private val _importStatus = MutableStateFlow(PlaylistImportStatus())
    val importStatus: StateFlow<PlaylistImportStatus> = _importStatus.asStateFlow()

    val amazonImportManager: PlaylistImportManager by lazy {
        PlaylistImportManager.createDefault(this, context)
    }

    private val _topChartsState = MutableStateFlow<List<Song>>(emptyList())
    val topChartsState: StateFlow<List<Song>> = _topChartsState.asStateFlow()

    private val _newReleasesState = MutableStateFlow<List<Song>>(emptyList())
    val newReleasesState: StateFlow<List<Song>> = _newReleasesState.asStateFlow()

    val selectedLanguages: StateFlow<Set<String>>
        get() = MusicLanguagePreferences.selectedLanguages

    init {
        // Observe Room cached feeds per active language selection so Home updates immediately
        @OptIn(ExperimentalCoroutinesApi::class)
        repositoryScope.launch {
            MusicLanguagePreferences.selectedLanguages
                .flatMapLatest { langs -> cachedFeedDao.observeFeed(topChartsFeedKey(langs)) }
                .collect { entity ->
                    if (entity != null && entity.songsJson.isNotBlank()) {
                        val cached = parseSongsJson(entity.songsJson)
                        if (cached.isNotEmpty()) {
                            _topChartsState.value = cached
                        }
                    } else if (entity == null) {
                        _topChartsState.value = emptyList()
                    }
                }
        }
        @OptIn(ExperimentalCoroutinesApi::class)
        repositoryScope.launch {
            MusicLanguagePreferences.selectedLanguages
                .flatMapLatest { langs -> cachedFeedDao.observeFeed(newReleasesFeedKey(langs)) }
                .collect { entity ->
                    if (entity != null && entity.songsJson.isNotBlank()) {
                        val cached = parseSongsJson(entity.songsJson)
                        if (cached.isNotEmpty()) {
                            _newReleasesState.value = cached
                        }
                    } else if (entity == null) {
                        _newReleasesState.value = emptyList()
                    }
                }
        }
        repositoryScope.launch {
            firestoreSyncManager?.cloudSettings?.collect { settingsMap ->
                val rawLangs = settingsMap["preferredLanguages"]
                if (rawLangs is List<*>) {
                    val langs = rawLangs.mapNotNull { it as? String }
                    if (MusicLanguagePreferences.setSelectedLanguagesFromCloud(langs)) {
                        _topChartsState.value = emptyList()
                        _newReleasesState.value = emptyList()
                        loadTopChartsIfNeeded(forceRefresh = true)
                        loadNewReleasesIfNeeded(forceRefresh = true)
                        recommendationEngine.onLanguagesChanged()
                    }
                }
            }
        }
        repositoryScope.launch {
            try {
                recommendationEngine.initialize()
            } catch (e: Exception) {
                android.util.Log.e("MusicRepository", "RecommendationEngine init error: ${e.message}")
            }
        }
    }

    fun setPreferredLanguages(languages: Set<String>) {
        val previousSig = MusicLanguagePreferences.selectionSignature()
        MusicLanguagePreferences.setSelectedLanguages(languages)
        val newSig = MusicLanguagePreferences.selectionSignature()
        if (previousSig != newSig) {
            _topChartsState.value = emptyList()
            _newReleasesState.value = emptyList()
        }
        loadTopChartsIfNeeded(forceRefresh = true)
        loadNewReleasesIfNeeded(forceRefresh = true)
        repositoryScope.launch {
            recommendationEngine.onLanguagesChanged()
            firestoreSyncManager?.saveSettings(
                preferredLanguages = MusicLanguagePreferences.current.toList()
            )
        }
    }

    fun loadTopChartsIfNeeded(forceRefresh: Boolean = false) {
        repositoryScope.launch {
            val activeLangs = MusicLanguagePreferences.current
            val feedKey = topChartsFeedKey(activeLangs)
            val cachedEntity = cachedFeedDao.getFeed(feedKey)
            val cachedSongs = cachedEntity?.let { parseSongsJson(it.songsJson) }.orEmpty()
            if (cachedSongs.isNotEmpty() && _topChartsState.value.isEmpty()) {
                _topChartsState.value = cachedSongs
            }

            val netStatus = AdaptiveNetworkManager.currentStatus
            val ds = DataSaverPreferences.current
            if (!netStatus.isConnected || netStatus.tier == NetworkTier.OFFLINE) {
                return@launch
            }
            if (ds.restrictMobileDataUsage && netStatus.isMetered && cachedSongs.isNotEmpty() && !forceRefresh) {
                return@launch
            }
            val ttl = if (ds.dataSaverEnabled || ds.reduceBackgroundSync || netStatus.tier == NetworkTier.SLOW) {
                FEED_TTL_SAVER_MS
            } else {
                FEED_TTL_NORMAL_MS
            }
            val isFresh = cachedEntity != null &&
                cachedSongs.isNotEmpty() &&
                (System.currentTimeMillis() - cachedEntity.updatedAt) < ttl
            if (!forceRefresh && isFresh) return@launch

            val trendingFromRecs = recommendationsState.value.sections.firstOrNull {
                it.categoryKey.contains("trending", true) || it.categoryKey.contains("popular", true)
            }?.songs.orEmpty()
            val limit = if (ds.dataSaverEnabled || netStatus.tier == NetworkTier.SLOW) 10 else 14
            val queries = MusicLanguagePreferences.buildChartQueries(activeLangs)
            val liveCharts = mutableListOf<Song>()
            for (chartQuery in queries) {
                val batch = try {
                    searchSongsPaged(chartQuery, "Charts", page = 1, limit = limit).songs
                } catch (_: Exception) {
                    emptyList()
                }
                liveCharts.addAll(batch)
            }
            val langTrending = MusicLanguagePreferences.filterSongs(
                trendingFromRecs,
                activeLangs,
                allowUnknownFallback = false
            )
            val rawCombined = (liveCharts + langTrending).distinctBy { it.id }
            val strictFiltered = MusicLanguagePreferences.filterSongs(
                rawCombined,
                activeLangs,
                allowUnknownFallback = false
            )
            val combined = (if (strictFiltered.isNotEmpty()) strictFiltered else rawCombined).take(16)
            if (combined.isNotEmpty()) {
                if (MusicLanguagePreferences.selectionSignature() == MusicLanguagePreferences.selectionSignature(activeLangs)) {
                    _topChartsState.value = combined
                }
                cachedFeedDao.upsertFeed(
                    CachedFeedEntity(
                        feedKey = feedKey,
                        category = "charts",
                        songsJson = serializeSongsJson(combined),
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    fun loadNewReleasesIfNeeded(forceRefresh: Boolean = false) {
        repositoryScope.launch {
            val activeLangs = MusicLanguagePreferences.current
            val feedKey = newReleasesFeedKey(activeLangs)
            val cachedEntity = cachedFeedDao.getFeed(feedKey)
            val cachedSongs = cachedEntity?.let { parseSongsJson(it.songsJson) }.orEmpty()
            if (cachedSongs.isNotEmpty() && _newReleasesState.value.isEmpty()) {
                _newReleasesState.value = cachedSongs
            }

            val netStatus = AdaptiveNetworkManager.currentStatus
            val ds = DataSaverPreferences.current
            if (!netStatus.isConnected || netStatus.tier == NetworkTier.OFFLINE) {
                return@launch
            }
            if (ds.restrictMobileDataUsage && netStatus.isMetered && cachedSongs.isNotEmpty() && !forceRefresh) {
                return@launch
            }
            val ttl = if (ds.dataSaverEnabled || ds.reduceBackgroundSync || netStatus.tier == NetworkTier.SLOW) {
                FEED_TTL_SAVER_MS
            } else {
                FEED_TTL_NORMAL_MS
            }
            val isFresh = cachedEntity != null &&
                cachedSongs.isNotEmpty() &&
                (System.currentTimeMillis() - cachedEntity.updatedAt) < ttl
            if (!forceRefresh && isFresh) return@launch

            val isConstrained = ds.dataSaverEnabled || netStatus.tier == NetworkTier.SLOW
            val releaseQueries = MusicLanguagePreferences.buildNewReleaseQueries(activeLangs).let {
                if (isConstrained) it.take(1) else it
            }
            val liveReleases = mutableListOf<Song>()
            for (relQuery in releaseQueries) {
                val batch = try {
                    searchSongsPaged(
                        relQuery,
                        "New Releases",
                        page = 1,
                        limit = if (isConstrained) 10 else 14
                    ).songs
                } catch (_: Exception) {
                    emptyList()
                }
                liveReleases.addAll(batch)
            }
            val distinctReleases = liveReleases.distinctBy { it.id }
            val strictReleases = MusicLanguagePreferences.filterSongs(
                distinctReleases,
                activeLangs,
                allowUnknownFallback = false
            )
            val combined = (if (strictReleases.isNotEmpty()) strictReleases else distinctReleases).take(16)
            if (combined.isNotEmpty()) {
                if (MusicLanguagePreferences.selectionSignature() == MusicLanguagePreferences.selectionSignature(activeLangs)) {
                    _newReleasesState.value = combined
                }
                cachedFeedDao.upsertFeed(
                    CachedFeedEntity(
                        feedKey = feedKey,
                        category = "new_releases",
                        songsJson = serializeSongsJson(combined),
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    fun dismissImportStatus() {
        _importStatus.value = PlaylistImportStatus()
    }

    fun startBackgroundImport(urlOrName: String) {
        val trimmed = urlOrName.trim()
        if (AmazonPlaylistUrlValidator.looksLikeAmazonInput(trimmed)) {
            amazonImportManager.startImportFromUrl(trimmed)
            return
        }
        if (_importStatus.value.isImporting) return
        val isUrl = trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.contains("spotify.com") ||
                trimmed.contains("spotify.link") ||
                trimmed.matches(Regex("^[a-zA-Z0-9]{22}$"))

        if (isUrl) {
            repositoryScope.launch {
                _importStatus.value = PlaylistImportStatus(
                    isImporting = true,
                    playlistName = "Connecting...",
                    currentTrack = 0,
                    totalTracks = 0,
                    trackTitle = "Fetching playlist tracks..."
                )
                try {
                    val playlist = importSpotifyPlaylist(trimmed)
                    _importStatus.value = PlaylistImportStatus(
                        isImporting = false,
                        playlistName = playlist.title,
                        currentTrack = playlist.songCount,
                        totalTracks = playlist.songCount,
                        completedPlaylist = playlist
                    )
                } catch (e: Exception) {
                    _importStatus.value = PlaylistImportStatus(
                        isImporting = false,
                        errorMessage = e.message ?: "Failed to import playlist. Please ensure the playlist is public."
                    )
                }
            }
        } else {
            startBackgroundImportByName(trimmed)
        }
    }

    suspend fun saveAmazonImportedPlaylist(
        title: String,
        description: String,
        coverUrl: String,
        sourceUrl: String,
        songs: List<Song>
    ): Playlist = withContext(Dispatchers.IO) {
        val playlistId = "spring_amz_${System.currentTimeMillis()}"
        val resolvedTitle = title.trim().ifBlank { "Amazon Music Playlist" }
        val resolvedCover = coverUrl.ifBlank { songs.firstOrNull { it.coverUrl.isNotBlank() }?.coverUrl.orEmpty() }
        val resolvedDesc = description.ifBlank {
            if (sourceUrl.isNotBlank()) "Imported from $sourceUrl" else "Imported from Amazon Music"
        }
        val playlist = Playlist(
            id = playlistId,
            title = resolvedTitle,
            description = resolvedDesc,
            subtitle = "Imported Playlist • ${songs.size} songs",
            coverUrl = resolvedCover,
            songCount = songs.size,
            songs = songs
        )
        val entity = UserPlaylistEntity(
            id = playlistId,
            title = playlist.title,
            description = resolvedDesc,
            coverUrl = playlist.coverUrl,
            songCount = songs.size,
            songsJson = serializeSongsJson(songs),
            isSpotifyImport = true
        )
        playlistDao.insertPlaylist(entity)
        syncPlaylistWithDeltaQueue(entity)
        playlist
    }

    fun startBackgroundImportByName(query: String) {
        if (_importStatus.value.isImporting) return
        repositoryScope.launch {
            _importStatus.value = PlaylistImportStatus(
                isImporting = true,
                playlistName = query,
                currentTrack = 0,
                totalTracks = 0,
                trackTitle = "Searching for '$query' playlists..."
            )
            try {
                val matches = searchPlaylists(query)
                if (matches.isEmpty()) {
                    _importStatus.value = PlaylistImportStatus(
                        isImporting = false,
                        errorMessage = "No playlist found matching '$query'. Try another name or keyword."
                    )
                    return@launch
                }
                importSearchedPlaylist(matches.first())
            } catch (e: Exception) {
                _importStatus.value = PlaylistImportStatus(
                    isImporting = false,
                    errorMessage = e.message ?: "Failed to import playlist by name."
                )
            }
        }
    }

    fun startBackgroundImportPlaylist(playlist: Playlist) {
        if (_importStatus.value.isImporting) return
        repositoryScope.launch {
            try {
                importSearchedPlaylist(playlist)
            } catch (e: Exception) {
                _importStatus.value = PlaylistImportStatus(
                    isImporting = false,
                    errorMessage = e.message ?: "Failed to import playlist."
                )
            }
        }
    }

    fun getFavorites(): Flow<List<Song>> = songDao.getFavorites().map { list ->
        list.map { it.toSong() }
    }

    fun getDownloads(): Flow<List<Song>> = songDao.getDownloads().map { list ->
        list.map { it.toSong() }
    }

    fun getRecentlyPlayed(): Flow<List<Song>> = songDao.getRecentlyPlayed().map { list ->
        list.map { it.toSong() }
    }

    fun getUserPlaylists(): Flow<List<Playlist>> = playlistDao.getAllPlaylists().map { entities ->
        entities.map { entity ->
            val songs = parseSongsJson(entity.songsJson)
            Playlist(
                id = entity.id,
                title = entity.title,
                subtitle = if (entity.isSpotifyImport) "Imported Playlist • ${entity.songCount} songs" else "${entity.songCount} songs",
                coverUrl = entity.coverUrl.ifBlank { songs.firstOrNull()?.coverUrl.orEmpty() },
                songCount = entity.songCount,
                songs = songs
            )
        }
    }

    suspend fun getUserPlaylistsSync(): List<Playlist> = withContext(Dispatchers.IO) {
        val downloadsById = runCatching { songDao.getDownloadsSync().associateBy { it.id } }.getOrDefault(emptyMap())
        val favoriteIds = runCatching { songDao.getFavoritesSync().map { it.id }.toSet() }.getOrDefault(emptySet())
        playlistDao.getAllPlaylistsSync().map { entity ->
            val songs = enrichSongsWithLocalState(parseSongsJson(entity.songsJson), downloadsById, favoriteIds)
            Playlist(
                id = entity.id,
                title = entity.title,
                subtitle = if (entity.isSpotifyImport) "Imported Playlist • ${songs.size} songs" else "${songs.size} songs",
                coverUrl = entity.coverUrl.ifBlank { songs.firstOrNull()?.coverUrl.orEmpty() },
                songCount = songs.size,
                songs = songs
            )
        }
    }

    suspend fun findSongById(songId: String): Song? = withContext(Dispatchers.IO) {
        if (songId.isBlank()) return@withContext null
        songDao.getSongById(songId)?.toSong()?.let { return@withContext it }
        _topChartsState.value.find { it.id == songId }?.let { return@withContext it }
        recommendationsState.value.sections.asSequence()
            .flatMap { it.songs.asSequence() }
            .firstOrNull { it.id == songId }
            ?.let { return@withContext it }
        recommendationsState.value.discoverWeekly.find { it.id == songId }?.let { return@withContext it }
        recommendationsState.value.madeForYouMixes.asSequence()
            .flatMap { it.songs.asSequence() }
            .firstOrNull { it.id == songId }
            ?.let { return@withContext it }
        getUserPlaylistsSync().asSequence()
            .flatMap { it.songs.asSequence() }
            .firstOrNull { it.id == songId }
    }

    suspend fun ensureRecommendationsLoaded(): RecommendationSectionsState = withContext(Dispatchers.IO) {
        val current = recommendationsState.value
        if (current.sections.isNotEmpty()) return@withContext current
        try {
            recommendationEngine.initialize()
        } catch (e: Exception) {
            android.util.Log.w("MusicRepository", "ensureRecommendationsLoaded failed: ${e.message}")
        }
        recommendationsState.value
    }

    suspend fun getTopChartsSync(): List<Song> = withContext(Dispatchers.IO) {
        val cached = _topChartsState.value
        if (cached.isNotEmpty()) return@withContext cached
        val activeLangs = MusicLanguagePreferences.current
        val feedKey = topChartsFeedKey(activeLangs)
        val dbCached = cachedFeedDao.getFeed(feedKey)?.let { parseSongsJson(it.songsJson) }.orEmpty()
        if (dbCached.isNotEmpty()) {
            _topChartsState.value = dbCached
            return@withContext dbCached
        }
        val trendingFromRecs = MusicLanguagePreferences.filterSongs(
            recommendationsState.value.sections.firstOrNull {
                it.categoryKey.contains("trending", true) || it.categoryKey.contains("popular", true)
            }?.songs.orEmpty(),
            activeLangs,
            allowUnknownFallback = false
        )
        if (!AdaptiveNetworkManager.currentStatus.isConnected) {
            return@withContext trendingFromRecs
        }
        val liveCharts = mutableListOf<Song>()
        for (chartQuery in MusicLanguagePreferences.buildChartQueries(activeLangs)) {
            val batch = try {
                searchSongs(chartQuery, "Charts")
            } catch (_: Exception) {
                emptyList()
            }
            liveCharts.addAll(batch)
        }
        val rawCombined = (liveCharts + trendingFromRecs).distinctBy { it.id }
        val strict = MusicLanguagePreferences.filterSongs(rawCombined, activeLangs, allowUnknownFallback = false)
        val combined = (if (strict.isNotEmpty()) strict else rawCombined).take(16)
        if (combined.isNotEmpty()) {
            _topChartsState.value = combined
            cachedFeedDao.upsertFeed(
                CachedFeedEntity(
                    feedKey = feedKey,
                    category = "charts",
                    songsJson = serializeSongsJson(combined),
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
        combined
    }

    suspend fun searchSongs(query: String, moodTag: String = "Spring Vibe"): List<Song> {
        return searchSongsPaged(query = query, moodTag = moodTag, page = 1, limit = 20).songs
    }

    suspend fun searchSongsPaged(
        query: String,
        moodTag: String = "Spring Vibe",
        page: Int = 1,
        limit: Int = 20
    ): PagedSearchResult = withContext(Dispatchers.IO) {
        val normalized = query.trim().lowercase()
        val safePage = page.coerceAtLeast(1)
        val safeLimit = limit.coerceIn(5, 40)
        val selectedLangs = MusicLanguagePreferences.current
        val langSig = MusicLanguagePreferences.selectionSignature(selectedLangs)
        val shouldApplyLangFilter = selectedLangs.isNotEmpty() &&
            !MusicLanguagePreferences.queryMentionsAnyLanguage(query)
        val feedKey = if (langSig == "all") {
            "search:${normalized}:p${safePage}"
        } else {
            "search:${normalized}:lang_${langSig}:p${safePage}"
        }
        val netStatus = AdaptiveNetworkManager.currentStatus
        val cachedEntity = runCatching { cachedFeedDao.getFeed(feedKey) }.getOrNull()
        val cachedSongs = cachedEntity?.let { parseSongsJson(it.songsJson) }.orEmpty()

        // Completely offline: serve Room cached search results or local library matches immediately
        if (!netStatus.isConnected || netStatus.tier == NetworkTier.OFFLINE) {
            if (cachedSongs.isNotEmpty()) {
                return@withContext PagedSearchResult(
                    songs = cachedSongs,
                    page = safePage,
                    hasMore = cachedEntity?.hasMore == true,
                    fromCache = true
                )
            }
            val localMatches = if (safePage == 1) {
                val rawLocal = findLocalLibraryMatches(query)
                if (shouldApplyLangFilter) {
                    val strictLocal = MusicLanguagePreferences.filterSongs(rawLocal, selectedLangs, allowUnknownFallback = false)
                    strictLocal.ifEmpty { rawLocal }
                } else {
                    rawLocal
                }
            } else emptyList()
            return@withContext PagedSearchResult(
                songs = localMatches,
                page = safePage,
                hasMore = false,
                fromCache = true
            )
        }

        // Fresh short-lived search cache hit (15 mins) avoids duplicate searches on rapid re-typing
        if (cachedEntity != null && cachedSongs.isNotEmpty() &&
            (System.currentTimeMillis() - cachedEntity.updatedAt) < 15L * 60L * 1000L
        ) {
            return@withContext PagedSearchResult(
                songs = cachedSongs,
                page = safePage,
                hasMore = cachedEntity.hasMore,
                fromCache = true
            )
        }

        try {
            val directSongs = JioSaavnDirectEngine.searchSongs(
                query = query,
                moodTag = moodTag,
                limit = safeLimit,
                page = safePage
            )
            if (directSongs.isNotEmpty()) {
                val finalSongs = if (shouldApplyLangFilter) {
                    var pool = directSongs
                    var strict = MusicLanguagePreferences.filterSongs(pool, selectedLangs, allowUnknownFallback = false)
                    if (strict.size < 5 && safePage == 1) {
                        val extra = mutableListOf<Song>()
                        for (opt in MusicLanguagePreferences.selectedOptions(selectedLangs).take(2)) {
                            runCatching {
                                extra.addAll(
                                    JioSaavnDirectEngine.searchSongs(
                                        query = "$query ${opt.displayName}",
                                        moodTag = moodTag,
                                        limit = safeLimit,
                                        page = 1
                                    )
                                )
                            }
                        }
                        if (extra.isNotEmpty()) {
                            pool = (pool + extra).distinctBy { it.id }
                            strict = MusicLanguagePreferences.filterSongs(pool, selectedLangs, allowUnknownFallback = false)
                        }
                    }
                    strict.ifEmpty { directSongs }
                } else {
                    directSongs
                }
                val hasMore = directSongs.size >= (safeLimit - 2).coerceAtLeast(5)
                runCatching {
                    cachedFeedDao.upsertFeed(
                        CachedFeedEntity(
                            feedKey = feedKey,
                            category = "search",
                            songsJson = serializeSongsJson(finalSongs),
                            page = safePage,
                            hasMore = hasMore,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
                return@withContext PagedSearchResult(
                    songs = finalSongs,
                    page = safePage,
                    hasMore = hasMore,
                    fromCache = false
                )
            }
        } catch (e: Exception) {
            android.util.Log.e("MusicRepository", "JioSaavnDirectEngine search error: ${e.message}")
        }

        try {
            val response = NetworkClient.apiService.searchSongs(query, page = safePage, limit = safeLimit)
            val songs = response.data?.results?.map { dto ->
                NetworkClient.mapSongDtoToDomain(dto, moodTag)
            } ?: emptyList()

            if (songs.isNotEmpty()) {
                val finalSongs = if (shouldApplyLangFilter) {
                    MusicLanguagePreferences.filterSongs(songs, selectedLangs, allowUnknownFallback = false)
                        .ifEmpty { songs }
                } else {
                    songs
                }
                val hasMore = songs.size >= (safeLimit - 2).coerceAtLeast(5)
                runCatching {
                    cachedFeedDao.upsertFeed(
                        CachedFeedEntity(
                            feedKey = feedKey,
                            category = "search",
                            songsJson = serializeSongsJson(finalSongs),
                            page = safePage,
                            hasMore = hasMore,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
                return@withContext PagedSearchResult(
                    songs = finalSongs,
                    page = safePage,
                    hasMore = hasMore,
                    fromCache = false
                )
            }
        } catch (_: Exception) {}

        // Preserve stale cached results if live request failed
        if (cachedSongs.isNotEmpty()) {
            return@withContext PagedSearchResult(
                songs = cachedSongs,
                page = safePage,
                hasMore = cachedEntity?.hasMore == true,
                fromCache = true
            )
        }

        val fallback = if (safePage == 1) fallbackSearch(query) else emptyList()
        PagedSearchResult(songs = fallback, page = safePage, hasMore = false, fromCache = false)
    }

    private suspend fun findLocalLibraryMatches(query: String): List<Song> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val favs = runCatching { songDao.getFavoritesSync().map { it.toSong() } }.getOrDefault(emptyList())
        val dls = runCatching { songDao.getDownloadsSync().map { it.toSong() } }.getOrDefault(emptyList())
        val recents = runCatching { songDao.getRecentlyPlayedSync().map { it.toSong() } }.getOrDefault(emptyList())
        val plSongs = runCatching { playlistDao.getAllPlaylistsSync().flatMap { parseSongsJson(it.songsJson) } }.getOrDefault(emptyList())
        return (dls + favs + recents + plSongs)
            .distinctBy { it.id }
            .filter {
                it.title.contains(q, ignoreCase = true) ||
                    it.artist.contains(q, ignoreCase = true) ||
                    it.album.contains(q, ignoreCase = true)
            }
            .take(25)
    }

    suspend fun searchPlaylists(query: String): List<Playlist> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isBlank()) return@withContext emptyList()

        val combinedResults = mutableListOf<Playlist>()
        val seenIds = mutableSetOf<String>()

        // 0. Local User & Imported Playlists + Presets (instant match even offline)
        try {
            val userPlaylists = getUserPlaylistsSync().filter {
                it.title.contains(q, ignoreCase = true) || it.subtitle.contains(q, ignoreCase = true)
            }
            for (p in userPlaylists) {
                if (seenIds.add(p.id)) combinedResults.add(p)
            }
            val presetMatches = PresetCatalog.PRESET_PLAYLISTS.filter {
                it.title.contains(q, ignoreCase = true) || it.subtitle.contains(q, ignoreCase = true)
            }
            for (p in presetMatches) {
                if (seenIds.add(p.id)) combinedResults.add(p)
            }
        } catch (_: Exception) {}

        // 1. Primary Priority: Spotify Search Engine (in-memory catalog + smart mix, ultra-fast & works offline)
        try {
            val spotifyResults = SpotifySearchEngine.searchSpotifyPlaylists(query)
            for (p in spotifyResults) {
                if (seenIds.add(p.id)) combinedResults.add(p)
            }
        } catch (e: Exception) {
            android.util.Log.e("MusicRepository", "SpotifySearchEngine search failed: ${e.message}")
        }

        // If offline, return local & in-memory matches immediately without network requests
        val netStatus = AdaptiveNetworkManager.currentStatus
        if (!netStatus.isConnected || netStatus.tier == NetworkTier.OFFLINE) {
            return@withContext combinedResults
        }

        // 2. Direct JioSaavn Playlists
        try {
            val directPlaylists = JioSaavnDirectEngine.searchPlaylists(query)
            for (p in directPlaylists) {
                if (seenIds.add(p.id)) combinedResults.add(p)
            }
        } catch (e: Exception) {
            android.util.Log.e("MusicRepository", "JioSaavnDirectEngine playlist error: ${e.message}")
        }

        // 3. Fallback to secondary network proxy if needed
        if (combinedResults.isEmpty()) {
            try {
                val response = NetworkClient.apiService.searchPlaylists(query)
                val playlists = response.data?.results?.map { dto ->
                    NetworkClient.mapPlaylistDtoToDomain(dto)
                } ?: emptyList()
                for (p in playlists) {
                    if (seenIds.add(p.id)) combinedResults.add(p)
                }
            } catch (_: Exception) {}
        }

        val selectedLangs = MusicLanguagePreferences.current
        if (selectedLangs.isNotEmpty() && !MusicLanguagePreferences.queryMentionsAnyLanguage(query)) {
            val selectedOpts = MusicLanguagePreferences.selectedOptions(selectedLangs)
            combinedResults.sortByDescending { pl ->
                val text = "${pl.title} ${pl.subtitle} ${pl.description}".lowercase()
                val songLangMatch = pl.songs.any { MusicLanguagePreferences.matchesSong(it, selectedLangs, allowUnknown = false) }
                val metaLangMatch = selectedOpts.any { opt ->
                    text.contains(opt.id) || text.contains(opt.displayName.lowercase())
                }
                when {
                    songLangMatch -> 2
                    metaLangMatch -> 1
                    else -> 0
                }
            }
        }

        combinedResults
    }

    suspend fun getPlaylistDetails(playlistId: String): Playlist = withContext(Dispatchers.IO) {
        // Check user/imported playlists first
        val userPlaylist = playlistDao.getPlaylistById(playlistId)
        if (userPlaylist != null) {
            val downloadsById = runCatching { songDao.getDownloadsSync().associateBy { it.id } }.getOrDefault(emptyMap())
            val favoriteIds = runCatching { songDao.getFavoritesSync().map { it.id }.toSet() }.getOrDefault(emptySet())
            val songs = enrichSongsWithLocalState(parseSongsJson(userPlaylist.songsJson), downloadsById, favoriteIds)
            return@withContext Playlist(
                id = userPlaylist.id,
                title = userPlaylist.title,
                subtitle = if (userPlaylist.isSpotifyImport) "Imported Playlist" else userPlaylist.description,
                coverUrl = userPlaylist.coverUrl.ifBlank { songs.firstOrNull()?.coverUrl.orEmpty() },
                songCount = songs.size,
                songs = songs
            )
        }

        // Check shared admin/community playlists
        val shared = sharedPlaylistsState.value.find { it.id == playlistId }
        if (shared != null) {
            val downloadsById = runCatching { songDao.getDownloadsSync().associateBy { it.id } }.getOrDefault(emptyMap())
            val favoriteIds = runCatching { songDao.getFavoritesSync().map { it.id }.toSet() }.getOrDefault(emptySet())
            return@withContext shared.copy(
                songs = enrichSongsWithLocalState(shared.songs, downloadsById, favoriteIds)
            )
        }

        // Check preset playlists
        val preset = PresetCatalog.PRESET_PLAYLISTS.find { it.id == playlistId }
        if (preset != null) return@withContext preset

        // If it's a Spotify smart mix ID, resolve it via importSmartMixPlaylist
        if (playlistId.startsWith("spotify_smart_")) {
            val queryStr = try {
                java.net.URLDecoder.decode(playlistId.removePrefix("spotify_smart_"), "UTF-8")
            } catch (_: Exception) {
                playlistId.removePrefix("spotify_smart_")
            }
            val title = "$queryStr (Spotify Mix)"
            val thematicCover = SpotifySearchEngine.SPOTIFY_CATALOG.find { it.keywords.contains(queryStr.lowercase()) }?.coverUrl ?: ""
            try {
                return@withContext importSmartMixPlaylist(queryStr, title, thematicCover)
            } catch (e: Exception) {
                android.util.Log.e("MusicRepository", "Failed to resolve Spotify smart mix $queryStr: ${e.message}")
            }
        }

        // If it's a Spotify playlist ID, resolve it via SpotifyImporter!
        val isSpotifyId = playlistId.startsWith("spotify_") ||
                playlistId.matches(Regex("^[a-zA-Z0-9]{22}$"))

        if (isSpotifyId && !playlistId.startsWith("spotify_smart_")) {
            val cleanId = playlistId.removePrefix("spotify_")
            try {
                return@withContext importSpotifyPlaylist("https://open.spotify.com/playlist/$cleanId")
            } catch (e: Exception) {
                android.util.Log.e("MusicRepository", "Failed to resolve Spotify playlist $cleanId: ${e.message}")
            }
        }

        // Query direct JioSaavn API
        try {
            val direct = JioSaavnDirectEngine.getPlaylistDetails(playlistId)
            if (direct != null && direct.songs.isNotEmpty()) {
                return@withContext direct
            }
        } catch (_: Exception) {}

        // Query secondary API
        try {
            val response = NetworkClient.apiService.getPlaylistDetail(playlistId)
            val data = response.data
            if (data != null) {
                val songs = data.songs?.map { dto ->
                    NetworkClient.mapSongDtoToDomain(dto, data.title ?: "Playlist")
                } ?: emptyList()

                val title = data.name ?: data.title ?: "Playlist"
                return@withContext Playlist(
                    id = data.id ?: playlistId,
                    title = title,
                    subtitle = "${songs.size} songs",
                    coverUrl = songs.firstOrNull()?.coverUrl ?: "",
                    songCount = songs.size,
                    songs = songs
                )
            }
        } catch (_: Exception) {}

        Playlist(id = playlistId, title = "Playlist", subtitle = "0 songs", coverUrl = "", songCount = 0, songs = emptyList())
    }

    suspend fun importSpotifyPlaylist(
        url: String,
        onProgress: ((current: Int, total: Int, trackName: String) -> Unit)? = null
    ): Playlist = withContext(Dispatchers.IO) {
        _importStatus.value = PlaylistImportStatus(
            isImporting = true,
            playlistName = "Reading playlist...",
            currentTrack = 0,
            totalTracks = 0,
            trackTitle = "Connecting..."
        )
        val result = SpotifyImporter.importPlaylist(url)
        val total = result.tracks.size
        _importStatus.value = PlaylistImportStatus(
            isImporting = true,
            playlistName = result.title,
            currentTrack = 0,
            totalTracks = total,
            trackTitle = "Matching songs in high speed..."
        )

        val completedCount = java.util.concurrent.atomic.AtomicInteger(0)
        val resolvedSongs = mutableListOf<Song>()

        // Concurrently match songs in batches of 6 for 6x faster import
        val chunks = result.tracks.chunked(6)
        for (chunk in chunks) {
            val deferredList = chunk.mapIndexed { idxInChunk, track ->
                val trackIndex = resolvedSongs.size + idxInChunk
                async(Dispatchers.IO) {
                    var streamUrl = ""
                    var coverUrl = track.cover
                    var audioQualities = listOf<AudioQuality>()

                    var sourceEngine = "jiosaavn"
                    try {
                        val searchRes = JioSaavnDirectEngine.searchSongs("${track.title} ${track.artist}")
                        val firstMatch = searchRes.firstOrNull()
                        if (firstMatch != null) {
                            streamUrl = firstMatch.audioUrl
                            if (coverUrl.isBlank()) coverUrl = firstMatch.coverUrl
                            audioQualities = firstMatch.qualityList
                            sourceEngine = "jiosaavn"
                        } else {
                            val legacyRes = NetworkClient.apiService.searchSongs("${track.title} ${track.artist}")
                            val legacyMatch = legacyRes.data?.results?.firstOrNull()
                            if (legacyMatch != null) {
                                val domainSong = NetworkClient.mapSongDtoToDomain(legacyMatch, "Spring Import")
                                streamUrl = domainSong.audioUrl
                                if (coverUrl.isBlank()) coverUrl = domainSong.coverUrl
                                audioQualities = domainSong.qualityList
                                sourceEngine = "jiosaavn"
                            }
                        }
                    } catch (_: Exception) {}

                    // Fallback to Jukebox streaming API if JioSaavn doesn't have the song!
                    if (streamUrl.isBlank()) {
                        streamUrl = JukeboxClient.buildStreamUrl(
                            title = track.title,
                            artist = track.artist,
                            spotifyTrackId = track.id,
                            context = context
                        )
                        sourceEngine = "jukebox"
                    }

                    val current = completedCount.incrementAndGet()
                    onProgress?.invoke(current, total, track.title)
                    _importStatus.value = _importStatus.value.copy(
                        isImporting = true,
                        playlistName = result.title,
                        currentTrack = current,
                        totalTracks = total,
                        trackTitle = track.title
                    )

                    Song(
                        id = "sp_${track.id.ifBlank { System.currentTimeMillis().toString() + trackIndex }}",
                        title = track.title,
                        artist = track.artist,
                        album = track.album,
                        coverUrl = coverUrl,
                        audioUrl = streamUrl,
                        durationMs = if (track.durationMs > 0) track.durationMs else 180000L,
                        mood = "Spring",
                        sourceEngine = sourceEngine,
                        spotifyId = track.id.ifBlank { null },
                        qualityList = audioQualities
                    )
                }
            }
            resolvedSongs.addAll(deferredList.awaitAll())
        }

        val playlistId = "spring_${System.currentTimeMillis()}"
        val playlist = Playlist(
            id = playlistId,
            title = result.title,
            subtitle = "Imported Playlist • ${resolvedSongs.size} songs",
            coverUrl = result.thumbnail.ifBlank { resolvedSongs.firstOrNull()?.coverUrl.orEmpty() },
            songCount = resolvedSongs.size,
            songs = resolvedSongs
        )

        // Save into Room database
        val entity = UserPlaylistEntity(
            id = playlistId,
            title = playlist.title,
            description = "Imported from ${result.playlistUrl}",
            coverUrl = playlist.coverUrl,
            songCount = resolvedSongs.size,
            songsJson = serializeSongsJson(resolvedSongs),
            isSpotifyImport = true
        )
        playlistDao.insertPlaylist(entity)
        syncPlaylistWithDeltaQueue(entity)

        _importStatus.value = PlaylistImportStatus(
            isImporting = false,
            playlistName = playlist.title,
            currentTrack = resolvedSongs.size,
            totalTracks = resolvedSongs.size,
            completedPlaylist = playlist
        )

        playlist
    }

    suspend fun importSearchedPlaylist(playlist: Playlist): Playlist = withContext(Dispatchers.IO) {
        if (playlist.id.startsWith("spotify_smart_")) {
            val queryStr = try {
                java.net.URLDecoder.decode(playlist.id.removePrefix("spotify_smart_"), "UTF-8")
            } catch (_: Exception) {
                playlist.title.removeSuffix(" (Spotify Mix)")
            }
            return@withContext importSmartMixPlaylist(queryStr, playlist.title, playlist.coverUrl)
        }

        val isSpotify = playlist.id.startsWith("spotify_") ||
                playlist.id.startsWith("sp_") ||
                playlist.id.matches(Regex("^[a-zA-Z0-9]{22}$")) ||
                playlist.id.contains("spotify.com")

        if (isSpotify) {
            val spotifyId = playlist.id.removePrefix("spotify_").removePrefix("sp_")
            val url = if (spotifyId.startsWith("http")) spotifyId else "https://open.spotify.com/playlist/$spotifyId"
            return@withContext importSpotifyPlaylist(url)
        }

        _importStatus.value = PlaylistImportStatus(
            isImporting = true,
            playlistName = playlist.title,
            currentTrack = 0,
            totalTracks = playlist.songCount.coerceAtLeast(1),
            trackTitle = "Fetching playlist tracks..."
        )
        val fullPlaylist = getPlaylistDetails(playlist.id)
        val songs = if (fullPlaylist.songs.isNotEmpty()) fullPlaylist.songs else playlist.songs
        val playlistId = "spring_${System.currentTimeMillis()}"
        val imported = Playlist(
            id = playlistId,
            title = fullPlaylist.title.ifBlank { playlist.title },
            subtitle = "Imported Playlist • ${songs.size} songs",
            coverUrl = fullPlaylist.coverUrl.ifBlank { playlist.coverUrl.ifBlank { songs.firstOrNull()?.coverUrl.orEmpty() } },
            songCount = songs.size,
            songs = songs
        )
        val entity = UserPlaylistEntity(
            id = playlistId,
            title = imported.title,
            description = "Imported by name: ${imported.title}",
            coverUrl = imported.coverUrl,
            songCount = songs.size,
            songsJson = serializeSongsJson(songs),
            isSpotifyImport = true
        )
        playlistDao.insertPlaylist(entity)
        syncPlaylistWithDeltaQueue(entity)
        _importStatus.value = PlaylistImportStatus(
            isImporting = false,
            playlistName = imported.title,
            currentTrack = songs.size,
            totalTracks = songs.size,
            completedPlaylist = imported
        )
        imported
    }

    private suspend fun importSmartMixPlaylist(
        query: String,
        title: String,
        coverUrl: String
    ): Playlist = withContext(Dispatchers.IO) {
        _importStatus.value = PlaylistImportStatus(
            isImporting = true,
            playlistName = title,
            currentTrack = 0,
            totalTracks = 25,
            trackTitle = "Gathering top songs for '$query'..."
        )

        val foundSongs = mutableListOf<Song>()
        try {
            val jioSongs = JioSaavnDirectEngine.searchSongs(query)
            foundSongs.addAll(jioSongs.take(25))
        } catch (_: Exception) {}

        if (foundSongs.isEmpty()) {
            try {
                val networkSongs = searchSongs(query)
                foundSongs.addAll(networkSongs.take(25))
            } catch (_: Exception) {}
        }

        if (foundSongs.isEmpty()) {
            throw IllegalStateException("No songs found for '$query'. Please try another playlist name.")
        }

        val playlistId = "spring_${System.currentTimeMillis()}"
        val playlist = Playlist(
            id = playlistId,
            title = title,
            subtitle = "Imported Spotify Mix • ${foundSongs.size} songs",
            coverUrl = coverUrl.ifBlank { foundSongs.firstOrNull()?.coverUrl.orEmpty() },
            songCount = foundSongs.size,
            songs = foundSongs
        )

        val entity = UserPlaylistEntity(
            id = playlistId,
            title = playlist.title,
            description = "Imported Spotify Mix: $query",
            coverUrl = playlist.coverUrl,
            songCount = foundSongs.size,
            songsJson = serializeSongsJson(foundSongs),
            isSpotifyImport = true
        )
        playlistDao.insertPlaylist(entity)
        syncPlaylistWithDeltaQueue(entity)

        _importStatus.value = PlaylistImportStatus(
            isImporting = false,
            playlistName = playlist.title,
            currentTrack = foundSongs.size,
            totalTracks = foundSongs.size,
            completedPlaylist = playlist
        )

        playlist
    }

    suspend fun createCustomPlaylist(title: String, description: String = ""): Playlist = withContext(Dispatchers.IO) {
        val id = "pl_custom_${System.currentTimeMillis()}"
        val entity = UserPlaylistEntity(
            id = id,
            title = title,
            description = description,
            coverUrl = "",
            songCount = 0,
            songsJson = "[]",
            isSpotifyImport = false
        )
        playlistDao.insertPlaylist(entity)
        syncPlaylistWithDeltaQueue(entity)
        Playlist(
            id = id,
            title = title,
            subtitle = if (description.isNotBlank()) description else "0 songs",
            coverUrl = "",
            songCount = 0,
            songs = emptyList()
        )
    }

    suspend fun updatePlaylistDetails(
        playlistId: String,
        title: String,
        description: String
    ): Playlist? = withContext(Dispatchers.IO) {
        val existing = playlistDao.getPlaylistById(playlistId) ?: return@withContext null
        val trimmedTitle = title.trim().ifBlank { existing.title }
        val trimmedDesc = description.trim()
        val songs = parseSongsJson(existing.songsJson)
        val updated = existing.copy(
            title = trimmedTitle,
            description = trimmedDesc
        )
        playlistDao.insertPlaylist(updated)
        syncPlaylistWithDeltaQueue(updated)
        Playlist(
            id = updated.id,
            title = updated.title,
            subtitle = trimmedDesc.ifBlank {
                if (updated.isSpotifyImport) "Imported Playlist • ${songs.size} songs" else "${songs.size} songs"
            },
            coverUrl = updated.coverUrl.ifBlank { songs.firstOrNull()?.coverUrl.orEmpty() },
            songCount = songs.size,
            songs = songs
        )
    }

    suspend fun addSongToPlaylist(playlistId: String, song: Song): Playlist? = withContext(Dispatchers.IO) {
        val existing = playlistDao.getPlaylistById(playlistId) ?: return@withContext null
        val currentSongs = parseSongsJson(existing.songsJson).toMutableList()
        if (currentSongs.none { it.id == song.id }) {
            currentSongs.add(song)
        }
        val updatedCover = existing.coverUrl.ifBlank {
            currentSongs.firstOrNull { it.coverUrl.isNotBlank() }?.coverUrl.orEmpty()
        }
        val updated = existing.copy(
            coverUrl = updatedCover,
            songCount = currentSongs.size,
            songsJson = serializeSongsJson(currentSongs)
        )
        playlistDao.insertPlaylist(updated)
        syncPlaylistWithDeltaQueue(updated)
        Playlist(
            id = updated.id,
            title = updated.title,
            subtitle = if (updated.isSpotifyImport) "Imported Playlist • ${currentSongs.size} songs" else "${currentSongs.size} songs",
            coverUrl = updatedCover,
            songCount = currentSongs.size,
            songs = currentSongs
        )
    }

    suspend fun removeSongFromPlaylist(playlistId: String, songId: String): Playlist? = withContext(Dispatchers.IO) {
        val existing = playlistDao.getPlaylistById(playlistId) ?: return@withContext null
        val currentSongs = parseSongsJson(existing.songsJson).filterNot { it.id == songId }
        val updatedCover = currentSongs.firstOrNull { it.coverUrl.isNotBlank() }?.coverUrl ?: existing.coverUrl
        val updated = existing.copy(
            coverUrl = updatedCover,
            songCount = currentSongs.size,
            songsJson = serializeSongsJson(currentSongs)
        )
        playlistDao.insertPlaylist(updated)
        syncPlaylistWithDeltaQueue(updated)
        Playlist(
            id = updated.id,
            title = updated.title,
            subtitle = if (updated.isSpotifyImport) "Imported Playlist • ${currentSongs.size} songs" else "${currentSongs.size} songs",
            coverUrl = updatedCover,
            songCount = currentSongs.size,
            songs = currentSongs
        )
    }

    suspend fun deletePlaylist(playlistId: String) = withContext(Dispatchers.IO) {
        playlistDao.deletePlaylist(playlistId)
        val synced = firestoreSyncManager?.deletePlaylist(playlistId) ?: true
        if (!synced) {
            enqueueDeltaMutation(
                entityKey = "playlist:$playlistId",
                entityType = "playlist_delete",
                payloadJson = JSONObject().put("id", playlistId).toString()
            )
        } else {
            runCatching { cachedFeedDao.deleteMutation("playlist:$playlistId") }
        }
        if (AuthManager.isCurrentUserAdmin(context)) {
            runCatching { firestoreSyncManager?.deleteSharedPlaylist(playlistId) }
        }
        com.example.service.SpringMediaLibraryService.instance?.notifyLibraryChanged()
    }

    suspend fun toggleFavorite(song: Song): Boolean = withContext(Dispatchers.IO) {
        val existing = songDao.getSongById(song.id)
        val newFav = if (existing != null) !existing.isFavorite else true

        if (existing != null) {
            songDao.updateFavorite(song.id, newFav)
        } else {
            songDao.upsertSong(
                SavedSongEntity.fromSong(song, isFavorite = newFav)
            )
        }
        val synced = firestoreSyncManager?.syncLikedSong(song, newFav) ?: true
        if (!synced) {
            enqueueDeltaMutation(
                entityKey = "liked:${song.id}",
                entityType = if (newFav) "liked_upsert" else "liked_delete",
                payloadJson = JSONObject().apply {
                    put("id", song.id)
                    put("title", song.title)
                    put("artist", song.artist)
                    put("album", song.album)
                    put("coverUrl", song.coverUrl)
                    put("audioUrl", song.audioUrl)
                    put("durationMs", song.durationMs)
                    put("mood", song.mood)
                }.toString()
            )
        } else {
            runCatching { cachedFeedDao.deleteMutation("liked:${song.id}") }
        }
        if (newFav) {
            try {
                recommendationEngine.recordFeedback(song, FeedbackType.LIKE)
            } catch (_: Exception) {}
        }
        com.example.service.SpringMediaLibraryService.instance?.let { svc ->
            svc.refreshCustomLayout()
            svc.notifyLibraryChanged()
        }
        newFav
    }

    suspend fun isFavorite(songId: String): Boolean = withContext(Dispatchers.IO) {
        if (songId.isBlank()) return@withContext false
        songDao.getSongById(songId)?.isFavorite == true
    }

    suspend fun saveSharedPlaylistToLibrary(playlist: Playlist): Boolean = withContext(Dispatchers.IO) {
        val entity = UserPlaylistEntity(
            id = playlist.id,
            title = playlist.title,
            description = playlist.description.ifBlank { playlist.subtitle },
            coverUrl = playlist.coverUrl,
            songCount = playlist.songs.size.coerceAtLeast(playlist.songCount),
            songsJson = serializeSongsJson(playlist.songs),
            isSpotifyImport = playlist.id.startsWith("spotify_") || playlist.id.startsWith("spring_")
        )
        playlistDao.insertPlaylist(entity)
        syncPlaylistWithDeltaQueue(entity, publishToHomeIfAdmin = false)
        true
    }

    suspend fun publishAllUserPlaylistsToHome(): Int = withContext(Dispatchers.IO) {
        if (!AuthManager.isCurrentUserAdmin(context)) return@withContext 0
        val allPlaylists = playlistDao.getAllPlaylistsSync()
        var published = 0
        for (entity in allPlaylists) {
            if (firestoreSyncManager?.publishSharedPlaylist(entity) == true) {
                published++
            }
        }
        published
    }

    private suspend fun syncPlaylistWithDeltaQueue(
        entity: UserPlaylistEntity,
        publishToHomeIfAdmin: Boolean = true
    ) {
        val synced = firestoreSyncManager?.savePlaylist(entity) ?: true
        val key = "playlist:${entity.id}"
        if (!synced) {
            enqueueDeltaMutation(
                entityKey = key,
                entityType = "playlist_upsert",
                payloadJson = JSONObject().put("id", entity.id).toString()
            )
        } else {
            runCatching { cachedFeedDao.deleteMutation(key) }
        }
        if (publishToHomeIfAdmin && AuthManager.isCurrentUserAdmin(context)) {
            runCatching { firestoreSyncManager?.publishSharedPlaylist(entity) }
        }
        com.example.service.SpringMediaLibraryService.instance?.notifyLibraryChanged()
    }

    private suspend fun enqueueDeltaMutation(entityKey: String, entityType: String, payloadJson: String) {
        runCatching {
            cachedFeedDao.enqueueMutation(
                PendingSyncMutationEntity(
                    entityKey = entityKey,
                    entityType = entityType,
                    payloadJson = payloadJson,
                    dirtyAt = System.currentTimeMillis()
                )
            )
            DeltaSyncScheduler.enqueueImmediateDeltaSync(context)
        }
    }

    suspend fun isSongAvailableOffline(song: Song): Boolean = withContext(Dispatchers.IO) {
        MediaCacheManager.isSongPlayableOffline(context, song)
    }


    suspend fun downloadSong(song: Song): Boolean = withContext(Dispatchers.IO) {
        val filePath = MediaCacheManager.downloadSongDirectly(context, song)
        if (filePath != null) {
            val existing = songDao.getSongById(song.id)
            if (existing != null) {
                songDao.updateDownloadStatus(song.id, true, filePath)
            } else {
                songDao.upsertSong(
                    SavedSongEntity.fromSong(
                        song,
                        isDownloaded = true,
                        localFilePath = filePath
                    )
                )
            }
            true
        } else {
            false
        }
    }

    suspend fun importLocalAudioFiles(uris: List<Uri>): List<Song> = withContext(Dispatchers.IO) {
        if (uris.isEmpty()) return@withContext emptyList()
        val downloadsDir = java.io.File(context.filesDir, "downloads").apply {
            if (!exists()) mkdirs()
        }
        val coversDir = java.io.File(context.filesDir, "imported_covers").apply {
            if (!exists()) mkdirs()
        }
        val importedSongs = mutableListOf<Song>()

        for (uri in uris) {
            try {
                var displayName = "Imported Song"
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            displayName = cursor.getString(idx) ?: displayName
                        }
                    }
                }
                val ext = displayName.substringAfterLast('.', "").lowercase().takeIf {
                    it in setOf("mp3", "flac", "wav", "m4a", "aac", "ogg", "opus", "alac")
                } ?: "mp3"
                val baseTitle = displayName.substringBeforeLast('.').ifBlank { "Imported Song" }
                val uniqueId = "local_${System.currentTimeMillis()}_${uri.toString().hashCode().toUInt()}"
                val safeFile = java.io.File(downloadsDir, "${uniqueId}.$ext")

                context.contentResolver.openInputStream(uri)?.use { input ->
                    java.io.FileOutputStream(safeFile).use { output ->
                        input.copyTo(output)
                    }
                }
                if (!safeFile.exists() || safeFile.length() == 0L) continue

                var title = baseTitle
                var artist = "Local Audio"
                var album = "Imported Music"
                var durationMs = 0L
                var coverUriString = ""

                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(safeFile.absolutePath)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                        ?.trim()?.takeIf { it.isNotBlank() }?.let { title = it }
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                        ?.trim()?.takeIf { it.isNotBlank() }?.let { artist = it }
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                        ?.trim()?.takeIf { it.isNotBlank() }?.let { album = it }
                    durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L

                    val embeddedArt = retriever.embeddedPicture
                    if (embeddedArt != null && embeddedArt.isNotEmpty()) {
                        val coverFile = java.io.File(coversDir, "${uniqueId}.jpg")
                        java.io.FileOutputStream(coverFile).use { it.write(embeddedArt) }
                        coverUriString = Uri.fromFile(coverFile).toString()
                    }
                } catch (_: Exception) {
                } finally {
                    runCatching { retriever.release() }
                }

                val song = Song(
                    id = uniqueId,
                    title = title,
                    artist = artist,
                    album = album,
                    coverUrl = coverUriString,
                    audioUrl = Uri.fromFile(safeFile).toString(),
                    durationMs = durationMs,
                    mood = "Local",
                    sourceEngine = "local",
                    isDownloaded = true,
                    localFilePath = safeFile.absolutePath
                )
                songDao.upsertSong(
                    SavedSongEntity.fromSong(
                        song,
                        isDownloaded = true,
                        localFilePath = safeFile.absolutePath
                    )
                )
                importedSongs.add(song)
            } catch (e: Exception) {
                android.util.Log.w("MusicRepository", "Failed to import local audio $uri: ${e.message}")
            }
        }
        importedSongs
    }

    suspend fun deleteDownload(song: Song): Boolean = withContext(Dispatchers.IO) {
        val existing = songDao.getSongById(song.id)
        if (existing?.localFilePath != null) {
            MediaCacheManager.deleteDownloadedSong(existing.localFilePath)
            songDao.updateDownloadStatus(song.id, false, null)
            true
        } else {
            false
        }
    }

    suspend fun recordPlayed(
        song: Song,
        playDurationMs: Long = 0L,
        isCompleted: Boolean = false,
        isSkipped: Boolean = false
    ) = withContext(Dispatchers.IO) {
        val existing = songDao.getSongById(song.id)
        val now = System.currentTimeMillis()
        if (existing != null) {
            songDao.updateLastPlayed(song.id, now)
        } else {
            songDao.upsertSong(
                SavedSongEntity.fromSong(song, lastPlayedTimestamp = now)
            )
        }
        try {
            recommendationEngine.recordSongPlayEvent(song, playDurationMs, isCompleted, isSkipped)
        } catch (e: Exception) {
            android.util.Log.w("MusicRepository", "Failed to update recommendation play event: ${e.message}")
        }
    }

    fun refreshRecommendations(force: Boolean = true) {
        repositoryScope.launch {
            recommendationEngine.refreshAllRecommendations(force = force)
        }
    }

    fun recordSongFeedback(song: Song, feedbackType: FeedbackType) {
        repositoryScope.launch {
            recommendationEngine.recordFeedback(song, feedbackType)
        }
    }

    suspend fun getSimilarSongs(song: Song): List<Song> {
        return recommendationEngine.fetchSimilarSongs(song)
    }

    suspend fun buildTrackRadio(seedSong: Song): List<Song> {
        return recommendationEngine.buildTrackRadio(seedSong)
    }

    suspend fun getAutoplayTracks(seedSong: Song, excludeIds: Set<String>): List<Song> {
        return recommendationEngine.getAutoplayContinuation(seedSong, excludeIds)
    }

    fun setPersonalizationEnabled(enabled: Boolean) {
        recommendationEngine.setPersonalizationEnabled(enabled)
    }

    fun clearRecommendationHistory() {
        repositoryScope.launch {
            recommendationEngine.clearHistory()
        }
    }

    fun resetRecommendationPreferences() {
        repositoryScope.launch {
            recommendationEngine.resetPreferences()
        }
    }

    fun removeFeedback(id: String) {
        repositoryScope.launch {
            recommendationEngine.recommendationDao.removeFeedback(id)
            recommendationEngine.refreshAllRecommendations(force = true)
        }
    }

    private fun fallbackSearch(query: String): List<Song> {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return emptyList()
        val streamUrl = JukeboxClient.buildStreamUrl(cleanQuery, "Spring Fallback", context = context)
        return listOf(
            Song(
                id = "jb_${System.currentTimeMillis()}",
                title = cleanQuery.replaceFirstChar { it.uppercase() },
                artist = "Spring Fallback",
                album = "Direct Stream",
                coverUrl = "https://images.unsplash.com/photo-1511671782779-c97d3d27a1d4?w=500&q=80",
                audioUrl = streamUrl,
                durationMs = 210000L,
                mood = "Spring",
                sourceEngine = "jukebox"
            )
        )
    }

    private fun enrichSongsWithLocalState(
        songs: List<Song>,
        downloadsById: Map<String, SavedSongEntity>,
        favoriteIds: Set<String>
    ): List<Song> {
        if (songs.isEmpty()) return songs
        return songs.map { s ->
            val dl = downloadsById[s.id]
            val isFav = s.isFavorite || favoriteIds.contains(s.id)
            if (dl != null && dl.isDownloaded && !dl.localFilePath.isNullOrBlank()) {
                s.copy(isFavorite = isFav, isDownloaded = true, localFilePath = dl.localFilePath)
            } else if (isFav != s.isFavorite) {
                s.copy(isFavorite = isFav)
            } else {
                s
            }
        }
    }

    private fun serializeSongsJson(songs: List<Song>): String {
        val array = JSONArray()
        for (s in songs) {
            val obj = JSONObject().apply {
                put("id", s.id)
                put("title", s.title)
                put("artist", s.artist)
                put("album", s.album)
                put("coverUrl", s.coverUrl)
                put("audioUrl", s.audioUrl)
                put("durationMs", s.durationMs)
                put("mood", s.mood)
                if (s.language.isNotBlank()) put("language", s.language)
                put("sourceEngine", s.sourceEngine)
                if (!s.spotifyId.isNullOrBlank()) put("spotifyId", s.spotifyId)
                if (s.isDownloaded) put("isDownloaded", true)
                if (!s.localFilePath.isNullOrBlank()) put("localFilePath", s.localFilePath)
            }
            array.put(obj)
        }
        return array.toString()
    }

    private fun parseSongsJson(jsonStr: String): List<Song> {
        if (jsonStr.isBlank()) return emptyList()
        val list = mutableListOf<Song>()
        try {
            val array = JSONArray(jsonStr)
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                list.add(
                    Song(
                        id = obj.optString("id"),
                        title = obj.optString("title"),
                        artist = obj.optString("artist"),
                        album = obj.optString("album", "Spring"),
                        coverUrl = obj.optString("coverUrl"),
                        audioUrl = obj.optString("audioUrl"),
                        durationMs = obj.optLong("durationMs", 180000L),
                        mood = obj.optString("mood", "Spring"),
                        language = obj.optString("language", ""),
                        sourceEngine = obj.optString("sourceEngine", "spring_import"),
                        spotifyId = obj.optString("spotifyId", "").takeIf { it.isNotBlank() },
                        isDownloaded = obj.optBoolean("isDownloaded", false),
                        localFilePath = obj.optString("localFilePath", "").takeIf { it.isNotBlank() }
                    )
                )
            }
        } catch (_: Exception) {}
        return list
    }
}
