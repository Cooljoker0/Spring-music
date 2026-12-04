package com.example.service

import android.app.PendingIntent
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.example.MainActivity
import com.example.R
import com.example.SpringApplication
import com.example.core.network.AdaptiveNetworkManager
import com.example.core.network.OptimizedNetworkStack
import com.example.core.perf.ArtworkUrlOptimizer
import com.example.core.perf.DataSaverPreferences
import com.example.core.perf.PerformanceMonitor
import com.example.data.local.MediaCacheManager
import com.example.data.model.Playlist
import com.example.data.model.Song
import com.example.data.network.JukeboxClient
import com.example.data.network.PresetCatalog
import com.example.data.repository.MusicRepository
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

@OptIn(UnstableApi::class)
class SpringMediaLibraryService : MediaLibraryService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    lateinit var player: ExoPlayer
    private var mediaLibrarySession: MediaLibrarySession? = null
    private var customLayoutJob: Job? = null

    // Thread-safe caches for resolving MediaItems across Android Auto / MediaBrowser IPC
    private val songCache = ConcurrentHashMap<String, Song>()
    private val songParentCache = ConcurrentHashMap<String, String>()
    private val containerSongsCache = ConcurrentHashMap<String, List<Song>>()
    private val searchResultsCache = ConcurrentHashMap<String, List<MediaItem>>()

    companion object {
        const val ROOT_ID = "spring_root"
        const val RECENT_ROOT_ID = "spring_recent_root"

        // Top-level 4 Android Auto tabs
        const val CATEGORY_HOME = "cat_home"
        const val CATEGORY_LIBRARY = "cat_library"
        const val CATEGORY_PLAYLISTS = "cat_playlists"
        const val CATEGORY_EXPLORE = "cat_explore"

        // Sub-categories inside Library & Explore
        const val CATEGORY_FAVORITES = "cat_favorites"
        const val CATEGORY_DOWNLOADS = "cat_downloads"
        const val CATEGORY_RECENT = "cat_recent"
        const val CATEGORY_ARTISTS = "cat_artists"
        const val CATEGORY_ALBUMS = "cat_albums"
        const val CATEGORY_TOP_CHARTS = "cat_top_charts"

        // Prefixes for dynamic folders
        private const val PREFIX_PLAYLIST = "playlist_"
        private const val PREFIX_MOOD = "mood_"
        private const val PREFIX_ARTIST = "artist_"
        private const val PREFIX_ALBUM = "album_"
        private const val PREFIX_REC_SECTION = "rec_sec_"

        // Custom Android Auto / MediaSession commands
        const val CMD_TOGGLE_FAVORITE = "com.example.spring.ACTION_TOGGLE_FAVORITE"
        const val CMD_START_RADIO = "com.example.spring.ACTION_START_RADIO"
        const val CMD_TOGGLE_SHUFFLE = "com.example.spring.ACTION_TOGGLE_SHUFFLE"
        const val CMD_TOGGLE_REPEAT = "com.example.spring.ACTION_TOGGLE_REPEAT"

        private const val KEY_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        private const val KEY_CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        private const val KEY_ROOT_CHILDREN_LIMIT = "androidx.media.MediaBrowserServiceCompat.BROWSABLE_ROOT_HINTS_KEY_ROOT_CHILDREN_LIMIT"
        private const val KEY_AUTO_ROOT_CHILDREN_LIMIT = "android.media.browse.ROOT_HINTS_KEY_ROOT_CHILDREN_LIMIT"
        private const val RESUME_PREFS = "spring_auto_resume"
        private const val KEY_RESUME_SNAPSHOT = "resume_snapshot_json"
        private const val MAX_CAR_ITEMS_PER_CONTAINER = 50

        var instance: SpringMediaLibraryService? = null
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        OptimizedNetworkStack.init(this)

        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()

        val cacheDataSourceFactory = MediaCacheManager.getCacheDataSourceFactory(this)
        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)

        val mediaSourceFactory = DefaultMediaSourceFactory(this, extractorsFactory)
            .setDataSourceFactory(cacheDataSourceFactory)

        // Use deterministic standard synchronous decoding and 16-bit PCM AudioTrack without offload/playbackParams drift
        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableAudioFloatOutput(false)
            .setEnableAudioTrackPlaybackParams(false)

        val trackSelector = DefaultTrackSelector(this).apply {
            parameters = buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                .setAudioOffloadPreferences(
                    TrackSelectionParameters.AudioOffloadPreferences.Builder()
                        .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED)
                        .build()
                )
                .build()
        }

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 30_000,
                /* maxBufferMs = */ 75_000,
                /* bufferForPlaybackMs = */ 1_500,
                /* bufferForPlaybackAfterRebufferMs = */ 3_500
            )
            .setBackBuffer(15_000, true)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        player.playbackParameters = PlaybackParameters(1.0f, 1.0f)

        player.addListener(object : Player.Listener {
            private var activeTrackReady = false

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                activeTrackReady = false
                refreshCustomLayout()
                persistPlaybackResumptionSnapshot()
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                refreshCustomLayout()
                persistPlaybackResumptionSnapshot()
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                refreshCustomLayout()
                persistPlaybackResumptionSnapshot()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        if (activeTrackReady && player.playWhenReady) {
                            PerformanceMonitor.recordRebuffer()
                        }
                    }
                    Player.STATE_READY -> {
                        if (player.playWhenReady) {
                            activeTrackReady = true
                            PerformanceMonitor.markAudioFirstFrameReady(player.currentMediaItem?.mediaId)
                        }
                        persistPlaybackResumptionSnapshot()
                    }
                    Player.STATE_ENDED, Player.STATE_IDLE -> {
                        activeTrackReady = false
                        persistPlaybackResumptionSnapshot()
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                android.util.Log.e("SpringMediaService", "Player error encountered: ${error.errorCodeName} - ${error.message}", error)
                if (!AdaptiveNetworkManager.currentStatus.isConnected) {
                    mediaLibrarySession?.sendError(
                        SessionError(
                            SessionError.ERROR_IO,
                            getString(R.string.auto_error_offline_unplayable)
                        )
                    )
                }
                val app = applicationContext as? SpringApplication
                app?.playerManager?.onServicePlayerError(player, error)
            }
        })

        val sessionActivityIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            sessionActivityIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        mediaLibrarySession = MediaLibrarySession.Builder(this, player, SpringLibrarySessionCallback())
            .setSessionActivity(pendingIntent)
            .setBitmapLoader(CacheBitmapLoader(VectorAwareBitmapLoader(this, serviceScope)))
            .setCustomLayout(buildCustomLayout(isFavorite = false, shuffleEnabled = false, repeatMode = Player.REPEAT_MODE_OFF))
            .setId("SpringMediaSession")
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaLibrarySession
    }

    internal fun getMediaLibrarySessionForTest(): MediaLibrarySession? = mediaLibrarySession

    override fun onTaskRemoved(rootIntent: Intent?) {
        persistPlaybackResumptionSnapshot()
        val prefs = getSharedPreferences("spring_prefs", MODE_PRIVATE)
        val stopOnTaskRemoved = prefs.getBoolean("stop_on_task_removed", false)
        if (stopOnTaskRemoved || !player.playWhenReady || player.mediaItemCount == 0) {
            player.pause()
            player.stop()
            stopSelf()
        }
    }

    override fun onDestroy() {
        persistPlaybackResumptionSnapshot()
        instance = null
        serviceScope.cancel()
        mediaLibrarySession?.run {
            player.release()
            release()
            mediaLibrarySession = null
        }
        super.onDestroy()
    }

    /**
     * Rebuilds the Android Auto / notification custom action layout dynamically to match the active
     * track's Liked state, Shuffle toggle, and Repeat mode.
     */
    fun refreshCustomLayout() {
        val session = mediaLibrarySession ?: return
        customLayoutJob?.cancel()
        customLayoutJob = serviceScope.launch {
            val currentId = withContext(Dispatchers.Main) {
                player.currentMediaItem?.mediaId.orEmpty()
            }
            val isFav = if (currentId.isNotBlank()) {
                getRepository()?.isFavorite(currentId) ?: false
            } else {
                false
            }
            withContext(Dispatchers.Main) {
                val buttons = buildCustomLayout(
                    isFavorite = isFav,
                    shuffleEnabled = player.shuffleModeEnabled,
                    repeatMode = player.repeatMode
                )
                session.setCustomLayout(buttons)
            }
        }
    }

    /**
     * Notifies connected Android Auto / MediaBrowser clients that browse folders updated (e.g.
     * newly imported Amazon/Spotify playlist, liked song toggle, or finished download).
     */
    fun notifyLibraryChanged() {
        val session = mediaLibrarySession ?: return
        ContextCompat.getMainExecutor(this).execute {
            val nullParams: LibraryParams? = null
            session.notifyChildrenChanged(ROOT_ID, 4, nullParams)
            session.notifyChildrenChanged(CATEGORY_HOME, Int.MAX_VALUE, nullParams)
            session.notifyChildrenChanged(CATEGORY_LIBRARY, Int.MAX_VALUE, nullParams)
            session.notifyChildrenChanged(CATEGORY_PLAYLISTS, Int.MAX_VALUE, nullParams)
            session.notifyChildrenChanged(CATEGORY_FAVORITES, Int.MAX_VALUE, nullParams)
            session.notifyChildrenChanged(CATEGORY_DOWNLOADS, Int.MAX_VALUE, nullParams)
            session.notifyChildrenChanged(CATEGORY_RECENT, Int.MAX_VALUE, nullParams)
        }
    }

    /**
     * Persists the active playback queue, track index, position, and playback modes so Android Auto
     * and Bluetooth/system resumption can restore the exact car session seamlessly across drives.
     */
    fun persistPlaybackResumptionSnapshot() {
        if (!::player.isInitialized) return
        val app = applicationContext as? SpringApplication
        val runCapture = {
            val count = player.mediaItemCount
            if (count > 0) {
                val safeIndex = player.currentMediaItemIndex.coerceIn(0, count - 1)
                val posMs = player.currentPosition.coerceAtLeast(0L)
                val shuffle = player.shuffleModeEnabled
                val repeat = player.repeatMode
                val capturedSongs = (0 until minOf(count, 20)).mapNotNull { idx ->
                    val item = player.getMediaItemAt(idx)
                    songCache[item.mediaId]
                        ?: app?.playerManager?.queue?.value?.find { it.id == item.mediaId }
                        ?: Song.fromMediaItem(item)
                }
                if (capturedSongs.isNotEmpty()) {
                    serviceScope.launch {
                        saveResumptionJson(
                            songs = capturedSongs,
                            currentIndex = safeIndex.coerceIn(0, capturedSongs.lastIndex),
                            positionMs = posMs,
                            shuffleEnabled = shuffle,
                            repeatMode = repeat
                        )
                    }
                }
            }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            runCapture()
        } else {
            ContextCompat.getMainExecutor(this).execute(runCapture)
        }
    }

    private fun saveResumptionJson(
        songs: List<Song>,
        currentIndex: Int,
        positionMs: Long,
        shuffleEnabled: Boolean,
        repeatMode: Int
    ) {
        runCatching {
            val arr = JSONArray()
            for (s in songs) {
                arr.put(JSONObject().apply {
                    put("id", s.id)
                    put("title", s.title)
                    put("artist", s.artist)
                    put("album", s.album)
                    put("coverUrl", s.coverUrl)
                    put("audioUrl", s.audioUrl)
                    put("durationMs", s.durationMs)
                    put("mood", s.mood)
                    put("sourceEngine", s.sourceEngine)
                    put("spotifyId", s.spotifyId ?: "")
                    put("isDownloaded", s.isDownloaded)
                    put("localFilePath", s.localFilePath ?: "")
                })
            }
            val root = JSONObject().apply {
                put("index", currentIndex)
                put("positionMs", positionMs)
                put("shuffle", shuffleEnabled)
                put("repeat", repeatMode)
                put("savedAt", System.currentTimeMillis())
                put("songs", arr)
            }
            getSharedPreferences(RESUME_PREFS, MODE_PRIVATE).edit {
                putString(KEY_RESUME_SNAPSHOT, root.toString())
            }
        }
    }

    private data class ResumptionSnapshot(
        val songs: List<Song>,
        val index: Int,
        val positionMs: Long,
        val shuffleEnabled: Boolean,
        val repeatMode: Int
    )

    private fun loadResumptionSnapshot(): ResumptionSnapshot? {
        val raw = getSharedPreferences(RESUME_PREFS, MODE_PRIVATE)
            .getString(KEY_RESUME_SNAPSHOT, null) ?: return null
        return runCatching {
            val root = JSONObject(raw)
            val arr = root.optJSONArray("songs") ?: return@runCatching null
            val list = mutableListOf<Song>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                val title = obj.optString("title")
                if (id.isBlank() || title.isBlank()) continue
                list.add(
                    Song(
                        id = id,
                        title = title,
                        artist = obj.optString("artist", "Spring Music"),
                        album = obj.optString("album", "Spring Music"),
                        coverUrl = obj.optString("coverUrl", ""),
                        audioUrl = obj.optString("audioUrl", ""),
                        durationMs = obj.optLong("durationMs", 0L),
                        mood = obj.optString("mood", "Spring"),
                        sourceEngine = obj.optString("sourceEngine", "jiosaavn"),
                        spotifyId = obj.optString("spotifyId", "").takeIf { it.isNotBlank() },
                        isDownloaded = obj.optBoolean("isDownloaded", false),
                        localFilePath = obj.optString("localFilePath", "").takeIf { it.isNotBlank() }
                    )
                )
            }
            if (list.isEmpty()) return@runCatching null
            ResumptionSnapshot(
                songs = list,
                index = root.optInt("index", 0).coerceIn(0, list.lastIndex),
                positionMs = root.optLong("positionMs", 0L).coerceAtLeast(0L),
                shuffleEnabled = root.optBoolean("shuffle", false),
                repeatMode = root.optInt("repeat", Player.REPEAT_MODE_OFF)
            )
        }.getOrNull()
    }

    internal fun buildCustomLayout(
        isFavorite: Boolean,
        shuffleEnabled: Boolean,
        repeatMode: Int
    ): List<CommandButton> {
        val favButton = CommandButton.Builder()
            .setDisplayName(getString(if (isFavorite) R.string.auto_action_unlike else R.string.auto_action_like))
            .setIconResId(if (isFavorite) R.drawable.ic_auto_favorite else R.drawable.ic_auto_favorite_border)
            .setSessionCommand(SessionCommand(CMD_TOGGLE_FAVORITE, Bundle.EMPTY))
            .setExtras(Bundle().apply {
                putInt(
                    MediaConstants.EXTRAS_KEY_COMMAND_BUTTON_ICON_COMPAT,
                    if (isFavorite) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED
                )
            })
            .build()

        val radioButton = CommandButton.Builder()
            .setDisplayName(getString(R.string.auto_action_radio))
            .setIconResId(R.drawable.ic_auto_radio)
            .setSessionCommand(SessionCommand(CMD_START_RADIO, Bundle.EMPTY))
            .setExtras(Bundle().apply {
                putInt(
                    MediaConstants.EXTRAS_KEY_COMMAND_BUTTON_ICON_COMPAT,
                    CommandButton.ICON_RADIO
                )
            })
            .build()

        val shuffleButton = CommandButton.Builder()
            .setDisplayName(getString(if (shuffleEnabled) R.string.auto_action_shuffle_on else R.string.auto_action_shuffle_off))
            .setIconResId(if (shuffleEnabled) R.drawable.ic_auto_shuffle_on else R.drawable.ic_auto_shuffle_off)
            .setSessionCommand(SessionCommand(CMD_TOGGLE_SHUFFLE, Bundle.EMPTY))
            .setExtras(Bundle().apply {
                putInt(
                    MediaConstants.EXTRAS_KEY_COMMAND_BUTTON_ICON_COMPAT,
                    if (shuffleEnabled) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF
                )
            })
            .build()

        val (repeatLabel, repeatDrawable, repeatCompat) = when (repeatMode) {
            Player.REPEAT_MODE_ALL -> Triple(
                getString(R.string.auto_action_repeat_all),
                R.drawable.ic_auto_repeat_all,
                CommandButton.ICON_REPEAT_ALL
            )
            Player.REPEAT_MODE_ONE -> Triple(
                getString(R.string.auto_action_repeat_one),
                R.drawable.ic_auto_repeat_one,
                CommandButton.ICON_REPEAT_ONE
            )
            else -> Triple(
                getString(R.string.auto_action_repeat_off),
                R.drawable.ic_auto_repeat_off,
                CommandButton.ICON_REPEAT_OFF
            )
        }
        val repeatButton = CommandButton.Builder()
            .setDisplayName(repeatLabel)
            .setIconResId(repeatDrawable)
            .setSessionCommand(SessionCommand(CMD_TOGGLE_REPEAT, Bundle.EMPTY))
            .setExtras(Bundle().apply {
                putInt(MediaConstants.EXTRAS_KEY_COMMAND_BUTTON_ICON_COMPAT, repeatCompat)
            })
            .build()

        return listOf(favButton, radioButton, shuffleButton, repeatButton)
    }

    internal fun drawableUri(resId: Int): Uri {
        return "${ContentResolver.SCHEME_ANDROID_RESOURCE}://$packageName/$resId".toUri()
    }

    internal fun getRepository(): MusicRepository? {
        return (applicationContext as? SpringApplication)?.repository
    }

    private fun applyPreferredQuality(song: Song): Song {
        if (!song.localFilePath.isNullOrBlank() || song.qualityList.isEmpty()) return song
        val prefs = getSharedPreferences("spring_prefs", MODE_PRIVATE)
        val userPref = prefs.getString("streaming_quality", "320kbps") ?: "320kbps"
        val net = AdaptiveNetworkManager.currentStatus
        val targetQuality = DataSaverPreferences.current.effectiveStreamingBitrate(
            userPreference = userPref,
            networkTier = net.tier,
            isMetered = net.isMetered
        )
        val targetBitrate = targetQuality.replace("kbps", "", ignoreCase = true).trim()
        val matched = song.qualityList.find {
            it.label.contains(targetBitrate, ignoreCase = true) && it.url.isNotBlank()
        }
        return if (matched != null && matched.url != song.audioUrl) {
            song.copy(audioUrl = matched.url)
        } else {
            song
        }
    }

    internal fun cacheSongsForParent(parentId: String, songs: List<Song>) {
        if (songs.isEmpty()) return
        containerSongsCache[parentId] = songs
        for (s in songs) {
            songCache[s.id] = s
            songParentCache[s.id] = parentId
        }
    }

    internal suspend fun collectAllLibrarySongs(repo: MusicRepository): List<Song> {
        val favs = runCatching { repo.getFavorites().first() }.getOrDefault(emptyList())
        val dls = runCatching { repo.getDownloads().first() }.getOrDefault(emptyList())
        val recents = runCatching { repo.getRecentlyPlayed().first() }.getOrDefault(emptyList())
        val playlists = runCatching { repo.getUserPlaylistsSync() }.getOrDefault(emptyList())
        val combined = (favs + dls + recents + playlists.flatMap { it.songs }).distinctBy { it.id }
        combined.forEach { songCache[it.id] = it }
        return combined
    }

    internal suspend fun resolveSongById(mediaId: String): Song? {
        if (mediaId.isBlank()) return null

        songCache[mediaId]?.let { return it }

        val app = applicationContext as? SpringApplication
        app?.playerManager?.queue?.value?.find { it.id == mediaId }?.let {
            songCache[mediaId] = it
            return it
        }
        app?.playerManager?.currentSong?.value?.takeIf { it.id == mediaId }?.let {
            songCache[mediaId] = it
            return it
        }

        val repo = app?.repository
        repo?.findSongById(mediaId)?.let {
            songCache[mediaId] = it
            return it
        }

        PresetCatalog.PRESET_SONGS.find { it.id == mediaId }?.let {
            songCache[mediaId] = it
            return it
        }

        return null
    }

    internal suspend fun resolvePlayableSong(item: MediaItem): Song? {
        val searchQuery = item.requestMetadata.searchQuery?.trim()
        if (!searchQuery.isNullOrBlank() && item.mediaId.isBlank()) {
            val repo = getRepository()
            val found = repo?.searchSongs(searchQuery, "Voice Search").orEmpty()
            if (found.isNotEmpty()) {
                cacheSongsForParent("search:$searchQuery", found)
                return preparePlayableSong(found.first())
            }
        }

        val resolved = resolveSongById(item.mediaId) ?: Song.fromMediaItem(item) ?: return null
        return preparePlayableSong(resolved)
    }

    internal fun preparePlayableSong(song: Song): Song {
        val withQuality = applyPreferredQuality(song)
        return if (withQuality.effectivePlayableUri.isNotBlank()) {
            withQuality
        } else {
            JukeboxClient.createJukeboxFallbackSong(withQuality, context = applicationContext)
        }
    }

    private fun isOfflinePlayable(song: Song): Boolean {
        return MediaCacheManager.isSongPlayableOffline(applicationContext, song)
    }

    private fun applyCarPagination(items: List<MediaItem>, page: Int, pageSize: Int): List<MediaItem> {
        if (items.isEmpty()) return emptyList()
        // Android Auto & AAOS often omit pagination (pageSize == Int.MAX_VALUE or <= 0).
        // Enforce a safe per-screen distraction & Binder IPC cap while honoring explicit paging.
        return if (page >= 0 && pageSize in 1..200 && items.size > pageSize) {
            val fromIndex = (page * pageSize).coerceAtMost(items.size)
            val toIndex = (fromIndex + pageSize).coerceAtMost(items.size)
            items.subList(fromIndex, toIndex)
        } else {
            items.take(MAX_CAR_ITEMS_PER_CONTAINER)
        }
    }

    inner class SpringLibrarySessionCallback : MediaLibrarySession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val isAutoOrSystem = session.isAutoCompanionController(controller) ||
                session.isMediaNotificationController(controller) ||
                controller.isTrusted ||
                controller.packageName == packageName

            if (!isAutoOrSystem) {
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session).build()
            }

            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                .buildUpon()
                .add(SessionCommand(CMD_TOGGLE_FAVORITE, Bundle.EMPTY))
                .add(SessionCommand(CMD_START_RADIO, Bundle.EMPTY))
                .add(SessionCommand(CMD_TOGGLE_SHUFFLE, Bundle.EMPTY))
                .add(SessionCommand(CMD_TOGGLE_REPEAT, Bundle.EMPTY))
                .build()

            val activeSongId = player.currentMediaItem?.mediaId
            val cachedFav = activeSongId?.let { songCache[it]?.isFavorite } ?: false
            val customButtons = buildCustomLayout(
                isFavorite = cachedFav,
                shuffleEnabled = player.shuffleModeEnabled,
                repeatMode = player.repeatMode
            )

            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .setCustomLayout(customButtons)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            val app = applicationContext as? SpringApplication
            when (customCommand.customAction) {
                CMD_TOGGLE_FAVORITE -> {
                    val future = SettableFuture.create<SessionResult>()
                    val mediaId = args.getString(MediaConstants.EXTRA_KEY_MEDIA_ID)
                        ?: player.currentMediaItem?.mediaId
                        ?: ""
                    serviceScope.launch {
                        try {
                            val song = if (mediaId.isNotBlank()) {
                                resolveSongById(mediaId) ?: player.currentMediaItem?.let { Song.fromMediaItem(it) }
                            } else {
                                null
                            }
                            if (song != null) {
                                val newFav = getRepository()?.toggleFavorite(song) ?: !song.isFavorite
                                songCache[song.id] = song.copy(isFavorite = newFav)
                                refreshCustomLayout()
                                notifyLibraryChanged()
                                future.set(SessionResult(SessionResult.RESULT_SUCCESS))
                            } else {
                                future.set(SessionResult(SessionError.ERROR_INVALID_STATE))
                            }
                        } catch (_: Exception) {
                            future.set(SessionResult(SessionError.ERROR_UNKNOWN))
                        }
                    }
                    return future
                }

                CMD_START_RADIO -> {
                    val mediaId = args.getString(MediaConstants.EXTRA_KEY_MEDIA_ID)
                        ?: player.currentMediaItem?.mediaId
                        ?: ""
                    val future = SettableFuture.create<SessionResult>()
                    serviceScope.launch {
                        try {
                            val seed = resolveSongById(mediaId)
                                ?: withContext(Dispatchers.Main) {
                                    player.currentMediaItem?.let { Song.fromMediaItem(it) }
                                }
                            if (seed != null && app != null) {
                                withContext(Dispatchers.Main) {
                                    app.playerManager.startSongRadio(seed)
                                }
                                future.set(SessionResult(SessionResult.RESULT_SUCCESS))
                            } else {
                                future.set(SessionResult(SessionError.ERROR_INVALID_STATE))
                            }
                        } catch (_: Exception) {
                            future.set(SessionResult(SessionError.ERROR_UNKNOWN))
                        }
                    }
                    return future
                }

                CMD_TOGGLE_SHUFFLE -> {
                    val nextShuffle = !player.shuffleModeEnabled
                    player.shuffleModeEnabled = nextShuffle
                    app?.playerManager?.syncModesFromService(nextShuffle, player.repeatMode)
                    refreshCustomLayout()
                    persistPlaybackResumptionSnapshot()
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }

                CMD_TOGGLE_REPEAT -> {
                    val nextRepeat = when (player.repeatMode) {
                        Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                        Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                        else -> Player.REPEAT_MODE_OFF
                    }
                    player.repeatMode = nextRepeat
                    app?.playerManager?.syncModesFromService(player.shuffleModeEnabled, nextRepeat)
                    refreshCustomLayout()
                    persistPlaybackResumptionSnapshot()
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val rootExtras = Bundle().apply {
                putBoolean(KEY_CONTENT_STYLE_SUPPORTED, true)
                putBoolean(KEY_SEARCH_SUPPORTED, true)
                putInt(
                    MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                    MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                )
                putInt(
                    MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                    MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                )
            }
            val libraryParams = LibraryParams.Builder()
                .setExtras(rootExtras)
                .setRecent(params?.isRecent == true)
                .setOffline(params?.isOffline == true)
                .setSuggested(params?.isSuggested == true)
                .build()

            val targetRootId = if (params?.isRecent == true) RECENT_ROOT_ID else ROOT_ID
            val rootTitle = if (params?.isRecent == true) "Recently Played" else "Spring Music"

            val rootMetadata = MediaMetadata.Builder()
                .setTitle(rootTitle)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                .build()

            val rootItem = MediaItem.Builder()
                .setMediaId(targetRootId)
                .setMediaMetadata(rootMetadata)
                .build()

            return Futures.immediateFuture(LibraryResult.ofItem(rootItem, libraryParams))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            val isOfflineMode = (params?.isOffline == true) || !AdaptiveNetworkManager.currentStatus.isConnected

            if (parentId == ROOT_ID) {
                val hintLimit = params?.extras?.let { ext ->
                    ext.getInt(KEY_AUTO_ROOT_CHILDREN_LIMIT, 0).takeIf { it > 0 }
                        ?: ext.getInt(KEY_ROOT_CHILDREN_LIMIT, 0).takeIf { it > 0 }
                } ?: 4
                val maxTabs = hintLimit.coerceIn(1, 4)

                val rootTabs = listOf(
                    createBrowsableCategory(
                        id = CATEGORY_HOME,
                        title = "Home",
                        subtitle = if (isOfflineMode) "Offline downloads & saved tracks" else "Recent tracks, mixes & charts",
                        iconRes = R.drawable.ic_auto_home,
                        mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                        browsableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
                        playableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                    ),
                    createBrowsableCategory(
                        id = CATEGORY_LIBRARY,
                        title = "Library",
                        subtitle = "Liked songs, downloads, playlists & more",
                        iconRes = R.drawable.ic_auto_library,
                        mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                        browsableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
                        playableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                    ),
                    createBrowsableCategory(
                        id = CATEGORY_PLAYLISTS,
                        title = "Playlists",
                        subtitle = "Your custom & imported playlists",
                        iconRes = R.drawable.ic_auto_playlists,
                        mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
                        browsableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
                        playableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                    ),
                    createBrowsableCategory(
                        id = CATEGORY_EXPLORE,
                        title = "Explore",
                        subtitle = if (isOfflineMode) "Offline library & cached charts" else "Moods, genres & top charts",
                        iconRes = R.drawable.ic_auto_explore,
                        mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_GENRES,
                        browsableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
                        playableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                    )
                ).take(maxTabs)
                future.set(LibraryResult.ofItemList(rootTabs, params))
                return future
            }

            serviceScope.launch {
                try {
                    val items = loadChildrenForParent(parentId, isOfflineMode)
                    val sliced = applyCarPagination(items, page, pageSize)
                    future.set(LibraryResult.ofItemList(sliced, params))
                } catch (e: Exception) {
                    android.util.Log.e("SpringMediaService", "onGetChildren($parentId) failed: ${e.message}", e)
                    future.set(LibraryResult.ofItemList(emptyList(), params))
                }
            }
            return future
        }

        private suspend fun loadChildrenForParent(parentId: String, isOfflineMode: Boolean): List<MediaItem> {
            val repo = getRepository() ?: return emptyList()

            return when {
                parentId == RECENT_ROOT_ID -> {
                    val recents = runCatching { repo.getRecentlyPlayed().first() }.getOrDefault(emptyList())
                    val dls = runCatching { repo.getDownloads().first() }.getOrDefault(emptyList())
                    val fallback = when {
                        isOfflineMode -> (dls + recents.filter { isOfflinePlayable(it) }).distinctBy { it.id }
                        recents.isNotEmpty() -> recents
                        else -> repo.getTopChartsSync()
                    }
                    val tracks = fallback.take(15)
                    cacheSongsForParent(RECENT_ROOT_ID, tracks)
                    tracks.map {
                        it.toMediaItem(groupTitle = if (isOfflineMode) "Offline Jump Back In" else "Jump Back In")
                    }
                }

                parentId == CATEGORY_HOME -> {
                    val dls = runCatching { repo.getDownloads().first() }.getOrDefault(emptyList())
                    val favs = runCatching { repo.getFavorites().first() }.getOrDefault(emptyList())
                    val recents = runCatching { repo.getRecentlyPlayed().first() }.getOrDefault(emptyList())

                    if (isOfflineMode) {
                        val offlineTracks = (dls + (favs + recents).filter { isOfflinePlayable(it) })
                            .distinctBy { it.id }
                            .take(25)
                        val homeSongs = offlineTracks.toMutableList()
                        val items = mutableListOf<MediaItem>()
                        for (song in offlineTracks) {
                            items.add(song.toMediaItem(groupTitle = "Available Offline"))
                        }
                        val playlists = runCatching { repo.getUserPlaylistsSync() }.getOrDefault(emptyList())
                        for (pl in playlists) {
                            val playableCount = pl.songs.count { isOfflinePlayable(it) }
                            if (playableCount > 0) {
                                val folderId = "$PREFIX_PLAYLIST${pl.id}"
                                val offlineSongs = pl.songs.filter { isOfflinePlayable(it) }
                                cacheSongsForParent(folderId, offlineSongs)
                                items.add(
                                    createBrowsableCategory(
                                        id = folderId,
                                        title = pl.title,
                                        subtitle = "$playableCount offline tracks",
                                        coverUrl = pl.coverUrl.takeIf { it.isNotBlank() },
                                        iconRes = R.drawable.ic_auto_playlists,
                                        mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                                        groupTitle = "Offline Playlists"
                                    )
                                )
                            }
                        }
                        cacheSongsForParent(CATEGORY_HOME, homeSongs)
                        return items
                    }

                    val recsState = repo.ensureRecommendationsLoaded()
                    val charts = repo.getTopChartsSync()

                    val homeSongs = mutableListOf<Song>()
                    val items = mutableListOf<MediaItem>()

                    val recentSlice = recents.take(6)
                    for (song in recentSlice) {
                        homeSongs.add(song)
                        items.add(song.toMediaItem(groupTitle = "Recently Played"))
                    }

                    val recSongs = (recsState.madeForYouMixes.flatMap { it.songs.take(4) } +
                        recsState.discoverWeekly +
                        recsState.sections.flatMap { it.songs })
                        .distinctBy { it.id }
                        .filter { s -> homeSongs.none { it.id == s.id } }
                        .take(12)
                    for (song in recSongs) {
                        homeSongs.add(song)
                        items.add(song.toMediaItem(groupTitle = "Made For You"))
                    }

                    val chartSlice = charts
                        .filter { s -> homeSongs.none { it.id == s.id } }
                        .take(10)
                    for (song in chartSlice) {
                        homeSongs.add(song)
                        items.add(song.toMediaItem(groupTitle = "Top Charts"))
                    }

                    for (section in recsState.sections.take(4)) {
                        if (section.songs.isNotEmpty()) {
                            val secId = "$PREFIX_REC_SECTION${encodeKey(section.categoryKey)}"
                            cacheSongsForParent(secId, section.songs)
                            items.add(
                                createBrowsableCategory(
                                    id = secId,
                                    title = section.title,
                                    subtitle = "${section.songs.size} tracks",
                                    coverUrl = section.songs.firstOrNull { it.coverUrl.isNotBlank() }?.coverUrl,
                                    iconRes = R.drawable.ic_auto_music,
                                    mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                                    groupTitle = "Curated Mixes"
                                )
                            )
                        }
                    }

                    cacheSongsForParent(CATEGORY_HOME, homeSongs)
                    items
                }

                parentId == CATEGORY_LIBRARY -> {
                    val favs = runCatching { repo.getFavorites().first() }.getOrDefault(emptyList())
                    val dls = runCatching { repo.getDownloads().first() }.getOrDefault(emptyList())
                    val recents = runCatching { repo.getRecentlyPlayed().first() }.getOrDefault(emptyList())
                    val playlists = runCatching { repo.getUserPlaylistsSync() }.getOrDefault(emptyList())
                    val allLibrary = (favs + dls + recents + playlists.flatMap { it.songs }).distinctBy { it.id }
                    val artistCount = allLibrary.map { it.artist.ifBlank { "Various Artists" } }.distinct().size
                    val albumCount = allLibrary.map { it.album.ifBlank { it.title } }.distinct().size

                    val items = mutableListOf(
                        createBrowsableCategory(
                            id = CATEGORY_FAVORITES,
                            title = "Liked Songs",
                            subtitle = "${favs.size} favorite tracks",
                            iconRes = R.drawable.ic_auto_favorite,
                            mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST
                        ),
                        createBrowsableCategory(
                            id = CATEGORY_DOWNLOADS,
                            title = "Downloaded",
                            subtitle = "${dls.size} offline songs",
                            iconRes = R.drawable.ic_auto_download,
                            mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST
                        ),
                        createBrowsableCategory(
                            id = CATEGORY_PLAYLISTS,
                            title = "Playlists",
                            subtitle = "${playlists.size} playlists",
                            iconRes = R.drawable.ic_auto_playlists,
                            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS
                        ),
                        createBrowsableCategory(
                            id = CATEGORY_RECENT,
                            title = "Recently Played",
                            subtitle = "${recents.size} recent tracks",
                            iconRes = R.drawable.ic_auto_recent,
                            mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST
                        ),
                        createBrowsableCategory(
                            id = CATEGORY_ARTISTS,
                            title = "Artists",
                            subtitle = "$artistCount artists",
                            iconRes = R.drawable.ic_auto_artist,
                            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS
                        ),
                        createBrowsableCategory(
                            id = CATEGORY_ALBUMS,
                            title = "Albums",
                            subtitle = "$albumCount albums",
                            iconRes = R.drawable.ic_auto_album,
                            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS
                        )
                    )

                    val quickLibraryTracks = if (isOfflineMode) {
                        (dls + (favs + recents).filter { isOfflinePlayable(it) }).distinctBy { it.id }.take(10)
                    } else {
                        (favs + dls + recents).distinctBy { it.id }.take(10)
                    }
                    if (quickLibraryTracks.isNotEmpty()) {
                        cacheSongsForParent(CATEGORY_LIBRARY, quickLibraryTracks)
                        val groupLabel = if (isOfflineMode) "Quick Play Offline" else "Quick Play from Library"
                        quickLibraryTracks.forEach { song ->
                            items.add(song.toMediaItem(groupTitle = groupLabel))
                        }
                    }

                    items
                }

                parentId == CATEGORY_PLAYLISTS -> {
                    val favs = runCatching { repo.getFavorites().first() }.getOrDefault(emptyList())
                    val dls = runCatching { repo.getDownloads().first() }.getOrDefault(emptyList())
                    val playlists = runCatching { repo.getUserPlaylistsSync() }.getOrDefault(emptyList())
                    val items = mutableListOf<MediaItem>()

                    items.add(
                        createBrowsableCategory(
                            id = CATEGORY_FAVORITES,
                            title = "Liked Songs",
                            subtitle = "${favs.size} favorite tracks",
                            coverUrl = favs.firstOrNull { it.coverUrl.isNotBlank() }?.coverUrl,
                            iconRes = R.drawable.ic_auto_favorite,
                            mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST
                        )
                    )

                    if (dls.isNotEmpty()) {
                        items.add(
                            createBrowsableCategory(
                                id = CATEGORY_DOWNLOADS,
                                title = "Downloaded",
                                subtitle = "${dls.size} offline tracks",
                                coverUrl = dls.firstOrNull { it.coverUrl.isNotBlank() }?.coverUrl,
                                iconRes = R.drawable.ic_auto_download,
                                mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST
                            )
                        )
                    }

                    for (playlist in playlists) {
                        val songs = if (isOfflineMode) {
                            playlist.songs.filter { isOfflinePlayable(it) }
                        } else {
                            playlist.songs
                        }
                        if (isOfflineMode && songs.isEmpty()) continue
                        val folderId = "$PREFIX_PLAYLIST${playlist.id}"
                        cacheSongsForParent(folderId, songs)
                        items.add(
                            createBrowsableCategory(
                                id = folderId,
                                title = playlist.title,
                                subtitle = if (isOfflineMode) {
                                    "${songs.size} offline songs"
                                } else {
                                    playlist.subtitle.ifBlank { "${playlist.songs.size} songs" }
                                },
                                coverUrl = playlist.coverUrl.takeIf { it.isNotBlank() },
                                iconRes = R.drawable.ic_auto_playlists,
                                mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST
                            )
                        )
                    }
                    items
                }

                parentId == CATEGORY_FAVORITES -> {
                    val favs = runCatching { repo.getFavorites().first() }.getOrDefault(emptyList())
                    val filtered = if (isOfflineMode) favs.filter { isOfflinePlayable(it) } else favs
                    cacheSongsForParent(CATEGORY_FAVORITES, filtered)
                    filtered.map { it.toMediaItem() }
                }

                parentId == CATEGORY_DOWNLOADS -> {
                    val dls = runCatching { repo.getDownloads().first() }.getOrDefault(emptyList())
                    cacheSongsForParent(CATEGORY_DOWNLOADS, dls)
                    dls.map { it.toMediaItem() }
                }

                parentId == CATEGORY_RECENT -> {
                    val recents = runCatching { repo.getRecentlyPlayed().first() }.getOrDefault(emptyList())
                    val filtered = if (isOfflineMode) recents.filter { isOfflinePlayable(it) } else recents
                    cacheSongsForParent(CATEGORY_RECENT, filtered)
                    filtered.map { it.toMediaItem() }
                }

                parentId == CATEGORY_ARTISTS -> {
                    val allSongs = collectAllLibrarySongs(repo)
                        .let { list -> if (isOfflineMode) list.filter { isOfflinePlayable(it) } else list }
                    allSongs.groupBy { it.artist.ifBlank { "Various Artists" } }
                        .entries
                        .sortedByDescending { it.value.size }
                        .map { (artist, songs) ->
                            val artistId = "$PREFIX_ARTIST${encodeKey(artist)}"
                            cacheSongsForParent(artistId, songs)
                            createBrowsableCategory(
                                id = artistId,
                                title = artist,
                                subtitle = "${songs.size} songs",
                                coverUrl = songs.firstOrNull { it.coverUrl.isNotBlank() }?.coverUrl,
                                iconRes = R.drawable.ic_auto_artist,
                                mediaType = MediaMetadata.MEDIA_TYPE_ARTIST
                            )
                        }
                }

                parentId == CATEGORY_ALBUMS -> {
                    val allSongs = collectAllLibrarySongs(repo)
                        .let { list -> if (isOfflineMode) list.filter { isOfflinePlayable(it) } else list }
                    allSongs.groupBy { it.album.ifBlank { it.title } }
                        .entries
                        .sortedByDescending { it.value.size }
                        .map { (album, songs) ->
                            val albumId = "$PREFIX_ALBUM${encodeKey(album)}"
                            cacheSongsForParent(albumId, songs)
                            createBrowsableCategory(
                                id = albumId,
                                title = album,
                                subtitle = "${songs.firstOrNull()?.artist ?: "Spring Music"} • ${songs.size} songs",
                                coverUrl = songs.firstOrNull { it.coverUrl.isNotBlank() }?.coverUrl,
                                iconRes = R.drawable.ic_auto_album,
                                mediaType = MediaMetadata.MEDIA_TYPE_ALBUM
                            )
                        }
                }

                parentId == CATEGORY_EXPLORE -> {
                    val items = mutableListOf<MediaItem>()
                    if (isOfflineMode) {
                        val dls = runCatching { repo.getDownloads().first() }.getOrDefault(emptyList())
                        items.add(
                            createBrowsableCategory(
                                id = CATEGORY_DOWNLOADS,
                                title = "Downloaded Music",
                                subtitle = "${dls.size} songs ready offline",
                                iconRes = R.drawable.ic_auto_download,
                                mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST
                            )
                        )
                        val cachedCharts = repo.getTopChartsSync().filter { isOfflinePlayable(it) }
                        if (cachedCharts.isNotEmpty()) {
                            cacheSongsForParent(CATEGORY_TOP_CHARTS, cachedCharts)
                            items.add(
                                createBrowsableCategory(
                                    id = CATEGORY_TOP_CHARTS,
                                    title = "Cached Top Charts",
                                    subtitle = "${cachedCharts.size} cached tracks",
                                    iconRes = R.drawable.ic_auto_explore,
                                    mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST
                                )
                            )
                        }
                        return items
                    }

                    items.add(
                        createBrowsableCategory(
                            id = CATEGORY_TOP_CHARTS,
                            title = "Top Charts",
                            subtitle = "Global Live Hits",
                            iconRes = R.drawable.ic_auto_explore,
                            mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST
                        )
                    )
                    for (mood in PresetCatalog.MOOD_CATEGORIES) {
                        items.add(
                            createBrowsableCategory(
                                id = "$PREFIX_MOOD${mood.id}",
                                title = mood.title,
                                subtitle = mood.description,
                                iconRes = R.drawable.ic_auto_music,
                                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_GENRES
                            )
                        )
                    }
                    items
                }

                parentId == CATEGORY_TOP_CHARTS -> {
                    val charts = repo.getTopChartsSync()
                        .let { list -> if (isOfflineMode) list.filter { isOfflinePlayable(it) } else list }
                    cacheSongsForParent(CATEGORY_TOP_CHARTS, charts)
                    charts.map { it.toMediaItem() }
                }

                parentId.startsWith(PREFIX_PLAYLIST) -> {
                    val playlistId = parentId.removePrefix(PREFIX_PLAYLIST)
                    val playlist: Playlist = repo.getPlaylistDetails(playlistId)
                    val songs = if (isOfflineMode) {
                        playlist.songs.filter { isOfflinePlayable(it) }
                    } else {
                        playlist.songs
                    }
                    cacheSongsForParent(parentId, songs)
                    songs.map { it.toMediaItem() }
                }

                parentId.startsWith(PREFIX_MOOD) -> {
                    val moodId = parentId.removePrefix(PREFIX_MOOD)
                    val cached = containerSongsCache[parentId]
                    val songs = if (!cached.isNullOrEmpty()) {
                        cached
                    } else if (!isOfflineMode) {
                        val mood = PresetCatalog.MOOD_CATEGORIES.find { it.id == moodId }
                        if (mood != null) {
                            repo.searchSongs(mood.searchTag, mood.title)
                        } else {
                            emptyList()
                        }
                    } else {
                        emptyList()
                    }.let { list -> if (isOfflineMode) list.filter { isOfflinePlayable(it) } else list }
                    cacheSongsForParent(parentId, songs)
                    songs.map { it.toMediaItem() }
                }

                parentId.startsWith(PREFIX_ARTIST) -> {
                    val cached = containerSongsCache[parentId]
                    val songs = if (!cached.isNullOrEmpty()) {
                        cached
                    } else {
                        val artistName = decodeKey(parentId.removePrefix(PREFIX_ARTIST))
                        collectAllLibrarySongs(repo).filter {
                            it.artist.ifBlank { "Various Artists" }.equals(artistName, ignoreCase = true)
                        }
                    }.let { list -> if (isOfflineMode) list.filter { isOfflinePlayable(it) } else list }
                    cacheSongsForParent(parentId, songs)
                    songs.map { it.toMediaItem() }
                }

                parentId.startsWith(PREFIX_ALBUM) -> {
                    val cached = containerSongsCache[parentId]
                    val songs = if (!cached.isNullOrEmpty()) {
                        cached
                    } else {
                        val albumName = decodeKey(parentId.removePrefix(PREFIX_ALBUM))
                        collectAllLibrarySongs(repo).filter {
                            it.album.ifBlank { it.title }.equals(albumName, ignoreCase = true)
                        }
                    }.let { list -> if (isOfflineMode) list.filter { isOfflinePlayable(it) } else list }
                    cacheSongsForParent(parentId, songs)
                    songs.map { it.toMediaItem() }
                }

                parentId.startsWith(PREFIX_REC_SECTION) -> {
                    val cached = containerSongsCache[parentId]
                    val songs = if (!cached.isNullOrEmpty()) {
                        cached
                    } else {
                        val sectionKey = decodeKey(parentId.removePrefix(PREFIX_REC_SECTION))
                        val recs = repo.ensureRecommendationsLoaded()
                        recs.sections.find { it.categoryKey == sectionKey }?.songs.orEmpty()
                    }.let { list -> if (isOfflineMode) list.filter { isOfflinePlayable(it) } else list }
                    cacheSongsForParent(parentId, songs)
                    songs.map { it.toMediaItem() }
                }

                else -> emptyList()
            }
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val future = SettableFuture.create<LibraryResult<MediaItem>>()
            serviceScope.launch {
                try {
                    val song = resolveSongById(mediaId)
                    if (song != null) {
                        future.set(LibraryResult.ofItem(preparePlayableSong(song).toMediaItem(), null))
                        return@launch
                    }
                    val folderItem = when {
                        mediaId == ROOT_ID -> createBrowsableCategory(ROOT_ID, "Spring Music", "", iconRes = R.drawable.ic_auto_music)
                        mediaId == CATEGORY_HOME -> createBrowsableCategory(CATEGORY_HOME, "Home", "Recent & recommended", iconRes = R.drawable.ic_auto_home)
                        mediaId == CATEGORY_LIBRARY -> createBrowsableCategory(CATEGORY_LIBRARY, "Library", "Saved music", iconRes = R.drawable.ic_auto_library)
                        mediaId == CATEGORY_PLAYLISTS -> createBrowsableCategory(CATEGORY_PLAYLISTS, "Playlists", "Your playlists", iconRes = R.drawable.ic_auto_playlists)
                        mediaId == CATEGORY_EXPLORE -> createBrowsableCategory(CATEGORY_EXPLORE, "Explore", "Moods & charts", iconRes = R.drawable.ic_auto_explore)
                        mediaId == CATEGORY_FAVORITES -> createBrowsableCategory(CATEGORY_FAVORITES, "Liked Songs", "", iconRes = R.drawable.ic_auto_favorite)
                        mediaId == CATEGORY_DOWNLOADS -> createBrowsableCategory(CATEGORY_DOWNLOADS, "Downloaded", "", iconRes = R.drawable.ic_auto_download)
                        mediaId == CATEGORY_RECENT -> createBrowsableCategory(CATEGORY_RECENT, "Recently Played", "", iconRes = R.drawable.ic_auto_recent)
                        mediaId == CATEGORY_ARTISTS -> createBrowsableCategory(CATEGORY_ARTISTS, "Artists", "", iconRes = R.drawable.ic_auto_artist)
                        mediaId == CATEGORY_ALBUMS -> createBrowsableCategory(CATEGORY_ALBUMS, "Albums", "", iconRes = R.drawable.ic_auto_album)
                        mediaId == CATEGORY_TOP_CHARTS -> createBrowsableCategory(CATEGORY_TOP_CHARTS, "Top Charts", "", iconRes = R.drawable.ic_auto_explore)
                        mediaId.startsWith(PREFIX_PLAYLIST) -> {
                            val pid = mediaId.removePrefix(PREFIX_PLAYLIST)
                            val pl = getRepository()?.getUserPlaylistsSync()?.find { it.id == pid }
                            pl?.let {
                                createBrowsableCategory(
                                    id = mediaId,
                                    title = it.title,
                                    subtitle = it.subtitle.ifBlank { "${it.songs.size} songs" },
                                    coverUrl = it.coverUrl.takeIf { c -> c.isNotBlank() },
                                    iconRes = R.drawable.ic_auto_playlists,
                                    mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST
                                )
                            }
                        }
                        else -> null
                    }
                    if (folderItem != null) {
                        future.set(LibraryResult.ofItem(folderItem, null))
                    } else {
                        future.set(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
                    }
                } catch (_: Exception) {
                    future.set(LibraryResult.ofError(SessionError.ERROR_IO))
                }
            }
            return future
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> {
            val future = SettableFuture.create<LibraryResult<Void>>()
            serviceScope.launch {
                try {
                    val items = performAutoSearch(query, params)
                    withContext(Dispatchers.Main) {
                        session.notifySearchResultChanged(browser, query, items.size, params)
                    }
                    future.set(LibraryResult.ofVoid())
                } catch (e: Exception) {
                    android.util.Log.e("SpringMediaService", "onSearch($query) failed: ${e.message}", e)
                    future.set(LibraryResult.ofVoid())
                }
            }
            return future
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            serviceScope.launch {
                try {
                    val cleanQuery = query.trim()
                    val results = searchResultsCache[cleanQuery] ?: performAutoSearch(cleanQuery, params)
                    val paged = applyCarPagination(results, page, pageSize)
                    future.set(LibraryResult.ofItemList(paged, params))
                } catch (e: Exception) {
                    android.util.Log.e("SpringMediaService", "onGetSearchResult($query) failed: ${e.message}", e)
                    future.set(LibraryResult.ofItemList(emptyList(), params))
                }
            }
            return future
        }

        private suspend fun performAutoSearch(query: String, params: LibraryParams?): List<MediaItem> {
            val repo = getRepository()
            val cleanQuery = query.trim()
            if (cleanQuery.isBlank() || repo == null) return emptyList()
            val isOfflineMode = (params?.isOffline == true) || !AdaptiveNetworkManager.currentStatus.isConnected

            val matchingPlaylists = runCatching { repo.getUserPlaylistsSync() }.getOrDefault(emptyList())
                .filter { it.title.contains(cleanQuery, ignoreCase = true) && it.songs.isNotEmpty() }
                .take(4)
                .mapNotNull { pl ->
                    val songs = if (isOfflineMode) pl.songs.filter { isOfflinePlayable(it) } else pl.songs
                    if (songs.isEmpty()) return@mapNotNull null
                    val folderId = "$PREFIX_PLAYLIST${pl.id}"
                    cacheSongsForParent(folderId, songs)
                    createBrowsableCategory(
                        id = folderId,
                        title = pl.title,
                        subtitle = "${songs.size} songs",
                        coverUrl = pl.coverUrl.takeIf { it.isNotBlank() },
                        iconRes = R.drawable.ic_auto_playlists,
                        mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                        groupTitle = "Playlists"
                    )
                }

            val localMatches = collectAllLibrarySongs(repo)
                .let { list -> if (isOfflineMode) list.filter { isOfflinePlayable(it) } else list }
                .filter { s ->
                    s.title.contains(cleanQuery, ignoreCase = true) ||
                        s.artist.contains(cleanQuery, ignoreCase = true) ||
                        s.album.contains(cleanQuery, ignoreCase = true)
                }

            val remoteMatches = if (!isOfflineMode) {
                runCatching { repo.searchSongs(cleanQuery, "Auto Search") }.getOrDefault(emptyList())
            } else {
                emptyList()
            }

            val combinedSongs = (localMatches + remoteMatches).distinctBy { it.id }.take(25)
            cacheSongsForParent("search:$cleanQuery", combinedSongs)

            val songItems = combinedSongs.map { song ->
                song.toMediaItem(groupTitle = if (matchingPlaylists.isNotEmpty()) "Songs" else null)
            }
            val resultItems = matchingPlaylists + songItems
            searchResultsCache[cleanQuery] = resultItems
            return resultItems
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>
        ): ListenableFuture<List<MediaItem>> {
            if (controller.packageName == packageName &&
                mediaItems.all { it.localConfiguration?.uri != null }
            ) {
                return Futures.immediateFuture(mediaItems)
            }
            val future = SettableFuture.create<List<MediaItem>>()
            serviceScope.launch {
                try {
                    val resolved = mediaItems.map { item ->
                        if (item.localConfiguration?.uri != null && item.mediaMetadata.isPlayable == true) {
                            item
                        } else {
                            resolvePlayableSong(item)?.toMediaItem() ?: item
                        }
                    }
                    future.set(resolved)
                } catch (_: Exception) {
                    future.set(mediaItems)
                }
            }
            return future
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            // Preserve internal PlayerManager queue operations (including Jukebox startMs seeking & quality switches)
            if (controller.packageName == packageName &&
                mediaItems.all { it.localConfiguration?.uri != null }
            ) {
                return Futures.immediateFuture(
                    MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs)
                )
            }

            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            serviceScope.launch {
                try {
                    val app = applicationContext as? SpringApplication
                    val isOffline = !AdaptiveNetworkManager.currentStatus.isConnected

                    // Handle single-item Android Auto tap or Google Assistant voice search
                    if (mediaItems.size == 1) {
                        val singleItem = mediaItems.first()
                        val searchQuery = singleItem.requestMetadata.searchQuery?.trim()
                        if (!searchQuery.isNullOrBlank() && singleItem.mediaId.isBlank()) {
                            val repo = getRepository()
                            val matchingPlaylist = repo?.getUserPlaylistsSync()?.firstOrNull {
                                it.songs.isNotEmpty() && it.title.equals(searchQuery, ignoreCase = true)
                            }
                            if (matchingPlaylist != null) {
                                val playableList = matchingPlaylist.songs.map { preparePlayableSong(it) }
                                cacheSongsForParent("$PREFIX_PLAYLIST${matchingPlaylist.id}", playableList)
                                app?.playerManager?.syncExternalPlayback(playableList, playableList.first())
                                future.set(
                                    MediaSession.MediaItemsWithStartPosition(
                                        playableList.map { it.toMediaItem() },
                                        0,
                                        startPositionMs.coerceAtLeast(0L)
                                    )
                                )
                                return@launch
                            }

                            val searchSongs = if (!isOffline) {
                                repo?.searchSongs(searchQuery, "Voice Search").orEmpty()
                            } else {
                                repo?.let { r ->
                                    collectAllLibrarySongs(r).filter { s ->
                                        isOfflinePlayable(s) && (
                                            s.title.contains(searchQuery, true) ||
                                                s.artist.contains(searchQuery, true)
                                            )
                                    }
                                }.orEmpty()
                            }
                            if (searchSongs.isNotEmpty()) {
                                val playableList = searchSongs.map { preparePlayableSong(it) }
                                cacheSongsForParent("search:$searchQuery", playableList)
                                app?.playerManager?.syncExternalPlayback(playableList, playableList.first())
                                future.set(
                                    MediaSession.MediaItemsWithStartPosition(
                                        playableList.map { it.toMediaItem() },
                                        0,
                                        startPositionMs.coerceAtLeast(0L)
                                    )
                                )
                                return@launch
                            }
                        }

                        // Support tapping a browsable playlist directly if head unit requests playFromMediaId
                        if (singleItem.mediaId.startsWith(PREFIX_PLAYLIST)) {
                            val playlistId = singleItem.mediaId.removePrefix(PREFIX_PLAYLIST)
                            val playlist = getRepository()?.getPlaylistDetails(playlistId)
                            val songs = playlist?.songs.orEmpty()
                                .let { list -> if (isOffline) list.filter { isOfflinePlayable(it) } else list }
                                .map { preparePlayableSong(it) }
                            if (songs.isNotEmpty()) {
                                cacheSongsForParent(singleItem.mediaId, songs)
                                app?.playerManager?.syncExternalPlayback(songs, songs.first())
                                future.set(
                                    MediaSession.MediaItemsWithStartPosition(
                                        songs.map { it.toMediaItem() },
                                        0,
                                        startPositionMs.coerceAtLeast(0L)
                                    )
                                )
                                return@launch
                            }
                        }

                        val clickedSong = resolvePlayableSong(singleItem)
                        if (clickedSong != null) {
                            if (isOffline && !isOfflinePlayable(clickedSong)) {
                                mediaLibrarySession?.sendError(
                                    SessionError(
                                        SessionError.ERROR_IO,
                                        getString(R.string.auto_error_offline_unplayable)
                                    )
                                )
                            }
                            val parentId = songParentCache[clickedSong.id]
                            val parentSongs = if (parentId != null) containerSongsCache[parentId] else null
                            val queueSongs = if (!parentSongs.isNullOrEmpty() && parentSongs.any { it.id == clickedSong.id }) {
                                parentSongs.map { if (it.id == clickedSong.id) clickedSong else preparePlayableSong(it) }
                            } else {
                                listOf(clickedSong)
                            }
                            val targetIdx = queueSongs.indexOfFirst { it.id == clickedSong.id }.coerceAtLeast(0)
                            app?.playerManager?.syncExternalPlayback(queueSongs, clickedSong)
                            val resolvedItems = queueSongs.map { it.toMediaItem() }
                            future.set(
                                MediaSession.MediaItemsWithStartPosition(
                                    resolvedItems,
                                    targetIdx,
                                    startPositionMs.coerceAtLeast(0L)
                                )
                            )
                            return@launch
                        }
                    }

                    val resolvedSongs = mediaItems.mapNotNull { resolvePlayableSong(it) }
                    val safeIndex = startIndex.coerceIn(0, (resolvedSongs.size - 1).coerceAtLeast(0))
                    if (resolvedSongs.isNotEmpty()) {
                        app?.playerManager?.syncExternalPlayback(resolvedSongs, resolvedSongs[safeIndex])
                        future.set(
                            MediaSession.MediaItemsWithStartPosition(
                                resolvedSongs.map { it.toMediaItem() },
                                safeIndex,
                                startPositionMs.coerceAtLeast(0L)
                            )
                        )
                    } else {
                        future.set(
                            MediaSession.MediaItemsWithStartPosition(
                                mediaItems,
                                startIndex,
                                startPositionMs
                            )
                        )
                    }
                } catch (e: Exception) {
                    android.util.Log.e("SpringMediaService", "onSetMediaItems error: ${e.message}", e)
                    future.set(MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs))
                }
            }
            return future
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            serviceScope.launch {
                try {
                    val app = applicationContext as? SpringApplication
                    val snapshot = loadResumptionSnapshot()
                    if (snapshot != null && snapshot.songs.isNotEmpty()) {
                        val preparedSongs = snapshot.songs.map { preparePlayableSong(it) }
                        val idx = snapshot.index.coerceIn(0, preparedSongs.lastIndex)
                        cacheSongsForParent(CATEGORY_RECENT, preparedSongs)
                        withContext(Dispatchers.Main) {
                            player.shuffleModeEnabled = snapshot.shuffleEnabled
                            player.repeatMode = snapshot.repeatMode
                            app?.playerManager?.syncModesFromService(snapshot.shuffleEnabled, snapshot.repeatMode)
                        }
                        app?.playerManager?.syncExternalPlayback(preparedSongs, preparedSongs[idx])
                        future.set(
                            MediaSession.MediaItemsWithStartPosition(
                                preparedSongs.map { it.toMediaItem() },
                                idx,
                                snapshot.positionMs
                            )
                        )
                        return@launch
                    }

                    val repo = getRepository()
                    val isOffline = !AdaptiveNetworkManager.currentStatus.isConnected
                    val dls = repo?.getDownloads()?.first().orEmpty()
                    val recents = repo?.getRecentlyPlayed()?.first().orEmpty()
                    val favs = if (recents.isEmpty()) repo?.getFavorites()?.first().orEmpty() else emptyList()
                    val charts = if (!isOffline && recents.isEmpty() && favs.isEmpty()) {
                        repo?.getTopChartsSync().orEmpty()
                    } else {
                        emptyList()
                    }
                    val source = if (isOffline) {
                        (dls + (recents + favs).filter { isOfflinePlayable(it) }).distinctBy { it.id }
                    } else {
                        recents.ifEmpty { favs.ifEmpty { dls.ifEmpty { charts } } }
                    }
                    val songs = source.take(15).map { preparePlayableSong(it) }
                    if (songs.isNotEmpty()) {
                        cacheSongsForParent(CATEGORY_RECENT, songs)
                        app?.playerManager?.syncExternalPlayback(songs, songs.first())
                        future.set(MediaSession.MediaItemsWithStartPosition(songs.map { it.toMediaItem() }, 0, 0L))
                    } else {
                        future.setException(IllegalStateException("No songs available to resume"))
                    }
                } catch (e: Exception) {
                    future.setException(e)
                }
            }
            return future
        }

        private fun createBrowsableCategory(
            id: String,
            title: String,
            subtitle: String,
            coverUrl: String? = null,
            iconRes: Int = R.drawable.ic_auto_music,
            mediaType: Int = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
            browsableStyle: Int = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            playableStyle: Int = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            groupTitle: String? = null
        ): MediaItem {
            val extras = Bundle().apply {
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, browsableStyle)
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, playableStyle)
                if (!groupTitle.isNullOrBlank()) {
                    putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, groupTitle)
                }
            }
            val artwork = if (!coverUrl.isNullOrBlank()) coverUrl.toUri() else drawableUri(iconRes)
            val metadata = MediaMetadata.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setArtworkUri(artwork)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(mediaType)
                .setExtras(extras)
                .build()
            return MediaItem.Builder()
                .setMediaId(id)
                .setMediaMetadata(metadata)
                .build()
        }

        private fun encodeKey(raw: String): String = URLEncoder.encode(raw, "UTF-8")

        private fun decodeKey(encoded: String): String = runCatching {
            URLDecoder.decode(encoded, "UTF-8")
        }.getOrDefault(encoded)
    }

    private class VectorAwareBitmapLoader(
        private val context: Context,
        private val scope: CoroutineScope
    ) : BitmapLoader {
        private val delegate = DataSourceBitmapLoader(context)

        override fun supportsMimeType(mimeType: String): Boolean {
            return delegate.supportsMimeType(mimeType)
        }

        override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> {
            return delegate.decodeBitmap(data)
        }

        override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
            if (uri.scheme == ContentResolver.SCHEME_ANDROID_RESOURCE) {
                val resId = uri.lastPathSegment?.toIntOrNull() ?: 0
                if (resId != 0) {
                    val drawable = ContextCompat.getDrawable(context, resId)
                    if (drawable != null) {
                        val width = drawable.intrinsicWidth.takeIf { it > 0 }?.coerceAtLeast(192) ?: 192
                        val height = drawable.intrinsicHeight.takeIf { it > 0 }?.coerceAtLeast(192) ?: 192
                        val bitmap = createBitmap(width, height)
                        val canvas = Canvas(bitmap)
                        drawable.setBounds(0, 0, canvas.width, canvas.height)
                        drawable.draw(canvas)
                        return Futures.immediateFuture(bitmap)
                    }
                    val decoded = BitmapFactory.decodeResource(context.resources, resId)
                    if (decoded != null) {
                        return Futures.immediateFuture(decoded)
                    }
                }
            }

            val scheme = uri.scheme?.lowercase()
            if (scheme == "http" || scheme == "https") {
                val future = SettableFuture.create<Bitmap>()
                scope.launch {
                    try {
                        val optimized = ArtworkUrlOptimizer.optimizeUrl(uri.toString(), targetSizeDp = 160)
                        val req = Request.Builder()
                            .url(optimized)
                            .header("Accept", "image/webp,image/png,image/jpeg,*/*;q=0.8")
                            .build()
                        OptimizedNetworkStack.imageClient.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) {
                                future.setException(IllegalStateException("HTTP ${resp.code} loading car artwork"))
                                return@use
                            }
                            val bytes = resp.body?.bytes()
                            val bitmap = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                            if (bitmap != null) {
                                future.set(bitmap)
                            } else {
                                future.setException(IllegalStateException("Failed to decode car artwork bytes"))
                            }
                        }
                    } catch (e: Exception) {
                        future.setException(e)
                    }
                }
                return future
            }

            return delegate.loadBitmap(uri)
        }
    }
}
