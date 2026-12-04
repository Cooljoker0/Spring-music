package com.example.data.importer

import android.content.Context
import android.util.Log
import com.example.core.network.AdaptiveNetworkManager
import com.example.core.network.OptimizedNetworkStack
import com.example.data.local.CachedFeedEntity
import com.example.data.local.SpringDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

data class AmazonExtractedTrack(
    val orderIndex: Int,
    val id: String,
    val title: String,
    val artist: String,
    val album: String = "Amazon Music",
    val durationMs: Long = 0L,
    val coverUrl: String = ""
)

data class AmazonExtractedPlaylist(
    val playlistId: String,
    val canonicalUrl: String,
    val title: String,
    val description: String = "",
    val coverUrl: String = "",
    val declaredTrackCount: Int = 0,
    val tracks: List<AmazonExtractedTrack> = emptyList(),
    val extractedAtMs: Long = System.currentTimeMillis(),
    val fromCache: Boolean = false
)

sealed class AmazonExtractionResult {
    data class Success(val playlist: AmazonExtractedPlaylist) : AmazonExtractionResult()

    /**
     * Returned honestly when Amazon Music exposes public OG metadata (e.g. playlist title/artwork)
     * without publicly exposing the underlying tracklist HTML/JSON (or requires signed-in client session).
     */
    data class MetadataOnlyNoTracks(
        val playlistId: String,
        val canonicalUrl: String,
        val title: String,
        val coverUrl: String,
        val reason: String
    ) : AmazonExtractionResult()

    data class Failure(
        val reason: String,
        val isRetryable: Boolean = true
    ) : AmazonExtractionResult()
}

/**
 * Extracts publicly accessible metadata (JSON-LD, embedded page hydration JSON, microdata, OpenGraph tags)
 * from public Amazon Music playlist share pages without bypassing authentication or DRM.
 */
object AmazonPlaylistMetadataExtractor {

    private const val TAG = "AmazonMetaExtractor"
    private const val METADATA_CACHE_TTL_MS = 6L * 60L * 60L * 1000L // 6 hours
    private const val CATEGORY_AMAZON_META = "amazon_meta"
    private const val MAX_JSON_DEPTH = 18

    private val memoryCache = ConcurrentHashMap<String, AmazonExtractedPlaylist>()

