package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.core.network.AdaptiveNetworkManager
import com.example.core.network.NetworkStatus
import com.example.core.network.NetworkTier
import com.example.core.network.OptimizedNetworkStack
import com.example.core.perf.MusicLanguagePreferences
import com.example.data.local.SavedSongEntity
import com.example.data.local.SpringDatabase
import com.example.data.model.Song
import com.example.data.repository.MusicRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MusicLanguagePreferencesTest {

    private lateinit var context: Context
    private lateinit var repository: MusicRepository

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        OptimizedNetworkStack.init(context)
        MusicLanguagePreferences.init(context)
        MusicLanguagePreferences.clearToAllLanguages()
        AdaptiveNetworkManager.setTestOverride(
            NetworkStatus(
                tier = NetworkTier.FAST,
                isConnected = true,
                isMetered = false,
                downstreamKbps = 15000,
                upstreamKbps = 5000,
                label = "Fast Wi-Fi"
            )
        )
        val db = SpringDatabase.getInstance(context)
        repository = MusicRepository(db.songDao(), db.playlistDao(), context)
    }

    @After
    fun tearDown() {
        MusicLanguagePreferences.clearToAllLanguages()
        AdaptiveNetworkManager.setTestOverride(null)
    }

    @Test
    fun testPreferencesPersistenceAndAliases() {
        assertTrue(MusicLanguagePreferences.current.isEmpty())
        assertEquals("All Languages", MusicLanguagePreferences.formatSelectionSummary())
        assertEquals("all", MusicLanguagePreferences.selectionSignature())

        MusicLanguagePreferences.setSelectedLanguages(setOf("bollywood", "English", "unknown_lang"))
        assertEquals(setOf("hindi", "english"), MusicLanguagePreferences.current)
        assertEquals("Hindi, English", MusicLanguagePreferences.formatSelectionSummary())
        assertEquals("english_hindi", MusicLanguagePreferences.selectionSignature())

        // Re-initializing from SharedPreferences restores saved languages
        MusicLanguagePreferences.init(context)
        assertEquals(setOf("hindi", "english"), MusicLanguagePreferences.current)

        MusicLanguagePreferences.setSelectedLanguages(setOf("hindi", "english", "punjabi"))
        assertEquals("Hindi, English +1 more", MusicLanguagePreferences.formatSelectionSummary())
    }

    @Test
    fun testCloudSyncUpdateReturnsChangedState() {
        assertTrue(MusicLanguagePreferences.setSelectedLanguagesFromCloud(listOf("tamil", "telugu")))
        assertEquals(setOf("tamil", "telugu"), MusicLanguagePreferences.current)

        // Applying identical normalized list returns false (no redundant refresh)
        assertFalse(MusicLanguagePreferences.setSelectedLanguagesFromCloud(listOf("Kollywood", "Tollywood")))

        // Clearing back to empty list returns true
        assertTrue(MusicLanguagePreferences.setSelectedLanguagesFromCloud(emptyList()))
        assertTrue(MusicLanguagePreferences.current.isEmpty())
    }

    @Test
    fun testSongMatchingAndFiltering() {
        val hindiSong = Song(
            id = "h1",
            title = "Kesariya",
            artist = "Arijit Singh",
            album = "Brahmastra",
            coverUrl = "",
            audioUrl = "",
            durationMs = 240000L,
            language = "hindi"
        )
        val englishSong = Song(
            id = "e1",
            title = "Blinding Lights",
            artist = "The Weeknd",
            album = "After Hours",
            coverUrl = "",
            audioUrl = "",
            durationMs = 200000L,
            language = "english"
        )
        val unknownSong = Song(
            id = "u1",
            title = "Midnight Sketch",
            artist = "Indie Band",
            album = "Late Sessions",
            coverUrl = "",
            audioUrl = "",
            durationMs = 190000L,
            language = ""
        )
        val pool = listOf(hindiSong, englishSong, unknownSong)

        // All Languages returns entire pool
        assertEquals(3, MusicLanguagePreferences.filterSongs(pool, emptySet()).size)

        // Hindi only strict excludes English and Unknown
        val strictHindi = MusicLanguagePreferences.filterSongs(
            pool,
            setOf("hindi"),
            allowUnknownFallback = false
        )
        assertEquals(listOf("h1"), strictHindi.map { it.id })

        // Unknown allowed fallback keeps Hindi when strict count < 3, or includes unknown if fallback triggered
        assertTrue(MusicLanguagePreferences.matchesSong(unknownSong, setOf("hindi"), allowUnknown = true))
        assertFalse(MusicLanguagePreferences.matchesSong(englishSong, setOf("hindi"), allowUnknown = true))
    }

    @Test
    fun testQueryMentionsLanguageDetectionAndQueryBuilders() {
        assertTrue(MusicLanguagePreferences.queryMentionsAnyLanguage("Best Punjabi workout hits"))
        assertTrue(MusicLanguagePreferences.queryMentionsAnyLanguage("Bollywood acoustic"))
        assertFalse(MusicLanguagePreferences.queryMentionsAnyLanguage("Late night chill drive"))

        val charts = MusicLanguagePreferences.buildChartQueries(setOf("tamil", "malayalam"))
        assertEquals(2, charts.size)
        assertTrue(charts.any { it.contains("Tamil", ignoreCase = true) })
        assertTrue(charts.any { it.contains("Malayalam", ignoreCase = true) })

        val releases = MusicLanguagePreferences.buildNewReleaseQueries(setOf("marathi"))
        assertTrue(releases.first().contains("Marathi", ignoreCase = true))
    }

    @Test
    fun testMediaItemAndEntityPreserveLanguage() {
        val song = Song(
            id = "lang_roundtrip_1",
            title = "Natu Natu",
            artist = "Rahul Sipligunj",
            album = "RRR",
            coverUrl = "https://example.com/c.jpg",
            audioUrl = "https://example.com/a.mp4",
            durationMs = 215000L,
            mood = "Dance",
            language = "telugu"
        )

        val mediaItem = song.toMediaItem()
        val parsed = Song.fromMediaItem(mediaItem)
        org.junit.Assert.assertNotNull(parsed)
        assertEquals("telugu", parsed?.language)

        val entity = SavedSongEntity.fromSong(song, isFavorite = true)
        assertEquals("telugu", entity.language)
        assertEquals("telugu", entity.toSong().language)

        val staticJson = """[{"id":"j1","title":"Song","artist":"Art","album":"Alb","coverUrl":"","audioUrl":"","durationMs":180000,"mood":"Pop","language":"punjabi"}]"""
        val fromStatic = MusicRepository.parseSongsJsonStatic(staticJson)
        assertEquals(1, fromStatic.size)
        assertEquals("punjabi", fromStatic.first().language)
    }

    @Test
    fun testOfflineSearchAndPlaylistPrioritizationRespectSelectedLanguage() = runBlocking {
        val db = SpringDatabase.getInstance(context)
        db.songDao().upsertSong(
            SavedSongEntity.fromSong(
                Song(
                    id = "off_hi",
                    title = "Love Song One",
                    artist = "Artist H",
                    album = "Album H",
                    coverUrl = "",
                    audioUrl = "",
                    durationMs = 180000L,
                    language = "hindi"
                ),
                isFavorite = true
            )
        )
        db.songDao().upsertSong(
            SavedSongEntity.fromSong(
                Song(
                    id = "off_en",
                    title = "Love Song Two",
                    artist = "Artist E",
                    album = "Album E",
                    coverUrl = "",
                    audioUrl = "",
                    durationMs = 180000L,
                    language = "english"
                ),
                isFavorite = true
            )
        )

        repository.createCustomPlaylist("English Acoustic Drive", "English acoustic favorites")
        repository.createCustomPlaylist("Hindi Acoustic Drive", "Hindi acoustic favorites")

        repository.setPreferredLanguages(setOf("hindi"))
        assertEquals(setOf("hindi"), repository.selectedLanguages.value)

        // Offline search filters local library songs to Hindi when selected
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

        val songRes = repository.searchSongsPaged("Love Song", page = 1, limit = 10)
        assertEquals(listOf("off_hi"), songRes.songs.map { it.id })

        val plRes = repository.searchPlaylists("Acoustic Drive")
        assertTrue(plRes.isNotEmpty())
        assertTrue(
            "Hindi playlist should rank before English playlist when Hindi is selected",
            plRes.first().title.contains("Hindi", ignoreCase = true)
        )
    }
}
