package com.example

import android.content.Context
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.test.core.app.ApplicationProvider
import com.example.core.network.AdaptiveNetworkManager
import com.example.core.network.NetworkStatus
import com.example.core.network.NetworkTier
import com.example.core.network.OptimizedNetworkStack
import com.example.data.local.SavedSongEntity
import com.example.data.local.UserPlaylistEntity
import com.example.data.model.Song
import com.example.service.SpringMediaLibraryService
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidAutoServiceTest {

    private lateinit var app: SpringApplication
    private lateinit var context: Context
    private lateinit var serviceController: ServiceController<SpringMediaLibraryService>
    private lateinit var service: SpringMediaLibraryService

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext()
        context = app
        // Drain any initial bindService callback queued by SpringApplication.onCreate() before test service starts
        runCatching { shadowOf(Looper.getMainLooper()).idle() }

        OptimizedNetworkStack.init(context)
        AdaptiveNetworkManager.setTestOverride(
            NetworkStatus(
                tier = NetworkTier.FAST,
                isConnected = true,
                isMetered = false,
                downstreamKbps = 20_000,
                upstreamKbps = 5_000,
                label = "Fast Wi-Fi"
            )
        )
        serviceController = Robolectric.buildService(SpringMediaLibraryService::class.java).create()
        service = serviceController.get()
        shadowOf(Looper.getMainLooper()).idle()

        val binder = service.onBind(android.content.Intent(androidx.media3.session.MediaLibraryService.SERVICE_INTERFACE))
        shadowOf(app).setComponentNameAndServiceForBindService(
            android.content.ComponentName(context, SpringMediaLibraryService::class.java),
            binder
        )
    }

    @After
    fun teardown() {
        AdaptiveNetworkManager.setTestOverride(null)
        runCatching { serviceController.destroy() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun <T> awaitFuture(future: ListenableFuture<T>): T {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!future.isDone && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return future.get(2, TimeUnit.SECONDS)
    }

    private fun buildConnectedBrowser(): MediaBrowser {
        val token = androidx.media3.session.SessionToken(
            context,
            android.content.ComponentName(context, SpringMediaLibraryService::class.java)
        )
        val future = MediaBrowser.Builder(context, token).buildAsync()
        return awaitFuture(future)
    }

    @Test
    fun libraryRootAndRootTabsHonorCarHints() {
        val browser = buildConnectedBrowser()
        try {
            val rootResult = awaitFuture(browser.getLibraryRoot(null))
            assertEquals(LibraryResult.RESULT_SUCCESS, rootResult.resultCode)
            val rootItem = rootResult.value!!
            assertEquals(SpringMediaLibraryService.ROOT_ID, rootItem.mediaId)
            assertEquals("Spring Music", rootItem.mediaMetadata.title.toString())
            assertTrue(rootResult.params!!.extras.getBoolean("android.media.browse.CONTENT_STYLE_SUPPORTED"))
            assertTrue(rootResult.params!!.extras.getBoolean("android.media.browse.SEARCH_SUPPORTED"))

            val recentResult = awaitFuture(
                browser.getLibraryRoot(LibraryParams.Builder().setRecent(true).build())
            )
            assertEquals(SpringMediaLibraryService.RECENT_ROOT_ID, recentResult.value!!.mediaId)

            val rootChildren = awaitFuture(
                browser.getChildren(SpringMediaLibraryService.ROOT_ID, 0, Int.MAX_VALUE, null)
            )
            val tabs = rootChildren.value!!
            assertEquals(4, tabs.size)
            assertEquals(
                listOf("Home", "Library", "Playlists", "Explore"),
                tabs.map { it.mediaMetadata.title.toString() }
            )
            assertTrue(tabs.all { it.mediaMetadata.isBrowsable == true && it.mediaMetadata.isPlayable == false })

            // Verify root child limit hint is respected
            val limitedParams = LibraryParams.Builder()
                .setExtras(Bundle().apply { putInt("android.media.browse.ROOT_HINTS_KEY_ROOT_CHILDREN_LIMIT", 2) })
                .build()
            val limitedTabs = awaitFuture(
                browser.getChildren(SpringMediaLibraryService.ROOT_ID, 0, Int.MAX_VALUE, limitedParams)
            ).value!!
            assertEquals(2, limitedTabs.size)
        } finally {
            browser.release()
        }
    }

    @Test
    fun playlistsPreserveOrderAndOfflineModeFiltersToDownloadedTracks() = runBlocking {
        val localAudioFile = File(context.cacheDir, "auto_offline_track.mp3").apply {
            writeBytes(ByteArray(128) { 1 })
        }
        val offlineSong = Song(
            id = "auto_song_offline_1",
            title = "Highway Nocturne",
            artist = "Midnight Drive",
            album = "Car Vibes",
            audioUrl = "https://example.com/offline.mp3",
            durationMs = 190_000L,
            isDownloaded = true,
            localFilePath = localAudioFile.absolutePath
        )
        val onlineOnlySong = Song(
            id = "auto_song_online_2",
            title = "Cloud Horizon",
            artist = "Skyline",
            album = "Car Vibes",
            audioUrl = "https://example.com/online.mp3",
            durationMs = 205_000L,
            isDownloaded = false
        )

        app.database.songDao().upsertSong(
            SavedSongEntity.fromSong(offlineSong, isFavorite = true, isDownloaded = true, localFilePath = localAudioFile.absolutePath)
        )
        app.database.songDao().upsertSong(
            SavedSongEntity.fromSong(onlineOnlySong, isFavorite = true, isDownloaded = false)
        )

        val playlistSongsJson = """
            [
              {"id":"${offlineSong.id}","title":"${offlineSong.title}","artist":"${offlineSong.artist}","album":"${offlineSong.album}","audioUrl":"${offlineSong.audioUrl}","durationMs":190000,"isDownloaded":true,"localFilePath":"${localAudioFile.absolutePath.replace("\\", "\\\\")}"},
              {"id":"${onlineOnlySong.id}","title":"${onlineOnlySong.title}","artist":"${onlineOnlySong.artist}","album":"${onlineOnlySong.album}","audioUrl":"${onlineOnlySong.audioUrl}","durationMs":205000,"isDownloaded":false}
            ]
        """.trimIndent()

        app.database.playlistDao().insertPlaylist(
            UserPlaylistEntity(
                id = "amz_auto_test_pl",
                title = "Amazon Road Trip",
                coverUrl = "",
                songCount = 2,
                songsJson = playlistSongsJson,
                isSpotifyImport = true
            )
        )

        val browser = buildConnectedBrowser()
        try {
            // Online: both tracks in exact playlist order
            val onlineChildren = awaitFuture(
                browser.getChildren("playlist_amz_auto_test_pl", 0, Int.MAX_VALUE, null)
            ).value!!
            assertEquals(2, onlineChildren.size)
            assertEquals(offlineSong.id, onlineChildren[0].mediaId)
            assertEquals(onlineOnlySong.id, onlineChildren[1].mediaId)
            assertEquals(
                2L,
                onlineChildren[0].mediaMetadata.extras?.getLong("android.media.extra.DOWNLOAD_STATUS")
            )

            // Pagination check
            val page0 = awaitFuture(
                browser.getChildren("playlist_amz_auto_test_pl", 0, 1, null)
            ).value!!
            val page1 = awaitFuture(
                browser.getChildren("playlist_amz_auto_test_pl", 1, 1, null)
            ).value!!
            assertEquals(listOf(offlineSong.id), page0.map { it.mediaId })
            assertEquals(listOf(onlineOnlySong.id), page1.map { it.mediaId })

            // Offline mode: only downloaded/cached playable track remains
            val offlineParams = LibraryParams.Builder().setOffline(true).build()
            val offlineChildren = awaitFuture(
                browser.getChildren("playlist_amz_auto_test_pl", 0, Int.MAX_VALUE, offlineParams)
            ).value!!
            assertEquals(listOf(offlineSong.id), offlineChildren.map { it.mediaId })

            // Search finds matching Amazon playlist + songs
            val searchCount = awaitFuture(browser.search("Road Trip", null))
            assertEquals(LibraryResult.RESULT_SUCCESS, searchCount.resultCode)
            val searchResults = awaitFuture(browser.getSearchResult("Road Trip", 0, 20, null)).value!!
            assertTrue(searchResults.any { it.mediaId == "playlist_amz_auto_test_pl" && it.mediaMetadata.isBrowsable == true })
        } finally {
            browser.release()
            localAudioFile.delete()
        }
    }

    @Test
    fun customLayoutAndCommandsReflectFavoriteShuffleAndRepeatState() {
        val layoutLikedRepeatOne = service.buildCustomLayout(
            isFavorite = true,
            shuffleEnabled = true,
            repeatMode = Player.REPEAT_MODE_ONE
        )
        assertEquals(4, layoutLikedRepeatOne.size)
        assertEquals(SpringMediaLibraryService.CMD_TOGGLE_FAVORITE, layoutLikedRepeatOne[0].sessionCommand?.customAction)
        assertEquals(
            CommandButton.ICON_HEART_FILLED,
            layoutLikedRepeatOne[0].extras.getInt(MediaConstants.EXTRAS_KEY_COMMAND_BUTTON_ICON_COMPAT)
        )
        assertEquals(
            CommandButton.ICON_SHUFFLE_ON,
            layoutLikedRepeatOne[2].extras.getInt(MediaConstants.EXTRAS_KEY_COMMAND_BUTTON_ICON_COMPAT)
        )
        assertEquals(
            CommandButton.ICON_REPEAT_ONE,
            layoutLikedRepeatOne[3].extras.getInt(MediaConstants.EXTRAS_KEY_COMMAND_BUTTON_ICON_COMPAT)
        )

        val browser = buildConnectedBrowser()
        try {
            assertFalse(service.player.shuffleModeEnabled)
            val shuffleResult = awaitFuture(
                browser.sendCustomCommand(
                    SessionCommand(SpringMediaLibraryService.CMD_TOGGLE_SHUFFLE, Bundle.EMPTY),
                    Bundle.EMPTY
                )
            )
            assertEquals(SessionResult.RESULT_SUCCESS, shuffleResult.resultCode)
            assertTrue(service.player.shuffleModeEnabled)

            val repeatResult = awaitFuture(
                browser.sendCustomCommand(
                    SessionCommand(SpringMediaLibraryService.CMD_TOGGLE_REPEAT, Bundle.EMPTY),
                    Bundle.EMPTY
                )
            )
            assertEquals(SessionResult.RESULT_SUCCESS, repeatResult.resultCode)
            assertEquals(Player.REPEAT_MODE_ALL, service.player.repeatMode)
        } finally {
            browser.release()
        }
    }

    @Test
    fun playbackResumptionRestoresSavedQueueAndModes() {
        val song = Song(
            id = "resume_track_1",
            title = "Midnight Cruise",
            artist = "Spring Synth",
            audioUrl = "https://example.com/cruise.mp3",
            durationMs = 210_000L
        )
        service.player.setMediaItems(listOf(song.toMediaItem()), 0, 0L)
        service.player.shuffleModeEnabled = true
        service.player.repeatMode = Player.REPEAT_MODE_ALL
        service.persistPlaybackResumptionSnapshot()
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(150)

        val callback = service.SpringLibrarySessionCallback()
        val browser = buildConnectedBrowser()
        try {
            val session = service.getMediaLibrarySessionForTest()
            assertNotNull(session)
            val controllerInfo = session!!.connectedControllers.first()
            val resumed = awaitFuture(callback.onPlaybackResumption(session, controllerInfo))
            assertEquals(1, resumed.mediaItems.size)
            assertEquals("resume_track_1", resumed.mediaItems.first().mediaId)
            assertTrue(service.player.shuffleModeEnabled)
            assertEquals(Player.REPEAT_MODE_ALL, service.player.repeatMode)
        } finally {
            browser.release()
        }
    }
}
