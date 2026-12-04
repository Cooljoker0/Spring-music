package com.example.data.importer

import com.example.core.network.OptimizedNetworkStack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.util.Locale

enum class AmazonUrlErrorType {
    EMPTY,
    INVALID_SYNTAX,
    INSECURE_SCHEME,
    UNSUPPORTED_HOST,
    NON_PLAYLIST_URL,
    MISSING_PLAYLIST_ID
}

sealed class AmazonUrlValidationResult {
    data class Valid(
        val normalizedUrl: String,
        val originalUrl: String,
        val playlistId: String,
        val regionHost: String,
        val isUserPlaylist: Boolean,
        val isShortLink: Boolean = false
    ) : AmazonUrlValidationResult()

    data class Invalid(
        val reason: String,
        val errorType: AmazonUrlErrorType
    ) : AmazonUrlValidationResult()
}

/**
 * Validates, normalizes, and optionally expands official Amazon Music playlist sharing URLs.
 */
object AmazonPlaylistUrlValidator {

    private val URL_IN_SHARE_TEXT_REGEX = Regex("""https?://[^\s<>"'()]+""", RegexOption.IGNORE_CASE)

    private val AMAZON_MUSIC_HOST_REGEX = Regex(
        """^(?:www\.)?music\.amazon\.(?:com|co\.uk|in|de|fr|es|it|co\.jp|ca|com\.au|com\.br|com\.mx|nl|sg|ae|sa|se|pl|com\.be)$""",
        RegexOption.IGNORE_CASE
    )

    private val AMAZON_RETAIL_HOST_REGEX = Regex(
        """^(?:www\.)?amazon\.(?:com|co\.uk|in|de|fr|es|it|co\.jp|ca|com\.au|com\.br|com\.mx|nl|sg|ae|sa|se|pl|com\.be)$""",
        RegexOption.IGNORE_CASE
    )

    private val SHORT_LINK_HOSTS = setOf(
        "amzn.to",
        "www.amzn.to",
        "amzn.eu",
        "www.amzn.eu",
        "amzn.in",
        "www.amzn.in",
        "amzn.asia",
        "www.amzn.asia",
        "a.co",
        "www.a.co"
    )

    private val USER_PLAYLIST_PATH_REGEX = Regex(
        """^/(?:music/player/)?user-playlists/([A-Za-z0-9._:-]+)(?:/.*)?$"""
    )

    private val CURATED_PLAYLIST_PATH_REGEX = Regex(
        """^/(?:music/player/)?playlists/([A-Za-z0-9._:-]+)(?:/.*)?$"""
    )

    private val SHORT_PATH_REGEX = Regex("""^/[A-Za-z0-9._-]+/?$""")

    /**
     * Quick heuristic used by the unified import input to route Amazon Music URLs or share text
     * to the Amazon Music importer instead of Spotify search.
     */
    fun looksLikeAmazonInput(rawInput: String): Boolean {
        val lower = rawInput.trim().lowercase(Locale.ROOT)
        if (lower.isBlank()) return false
        if (lower.contains("music.amazon.") || lower.contains("amazon.com/music")) return true
        return SHORT_LINK_HOSTS.any { host ->
            lower.contains("://$host/") || lower.startsWith("$host/")
        }
    }

    /**
     * Extracts a clean URL string when the user pastes an Amazon Music share message containing surrounding text.
     */
    fun extractCandidateUrl(rawInput: String): String {
        val trimmed = rawInput.trim()
        val embedded = URL_IN_SHARE_TEXT_REGEX.find(trimmed)?.value
        if (!embedded.isNullOrBlank()) {
            return embedded.trimEnd('.', ',', ';', ')', ']')
        }
        val bareHostPrefix = trimmed.lowercase(Locale.ROOT)
        if ((bareHostPrefix.startsWith("music.amazon.") ||
                bareHostPrefix.startsWith("www.music.amazon.") ||
                SHORT_LINK_HOSTS.any { bareHostPrefix.startsWith("$it/") }) &&
            !bareHostPrefix.contains("://")
        ) {
            return "https://$trimmed"
        }
        return trimmed
    }