    private val META_TAG_REGEX = Regex(
        """<meta\b([^>]+)>""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val ATTR_REGEX = Regex(
        """([A-Za-z0-9_:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')"""
    )
    private val TITLE_TAG_REGEX = Regex(
        """<title[^>]*>([\s\S]*?)</title>""",
        RegexOption.IGNORE_CASE
    )
    private val SCRIPT_LD_JSON_REGEX = Pattern.compile(
        """<script\b[^>]*type\s*=\s*["']application/ld\+json["'][^>]*>([\s\S]*?)</script>""",
        Pattern.CASE_INSENSITIVE
    )
    private val GENERIC_SCRIPT_REGEX = Pattern.compile(
        """<script\b([^>]*)>([\s\S]*?)</script>""",
        Pattern.CASE_INSENSITIVE
    )
    private val MICRODATA_TRACK_BLOCK_REGEX = Regex(
        """<[^>]*itemprop\s*=\s*["']track["'][^>]*>([\s\S]*?)(?=<[^>]*itemprop\s*=\s*["']track["']|</ol>|</ul>|</section>|</div>\s*</div>)""",
        RegexOption.IGNORE_CASE
    )
    private val DATA_ATTR_TRACK_REGEX = Regex(
        """data-track-title\s*=\s*["']([^"']+)["'][^>]*data-track-artist\s*=\s*["']([^"']+)["'](?:[^>]*data-track-album\s*=\s*["']([^"']*)["'])?""",
        RegexOption.IGNORE_CASE
    )

    fun clearMemoryCache() {
        memoryCache.clear()
    }

    suspend fun extract(
        validatedUrl: AmazonUrlValidationResult.Valid,
        context: Context? = null,
        forceRefresh: Boolean = false,
        fetchUrlOverride: String? = null,
        httpClient: OkHttpClient = OptimizedNetworkStack.apiClient
    ): AmazonExtractionResult = withContext(Dispatchers.IO) {
        val canonicalUrl = validatedUrl.normalizedUrl
        val feedKey = cacheKeyFor(canonicalUrl)

        if (!forceRefresh) {
            memoryCache[canonicalUrl]?.let { cached ->
                if ((System.currentTimeMillis() - cached.extractedAtMs) < METADATA_CACHE_TTL_MS &&
                    cached.tracks.isNotEmpty()
                ) {
                    return@withContext AmazonExtractionResult.Success(cached.copy(fromCache = true))
                }
            }

            if (context != null) {
                loadFromRoomCache(context, feedKey)?.let { roomCached ->
                    if ((System.currentTimeMillis() - roomCached.extractedAtMs) < METADATA_CACHE_TTL_MS &&
                        roomCached.tracks.isNotEmpty()
                    ) {
                        memoryCache[canonicalUrl] = roomCached
                        return@withContext AmazonExtractionResult.Success(roomCached.copy(fromCache = true))
                    }
                }
            }
        }

        val networkStatus = AdaptiveNetworkManager.currentStatus
        if (!networkStatus.isConnected) {
            // Serve even expired cache when completely offline rather than failing hard
            if (context != null) {
                loadFromRoomCache(context, feedKey)?.let { offlineCached ->
                    if (offlineCached.tracks.isNotEmpty()) {
                        return@withContext AmazonExtractionResult.Success(offlineCached.copy(fromCache = true))
                    }
                }
            }
            return@withContext AmazonExtractionResult.Failure(
                reason = "You're offline and this Amazon Music playlist isn't cached yet. Connect to the internet to extract it.",
                isRetryable = true
            )
        }

        val targetUrl = fetchUrlOverride ?: canonicalUrl
        var lastError: Exception? = null
        val maxAttempts = if (AdaptiveNetworkManager.currentStatus.tier.name == "SLOW") 2 else 3

        for (attempt in 0 until maxAttempts) {
            try {
                val request = Request.Builder()
                    .url(targetUrl)
                    .header(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
                    )
                    .header(
                        "Accept",
                        "text/html,application/xhtml+xml,application/ld+json,application/json;q=0.9,*/*;q=0.8"
                    )
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .header("Referer", "https://${validatedUrl.regionHost}/")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val code = response.code
                    val finalUrl = response.request.url.toString()

                    if (code == 401 || code == 403 || code == 407) {
                        return@withContext AmazonExtractionResult.Failure(
                            reason = "Amazon Music restricted public access to this playlist (HTTP $code). Spring Music does not bypass login or access controls.",
                            isRetryable = false
                        )
                    }
                    if (code == 404 || code == 410) {
                        return@withContext AmazonExtractionResult.Failure(
                            reason = "Playlist not found on Amazon Music (HTTP $code). Verify the link is public and still active.",
                            isRetryable = false
                        )
                    }
                    if (code == 429 || code in 500..599) {
                        throw IOException("Temporary Amazon Music server response (HTTP $code)")
                    }
                    if (!response.isSuccessful) {
                        return@withContext AmazonExtractionResult.Failure(
                            reason = "Amazon Music returned an unexpected error (HTTP $code).",
                            isRetryable = false
                        )
                    }

                    val body = response.body?.string().orEmpty()
                    if (body.isBlank()) {
                        return@withContext AmazonExtractionResult.Failure(
                            reason = "Amazon Music returned an empty response for this playlist link.",
                            isRetryable = true
                        )
                    }

                    val parsed = parseHtmlResponse(
                        html = body,
                        canonicalUrl = canonicalUrl,
                        playlistId = validatedUrl.playlistId,
                        finalResolvedUrl = finalUrl
                    )

                    if (parsed is AmazonExtractionResult.Success) {
                        memoryCache[canonicalUrl] = parsed.playlist
                        if (context != null) {
                            saveToRoomCache(context, feedKey, parsed.playlist)
                        }
                    }
                    return@withContext parsed
                }
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "Extract attempt ${attempt + 1} failed: ${e.message}")
                if (attempt < maxAttempts - 1) {
                    OptimizedNetworkStack.awaitExponentialBackoff(attempt)
                }
            }
        }

        // Fall back to cached metadata if network failed transiently
        if (context != null) {
            loadFromRoomCache(context, feedKey)?.let { stale ->
                if (stale.tracks.isNotEmpty()) {
                    return@withContext AmazonExtractionResult.Success(stale.copy(fromCache = true))
                }
            }
        }

        AmazonExtractionResult.Failure(
            reason = "Network error while reading Amazon Music playlist: ${lastError?.message ?: "Connection timed out"}. Tap Retry when signal stabilizes.",
            isRetryable = true
        )
    }

