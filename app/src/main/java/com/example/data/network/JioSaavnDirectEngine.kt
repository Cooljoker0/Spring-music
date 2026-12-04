package com.example.data.network

import android.annotation.SuppressLint
import android.util.Base64
import androidx.annotation.VisibleForTesting
import com.example.core.network.OptimizedNetworkStack
import com.example.data.model.AudioQuality
import com.example.data.model.Playlist
import com.example.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

object JioSaavnDirectEngine {
    private const val DEFAULT_JIOSAAVN_API_BASE = "https://www.jiosaavn.com/api.php"
    private const val DES_SECRET_KEY = "38346591"

    @Volatile
    private var apiBaseUrlOverride: String? = null

    private val apiBaseUrl: String
        get() = apiBaseUrlOverride ?: DEFAULT_JIOSAAVN_API_BASE

    @VisibleForTesting
    fun setApiBaseUrlForTesting(url: String?) {
        apiBaseUrlOverride = url
    }

    private val httpClient: OkHttpClient
        get() = OptimizedNetworkStack.apiClient

    /**
     * Decrypts the DES ECB encrypted_media_url returned by JioSaavn's internal API into direct CDN link
     */
    @SuppressLint("GetInstance") // Required by JioSaavn upstream encrypted_media_url response format
    fun decryptMediaUrl(encryptedUrl: String?): String? {
        if (encryptedUrl.isNullOrBlank()) return null
        return try {
            val keySpec = SecretKeySpec(DES_SECRET_KEY.toByteArray(StandardCharsets.UTF_8), "DES")
            val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec)
            val decoded = Base64.decode(encryptedUrl, Base64.DEFAULT)
            val decryptedBytes = cipher.doFinal(decoded)
            String(decryptedBytes, StandardCharsets.UTF_8)
                .trim()
                .replace("http://", "https://")
        } catch (e: Exception) {
            android.util.Log.e("JioSaavnDirect", "Failed to decrypt media url: ${e.message}")
            null
        }
    }

    /**
     * Generates all bitrates (320kbps, 160kbps, 128kbps, 96kbps) from decrypted stream URL
     */
    fun buildQualityList(rawUrl: String): List<AudioQuality> {
        if (rawUrl.isBlank()) return emptyList()
        val qualities = mutableListOf<AudioQuality>()

        if (rawUrl.contains("_96.")) {
            qualities.add(AudioQuality("320kbps", rawUrl.replace("_96.", "_320.")))
            qualities.add(AudioQuality("160kbps", rawUrl.replace("_96.", "_160.")))
            qualities.add(AudioQuality("128kbps", rawUrl.replace("_96.", "_128.")))
            qualities.add(AudioQuality("96kbps", rawUrl))
        } else if (rawUrl.contains("_160.")) {
            qualities.add(AudioQuality("320kbps", rawUrl.replace("_160.", "_320.")))
            qualities.add(AudioQuality("160kbps", rawUrl))
            qualities.add(AudioQuality("128kbps", rawUrl.replace("_160.", "_128.")))
            qualities.add(AudioQuality("96kbps", rawUrl.replace("_160.", "_96.")))
        } else if (rawUrl.contains("_320.")) {
            qualities.add(AudioQuality("320kbps", rawUrl))
            qualities.add(AudioQuality("160kbps", rawUrl.replace("_320.", "_160.")))
            qualities.add(AudioQuality("128kbps", rawUrl.replace("_320.", "_128.")))
            qualities.add(AudioQuality("96kbps", rawUrl.replace("_320.", "_96.")))
        } else {
            qualities.add(AudioQuality("320kbps", rawUrl))
        }
        return qualities
    }

    /**
     * Searches JioSaavn directly for songs with pagination & in-flight deduplication.
     */
    suspend fun searchSongs(
        query: String,
        moodTag: String = "Spring Vibes",
        limit: Int = 25,
        page: Int = 1,
        baseUrlOverride: String? = null
    ): List<Song> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return@withContext emptyList()
        val safePage = page.coerceAtLeast(1)
        val safeLimit = limit.coerceIn(1, 50)
        val effectiveBase = baseUrlOverride ?: apiBaseUrl
        val dedupKey = "jiosaavn:songs:${cleanQuery.lowercase()}:$safePage:$safeLimit:$effectiveBase"

        OptimizedNetworkStack.deduplicator.execute(dedupKey) {
            val encQuery = URLEncoder.encode(cleanQuery, StandardCharsets.UTF_8.toString())
            val url = "$effectiveBase?__call=search.getResults&_format=json&_marker=0&api_version=4&ctx=web6dot0&n=$safeLimit&p=$safePage&q=$encQuery"

            try {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
                    .header("Accept", "application/json")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@execute emptyList()
                    val bodyStr = response.body?.string() ?: return@execute emptyList()
                    val rootJson = JSONObject(bodyStr)
                    val results = rootJson.optJSONArray("results") ?: return@execute emptyList()

                    val songs = mutableListOf<Song>()
                    for (i in 0 until results.length()) {
                        val item = results.optJSONObject(i) ?: continue
                        val song = parseSongJson(item, moodTag)
                        if (song != null) {
                            songs.add(song)
                        }
                    }
                    songs
                }
            } catch (e: Exception) {
                android.util.Log.e("JioSaavnDirect", "searchSongs error: ${e.message}")
                emptyList()
            }
        }
    }

    /**
     * Searches JioSaavn directly for playlists with pagination & deduplication.
     */
    suspend fun searchPlaylists(
        query: String,
        limit: Int = 20,
        page: Int = 1
    ): List<Playlist> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return@withContext emptyList()
        val safePage = page.coerceAtLeast(1)
        val safeLimit = limit.coerceIn(1, 40)
        val dedupKey = "jiosaavn:playlists:${cleanQuery.lowercase()}:$safePage:$safeLimit"

        OptimizedNetworkStack.deduplicator.execute(dedupKey) {
            val encQuery = URLEncoder.encode(cleanQuery, StandardCharsets.UTF_8.toString())
            val url = "$apiBaseUrl?__call=search.getPlaylistResults&_format=json&_marker=0&api_version=4&ctx=web6dot0&n=$safeLimit&p=$safePage&q=$encQuery"

            try {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
                    .header("Accept", "application/json")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@execute emptyList()
                    val bodyStr = response.body?.string() ?: return@execute emptyList()
                    val rootJson = JSONObject(bodyStr)
                    val results = rootJson.optJSONArray("results") ?: return@execute emptyList()

                    val playlists = mutableListOf<Playlist>()
                    for (i in 0 until results.length()) {
                        val item = results.optJSONObject(i) ?: continue
                        val id = item.optString("id").ifBlank { "pl_$i" }
                        val rawTitle = item.optString("title").ifBlank { "Playlist" }
                        val title = decodeHtml(rawTitle)
                        val rawDesc = item.optString("subtitle").ifBlank { item.optString("description") }
                        val subtitle = decodeHtml(rawDesc)
                        val rawImg = item.optString("image")
                        val cover = formatHighResImage(rawImg)
                        val moreInfo = item.optJSONObject("more_info")
                        val songCount = moreInfo?.optString("song_count")?.toIntOrNull()
                            ?: moreInfo?.optInt("song_count", 0) ?: 0

                        playlists.add(
                            Playlist(
                                id = id,
                                title = title,
                                description = subtitle,
                                subtitle = if (songCount > 0) "$songCount songs" else subtitle,
                                coverUrl = cover,
                                songCount = songCount
                            )
                        )
                    }
                    playlists
                }
            } catch (e: Exception) {
                android.util.Log.e("JioSaavnDirect", "searchPlaylists error: ${e.message}")
                emptyList()
            }
        }
    }

    /**
     * Gets full playlist details and all song tracks from JioSaavn directly
     */
    suspend fun getPlaylistDetails(playlistId: String): Playlist? = withContext(Dispatchers.IO) {
        val dedupKey = "jiosaavn:playlist_detail:$playlistId"
        OptimizedNetworkStack.deduplicator.execute(dedupKey) {
            val url = "$apiBaseUrl?__call=playlist.getDetails&_format=json&_marker=0&api_version=4&ctx=web6dot0&listid=$playlistId"

            try {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
                    .header("Accept", "application/json")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@execute null
                    val bodyStr = response.body?.string() ?: return@execute null
                    val rootJson = JSONObject(bodyStr)

                    val id = rootJson.optString("id").ifBlank { playlistId }
                    val title = decodeHtml(rootJson.optString("title").ifBlank { "Curated Playlist" })
                    val cover = formatHighResImage(rootJson.optString("image"))

                    val songsList = mutableListOf<Song>()
                    val listArr = rootJson.optJSONArray("list")
                    if (listArr != null) {
                        for (i in 0 until listArr.length()) {
                            val item = listArr.optJSONObject(i) ?: continue
                            val song = parseSongJson(item, title)
                            if (song != null) {
                                songsList.add(song)
                            }
                        }
                    }

                    Playlist(
                        id = id,
                        title = title,
                        description = decodeHtml(rootJson.optString("subtitle").ifBlank { "${songsList.size} songs" }),
                        subtitle = "${songsList.size} songs",
                        coverUrl = cover.ifBlank { songsList.firstOrNull()?.coverUrl.orEmpty() },
                        songCount = songsList.size,
                        songs = songsList
                    )
                }
            } catch (e: Exception) {
                android.util.Log.e("JioSaavnDirect", "getPlaylistDetails error: ${e.message}")
                null
            }
        }
    }

    /**
     * Fetches Spotify-style track-to-track recommendations from JioSaavn's reco.getreco endpoint
     * and enriches with artist/mood matches if fewer than requested tracks are returned.
     */
    suspend fun getSongRecommendations(
        songId: String,
        title: String = "",
        artist: String = "",
        moodTag: String = "Spring Vibes",
        limit: Int = 20
    ): List<Song> = withContext(Dispatchers.IO) {
        val dedupKey = "jiosaavn:reco:$songId:${title.lowercase()}:$limit"
        OptimizedNetworkStack.deduplicator.execute(dedupKey) {
            val collected = mutableListOf<Song>()
            val seenIds = mutableSetOf<String>()
            if (songId.isNotBlank()) seenIds.add(songId)

            if (songId.isNotBlank() && !songId.startsWith("sp_") && !songId.startsWith("jb_") && !songId.startsWith("preset_")) {
                val encPid = URLEncoder.encode(songId.trim(), StandardCharsets.UTF_8.toString())
                val url = "$apiBaseUrl?__call=reco.getreco&_format=json&_marker=0&api_version=4&ctx=web6dot0&pid=$encPid"
                try {
                    val request = Request.Builder()
                        .url(url)
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
                        .header("Accept", "application/json")
                        .build()

                    httpClient.newCall(request).execute().use { response ->
                        if (response.isSuccessful) {
                            val bodyStr = response.body?.string()?.trim().orEmpty()
                            val array = when {
                                bodyStr.startsWith("[") -> JSONArray(bodyStr)
                                bodyStr.startsWith("{") -> {
                                    val obj = JSONObject(bodyStr)
                                    obj.optJSONArray("results") ?: obj.optJSONArray("list")
                                }
                                else -> null
                            }
                            if (array != null) {
                                for (i in 0 until array.length()) {
                                    val item = array.optJSONObject(i) ?: continue
                                    val song = parseSongJson(item, moodTag)
                                    if (song != null && seenIds.add(song.id)) {
                                        collected.add(song)
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.w("JioSaavnDirect", "reco.getreco failed for $songId: ${e.message}")
                }
            }

            val primaryArtist = artist.split(",", "&", "feat.", "ft.").firstOrNull()?.trim().orEmpty()
            if (collected.size < limit && primaryArtist.isNotBlank()) {
                val artistTracks = searchSongs(primaryArtist, moodTag = moodTag, limit = 14)
                for (s in artistTracks) {
                    if (seenIds.add(s.id)) collected.add(s)
                }
            }

            if (collected.size < limit && (title.isNotBlank() || primaryArtist.isNotBlank())) {
                val radioQuery = if (primaryArtist.isNotBlank()) "$primaryArtist radio hits" else "$title similar songs"
                val extra = searchSongs(radioQuery, moodTag = moodTag, limit = 12)
                for (s in extra) {
                    if (seenIds.add(s.id)) collected.add(s)
                }
            }

            collected.take(limit)
        }
    }

    private fun parseSongJson(item: JSONObject, moodTag: String): Song? {
        val id = item.optString("id").ifBlank { return null }
        val rawTitle = item.optString("title").ifBlank { item.optString("song") }
        val title = decodeHtml(rawTitle.ifBlank { "Unknown Track" })

        val moreInfo = item.optJSONObject("more_info") ?: JSONObject()

        // Parse artist
        var artist = ""
        val artistMap = moreInfo.optJSONObject("artistMap")
        if (artistMap != null) {
            val primary = artistMap.optJSONArray("primary_artists")
            if (primary != null && primary.length() > 0) {
                val names = mutableListOf<String>()
                for (j in 0 until primary.length()) {
                    val aObj = primary.optJSONObject(j)
                    val aName = aObj?.optString("name")
                    if (!aName.isNullOrBlank()) names.add(aName)
                }
                artist = names.joinToString(", ")
            }
        }
        if (artist.isBlank()) {
            artist = moreInfo.optString("singers").ifBlank {
                moreInfo.optString("music").ifBlank {
                    item.optString("subtitle").ifBlank { "Various Artists" }
                }
            }
        }
        artist = decodeHtml(artist)

        // Parse album
        val album = decodeHtml(moreInfo.optString("album").ifBlank { "Spring Music" })

        // Parse cover art
        val coverUrl = formatHighResImage(item.optString("image"))

        // Parse duration
        val durSec = moreInfo.optString("duration").toLongOrNull() ?: moreInfo.optLong("duration", 180L)
        val durationMs = durSec.coerceAtLeast(10L) * 1000L

        // Decrypt media URL
        val encUrl = moreInfo.optString("encrypted_media_url")
        val decrypted = decryptMediaUrl(encUrl)

        var bestAudioUrl = ""
        var qualityList = emptyList<AudioQuality>()

        if (!decrypted.isNullOrBlank()) {
            qualityList = buildQualityList(decrypted)
            bestAudioUrl = qualityList.find { it.label == "320kbps" }?.url ?: decrypted
        }

        if (bestAudioUrl.isBlank()) {
            // If encrypted URL was missing, fallback to Jukebox stream directly
            bestAudioUrl = JukeboxClient.buildStreamUrl(title, artist)
        }

        // Parse track language
        val language = decodeHtml(
            item.optString("language").ifBlank { moreInfo.optString("language") }
        ).lowercase()

        return Song(
            id = id,
            title = title,
            artist = artist,
            album = album,
            coverUrl = coverUrl,
            audioUrl = bestAudioUrl,
            durationMs = durationMs,
            mood = moodTag,
            sourceEngine = if (decrypted.isNullOrBlank()) "jukebox" else "jiosaavn",
            qualityList = qualityList,
            language = language
        )
    }

    private fun formatHighResImage(imgUrl: String?): String {
        if (imgUrl.isNullOrBlank()) {
            return "https://images.unsplash.com/photo-1511671782779-c97d3d27a1d4?w=700&auto=format&fit=crop&q=85"
        }
        return imgUrl
            .replace("150x150", "500x500")
            .replace("50x50", "500x500")
            .replace("http://", "https://")
    }

    private fun decodeHtml(text: String): String {
        return text.replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .trim()
    }
}