    fun validate(rawInput: String): AmazonUrlValidationResult {
        val candidate = extractCandidateUrl(rawInput)
        if (candidate.isBlank()) {
            return AmazonUrlValidationResult.Invalid(
                reason = "Please paste an Amazon Music playlist URL.",
                errorType = AmazonUrlErrorType.EMPTY
            )
        }

        val parsedUri = try {
            URI(candidate)
        } catch (_: Exception) {
            return AmazonUrlValidationResult.Invalid(
                reason = "The link format is invalid. Paste a full Amazon Music playlist share URL.",
                errorType = AmazonUrlErrorType.INVALID_SYNTAX
            )
        }

        val scheme = parsedUri.scheme?.lowercase(Locale.ROOT).orEmpty()
        if (scheme.isBlank()) {
            return AmazonUrlValidationResult.Invalid(
                reason = "Missing link scheme. Please paste a full https://music.amazon.com playlist URL.",
                errorType = AmazonUrlErrorType.INVALID_SYNTAX
            )
        }
        if (scheme != "https" && scheme != "http") {
            return AmazonUrlValidationResult.Invalid(
                reason = "Unsupported link protocol ($scheme). Only HTTPS Amazon Music playlist links are supported.",
                errorType = AmazonUrlErrorType.INSECURE_SCHEME
            )
        }

        val host = parsedUri.host?.lowercase(Locale.ROOT).orEmpty()
        if (host.isBlank()) {
            return AmazonUrlValidationResult.Invalid(
                reason = "Unable to read the website domain from this link.",
                errorType = AmazonUrlErrorType.INVALID_SYNTAX
            )
        }

        val rawPath = parsedUri.path.orEmpty()
        val path = if (rawPath.length > 1) rawPath.trimEnd('/') else rawPath

        if (host in SHORT_LINK_HOSTS) {
            val shortId = path.trim('/')
            if (!SHORT_PATH_REGEX.matches(path) || shortId.length < 3) {
                return AmazonUrlValidationResult.Invalid(
                    reason = "This Amazon short link is incomplete. Copy the full share link from Amazon Music.",
                    errorType = AmazonUrlErrorType.MISSING_PLAYLIST_ID
                )
            }
            return AmazonUrlValidationResult.Valid(
                normalizedUrl = "https://$host/$shortId",
                originalUrl = candidate,
                playlistId = shortId,
                regionHost = host,
                isUserPlaylist = false,
                isShortLink = true
            )
        }

        val isAmazonMusicHost = AMAZON_MUSIC_HOST_REGEX.matches(host)
        val isAmazonRetailMusicHost = AMAZON_RETAIL_HOST_REGEX.matches(host) &&
            path.lowercase(Locale.ROOT).startsWith("/music/")

        if (!isAmazonMusicHost && !isAmazonRetailMusicHost) {
            return AmazonUrlValidationResult.Invalid(
                reason = "Unsupported domain ($host). Paste a link from music.amazon.com or an Amazon Music share link.",
                errorType = AmazonUrlErrorType.UNSUPPORTED_HOST
            )
        }

        val lowerPath = path.lowercase(Locale.ROOT)
        when {
            lowerPath.contains("/albums/") -> {
                return AmazonUrlValidationResult.Invalid(
                    reason = "Amazon Music album links are not supported here. Please share a playlist link (/playlists/ or /user-playlists/).",
                    errorType = AmazonUrlErrorType.NON_PLAYLIST_URL
                )
            }
            lowerPath.contains("/artists/") -> {
                return AmazonUrlValidationResult.Invalid(
                    reason = "Artist links cannot be imported as playlists. Please share an Amazon Music playlist link.",
                    errorType = AmazonUrlErrorType.NON_PLAYLIST_URL
                )
            }
            lowerPath.contains("/tracks/") || lowerPath.contains("/songs/") -> {
                return AmazonUrlValidationResult.Invalid(
                    reason = "Single Amazon Music track links are not playlists. Please paste a playlist link (/playlists/ or /user-playlists/).",
                    errorType = AmazonUrlErrorType.NON_PLAYLIST_URL
                )
            }
            lowerPath.contains("/podcasts/") || lowerPath.contains("/episodes/") -> {
                return AmazonUrlValidationResult.Invalid(
                    reason = "Podcast and episode links are not supported. Please paste an Amazon Music song playlist link.",
                    errorType = AmazonUrlErrorType.NON_PLAYLIST_URL
                )
            }
            lowerPath.contains("/stations/") -> {
                return AmazonUrlValidationResult.Invalid(
                    reason = "Amazon Music radio stations have dynamic streams and cannot be imported as a fixed playlist.",
                    errorType = AmazonUrlErrorType.NON_PLAYLIST_URL
                )
            }
        }

        val userPlaylistMatch = USER_PLAYLIST_PATH_REGEX.find(path)
        val curatedPlaylistMatch = CURATED_PLAYLIST_PATH_REGEX.find(path)

        val (playlistId, isUserPlaylist) = when {
            userPlaylistMatch != null -> userPlaylistMatch.groupValues[1] to true
            curatedPlaylistMatch != null -> curatedPlaylistMatch.groupValues[1] to false
            else -> {
                val message = if (lowerPath.contains("playlist")) {
                    "Playlist ID is missing from this Amazon Music link."
                } else {
                    "This Amazon Music link does not point to a playlist. Share a playlist link containing /playlists/ or /user-playlists/."
                }
                return AmazonUrlValidationResult.Invalid(
                    reason = message,
                    errorType = if (lowerPath.contains("playlist")) {
                        AmazonUrlErrorType.MISSING_PLAYLIST_ID
                    } else {
                        AmazonUrlErrorType.NON_PLAYLIST_URL
                    }
                )
            }
        }

        if (playlistId.length < 6) {
            return AmazonUrlValidationResult.Invalid(
                reason = "The playlist identifier \"$playlistId\" is incomplete.",
                errorType = AmazonUrlErrorType.MISSING_PLAYLIST_ID
            )
        }

        val normalizedHost = if (isAmazonRetailMusicHost) {
            val suffix = host.removePrefix("www.").removePrefix("amazon.")
            "music.amazon.$suffix"
        } else {
            host.removePrefix("www.")
        }

        val segment = if (isUserPlaylist) "user-playlists" else "playlists"
        val canonicalUrl = "https://$normalizedHost/$segment/$playlistId"

        return AmazonUrlValidationResult.Valid(
            normalizedUrl = canonicalUrl,
            originalUrl = candidate,
            playlistId = playlistId,
            regionHost = normalizedHost,
            isUserPlaylist = isUserPlaylist,
            isShortLink = false
        )
    }

