package com.example.data.importer

import com.example.core.network.AdaptiveNetworkManager
import com.example.core.network.OptimizedNetworkStack
import com.example.data.local.SongDao
import com.example.data.model.Song
import com.example.data.network.JioSaavnDirectEngine
import com.example.data.network.NetworkClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class TrackMatchState {
    PENDING,
    MATCHING,
    MATCHED,
    UNMATCHED
}

data class TrackMatchResult(
    val extractedTrack: AmazonExtractedTrack,
    val state: TrackMatchState = TrackMatchState.PENDING,
    val matchedSong: Song? = null,
    val confidenceScore: Double = 0.0,
    val matchReason: String = "",
    val failureReason: String? = null
)

fun interface TrackProviderSearchDelegate {
    suspend fun searchCandidates(query: String, relaxedPass: Boolean): List<Song>
}

/**
 * Matches extracted Amazon Music tracks against Spring Music's existing music providers
 * (JioSaavn Direct, Spring REST API, and Local Library) using normalized metadata scoring,
 * careful remix/version comparison, and duplicate track suppression.
 */
class PlaylistTrackMatcher(
    private val songDao: SongDao? = null,
    private val searchDelegate: TrackProviderSearchDelegate? = null
) {

    companion object {
        private const val MIN_MATCH_SCORE = 0.56
        private const val MIN_TITLE_SIMILARITY = 0.45

        private val VERSION_KEYWORDS = setOf(
            "remix", "acoustic", "live", "instrumental", "lofi", "slowed",
            "sped", "unplugged", "cover", "karaoke", "vip", "mashup",
            "8d", "radio", "club", "extended", "reprise", "version", "mix"
        )

        private val STRICT_VARIANT_PENALTY_TAGS = setOf(
            "remix", "cover", "karaoke", "instrumental", "8d",
            "slowed", "sped", "mashup", "lofi", "unplugged", "live"
        )

        private val NOISE_PARENTHESES_REGEX = Regex(
            """[\(\[](?:official\s*(?:audio|video|music\s*video|lyric\s*video)?|lyrics?|hd|hq|4k|explicit|clean|remastered?(?:\s*\d{2,4})?|album\s*version|single\s*version|original\s*motion\s*picture\s*soundtrack)[\)\]]""",
            RegexOption.IGNORE_CASE
        )
        private val FEATURE_SUFFIX_REGEX = Regex(
            """[\(\[]\s*(?:feat\.?|ft\.?|featuring|with)\s+[^\)\]]+[\)\]]""",
            RegexOption.IGNORE_CASE
        )
        private val INLINE_FEATURE_REGEX = Regex(
            """\s+(?:feat\.?|ft\.?|featuring)\s+.*$""",
            RegexOption.IGNORE_CASE
        )
        private val DIACRITICS_REGEX = Regex("""\p{InCombiningDiacriticalMarks}+""")
        private val NON_ALNUM_REGEX = Regex("""[^a-z0-9\s]""")
        private val MULTI_SPACE_REGEX = Regex("""\s+""")
    }

    suspend fun matchTrack(
        track: AmazonExtractedTrack,
        excludedSongIds: Set<String> = emptySet(),
        excludedTitleArtistKeys: Set<String> = emptySet(),
        relaxedPass: Boolean = false
    ): TrackMatchResult = withContext(Dispatchers.IO) {
        val coreTitle = stripNoise(track.title)
        val primaryArtist = extractPrimaryArtist(track.artist)
        val isOffline = !AdaptiveNetworkManager.currentStatus.isConnected

        val queries = buildList {
            if (primaryArtist.isNotBlank()) {
                add("$coreTitle $primaryArtist")
            }
            if (coreTitle.isNotBlank() && (!isOffline || relaxedPass)) {
                val baseWithoutParens = coreTitle.replace(Regex("""[\(\[][^\)\]]+[\)\]]"""), "").trim()
                if (baseWithoutParens.isNotBlank() && !baseWithoutParens.equals(coreTitle, ignoreCase = true)) {
                    add("$baseWithoutParens $primaryArtist".trim())
                }
                if (relaxedPass) {
                    add(coreTitle)
                }
            }
        }.distinct()

        val allCandidates = mutableListOf<Song>()
        val seenCandidateIds = mutableSetOf<String>()

        // Always check local downloaded/saved library first (instant & offline-capable)
        for (local in searchLocalLibrary(track)) {
            if (seenCandidateIds.add(local.id)) {
                allCandidates.add(local)
            }
        }

        if (!isOffline || searchDelegate != null) {
            for ((idx, query) in queries.withIndex()) {
                val batch = queryProviders(query, relaxedPass = relaxedPass || idx > 0)
                for (c in batch) {
                    if (c.audioUrl.isNotBlank() && seenCandidateIds.add(c.id)) {
                        allCandidates.add(c)
                    }
                }
                // Stop issuing extra queries early if a high-confidence match is already present
                val earlyBest = scoreAndSelectBest(track, allCandidates, excludedSongIds, excludedTitleArtistKeys)
                if (earlyBest != null && earlyBest.second >= 0.84) {
                    break
                }
            }
        }

        val best = scoreAndSelectBest(track, allCandidates, excludedSongIds, excludedTitleArtistKeys)
        if (best != null) {
            val (song, score, reason) = best
            return@withContext TrackMatchResult(
                extractedTrack = track,
                state = TrackMatchState.MATCHED,
                matchedSong = song,
                confidenceScore = score,
                matchReason = reason,
                failureReason = null
            )
        }

        val failureMsg = when {
            isOffline -> "Offline — local library match not found"
            allCandidates.isEmpty() -> "Not found in Spring Music catalog"
            else -> "Closest results differed too much from original title, artist, or version"
        }

        TrackMatchResult(
            extractedTrack = track,
            state = TrackMatchState.UNMATCHED,
            matchedSong = null,
            confidenceScore = 0.0,
            matchReason = "",
            failureReason = failureMsg
        )
    }

    private suspend fun searchLocalLibrary(track: AmazonExtractedTrack): List<Song> {
        val dao = songDao ?: return emptyList()
        val normTitle = normalizeText(stripNoise(track.title))
        if (normTitle.isBlank()) return emptyList()

        val allSaved = runCatching {
            (dao.getDownloadsSync() + dao.getFavoritesSync() + dao.getRecentlyPlayedSync())
                .distinctBy { it.id }
                .map { it.toSong() }
        }.getOrDefault(emptyList())

        return allSaved.filter { song ->
            song.effectivePlayableUri.isNotBlank() &&
                normalizeText(stripNoise(song.title)).contains(normTitle.take(8))
        }
    }

    private suspend fun queryProviders(query: String, relaxedPass: Boolean): List<Song> {
        val delegate = searchDelegate
        if (delegate != null) {
            return runCatching { delegate.searchCandidates(query, relaxedPass) }.getOrDefault(emptyList())
        }

        val candidates = mutableListOf<Song>()
        val limit = if (AdaptiveNetworkManager.currentStatus.tier.name == "SLOW") 6 else 10

        var attempt = 0
        while (attempt < 2) {
            try {
                val direct = JioSaavnDirectEngine.searchSongs(
                    query = query,
                    moodTag = "Amazon Import",
                    limit = limit,
                    page = 1
                )
                candidates.addAll(direct)
                break
            } catch (_: Exception) {
                attempt++
                if (attempt < 2) {
                    OptimizedNetworkStack.awaitExponentialBackoff(attempt - 1, baseDelayMs = 250L, maxDelayMs = 900L)
                }
            }
        }

        if (candidates.isEmpty() || relaxedPass) {
            runCatching {
                val resp = NetworkClient.apiService.searchSongs(query, page = 1, limit = limit)
                val mapped = resp.data?.results?.map { dto ->
                    NetworkClient.mapSongDtoToDomain(dto, "Amazon Import")
                }.orEmpty()
                candidates.addAll(mapped)
            }
        }

        return candidates.distinctBy { it.id }
    }

    internal fun scoreAndSelectBest(
        target: AmazonExtractedTrack,
        candidates: List<Song>,
        excludedSongIds: Set<String> = emptySet(),
        excludedTitleArtistKeys: Set<String> = emptySet()
    ): Triple<Song, Double, String>? {
        if (candidates.isEmpty()) return null

        var bestSong: Song? = null
        var bestScore = -1.0
        var bestReason = ""

        for (candidate in candidates) {
            if (candidate.id in excludedSongIds) continue
            val candKey = buildCanonicalTrackKey(candidate.title, candidate.artist)
            if (candKey in excludedTitleArtistKeys) continue
            if (candidate.effectivePlayableUri.isBlank()) continue

            val (score, reason) = computeMatchScore(target, candidate)
            if (score >= MIN_MATCH_SCORE && score > bestScore) {
                bestScore = score
                bestSong = candidate
                bestReason = reason
            }
        }

        return bestSong?.let { Triple(it, bestScore, bestReason) }
    }

    internal fun computeMatchScore(target: AmazonExtractedTrack, candidate: Song): Pair<Double, String> {
        val targetCleanTitle = stripNoise(target.title)
        val candCleanTitle = stripNoise(candidate.title)

        val targetBase = removeBrackets(targetCleanTitle)
        val candBase = removeBrackets(candCleanTitle)

        val normTargetTitle = normalizeText(targetBase)
        val normCandTitle = normalizeText(candBase)
        val normTargetFull = normalizeText(targetCleanTitle)
        val normCandFull = normalizeText(candCleanTitle)

        val baseSim = max(
            stringAndTokenSimilarity(normTargetTitle, normCandTitle),
            stringAndTokenSimilarity(normTargetFull, normCandFull)
        )
        if (baseSim < MIN_TITLE_SIMILARITY) {
            return 0.0 to "Title mismatch"
        }

        val artistSim = computeArtistSimilarity(target.artist, candidate.artist)
        // Guardrail: reject same-name songs by completely different artists unless title + album strongly align
        val albumSim = computeAlbumSimilarity(target.album, candidate.album)
        if (artistSim < 0.25 && !(baseSim >= 0.92 && albumSim >= 0.70)) {
            return (baseSim * 0.35) to "Artist mismatch"
        }

        val targetVersions = extractVersionTags(target.title)
        val candVersions = extractVersionTags(candidate.title)
        val versionAdjustment = computeVersionAdjustment(targetVersions, candVersions, target.title, candidate.title)

        val durationAdjustment = computeDurationAdjustment(target.durationMs, candidate.durationMs)

        val rawScore = (baseSim * 0.54) +
            (artistSim * 0.34) +
            (albumSim * 0.06) +
            durationAdjustment +
            versionAdjustment

        val clampedScore = rawScore.coerceIn(0.0, 1.0)

        val reason = when {
            baseSim >= 0.94 && artistSim >= 0.85 && versionAdjustment >= 0.0 -> "Exact title & artist match"
            targetVersions.isNotEmpty() && versionAdjustment > 0.0 -> "Matched ${targetVersions.joinToString("/")} version"
            artistSim >= 0.75 -> "Title & primary artist match"
            else -> "Verified catalog match"
        }
        return clampedScore to reason
    }

    private fun computeVersionAdjustment(
        targetTags: Set<String>,
        candTags: Set<String>,
        rawTargetTitle: String,
        rawCandTitle: String
    ): Double {
        val targetIsOriginal = targetTags.none { it in STRICT_VARIANT_PENALTY_TAGS }
        val unwantedCandVariant = candTags.any { it in STRICT_VARIANT_PENALTY_TAGS && it !in targetTags }

        if (targetIsOriginal && unwantedCandVariant) {
            // Original track requested, candidate is Remix / Cover / Karaoke / Slowed / Instrumental
            return -0.34
        }

        if (targetTags.isNotEmpty()) {
            val overlap = targetTags.intersect(candTags)
            if (overlap.isNotEmpty()) {
                // If both specify remix, make sure different remixers don't clash completely
                val targetQual = extractRemixQualifier(rawTargetTitle)
                val candQual = extractRemixQualifier(rawCandTitle)
                if (targetQual.isNotBlank() && candQual.isNotBlank() &&
                    stringAndTokenSimilarity(targetQual, candQual) < 0.40
                ) {
                    return -0.22
                }
                return +0.08
            }
            val missingStrict = targetTags.any { it in STRICT_VARIANT_PENALTY_TAGS }
            if (missingStrict) {
                return -0.22
            }
        }

        return +0.04
    }

    private fun computeDurationAdjustment(targetMs: Long, candidateMs: Long): Double {
        if (targetMs <= 0L || candidateMs <= 0L) return 0.04
        val diffSec = abs(targetMs - candidateMs) / 1000L
        return when {
            diffSec <= 5L -> 0.08
            diffSec <= 15L -> 0.04
            diffSec <= 35L -> 0.0
            diffSec <= 60L -> -0.06
            else -> -0.14
        }
    }

    internal fun extractVersionTags(title: String): Set<String> {
        val lower = normalizeText(title)
        if (lower.isBlank()) return emptySet()
        val tokens = lower.split(" ").toSet()
        val matched = mutableSetOf<String>()
        for (kw in VERSION_KEYWORDS) {
            if (kw in tokens) matched.add(kw)
        }
        if (lower.contains("unplugged")) matched.add("unplugged")
        if (lower.contains("slowed")) matched.add("slowed")
        if (lower.contains("sped up")) matched.add("sped")
        if (lower.contains("lofi") || lower.contains("lo fi")) matched.add("lofi")
        return matched
    }

    private fun extractRemixQualifier(title: String): String {
        val paren = Regex("""[\(\[]([^)\]]*(?:remix|mix|edit)[^)\]]*)[\)\]]""", RegexOption.IGNORE_CASE)
            .find(title)?.groupValues?.getOrNull(1).orEmpty()
        return normalizeText(paren)
    }

    private fun computeArtistSimilarity(targetArtist: String, candArtist: String): Double {
        val targetParts = splitArtists(targetArtist)
        val candParts = splitArtists(candArtist)
        if (targetParts.isEmpty() || candParts.isEmpty()) return 0.0

        val primaryTarget = targetParts.first()
        var bestPrimarySim = 0.0
        for (ca in candParts) {
            bestPrimarySim = max(bestPrimarySim, stringAndTokenSimilarity(primaryTarget, ca))
        }

        var pairBestSum = 0.0
        for (ta in targetParts) {
            var localBest = 0.0
            for (ca in candParts) {
                localBest = max(localBest, stringAndTokenSimilarity(ta, ca))
            }
            pairBestSum += localBest
        }
        val avgSim = pairBestSum / targetParts.size.toDouble()
        return max(bestPrimarySim * 0.70 + avgSim * 0.30, bestPrimarySim * 0.90)
    }

    private fun computeAlbumSimilarity(targetAlbum: String, candAlbum: String): Double {
        val t = normalizeText(stripNoise(targetAlbum))
        val c = normalizeText(stripNoise(candAlbum))
        if (t.isBlank() || c.isBlank()) return 0.0
        if (t in setOf("amazon music", "spring music", "single")) return 0.0
        if (c in setOf("amazon music", "spring music", "single")) return 0.0
        return stringAndTokenSimilarity(t, c)
    }

    fun buildCanonicalTrackKey(title: String, artist: String): String {
        val normTitle = normalizeText(removeBrackets(stripNoise(title)))
        val normArtist = splitArtists(artist).firstOrNull().orEmpty()
        return "$normTitle|$normArtist"
    }

    fun normalizeText(input: String): String {
        if (input.isBlank()) return ""
        val decomposed = Normalizer.normalize(input, Normalizer.Form.NFKD)
        val withoutDiacritics = DIACRITICS_REGEX.replace(decomposed, "")
        val lowered = withoutDiacritics
            .lowercase(Locale.ROOT)
            .replace("&", " and ")
            .replace("'", "")
            .replace("’", "")
        val alnum = NON_ALNUM_REGEX.replace(lowered, " ")
        return MULTI_SPACE_REGEX.replace(alnum, " ").trim()
    }

    private fun stripNoise(title: String): String {
        var out = NOISE_PARENTHESES_REGEX.replace(title, " ")
        out = FEATURE_SUFFIX_REGEX.replace(out, " ")
        out = INLINE_FEATURE_REGEX.replace(out, " ")
        return MULTI_SPACE_REGEX.replace(out, " ").trim()
    }

    private fun removeBrackets(text: String): String {
        return text
            .replace(Regex("""[\(\[][^\)\]]+[\)\]]"""), " ")
            .let { MULTI_SPACE_REGEX.replace(it, " ").trim() }
    }

    private fun extractPrimaryArtist(artist: String): String {
        return artist
            .split(Regex(""",|&|\bfeat\.?\b|\bft\.?\b|\band\b|\bx\b""", RegexOption.IGNORE_CASE))
            .firstOrNull { it.isNotBlank() }
            ?.trim()
            ?: artist.trim()
    }

    private fun splitArtists(artist: String): List<String> {
        return artist
            .split(Regex(""",|&|/|\bfeat\.?\b|\bft\.?\b|\bwith\b""", RegexOption.IGNORE_CASE))
            .map { normalizeText(it) }
            .filter { it.isNotBlank() }
            .distinct()
    }

    private fun stringAndTokenSimilarity(a: String, b: String): Double {
        if (a.isBlank() || b.isBlank()) return 0.0
        if (a == b) return 1.0

        val aTokens = a.split(" ").filter { it.isNotBlank() }.toSet()
        val bTokens = b.split(" ").filter { it.isNotBlank() }.toSet()
        val intersection = aTokens.intersect(bTokens).size
        val union = aTokens.union(bTokens).size.coerceAtLeast(1)
        val jaccard = intersection.toDouble() / union.toDouble()

        val levenshtein = 1.0 - (levenshteinDistance(a, b).toDouble() / max(a.length, b.length).toDouble())
        val containmentBonus = if ((a.contains(b) || b.contains(a)) && min(a.length, b.length) >= 4) 0.12 else 0.0

        return ((jaccard * 0.55) + (levenshtein * 0.45) + containmentBonus).coerceIn(0.0, 1.0)
    }

    private fun levenshteinDistance(s1: String, s2: String): Int {
        if (s1 == s2) return 0
        if (s1.isEmpty()) return s2.length
        if (s2.isEmpty()) return s1.length

        val prev = IntArray(s2.length + 1) { it }
        val curr = IntArray(s2.length + 1)

        for (i in s1.indices) {
            curr[0] = i + 1
            for (j in s2.indices) {
                val cost = if (s1[i] == s2[j]) 0 else 1
                curr[j + 1] = min(
                    min(curr[j] + 1, prev[j + 1] + 1),
                    prev[j] + cost
                )
            }
            for (k in prev.indices) {
                prev[k] = curr[k]
            }
        }
        return prev[s2.length]
    }
}
