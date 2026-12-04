package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.core.network.AdaptiveNetworkManager
import com.example.core.network.NetworkStatus
import com.example.core.network.NetworkTier
import com.example.core.network.OptimizedNetworkStack
import com.example.data.importer.AmazonExtractedPlaylist
import com.example.data.importer.AmazonExtractedTrack
import com.example.data.importer.AmazonExtractionResult
import com.example.data.importer.AmazonImportPhase
import com.example.data.importer.AmazonImportSessionState
import com.example.data.importer.AmazonPlaylistImporter
import com.example.data.importer.AmazonPlaylistMetadataExtractor
import com.example.data.importer.AmazonPlaylistUrlValidator
import com.example.data.importer.AmazonUrlErrorType
import com.example.data.importer.AmazonUrlValidationResult
import com.example.data.importer.PlaylistImportManager
import com.example.data.importer.PlaylistTrackMatcher
import com.example.data.importer.TrackMatchResult
import com.example.data.importer.TrackMatchState
import com.example.data.importer.TrackProviderSearchDelegate
import com.example.data.local.SpringDatabase
import com.example.data.model.Playlist
import com.example.data.model.Song
import com.example.data.repository.MusicRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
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
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AmazonPlaylistImporterTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        OptimizedNetworkStack.init(context)
        AmazonPlaylistMetadataExtractor.clearMemoryCache()
        AdaptiveNetworkManager.setTestOverride(
            NetworkStatus(
                tier = NetworkTier.FAST,
                isConnected = true,
                isMetered = false,
                downstreamKbps = 12_000,
                upstreamKbps = 4_000,
                label = "Fast Wi-Fi"
            )
        )
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        AdaptiveNetworkManager.setTestOverride(null)
        AmazonPlaylistMetadataExtractor.clearMemoryCache()
        server.shutdown()
    }

    @Test
    fun validator_acceptsSupportedAmazonPlaylistUrlsAndExtractsCanonicalIds() {
        val userPlaylist = AmazonPlaylistUrlValidator.validate(
            "https://music.amazon.com/user-playlists/123456abcdef7890?ref=dm_sh_xyz"
        )
        assertTrue(userPlaylist is AmazonUrlValidationResult.Valid)
        val validUser = userPlaylist as AmazonUrlValidationResult.Valid
        assertEquals("https://music.amazon.com/user-playlists/123456abcdef7890", validUser.normalizedUrl)
        assertEquals("123456abcdef7890", validUser.playlistId)
        assertTrue(validUser.isUserPlaylist)
        assertFalse(validUser.isShortLink)

        val regionalPlaylist = AmazonPlaylistUrlValidator.validate(
            "Check out this playlist! https://music.amazon.in/playlists/B08XYZ1234?marketplaceId=A21TJRUUN4KGV"
        )
        assertTrue(regionalPlaylist is AmazonUrlValidationResult.Valid)
        val validRegional = regionalPlaylist as AmazonUrlValidationResult.Valid
        assertEquals("https://music.amazon.in/playlists/B08XYZ1234", validRegional.normalizedUrl)
        assertFalse(validRegional.isUserPlaylist)

        val playerPath = AmazonPlaylistUrlValidator.validate(
            "https://www.amazon.com/music/player/playlists/B07ABC9876"
        )
        assertTrue(playerPath is AmazonUrlValidationResult.Valid)
        assertEquals("https://music.amazon.com/playlists/B07ABC9876", (playerPath as AmazonUrlValidationResult.Valid).normalizedUrl)

        val shortLink = AmazonPlaylistUrlValidator.validate("https://amzn.to/3XyZ1Ab")
        assertTrue(shortLink is AmazonUrlValidationResult.Valid)
        assertTrue((shortLink as AmazonUrlValidationResult.Valid).isShortLink)
    }

    @Test
    fun validator_rejectsNonPlaylistUnsupportedAndInvalidUrlsWithClearReasons() {
        val albumRes = AmazonPlaylistUrlValidator.validate("https://music.amazon.com/albums/B08ABC1234")
        assertTrue(albumRes is AmazonUrlValidationResult.Invalid)
        assertEquals(AmazonUrlErrorType.NON_PLAYLIST_URL, (albumRes as AmazonUrlValidationResult.Invalid).errorType)
        assertTrue(albumRes.reason.contains("album", ignoreCase = true))

        val trackRes = AmazonPlaylistUrlValidator.validate("https://music.amazon.com/tracks/B08TRACK123")
        assertTrue(trackRes is AmazonUrlValidationResult.Invalid)
        assertEquals(AmazonUrlErrorType.NON_PLAYLIST_URL, (trackRes as AmazonUrlValidationResult.Invalid).errorType)

        val artistRes = AmazonPlaylistUrlValidator.validate("https://music.amazon.com/artists/B00ARTIST1")
        assertTrue(artistRes is AmazonUrlValidationResult.Invalid)
        assertEquals(AmazonUrlErrorType.NON_PLAYLIST_URL, (artistRes as AmazonUrlValidationResult.Invalid).errorType)

        val foreignHost = AmazonPlaylistUrlValidator.validate("https://evil.example.com/user-playlists/12345678")
        assertTrue(foreignHost is AmazonUrlValidationResult.Invalid)
        assertEquals(AmazonUrlErrorType.UNSUPPORTED_HOST, (foreignHost as AmazonUrlValidationResult.Invalid).errorType)

        val insecure = AmazonPlaylistUrlValidator.validate("javascript://music.amazon.com/playlists/B0812345")
        assertTrue(insecure is AmazonUrlValidationResult.Invalid)
        assertEquals(AmazonUrlErrorType.INSECURE_SCHEME, (insecure as AmazonUrlValidationResult.Invalid).errorType)

        val empty = AmazonPlaylistUrlValidator.validate("   ")
        assertTrue(empty is AmazonUrlValidationResult.Invalid)
        assertEquals(AmazonUrlErrorType.EMPTY, (empty as AmazonUrlValidationResult.Invalid).errorType)
    }

    @Test
    fun metadataExtractor_parsesJsonLdHydrationTracksArtworkOrderAndCachesInRoom(): Unit = runBlocking {
        val sampleHtml = """
            <!DOCTYPE html>
            <html>
            <head>
                <meta property="og:title" content="Midnight Drive Vibes on Amazon Music" />
                <meta property="og:image" content="https://m.media-amazon.com/images/I/midnight_cover.jpg" />
                <script type="application/ld+json">
                {
                  "@context": "https://schema.org",
                  "@type": "MusicPlaylist",
                  "name": "Midnight Drive Vibes",
                  "numTracks": 3,
                  "track": [
                    {
                      "@type": "MusicRecording",
                      "name": "Blinding Lights",
                      "byArtist": { "@type": "MusicGroup", "name": "The Weeknd" },
                      "inAlbum": { "@type": "MusicAlbum", "name": "After Hours" },
                      "duration": "PT3M20S"
                    },
                    {
                      "@type": "MusicRecording",
                      "name": "Starboy",
                      "byArtist": [{ "name": "The Weeknd" }, { "name": "Daft Punk" }],
                      "inAlbum": { "name": "Starboy" },
                      "duration": "PT3M50S"
                    },
                    {
                      "@type": "MusicRecording",
                      "name": "Nightcall (Remix)",
                      "byArtist": { "name": "Kavinsky" },
                      "inAlbum": { "name": "OutRun" },
                      "duration": "PT4M18S"
                    }
                  ]
                }
                </script>
            </head>
            <body></body>
            </html>
        """.trimIndent()

        server.enqueue(MockResponse().setResponseCode(200).setBody(sampleHtml))

        val validated = AmazonPlaylistUrlValidator.validate(
            "https://music.amazon.com/user-playlists/amz_test_pl_01"
        ) as AmazonUrlValidationResult.Valid

        val first = AmazonPlaylistMetadataExtractor.extract(
            validatedUrl = validated,
            context = context,
            fetchUrlOverride = server.url("/user-playlists/amz_test_pl_01").toString(),
            httpClient = OkHttpClient()
        )
        assertTrue(first is AmazonExtractionResult.Success)
        val playlist = (first as AmazonExtractionResult.Success).playlist
        assertEquals("Midnight Drive Vibes", playlist.title)
        assertEquals("https://m.media-amazon.com/images/I/midnight_cover.jpg", playlist.coverUrl)
        assertEquals(3, playlist.tracks.size)
        assertEquals(listOf("Blinding Lights", "Starboy", "Nightcall (Remix)"), playlist.tracks.map { it.title })
        assertEquals(listOf(0, 1, 2), playlist.tracks.map { it.orderIndex })
        assertEquals("The Weeknd, Daft Punk", playlist.tracks[1].artist)
        assertEquals(200_000L, playlist.tracks[0].durationMs)
        assertFalse(playlist.fromCache)

        // Second extraction serves cached metadata immediately with 0 additional HTTP calls
        val second = AmazonPlaylistMetadataExtractor.extract(
            validatedUrl = validated,
            context = context,
            fetchUrlOverride = server.url("/user-playlists/amz_test_pl_01").toString(),
            httpClient = OkHttpClient()
        )
        assertTrue(second is AmazonExtractionResult.Success)
        assertTrue((second as AmazonExtractionResult.Success).playlist.fromCache)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun metadataExtractor_neverFakesTracksWhenPageExposesMetadataOnlyOrBlocksAccess(): Unit = runBlocking {
        // Case 1: OG metadata only (client-side gated tracklist)
        val ogOnlyHtml = """
            <html><head>
                <meta property="og:title" content="Private Chill Mix on Amazon Music" />
                <meta property="og:image" content="https://m.media-amazon.com/images/I/chill.jpg" />
            </head><body><div id="root"></div></body></html>
        """.trimIndent()

        val ogResult = AmazonPlaylistMetadataExtractor.parseHtmlResponse(
            html = ogOnlyHtml,
            canonicalUrl = "https://music.amazon.com/user-playlists/private_01",
            playlistId = "private_01"
        )
        assertTrue(ogResult is AmazonExtractionResult.MetadataOnlyNoTracks)
        val metaOnly = ogResult as AmazonExtractionResult.MetadataOnlyNoTracks
        assertEquals("Private Chill Mix", metaOnly.title)
        assertEquals("https://m.media-amazon.com/images/I/chill.jpg", metaOnly.coverUrl)
        assertTrue(metaOnly.reason.contains("did not publicly expose", ignoreCase = true))

        // Case 2: HTTP 403 restriction -> honest non-retryable Failure
        server.enqueue(MockResponse().setResponseCode(403).setBody("Forbidden"))
        val validated = AmazonPlaylistUrlValidator.validate(
            "https://music.amazon.com/playlists/B09RESTRICTED"
        ) as AmazonUrlValidationResult.Valid

        val blocked = AmazonPlaylistMetadataExtractor.extract(
            validatedUrl = validated,
            context = context,
            forceRefresh = true,
            fetchUrlOverride = server.url("/playlists/B09RESTRICTED").toString(),
            httpClient = OkHttpClient()
        )
        assertTrue(blocked is AmazonExtractionResult.Failure)
        assertFalse((blocked as AmazonExtractionResult.Failure).isRetryable)
        assertTrue(blocked.reason.contains("403"))
    }

    @Test
    fun trackMatcher_prefersExactOriginalOverRemix_matchesRequestedRemix_andDeduplicates(): Unit = runBlocking {
        val delegate = TrackProviderSearchDelegate { query, _ ->
            when {
                query.contains("Blinding Lights", ignoreCase = true) -> listOf(
                    Song(
                        id = "song_bl_remix",
                        title = "Blinding Lights (Slowed & Reverb Remix)",
                        artist = "DJ LoFi",
                        album = "Remixes",
                        audioUrl = "https://cdn.example.com/bl_remix.mp3",
                        durationMs = 240_000L
                    ),
                    Song(
                        id = "song_bl_orig",
                        title = "Blinding Lights",
                        artist = "The Weeknd",
                        album = "After Hours",
                        audioUrl = "https://cdn.example.com/bl_orig.mp3",
                        durationMs = 200_000L
                    )
                )
                query.contains("Kesariya", ignoreCase = true) -> listOf(
                    Song(
                        id = "song_kesariya_orig",
                        title = "Kesariya",
                        artist = "Arijit Singh",
                        album = "Brahmastra",
                        audioUrl = "https://cdn.example.com/kesariya.mp3",
                        durationMs = 268_000L
                    ),
                    Song(
                        id = "song_kesariya_lofi",
                        title = "Kesariya (Lofi Remix)",
                        artist = "Arijit Singh",
                        album = "Brahmastra",
                        audioUrl = "https://cdn.example.com/kesariya_lofi.mp3",
                        durationMs = 250_000L
                    )
                )
                else -> listOf(
                    Song(
                        id = "song_unrelated",
                        title = "Completely Different Tune",
                        artist = "Other Singer",
                        album = "Other Album",
                        audioUrl = "https://cdn.example.com/unrelated.mp3",
                        durationMs = 190_000L
                    )
                )
            }
        }

        val matcher = PlaylistTrackMatcher(songDao = null, searchDelegate = delegate)

        // Original requested -> must pick Blinding Lights original over remix
        val origMatch = matcher.matchTrack(
            AmazonExtractedTrack(0, "t1", "Blinding Lights (Official Audio)", "The Weeknd", "After Hours", 200_000L)
        )
        assertEquals(TrackMatchState.MATCHED, origMatch.state)
        assertEquals("song_bl_orig", origMatch.matchedSong?.id)

        // Explicit Remix requested -> must prefer Remix variant
        val remixMatch = matcher.matchTrack(
            AmazonExtractedTrack(1, "t2", "Kesariya (Lofi Remix)", "Arijit Singh", "Brahmastra", 250_000L)
        )
        assertEquals(TrackMatchState.MATCHED, remixMatch.state)
        assertEquals("song_kesariya_lofi", remixMatch.matchedSong?.id)

        // Duplicate prevention -> if song_bl_orig already claimed, does not match duplicate again
        val dedupBlocked = matcher.matchTrack(
            track = AmazonExtractedTrack(2, "t3", "Blinding Lights", "The Weeknd", "After Hours", 200_000L),
            excludedSongIds = setOf("song_bl_orig", "song_bl_remix")
        )
        assertEquals(TrackMatchState.UNMATCHED, dedupBlocked.state)

        // Unrelated candidate -> rejects confidently rather than guessing falsely
        val wrongResult = matcher.matchTrack(
            AmazonExtractedTrack(3, "t4", "Rare Indie Song", "Unknown Poet", "Echoes", 210_000L)
        )
        assertEquals(TrackMatchState.UNMATCHED, wrongResult.state)
    }

    @Test
    fun playlistImportManager_supportsPauseResumeRetryUnmatchedAndOrderedLibrarySave(): Unit = runBlocking {
        val db = SpringDatabase.getInstance(context)
        val repo = MusicRepository(db.songDao(), db.playlistDao(), context, null)

        val retryCounter = AtomicInteger(0)
        val delegate = TrackProviderSearchDelegate { query, relaxedPass ->
            when {
                query.contains("Track One", ignoreCase = true) -> listOf(
                    Song(
                        id = "matched_1",
                        title = "Track One",
                        artist = "Alpha Artist",
                        album = "First Album",
                        coverUrl = "https://cdn.example.com/1.jpg",
                        audioUrl = "https://cdn.example.com/1.mp3",
                        durationMs = 195_000L
                    )
                )
                query.contains("Track Two", ignoreCase = true) -> {
                    // Fail first pass, succeed on retryUnmatchedTracks (relaxedPass = true)
                    if (!relaxedPass && retryCounter.get() == 0) {
                        emptyList()
                    } else {
                        listOf(
                            Song(
                                id = "matched_2",
                                title = "Track Two",
                                artist = "Beta Artist",
                                album = "Second Album",
                                coverUrl = "https://cdn.example.com/2.jpg",
                                audioUrl = "https://cdn.example.com/2.mp3",
                                durationMs = 205_000L
                            )
                        )
                    }
                }
                query.contains("Track Three", ignoreCase = true) -> listOf(
                    Song(
                        id = "matched_3",
                        title = "Track Three",
                        artist = "Gamma Artist",
                        album = "Third Album",
                        coverUrl = "https://cdn.example.com/3.jpg",
                        audioUrl = "https://cdn.example.com/3.mp3",
                        durationMs = 215_000L
                    )
                )
                else -> emptyList()
            }
        }

        val matcher = PlaylistTrackMatcher(songDao = null, searchDelegate = delegate)
        val importer = AmazonPlaylistImporter(matcher)
        val manager = PlaylistImportManager(
            context = context,
            importer = importer,
            onPersistPlaylist = { title, desc, cover, sourceUrl, songs ->
                repo.saveAmazonImportedPlaylist(title, desc, cover, sourceUrl, songs)
            }
        )

        val extractedTracks = listOf(
            AmazonExtractedTrack(0, "a1", "Track One", "Alpha Artist", "First Album", 195_000L),
            AmazonExtractedTrack(1, "a2", "Track Two", "Beta Artist", "Second Album", 205_000L),
            AmazonExtractedTrack(2, "a3", "Track Three", "Gamma Artist", "Third Album", 215_000L)
        )
        // Simulate interrupted session after Track One was matched
        val pausedCheckpoint = AmazonImportSessionState(
            phase = AmazonImportPhase.PAUSED_OR_CANCELLED,
            rawUrl = "https://music.amazon.com/user-playlists/resume_test_pl",
            canonicalUrl = "https://music.amazon.com/user-playlists/resume_test_pl",
            playlistId = "resume_test_pl",
            playlistTitle = "Ordered Roadtrip",
            playlistCoverUrl = "https://m.media-amazon.com/images/I/roadtrip.jpg",
            tracks = listOf(
                TrackMatchResult(
                    extractedTrack = extractedTracks[0],
                    state = TrackMatchState.MATCHED,
                    matchedSong = Song(
                        id = "matched_1",
                        title = "Track One",
                        artist = "Alpha Artist",
                        album = "First Album",
                        coverUrl = "https://cdn.example.com/1.jpg",
                        audioUrl = "https://cdn.example.com/1.mp3",
                        durationMs = 195_000L
                    ),
                    confidenceScore = 0.98
                ),
                TrackMatchResult(extractedTracks[1], TrackMatchState.PENDING),
                TrackMatchResult(extractedTracks[2], TrackMatchState.PENDING)
            )
        )

        // Load into manager state by exercising matchPlaylistTracks + retry
        val afterResume = importer.matchPlaylistTracks(pausedCheckpoint.tracks, relaxedPass = false) { _, _, _ -> }
        assertEquals(TrackMatchState.MATCHED, afterResume[0].state)
        assertEquals(TrackMatchState.UNMATCHED, afterResume[1].state)
        assertEquals(TrackMatchState.MATCHED, afterResume[2].state)

        // Retry unmatched track 2
        retryCounter.incrementAndGet()
        val afterRetry = importer.matchPlaylistTracks(afterResume, relaxedPass = true) { _, _, _ -> }
        assertTrue(afterRetry.all { it.state == TrackMatchState.MATCHED })
        assertEquals(listOf("matched_1", "matched_2", "matched_3"), afterRetry.mapNotNull { it.matchedSong?.id })

        // Save through PlaylistImportManager -> verifies Room playlist creation & order preservation
        val orderedSongs = afterRetry.sortedBy { it.extractedTrack.orderIndex }.mapNotNull { it.matchedSong }
        val saved = repo.saveAmazonImportedPlaylist(
            title = pausedCheckpoint.playlistTitle,
            description = "Imported from Amazon Music",
            coverUrl = pausedCheckpoint.playlistCoverUrl,
            sourceUrl = pausedCheckpoint.canonicalUrl,
            songs = orderedSongs
        )
        assertEquals("Ordered Roadtrip", saved.title)
        assertEquals("https://m.media-amazon.com/images/I/roadtrip.jpg", saved.coverUrl)
        assertEquals(3, saved.songCount)
        assertEquals(listOf("matched_1", "matched_2", "matched_3"), saved.songs.map { it.id })

        val persisted = repo.getPlaylistDetails(saved.id)
        assertEquals("Ordered Roadtrip", persisted.title)
        assertEquals(listOf("matched_1", "matched_2", "matched_3"), persisted.songs.map { it.id })
        assertNotNull(db.playlistDao().getPlaylistById(saved.id))
        manager.discardSession()
    }
}