    /**
     * Validates an Amazon Music link and resolves official short links (amzn.to, a.co, amzn.in)
     * strictly onto validated Amazon Music playlist destinations.
     */
    suspend fun resolveAndValidate(
        rawInput: String,
        httpClient: OkHttpClient = OptimizedNetworkStack.apiClient
    ): AmazonUrlValidationResult = withContext(Dispatchers.IO) {
        val initial = validate(rawInput)
        if (initial !is AmazonUrlValidationResult.Valid || !initial.isShortLink) {
            return@withContext initial
        }

        return@withContext try {
            val req = Request.Builder()
                .url(initial.normalizedUrl)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
                )
                .get()
                .build()

            httpClient.newCall(req).execute().use { response ->
                val resolvedUrl = response.request.url.toString()
                val resolvedValidation = validate(resolvedUrl)
                if (resolvedValidation is AmazonUrlValidationResult.Valid && resolvedValidation.isShortLink) {
                    AmazonUrlValidationResult.Invalid(
                        reason = "Could not expand this Amazon short link to a playlist page. Paste the full music.amazon.com playlist URL.",
                        errorType = AmazonUrlErrorType.NON_PLAYLIST_URL
                    )
                } else {
                    resolvedValidation
                }
            }
        } catch (e: Exception) {
            AmazonUrlValidationResult.Invalid(
                reason = "Unable to expand short Amazon share link (${e.message ?: "network error"}). Try pasting the full music.amazon.com playlist URL.",
                errorType = AmazonUrlErrorType.INVALID_SYNTAX
            )
        }
    }
}