    /**
     * Parses raw public HTML or JSON payload returned for an Amazon Music playlist share page.
     * Kept pure/internal-accessible for direct unit testing.
     */
    fun parseHtmlResponse(
        html: String,
        canonicalUrl: String,
        playlistId: String,
        finalResolvedUrl: String = canonicalUrl
    ): AmazonExtractionResult {
        val trimmed = html.trim()
        val lowerFinal = finalResolvedUrl.lowercase(Locale.ROOT)
        val lowerSnippet = trimmed.take(4096).lowercase(Locale.ROOT)

        if (lowerFinal.contains("/ap/signin") ||
            lowerSnippet.contains("validatecaptcha") ||
            lowerSnippet.contains("not a robot") ||
            (lowerSnippet.contains("sign in to amazon") && !lowerSnippet.contains("musicrecording") && !lowerSnippet.contains("og:title"))
        ) {
            return AmazonExtractionResult.Failure(
                reason = "Amazon Music required sign-in or automated verification on this link. Spring Music only extracts publicly exposed metadata.",
                isRetryable = false
            )
        }

        var playlistTitle = ""
        var playlistDescription = ""
        var playlistCover = ""
        var declaredTrackCount = 0

        val foundTracks = mutableListOf<AmazonExtractedTrack>()
        val seenKeys = mutableSetOf<String>()

        // Support direct JSON responses if a share/endpoint returns JSON directly
        if (trimmed.startsWith("{")) {
            runCatching {
                val root = JSONObject(trimmed)
                val hint = walkJsonNode(root, 0, foundTracks, seenKeys)
                if (hint.title.isNotBlank()) playlistTitle = hint.title
                if (hint.coverUrl.isNotBlank()) playlistCover = hint.coverUrl
                if (hint.description.isNotBlank()) playlistDescription = hint.description
                if (hint.declaredCount > declaredTrackCount) declaredTrackCount = hint.declaredCount
            }
        }

        // 1. Parse Meta tags (OpenGraph / Twitter / standard HTML title)
        val metaValues = extractMetaTags(trimmed)
        val rawOgTitle = metaValues["og:title"]
            ?: metaValues["twitter:title"]
            ?: TITLE_TAG_REGEX.find(trimmed)?.groupValues?.getOrNull(1).orEmpty()
        val cleanedOgTitle = cleanAmazonPlaylistTitle(decodeHtml(rawOgTitle))
        if (playlistTitle.isBlank() && cleanedOgTitle.isNotBlank() && !isGenericAmazonShellTitle(cleanedOgTitle)) {
            playlistTitle = cleanedOgTitle
        }

        val ogImage = metaValues["og:image"] ?: metaValues["twitter:image"] ?: ""
        if (playlistCover.isBlank() && ogImage.isNotBlank()) {
            playlistCover = normalizeCoverUrl(decodeHtml(ogImage))
        }

        val ogDesc = metaValues["og:description"] ?: metaValues["description"] ?: ""
        if (playlistDescription.isBlank() && ogDesc.isNotBlank()) {
            playlistDescription = decodeHtml(ogDesc)
        }

        // 2. Parse <script type="application/ld+json">
        val ldMatcher = SCRIPT_LD_JSON_REGEX.matcher(trimmed)
        while (ldMatcher.find()) {
            val block = ldMatcher.group(1)?.trim().orEmpty()
            if (block.isBlank()) continue
            runCatching {
                val jsonValue: Any = if (block.startsWith("[")) JSONArray(block) else JSONObject(block)
                val hint = walkJsonNode(jsonValue, 0, foundTracks, seenKeys)
                if (playlistTitle.isBlank() && hint.title.isNotBlank()) playlistTitle = hint.title
                if (playlistCover.isBlank() && hint.coverUrl.isNotBlank()) playlistCover = hint.coverUrl
                if (playlistDescription.isBlank() && hint.description.isNotBlank()) playlistDescription = hint.description
                if (hint.declaredCount > declaredTrackCount) declaredTrackCount = hint.declaredCount
            }
        }

        // 3. Parse embedded SSR JSON payloads (__NEXT_DATA__, application/json, window hydration objects)
        val scriptMatcher = GENERIC_SCRIPT_REGEX.matcher(trimmed)
        while (scriptMatcher.find()) {
            val attrs = scriptMatcher.group(1).orEmpty().lowercase(Locale.ROOT)
            if (attrs.contains("application/ld+json")) continue
            val body = scriptMatcher.group(2)?.trim().orEmpty()
            if (body.isBlank() || body.length > 8_000_000) continue

            val jsonCandidates = extractEmbeddedJsonCandidates(body)
            for (jsonStr in jsonCandidates) {
                runCatching {
                    val jsonVal: Any = if (jsonStr.startsWith("[")) JSONArray(jsonStr) else JSONObject(jsonStr)
                    val hint = walkJsonNode(jsonVal, 0, foundTracks, seenKeys)
                    if (playlistTitle.isBlank() && hint.title.isNotBlank()) playlistTitle = hint.title
                    if (playlistCover.isBlank() && hint.coverUrl.isNotBlank()) playlistCover = hint.coverUrl
                    if (playlistDescription.isBlank() && hint.description.isNotBlank()) playlistDescription = hint.description
                    if (hint.declaredCount > declaredTrackCount) declaredTrackCount = hint.declaredCount
                }
            }
        }

        // 4. Parse accessible HTML tracklist microdata / data-attributes if present
        if (foundTracks.isEmpty()) {
            extractFromHtmlRows(trimmed, foundTracks, seenKeys)
        }

        val normalizedTracks = foundTracks.mapIndexed { idx, track ->
            track.copy(orderIndex = idx)
        }

        val resolvedTitle = playlistTitle.ifBlank { "Amazon Music Playlist" }
        if (normalizedTracks.isEmpty()) {
            val reason = if (playlistTitle.isNotBlank() || playlistCover.isNotBlank()) {
                "Amazon Music shared preview info for \"$resolvedTitle\", but did not publicly expose its track list in accessible page metadata. Private or JavaScript-gated playlists cannot be extracted without authentication."
            } else {
                "Amazon Music did not expose public playlist metadata or tracks for this URL. Ensure the playlist is set to Public in Amazon Music before sharing."
            }
            return AmazonExtractionResult.MetadataOnlyNoTracks(
                playlistId = playlistId,
                canonicalUrl = canonicalUrl,
                title = resolvedTitle,
                coverUrl = playlistCover,
                reason = reason
            )
        }

        val extracted = AmazonExtractedPlaylist(
            playlistId = playlistId,
            canonicalUrl = canonicalUrl,
            title = resolvedTitle,
            description = playlistDescription,
            coverUrl = playlistCover.ifBlank { normalizedTracks.firstOrNull { it.coverUrl.isNotBlank() }?.coverUrl.orEmpty() },
            declaredTrackCount = maxOf(declaredTrackCount, normalizedTracks.size),
            tracks = normalizedTracks,
            extractedAtMs = System.currentTimeMillis(),
            fromCache = false
        )
        return AmazonExtractionResult.Success(extracted)
    }

