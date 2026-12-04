package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.core.network.AdaptiveNetworkManager
import com.example.core.network.NetworkStatus
import com.example.core.network.NetworkTier
import com.example.core.network.OptimizedNetworkStack
import com.example.data.local.SpringDatabase
import com.example.data.model.Song
import com.example.data.network.PresetCatalog
import com.example.data.repository.MusicRepository
import com.example.ui.SearchCategory
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SearchCategoryAndPlaylistTest {

    private lateinit var context: Context
    private lateinit var repository: MusicRepository

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        OptimizedNetworkStack.init(context)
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
        AdaptiveNetworkManager.setTestOverride(null)
    }

    @Test
    fun testSearchCategoryEnumValuesAndLabels() {
        assertEquals(3, SearchCategory.entries.size)
        assertEquals("All", SearchCategory.ALL.label)
        assertEquals("Songs", SearchCategory.SONGS.label)
        assertEquals("Playlists", SearchCategory.PLAYLISTS.label)
    }

    @Test
    fun testBlankQueryReturnsEmptyList() = runBlocking {
        val blankResults = repository.searchPlaylists("   ")
        assertTrue("Blank query must return empty list immediately", blankResults.isEmpty())
    }

    @Test
    fun testSearchPlaylistsFindsUserCreatedAndImportedPlaylists() = runBlocking {
        // Create user playlist in database
        val customPlaylist = repository.createCustomPlaylist("Roadtrip Chill Anthems", "Vibes for driving")
        assertNotNull(customPlaylist)

        // Also save an imported playlist
        val dummySongs = listOf(
            Song(
                id = "song_test_1",
                title = "Roadtrip Lead Song",
                artist = "Sample Artist",
                album = "Sample Album",
                coverUrl = "https://example.com/cover.webp",
                audioUrl = "https://example.com/stream.mp4",
                durationMs = 210000L
            )
        )
        repository.saveAmazonImportedPlaylist(
            title = "Amazon Roadtrip Mix",
            description = "Imported test playlist",
            coverUrl = "https://example.com/amz.webp",
            sourceUrl = "https://music.amazon.in/playlists/B0TEST",
            songs = dummySongs
        )

        // Search for "Roadtrip"
        val results = repository.searchPlaylists("Roadtrip")
        assertTrue("Should return playlists matching 'Roadtrip'", results.isNotEmpty())

        val titles = results.map { it.title }
        assertTrue("Should contain 'Roadtrip Chill Anthems'", titles.any { it.contains("Roadtrip Chill Anthems", ignoreCase = true) })
        assertTrue("Should contain 'Amazon Roadtrip Mix'", titles.any { it.contains("Amazon Roadtrip Mix", ignoreCase = true) })
    }

    @Test
    fun testSearchPlaylistsFindsCuratedEditorialPlaylists() = runBlocking {
        val results = repository.searchPlaylists("Top 50")
        assertTrue("Should find Top 50 playlists", results.isNotEmpty())
        assertTrue(results.any { it.title.contains("Top 50", ignoreCase = true) })

        val bollywoodResults = repository.searchPlaylists("Bollywood")
        assertTrue("Should find Bollywood playlists", bollywoodResults.isNotEmpty())
        assertTrue(bollywoodResults.any { it.title.contains("Bollywood", ignoreCase = true) })
    }

    @Test
    fun testSearchPlaylistsWorksCompletelyOffline() = runBlocking {
        // Create a local playlist
        repository.createCustomPlaylist("Offline Acoustic Sessions", "Cozy unplugged")

        // Set network to offline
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

        // Searching offline should return local matches without hanging or failing
        val offlineResults = repository.searchPlaylists("Acoustic")
        assertTrue("Offline search must find local matching playlist", offlineResults.isNotEmpty())
        assertTrue(offlineResults.any { it.title.contains("Offline Acoustic Sessions", ignoreCase = true) })
    }

    @Test
    fun testSearchPlaylistsGeneratesSpotifyMixCandidateForNovelQuery() = runBlocking {
        val novelQuery = "Synthwave Neon Retrowave"
        val results = repository.searchPlaylists(novelQuery)
        assertTrue("Should return at least a curated or Spotify mix candidate", results.isNotEmpty())
        assertTrue(
            "Candidate should contain the search keywords",
            results.any { it.title.contains("Synthwave", ignoreCase = true) || it.title.contains("Mix", ignoreCase = true) }
        )
    }
}
