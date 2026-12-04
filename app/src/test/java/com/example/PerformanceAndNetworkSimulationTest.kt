package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.example.core.network.AdaptiveNetworkManager
import com.example.core.network.NetworkStatus
import com.example.core.network.NetworkTier
import com.example.core.network.OptimizedNetworkStack
import com.example.core.perf.ArtworkQualityMode
import com.example.core.perf.ArtworkUrlOptimizer
import com.example.core.perf.DataSaverPreferences
import com.example.core.perf.PerformanceMonitor
import com.example.data.local.CachedFeedEntity
import com.example.data.local.MediaCacheManager
import com.example.data.local.PendingSyncMutationEntity
import com.example.data.local.SpringDatabase
import com.example.data.model.Song
import com.example.data.network.JioSaavnDirectEngine
import com.example.data.repository.MusicRepository
import com.example.data.sync.DeltaSyncWorker
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PerformanceAndNetworkSimulationTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        OptimizedNetworkStack.init(context)
        OptimizedNetworkStack.clearHttpCache()
        DataSaverPreferences.init(context)
        DataSaverPreferences.setDataSaverEnabled(false)
        DataSaverPreferences.setArtworkQuality(ArtworkQualityMode.AUTO)
        DataSaverPreferences.setDisableAutoPreload(false)
        DataSaverPreferences.setReduceBackgroundSync(false)
        DataSaverPreferences.setRestrictMobileDataUsage(false)
        DataSaverPreferences.setMobileDataStreamingCap("Auto")
        AdaptiveNetworkManager.setTestOverride(
            NetworkStatus(
                tier = NetworkTier.FAST,
                isConnected = true,
                isMetered = false,
                downstreamKbps = 10_000,
                upstreamKbps = 3_000,
                label = "Fast Wi-Fi"
            )
        )
        PerformanceMonitor.resetSessionStats()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        AdaptiveNetworkManager.setTestOverride(null)
        DataSaverPreferences.setDataSaverEnabled(false)
        server.shutdown()
    }

    private fun mockApiUrl(): String = server.url("/api.php").toString()

    private fun sampleJioSaavnJson(songId: String, title: String): String {
        return """
            {
              "results": [
                {
                  "id": "$songId",
                  "title": "$title",
                  "subtitle": "Arijit Singh",
                  "image": "https://c.saavncdn.com/123/test_150x150.jpg",
                  "more_info": {
                    "album": "Midnight Echoes",
                    "duration": "210",
                    "vlink": "https://aac.saavncdn.com/test_160.mp4"
                  }
                }
              ]
            }
        """.trimIndent()
    }

    @Test
    fun simulation2G_slowBandwidthAndThrottledBodyAdaptsQualityAndCompletes(): Unit = runBlocking {
        val status2G = AdaptiveNetworkManager.classifyBandwidth(
            isConnected = true,
            isWifiOrEthernet = false,
            isMetered = true,
            downstreamKbps = 50,
            upstreamKbps = 16
        )
        assertEquals(NetworkTier.SLOW, status2G.tier)
        assertEquals("2G / Edge", status2G.label)
        assertEquals(24_000, status2G.connectTimeoutMs)
        assertEquals(35_000, status2G.readTimeoutMs)

        AdaptiveNetworkManager.setTestOverride(status2G)

        // Bitrate & preload adaptation under 2G
        val ds = DataSaverPreferences.current
        assertEquals("96kbps", ds.effectiveStreamingBitrate("320kbps", status2G.tier, isMetered = true))
        assertFalse(ds.shouldPreloadAudio(status2G.tier, isMetered = true))

        // Thumbnail & WebP adaptation under 2G
        val optimizedSaavn = ArtworkUrlOptimizer.optimizeUrl(
            "https://c.saavncdn.com/999/cover_500x500.jpg",
            targetSizeDp = 58
        )
        assertTrue(optimizedSaavn.contains("50x50"))

        val optimizedUnsplash = ArtworkUrlOptimizer.optimizeUrl(
            "https://images.unsplash.com/photo-1511671782779-c97d3d27a1d4?w=1080&auto=format&q=90",
            targetSizeDp = 70
        )
        assertTrue(optimizedUnsplash.contains("w=140"))
        assertTrue(optimizedUnsplash.contains("fm=webp"))
        assertFalse(optimizedUnsplash.contains("auto=format"))

        // Simulated 2G throttled API stream (bytes per period + delay)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .throttleBody(64, 15, TimeUnit.MILLISECONDS)
                .setBody(sampleJioSaavnJson("2g_song_1", "Slow Stream Track"))
        )

        val songs = JioSaavnDirectEngine.searchSongs(
            query = "slow test",
            page = 1,
            limit = 10,
            baseUrlOverride = mockApiUrl()
        )
        assertEquals(1, songs.size)
        assertEquals("Slow Stream Track", songs.first().title)
    }

    @Test
    fun simulation3G_etagAndHttpCacheAvoidsRedundantPayloadDownload() {
        val status3G = AdaptiveNetworkManager.classifyBandwidth(
            isConnected = true,
            isWifiOrEthernet = false,
            isMetered = true,
            downstreamKbps = 350,
            upstreamKbps = 120
        )
        assertEquals(NetworkTier.SLOW, status3G.tier)
        AdaptiveNetworkManager.setTestOverride(status3G)

        val body = sampleJioSaavnJson("3g_cached", "Cached Track")
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", "\"etag-3g-v1\"")
                .setHeader("Cache-Control", "public, max-age=60")
                .setBodyDelay(80, TimeUnit.MILLISECONDS)
                .setBody(body)
        )

        val req = Request.Builder().url(server.url("/etag-feed")).build()
        OptimizedNetworkStack.apiClient.newCall(req).execute().use { first ->
            assertEquals(200, first.code)
            assertEquals(body, first.body?.string())
        }

        // Second request should be served straight from OkHttp disk cache without hitting MockWebServer
        OptimizedNetworkStack.apiClient.newCall(req).execute().use { second ->
            assertEquals(200, second.code)
            assertEquals(body, second.body?.string())
        }

        assertEquals(1, server.requestCount)
        assertTrue(PerformanceMonitor.snapshot.value.apiCacheHitCount >= 1)
    }

    @Test
    fun simulationSlow4G_meteredNetworkHonorsDataSaverAndMobileStreamingCaps() {
        val slow4G = AdaptiveNetworkManager.classifyBandwidth(
            isConnected = true,
            isWifiOrEthernet = false,
            isMetered = true,
            downstreamKbps = 1_200,
            upstreamKbps = 400
        )
        assertEquals(NetworkTier.NORMAL, slow4G.tier)
        assertTrue(slow4G.isMetered)

        DataSaverPreferences.setMobileDataStreamingCap("128kbps")
        assertEquals(
            "128kbps",
            DataSaverPreferences.current.effectiveStreamingBitrate("320kbps", slow4G.tier, isMetered = true)
        )

        DataSaverPreferences.setDataSaverEnabled(true)
        assertEquals(
            "96kbps",
            DataSaverPreferences.current.effectiveStreamingBitrate("320kbps", NetworkTier.FAST, isMetered = false)
        )
        assertFalse(DataSaverPreferences.current.shouldPreloadAudio(NetworkTier.FAST, isMetered = false))
    }

    @Test
    fun simulationHighLatencyAndPacketLoss_recoversViaExponentialBackoff(): Unit = runBlocking {
        // Two simulated packet-loss / transient 503 drops followed by delayed 200 OK
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(300, TimeUnit.MILLISECONDS)
                .setBody(sampleJioSaavnJson("retry_ok", "Recovered After Packet Loss"))
        )

        val songs = JioSaavnDirectEngine.searchSongs(
            query = "packet loss recovery",
            page = 1,
            limit = 10,
            baseUrlOverride = mockApiUrl()
        )
        assertEquals(1, songs.size)
        assertEquals("Recovered After Packet Loss", songs.first().title)
        assertEquals(3, server.requestCount)
        assertTrue(PerformanceMonitor.snapshot.value.apiRetryCount >= 2)
    }

    @Test
    fun concurrentDeduplicationAndPagination_coalescesInFlightCallsAndRequestsSeparatePages(): Unit = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(120, TimeUnit.MILLISECONDS)
                .setBody(sampleJioSaavnJson("dedup_1", "Dedup Song Page 1"))
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(sampleJioSaavnJson("dedup_2", "Dedup Song Page 2"))
        )

        val endpoint = mockApiUrl()
        val concurrentPage1 = (1..5).map {
            async {
                JioSaavnDirectEngine.searchSongs(
                    query = "lofi chill",
                    page = 1,
                    limit = 10,
                    baseUrlOverride = endpoint
                )
            }
        }.awaitAll()

        assertTrue(concurrentPage1.all { it.size == 1 && it.first().id == "dedup_1" })
        assertEquals(1, server.requestCount)
        assertTrue(PerformanceMonitor.snapshot.value.apiDeduplicatedCount >= 4)

        val page2 = JioSaavnDirectEngine.searchSongs(
            query = "lofi chill",
            page = 2,
            limit = 10,
            baseUrlOverride = endpoint
        )
        assertEquals(1, page2.size)
        assertEquals("dedup_2", page2.first().id)

        val req1 = server.takeRequest()
        val req2 = server.takeRequest()
        assertTrue(req1.path.orEmpty().contains("p=1&n=10") || req1.path.orEmpty().contains("n=10&p=1"))
        assertTrue(req2.path.orEmpty().contains("p=2&n=10") || req2.path.orEmpty().contains("n=10&p=2"))
    }

    @Test
    fun completelyOffline_preservesCachedFeedsAndReportsHonestPlayability(): Unit = runBlocking {
        val feedUrl = server.url("/offline-chart").toString()
        val jsonBody = sampleJioSaavnJson("offline_track", "Offline Chart Hit")
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Cache-Control", "public, max-age=120")
                .setBody(jsonBody)
        )

        val req = Request.Builder().url(feedUrl).build()
        OptimizedNetworkStack.apiClient.newCall(req).execute().use {
            assertEquals(200, it.code)
        }

        // Go completely offline
        AdaptiveNetworkManager.setTestOverride(
            NetworkStatus(
                tier = NetworkTier.OFFLINE,
                isConnected = false,
                isMetered = false,
                downstreamKbps = 0,
                upstreamKbps = 0,
                label = "Offline"
            )
        )

        // Cached HTTP response still loads instantly with 0 server hits
        OptimizedNetworkStack.apiClient.newCall(req).execute().use { offlineResp ->
            assertEquals(200, offlineResp.code)
            assertEquals(jsonBody, offlineResp.body?.string())
        }
        assertEquals(1, server.requestCount)

        // Verify Room search cache works completely offline without hitting remote server
        val db = SpringDatabase.getInstance(context)
        val repo = MusicRepository(db.songDao(), db.playlistDao(), context, null)
        db.cachedFeedDao().upsertFeed(
            CachedFeedEntity(
                feedKey = "search:offline_mix:p1",
                category = "search",
                songsJson = """[{"id":"cached_1","title":"Offline Mix","artist":"Artist","album":"Album","coverUrl":"","audioUrl":"https://cdn.example.com/a.mp3","durationMs":180000,"mood":"Chill","sourceEngine":"jiosaavn"}]""",
                page = 1,
                hasMore = false,
                updatedAt = System.currentTimeMillis()
            )
        )
        val offlinePaged = repo.searchSongsPaged("offline_mix", page = 1, limit = 20)
        assertTrue(offlinePaged.fromCache)
        assertEquals("Offline Mix", offlinePaged.songs.first().title)

        // Honest offline audio playback verification
        val remoteUncachedSong = Song(
            id = "uncached_remote",
            title = "Remote Track",
            artist = "Artist",
            album = "Album",
            coverUrl = "",
            audioUrl = "https://cdn.example.com/uncached_song_999.mp3",
            durationMs = 180_000L,
            mood = "Pop",
            isDownloaded = false,
            localFilePath = null
        )
        assertFalse(MediaCacheManager.isSongPlayableOffline(context, remoteUncachedSong))

        val localTemp = File(context.cacheDir, "honest_offline_song.mp3").apply {
            writeBytes(ByteArray(4096) { 1 })
        }
        val localPlayableSong = remoteUncachedSong.copy(
            id = "local_verified",
            isDownloaded = true,
            localFilePath = localTemp.absolutePath
        )
        assertTrue(localPlayableSong.hasLocalPlayableFile)
        assertTrue(MediaCacheManager.isSongPlayableOffline(context, localPlayableSong))
        localTemp.delete()
    }

    @Test
    fun intermittentConnectivity_deltaSyncWorkerDefersOfflineThenDrainsOnline(): Unit = runBlocking {
        val db = SpringDatabase.getInstance(context)
        val feedDao = db.cachedFeedDao()

        feedDao.enqueueMutation(
            PendingSyncMutationEntity(
                entityKey = "playlist:delta_test_1",
                entityType = "playlist_upsert",
                payloadJson = """{"id":"delta_test_1"}""",
                dirtyAt = System.currentTimeMillis()
            )
        )
        assertEquals(1, feedDao.getPendingMutations().size)

        // Offline: worker returns retry() and preserves dirty mutation
        AdaptiveNetworkManager.setTestOverride(
            NetworkStatus(tier = NetworkTier.OFFLINE, isConnected = false, label = "Offline")
        )
        val offlineWorker = TestListenableWorkerBuilder<DeltaSyncWorker>(context).build()
        val offlineResult = offlineWorker.doWork()
        assertEquals(ListenableWorker.Result.retry(), offlineResult)
        assertEquals(1, feedDao.getPendingMutations().size)

        // Connectivity restored: worker drains mutation and returns success()
        AdaptiveNetworkManager.setTestOverride(
            NetworkStatus(tier = NetworkTier.FAST, isConnected = true, isMetered = false, downstreamKbps = 8000, label = "Fast Wi-Fi")
        )
        val onlineWorker = TestListenableWorkerBuilder<DeltaSyncWorker>(context).build()
        val onlineResult = onlineWorker.doWork()
        assertEquals(ListenableWorker.Result.success(), onlineResult)
        assertTrue(feedDao.getPendingMutations().isEmpty())
    }

    @Test
    fun roomMigration2To3_preservesExistingUserSongsAndPlaylistsNonDestructively(): Unit = runBlocking {
        val dbName = "migration_v2_to_v3_test.db"
        context.deleteDatabase(dbName)

        // Create authentic Version 2 SQLite database with legacy tables & user rows
        val v2Helper = object : SQLiteOpenHelper(context, dbName, null, 2) {
            override fun onCreate(db: SQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `saved_songs` (
                        `id` TEXT NOT NULL PRIMARY KEY,
                        `title` TEXT NOT NULL,
                        `artist` TEXT NOT NULL,
                        `album` TEXT NOT NULL,
                        `coverUrl` TEXT NOT NULL,
                        `audioUrl` TEXT NOT NULL,
                        `durationMs` INTEGER NOT NULL,
                        `mood` TEXT NOT NULL,
                        `isFavorite` INTEGER NOT NULL,
                        `isDownloaded` INTEGER NOT NULL,
                        `localFilePath` TEXT,
                        `lastPlayedTimestamp` INTEGER
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `user_playlists` (
                        `id` TEXT NOT NULL PRIMARY KEY,
                        `title` TEXT NOT NULL,
                        `description` TEXT NOT NULL,
                        `coverUrl` TEXT NOT NULL,
                        `songCount` INTEGER NOT NULL,
                        `songsJson` TEXT NOT NULL,
                        `isSpotifyImport` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `song_play_history` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `songId` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `artist` TEXT NOT NULL,
                        `album` TEXT NOT NULL,
                        `coverUrl` TEXT NOT NULL,
                        `audioUrl` TEXT NOT NULL,
                        `durationMs` INTEGER NOT NULL,
                        `mood` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `playDurationMs` INTEGER NOT NULL,
                        `isCompleted` INTEGER NOT NULL,
                        `isSkipped` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `user_taste_profile` (
                        `key` TEXT NOT NULL PRIMARY KEY,
                        `type` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `affinityScore` REAL NOT NULL,
                        `playCount` INTEGER NOT NULL,
                        `skipCount` INTEGER NOT NULL,
                        `lastInteractedAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `recommendation_feedback` (
                        `id` TEXT NOT NULL PRIMARY KEY,
                        `targetId` TEXT NOT NULL,
                        `targetType` TEXT NOT NULL,
                        `feedbackType` TEXT NOT NULL,
                        `targetName` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `cached_recommendations` (
                        `categoryKey` TEXT NOT NULL PRIMARY KEY,
                        `songsJson` TEXT NOT NULL,
                        `updatedAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    INSERT INTO saved_songs (id, title, artist, album, coverUrl, audioUrl, durationMs, mood, isFavorite, isDownloaded, localFilePath, lastPlayedTimestamp)
                    VALUES ('legacy_s1', 'Preserved Song', 'Legacy Artist', 'Old Album', '', 'https://example.com/1.mp3', 200000, 'Chill', 1, 0, NULL, 1700000000000)
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO user_playlists (id, title, description, coverUrl, songCount, songsJson, isSpotifyImport, createdAt)
                    VALUES ('legacy_pl1', 'Preserved Playlist', 'Do Not Lose', '', 1, '[]', 0, 1700000000000)
                    """.trimIndent()
                )
            }

            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        v2Helper.writableDatabase.close()
        v2Helper.close()

        val migratedDb = Room.databaseBuilder(context, SpringDatabase::class.java, dbName)
            .addMigrations(SpringDatabase.MIGRATION_2_3, SpringDatabase.MIGRATION_3_4)
            .allowMainThreadQueries()
            .build()

        val preservedSong = migratedDb.songDao().getSongById("legacy_s1")
        val preservedPlaylist = migratedDb.playlistDao().getPlaylistById("legacy_pl1")
        assertNotNull(preservedSong)
        assertEquals("Preserved Song", preservedSong?.title)
        assertTrue(preservedSong?.isFavorite == true)
        assertNotNull(preservedPlaylist)
        assertEquals("Preserved Playlist", preservedPlaylist?.title)

        // Verify newly added v3 tables work post-migration
        migratedDb.cachedFeedDao().upsertFeed(
            CachedFeedEntity(
                feedKey = "top_charts",
                category = "charts",
                songsJson = "[]",
                page = 1,
                hasMore = false
            )
        )
        assertNotNull(migratedDb.cachedFeedDao().getFeed("top_charts"))

        migratedDb.close()
        context.deleteDatabase(dbName)
    }
}