    private data class JsonMetaHint(
        val title: String = "",
        val coverUrl: String = "",
        val description: String = "",
        val declaredCount: Int = 0
    )

    private fun walkJsonNode(
        node: Any?,
        depth: Int,
        outTracks: MutableList<AmazonExtractedTrack>,
        seenKeys: MutableSet<String>
    ): JsonMetaHint {
        if (node == null || depth > MAX_JSON_DEPTH) return JsonMetaHint()

        var bestTitle = ""
        var bestCover = ""
        var bestDesc = ""
        var bestCount = 0

        when (node) {
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val childHint = walkJsonNode(node.opt(i), depth + 1, outTracks, seenKeys)
                    if (bestTitle.isBlank() && childHint.title.isNotBlank()) bestTitle = childHint.title
                    if (bestCover.isBlank() && childHint.coverUrl.isNotBlank()) bestCover = childHint.coverUrl
                    if (bestDesc.isBlank() && childHint.description.isNotBlank()) bestDesc = childHint.description
                    if (childHint.declaredCount > bestCount) bestCount = childHint.declaredCount
                }
            }
            is JSONObject -> {
                val typeStr = (node.optString("@type").ifBlank {
                    node.optString("type").ifBlank { node.optString("__typename") }
                }).lowercase(Locale.ROOT)

                val isPlaylistNode = typeStr.contains("playlist") ||
                    node.has("playlistTitle") ||
                    (node.has("tracks") && (node.has("name") || node.has("title")))

                if (isPlaylistNode) {
                    val pTitle = cleanAmazonPlaylistTitle(
                        decodeHtml(
                            node.optString("playlistTitle")
                                .ifBlank { node.optString("name") }
                                .ifBlank { node.optString("title") }
                        )
                    )
                    if (pTitle.isNotBlank() && !isGenericAmazonShellTitle(pTitle)) {
                        bestTitle = pTitle
                    }
                    val pCover = extractCoverFromJsonObject(node)
                    if (pCover.isNotBlank()) bestCover = pCover
                    val pDesc = decodeHtml(node.optString("description"))
                    if (pDesc.isNotBlank()) bestDesc = pDesc
                    val count = node.optInt("numTracks", node.optInt("trackCount", 0))
                    if (count > bestCount) bestCount = count
                }

                // Detect ListItem wrapping a MusicRecording ("item": { "@type": "MusicRecording", ... })
                if (typeStr == "listitem" && node.has("item")) {
                    walkJsonNode(node.opt("item"), depth + 1, outTracks, seenKeys)
                } else {
                    tryExtractTrackFromJsonObject(node, typeStr)?.let { track ->
                        val dedupKey = if (track.id.isNotBlank() && !track.id.startsWith("amz_pos_")) {
                            track.id
                        } else {
                            "${track.title.lowercase(Locale.ROOT)}|${track.artist.lowercase(Locale.ROOT)}"
                        }
                        if (seenKeys.add(dedupKey)) {
                            outTracks.add(track.copy(orderIndex = outTracks.size))
                        }
                    }
                }

                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k == "byArtist" || k == "artist" || k == "artists" || k == "inAlbum" || k == "album") {
                        continue
                    }
                    val childHint = walkJsonNode(node.opt(k), depth + 1, outTracks, seenKeys)
                    if (bestTitle.isBlank() && childHint.title.isNotBlank()) bestTitle = childHint.title
                    if (bestCover.isBlank() && childHint.coverUrl.isNotBlank()) bestCover = childHint.coverUrl
                    if (bestDesc.isBlank() && childHint.description.isNotBlank()) bestDesc = childHint.description
                    if (childHint.declaredCount > bestCount) bestCount = childHint.declaredCount
                }
            }
        }
        return JsonMetaHint(bestTitle, bestCover, bestDesc, bestCount)
    }

    private fun tryExtractTrackFromJsonObject(obj: JSONObject, typeStr: String): AmazonExtractedTrack? {
        if (typeStr.contains("playlist") || typeStr.contains("album") && !typeStr.contains("recording")) {
            return null
        }

        val rawTitle = decodeHtml(
            obj.optString("trackName")
                .ifBlank { obj.optString("songTitle") }
                .ifBlank { obj.optString("name") }
                .ifBlank { obj.optString("title") }
        ).trim()
        if (rawTitle.isBlank() || isGenericAmazonShellTitle(rawTitle)) return null

        val rawArtist = extractArtistFromJsonObject(obj)
        if (rawArtist.isBlank()) return null

        val hasTrackSignal = typeStr.contains("musicrecording") ||
            typeStr == "track" ||
            typeStr.contains("song") ||
            obj.has("trackName") ||
            obj.has("byArtist") ||
            obj.has("inAlbum") ||
            obj.has("artistName") ||
            obj.has("durationMs") ||
            obj.has("duration") ||
            obj.has("asin")

        if (!hasTrackSignal) return null

        val albumName = extractAlbumFromJsonObject(obj).ifBlank { "Amazon Music" }
        val durationMs = parseDurationMs(obj)
        val cover = extractCoverFromJsonObject(obj)
        val id = obj.optString("asin")
            .ifBlank { obj.optString("id") }
            .ifBlank { obj.optString("@id").substringAfterLast('/') }
            .ifBlank { "amz_${rawTitle.hashCode()}_${rawArtist.hashCode()}" }

        return AmazonExtractedTrack(
            orderIndex = 0,
            id = id,
            title = rawTitle,
            artist = rawArtist,
            album = albumName,
            durationMs = durationMs,
            coverUrl = cover
        )
    }

    private fun extractArtistFromJsonObject(obj: JSONObject): String {
        val byArtist = obj.opt("byArtist") ?: obj.opt("artist") ?: obj.opt("artists")
        val resolved = when (byArtist) {
            is JSONObject -> byArtist.optString("name").ifBlank { byArtist.optString("title") }
            is JSONArray -> (0 until byArtist.length()).mapNotNull { idx ->
                when (val entry = byArtist.opt(idx)) {
                    is JSONObject -> entry.optString("name").ifBlank { entry.optString("title") }.takeIf { it.isNotBlank() }
                    is String -> entry.takeIf { it.isNotBlank() }
                    else -> null
                }
            }.joinToString(", ")
            is String -> byArtist
            else -> ""
        }
        val fallback = resolved.ifBlank {
            obj.optString("artistName")
                .ifBlank { obj.optString("primaryArtist") }
                .ifBlank { obj.optString("secondaryText") }
                .ifBlank { obj.optString("subtitle") }
        }
        return decodeHtml(fallback).trim()
    }

    private fun extractAlbumFromJsonObject(obj: JSONObject): String {
        val inAlbum = obj.opt("inAlbum") ?: obj.opt("album")
        val resolved = when (inAlbum) {
            is JSONObject -> inAlbum.optString("name").ifBlank { inAlbum.optString("title") }
            is String -> inAlbum
            else -> ""
        }
        return decodeHtml(resolved.ifBlank { obj.optString("albumName") }).trim()
    }

    private fun extractCoverFromJsonObject(obj: JSONObject): String {
        val img = obj.opt("image") ?: obj.opt("artwork") ?: obj.opt("primaryImage") ?: obj.opt("coverUrl")
        val candidate = when (img) {
            is String -> img
            is JSONObject -> img.optString("url").ifBlank { img.optString("src") }
            is JSONArray -> {
                val last = if (img.length() > 0) img.opt(img.length() - 1) else null
                when (last) {
                    is String -> last
                    is JSONObject -> last.optString("url")
                    else -> ""
                }
            }
            else -> ""
        }.ifBlank {
            obj.optString("imageUrl").ifBlank { obj.optString("thumbnailUrl") }
        }
        return normalizeCoverUrl(decodeHtml(candidate))
    }

    private fun parseDurationMs(obj: JSONObject): Long {
        val ms = obj.optLong("durationMs", -1L).takeIf { it > 0L }
            ?: obj.optLong("duration_ms", -1L).takeIf { it > 0L }
        if (ms != null) return ms

        val sec = obj.optLong("durationSeconds", -1L).takeIf { it > 0L }
        if (sec != null) return sec * 1000L

        val rawDur = obj.opt("duration") ?: return 0L
        return when (rawDur) {
            is Number -> {
                val v = rawDur.toLong()
                if (v > 2_000L) v else v * 1000L
            }
            is String -> parseIso8601DurationMs(rawDur)
            else -> 0L
        }
    }

    fun parseIso8601DurationMs(raw: String): Long {
        val s = raw.trim().uppercase(Locale.ROOT)
        if (s.isBlank()) return 0L
        s.toLongOrNull()?.let { num ->
            return if (num > 2_000L) num else num * 1000L
        }
        val match = Regex("""^PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?$""").find(s) ?: return 0L
        val hours = match.groupValues[1].toLongOrNull() ?: 0L
        val mins = match.groupValues[2].toLongOrNull() ?: 0L
        val secs = match.groupValues[3].toDoubleOrNull() ?: 0.0
        val totalSec = hours * 3600L + mins * 60L + secs
        return (totalSec * 1000.0).toLong().coerceAtLeast(0L)
    }

    private fun extractEmbeddedJsonCandidates(scriptBody: String): List<String> {
        val out = mutableListOf<String>()
        val trimmed = scriptBody.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            out.add(trimmed)
        }
        // Look for hydration assignments like window.__INITIAL_STATE__ = {...};
        val assignPatterns = listOf(
            "__NEXT_DATA__",
            "__INITIAL_STATE__",
            "amznMusic",
            "skyfire",
            "initialData"
        )
        for (marker in assignPatterns) {
            val idx = trimmed.indexOf(marker)
            if (idx >= 0) {
                val braceStart = trimmed.indexOf('{', idx)
                if (braceStart >= 0) {
                    extractBalancedJsonObject(trimmed, braceStart)?.let { out.add(it) }
                }
            }
        }
        return out
    }

    private fun extractBalancedJsonObject(text: String, startIndex: Int): String? {
        if (startIndex !in text.indices || text[startIndex] != '{') return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in startIndex until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return text.substring(startIndex, i + 1)
                        }
                    }
                }
            }
        }
        return null
    }

    private fun extractFromHtmlRows(
        html: String,
        outTracks: MutableList<AmazonExtractedTrack>,
        seenKeys: MutableSet<String>
    ) {
        DATA_ATTR_TRACK_REGEX.findAll(html).forEach { m ->
            val title = decodeHtml(m.groupValues[1]).trim()
            val artist = decodeHtml(m.groupValues[2]).trim()
            val album = decodeHtml(m.groupValues[3]).trim().ifBlank { "Amazon Music" }
            if (title.isNotBlank() && artist.isNotBlank()) {
                val key = "${title.lowercase(Locale.ROOT)}|${artist.lowercase(Locale.ROOT)}"
                if (seenKeys.add(key)) {
                    outTracks.add(
                        AmazonExtractedTrack(
                            orderIndex = outTracks.size,
                            id = "amz_pos_${outTracks.size}",
                            title = title,
                            artist = artist,
                            album = album
                        )
                    )
                }
            }
        }

        if (outTracks.isNotEmpty()) return

        MICRODATA_TRACK_BLOCK_REGEX.findAll(html).forEach { blockMatch ->
            val block = blockMatch.groupValues[1]
            val title = extractMicrodataProp(block, "name")
            val artist = extractMicrodataProp(block, "byArtist")
            val album = extractMicrodataProp(block, "inAlbum").ifBlank { "Amazon Music" }
            val durationStr = extractMicrodataProp(block, "duration")
            if (title.isNotBlank() && artist.isNotBlank()) {
                val key = "${title.lowercase(Locale.ROOT)}|${artist.lowercase(Locale.ROOT)}"
                if (seenKeys.add(key)) {
                    outTracks.add(
                        AmazonExtractedTrack(
                            orderIndex = outTracks.size,
                            id = "amz_pos_${outTracks.size}",
                            title = title,
                            artist = artist,
                            album = album,
                            durationMs = parseIso8601DurationMs(durationStr)
                        )
                    )
                }
            }
        }
    }

    private fun extractMicrodataProp(block: String, propName: String): String {
        val metaMatch = Regex(
            """itemprop\s*=\s*["']$propName["'][^>]*content\s*=\s*["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        ).find(block)
        if (metaMatch != null) return decodeHtml(metaMatch.groupValues[1]).trim()

        val tagMatch = Regex(
            """itemprop\s*=\s*["']$propName["'][^>]*>([^<]+)<""",
            RegexOption.IGNORE_CASE
        ).find(block)
        return tagMatch?.let { decodeHtml(it.groupValues[1]).trim() }.orEmpty()
    }

    private fun extractMetaTags(html: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        META_TAG_REGEX.findAll(html).forEach { match ->
            val attrs = match.groupValues[1]
            var key = ""
            var content = ""
            ATTR_REGEX.findAll(attrs).forEach { attrMatch ->
                val attrName = attrMatch.groupValues[1].lowercase(Locale.ROOT)
                val attrVal = attrMatch.groupValues[2].ifEmpty { attrMatch.groupValues[3] }
                when (attrName) {
                    "property", "name" -> key = attrVal.lowercase(Locale.ROOT)
                    "content" -> content = attrVal
                }
            }
            if (key.isNotBlank() && content.isNotBlank() && !result.containsKey(key)) {
                result[key] = content
            }
        }
        return result
    }

    private fun cleanAmazonPlaylistTitle(raw: String): String {
        return raw.trim()
            .replace(Regex("""\s+on Amazon Music$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*[|\-–]\s*Amazon Music(?:\s+Unlimited)?$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^Amazon Music\s*[-–|:]\s*""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun isGenericAmazonShellTitle(title: String): Boolean {
        val lower = title.lowercase(Locale.ROOT).trim()
        return lower == "amazon music" ||
            lower == "amazon music unlimited" ||
            lower == "amazon.com" ||
            lower == "sign-in" ||
            lower == "sign in"
    }

    private fun normalizeCoverUrl(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return ""
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://") -> trimmed.replaceFirst("http://", "https://")
            else -> trimmed
        }
    }

    private fun decodeHtml(value: String): String {
        if (value.isBlank()) return ""
        return value
            .replace("&quot;", "\"")
            .replace("&#34;", "\"")
            .replace("&#39;", "'")
            .replace("&#039;", "'")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("\\u0026", "&")
            .replace("\\u0027", "'")
            .trim()
    }

    private fun cacheKeyFor(canonicalUrl: String): String {
        return "amazon_meta:${canonicalUrl.lowercase(Locale.ROOT).hashCode()}"
    }

    private suspend fun loadFromRoomCache(context: Context, feedKey: String): AmazonExtractedPlaylist? {
        return runCatching {
            val entity = SpringDatabase.getInstance(context).cachedFeedDao().getFeed(feedKey) ?: return null
            val root = JSONObject(entity.songsJson)
            val arr = root.optJSONArray("tracks") ?: JSONArray()
            val tracks = (0 until arr.length()).mapNotNull { idx ->
                val obj = arr.optJSONObject(idx) ?: return@mapNotNull null
                AmazonExtractedTrack(
                    orderIndex = obj.optInt("orderIndex", idx),
                    id = obj.optString("id"),
                    title = obj.optString("title"),
                    artist = obj.optString("artist"),
                    album = obj.optString("album", "Amazon Music"),
                    durationMs = obj.optLong("durationMs", 0L),
                    coverUrl = obj.optString("coverUrl")
                )
            }
            AmazonExtractedPlaylist(
                playlistId = root.optString("playlistId"),
                canonicalUrl = root.optString("canonicalUrl"),
                title = root.optString("title"),
                description = root.optString("description"),
                coverUrl = root.optString("coverUrl"),
                declaredTrackCount = root.optInt("declaredTrackCount", tracks.size),
                tracks = tracks,
                extractedAtMs = entity.updatedAt,
                fromCache = true
            )
        }.onFailure {
            Log.w(TAG, "Failed reading cached Amazon playlist metadata: ${it.message}")
        }.getOrNull()
    }

    private suspend fun saveToRoomCache(
        context: Context,
        feedKey: String,
        playlist: AmazonExtractedPlaylist
    ) {
        runCatching {
            val arr = JSONArray()
            playlist.tracks.forEach { t ->
                arr.put(
                    JSONObject().apply {
                        put("orderIndex", t.orderIndex)
                        put("id", t.id)
                        put("title", t.title)
                        put("artist", t.artist)
                        put("album", t.album)
                        put("durationMs", t.durationMs)
                        put("coverUrl", t.coverUrl)
                    }
                )
            }
            val root = JSONObject().apply {
                put("playlistId", playlist.playlistId)
                put("canonicalUrl", playlist.canonicalUrl)
                put("title", playlist.title)
                put("description", playlist.description)
                put("coverUrl", playlist.coverUrl)
                put("declaredTrackCount", playlist.declaredTrackCount)
                put("tracks", arr)
            }
            SpringDatabase.getInstance(context).cachedFeedDao().upsertFeed(
                CachedFeedEntity(
                    feedKey = feedKey,
                    category = CATEGORY_AMAZON_META,
                    songsJson = root.toString(),
                    etag = playlist.playlistId,
                    page = 1,
                    hasMore = false,
                    updatedAt = playlist.extractedAtMs
                )
            )
        }.onFailure {
            Log.w(TAG, "Failed writing Amazon playlist cache: ${it.message}")
        }
    }
}
