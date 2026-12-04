package com.example.core.perf

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.example.data.model.Song
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

data class MusicLanguageOption(
    val id: String,
    val displayName: String,
    val subtitle: String,
    val chartQuery: String,
    val newReleaseQuery: String,
    val discoverQuery: String
)

object MusicLanguagePreferences {
    private const val PREFS_NAME = "spring_prefs"
    private const val KEY_PREFERRED_LANGUAGES = "preferred_music_languages"

    val SUPPORTED_LANGUAGES: List<MusicLanguageOption> = listOf(
        MusicLanguageOption(
            id = "hindi",
            displayName = "Hindi",
            subtitle = "Bollywood & Hindi vocals",
            chartQuery = "Top 50 Hindi Songs",
            newReleaseQuery = "Latest Hindi New Releases",
            discoverQuery = "Trending Hindi Hits"
        ),
        MusicLanguageOption(
            id = "english",
            displayName = "English",
            subtitle = "Global pop, R&B & hip-hop",
            chartQuery = "English Top 50 Global Hits",
            newReleaseQuery = "Latest English Pop New Releases",
            discoverQuery = "English Viral Pop Hits"
        ),
        MusicLanguageOption(
            id = "punjabi",
            displayName = "Punjabi",
            subtitle = "Bhangra, hip-hop & urban beats",
            chartQuery = "Top 50 Punjabi Hits",
            newReleaseQuery = "Latest Punjabi New Releases",
            discoverQuery = "Trending Punjabi Songs"
        ),
        MusicLanguageOption(
            id = "tamil",
            displayName = "Tamil",
            subtitle = "Kollywood & Tamil indie",
            chartQuery = "Tamil Top Hits",
            newReleaseQuery = "Latest Tamil New Releases",
            discoverQuery = "Trending Tamil Songs"
        ),
        MusicLanguageOption(
            id = "telugu",
            displayName = "Telugu",
            subtitle = "Tollywood & melodies",
            chartQuery = "Telugu Top Hits",
            newReleaseQuery = "Latest Telugu New Releases",
            discoverQuery = "Trending Telugu Songs"
        ),
        MusicLanguageOption(
            id = "marathi",
            displayName = "Marathi",
            subtitle = "Marathi classics & modern pop",
            chartQuery = "Marathi Top Hits",
            newReleaseQuery = "Latest Marathi New Releases",
            discoverQuery = "Trending Marathi Songs"
        ),
        MusicLanguageOption(
            id = "bengali",
            displayName = "Bengali",
            subtitle = "Bangla vocals & modern indie",
            chartQuery = "Bengali Top Hits",
            newReleaseQuery = "Latest Bengali New Releases",
            discoverQuery = "Trending Bengali Songs"
        ),
        MusicLanguageOption(
            id = "bhojpuri",
            displayName = "Bhojpuri",
            subtitle = "Bhojpuri hits & party tracks",
            chartQuery = "Bhojpuri Top Hits",
            newReleaseQuery = "Latest Bhojpuri New Releases",
            discoverQuery = "Trending Bhojpuri Songs"
        ),
        MusicLanguageOption(
            id = "haryanvi",
            displayName = "Haryanvi",
            subtitle = "Haryanvi & desi beats",
            chartQuery = "Haryanvi Top Hits",
            newReleaseQuery = "Latest Haryanvi New Releases",
            discoverQuery = "Trending Haryanvi Songs"
        ),
        MusicLanguageOption(
            id = "kannada",
            displayName = "Kannada",
            subtitle = "Sandalwood & Kannada hits",
            chartQuery = "Kannada Top Hits",
            newReleaseQuery = "Latest Kannada New Releases",
            discoverQuery = "Trending Kannada Songs"
        ),
        MusicLanguageOption(
            id = "malayalam",
            displayName = "Malayalam",
            subtitle = "Mollywood & acoustic melodies",
            chartQuery = "Malayalam Top Hits",
            newReleaseQuery = "Latest Malayalam New Releases",
            discoverQuery = "Trending Malayalam Songs"
        ),
        MusicLanguageOption(
            id = "gujarati",
            displayName = "Gujarati",
            subtitle = "Garba, folk & Gujarati pop",
            chartQuery = "Gujarati Top Hits",
            newReleaseQuery = "Latest Gujarati New Releases",
            discoverQuery = "Trending Gujarati Songs"
        )
    )

    private val SUPPORTED_BY_ID: Map<String, MusicLanguageOption> =
        SUPPORTED_LANGUAGES.associateBy { it.id }

    private val LANGUAGE_ALIASES: Map<String, String> = mapOf(
        "bollywood" to "hindi",
        "kollywood" to "tamil",
        "tollywood" to "telugu",
        "sandalwood" to "kannada",
        "mollywood" to "malayalam",
        "bangla" to "bengali"
    )

    private val QUERY_LANGUAGE_TOKENS: Set<String> =
        (SUPPORTED_BY_ID.keys + LANGUAGE_ALIASES.keys).toSet()

    @Volatile
    private var prefs: SharedPreferences? = null

    private val _selectedLanguages = MutableStateFlow<Set<String>>(emptySet())
    val selectedLanguages: StateFlow<Set<String>> = _selectedLanguages.asStateFlow()

    val current: Set<String>
        get() = _selectedLanguages.value

    fun init(context: Context) {
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        _selectedLanguages.value = readFromPrefs(sp)
    }

    fun ensureInitialized(context: Context) {
        if (prefs == null) {
            init(context)
        }
    }

    private fun readFromPrefs(sp: SharedPreferences): Set<String> {
        val raw = sp.getString(KEY_PREFERRED_LANGUAGES, "").orEmpty()
        return parseLanguageList(raw.split(","))
    }

    fun normalizeLanguage(raw: String?): String {
        val clean = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (clean.isBlank()) return ""
        return LANGUAGE_ALIASES[clean] ?: clean
    }

    fun parseLanguageList(rawList: Iterable<String>): Set<String> {
        val normalized = linkedSetOf<String>()
        for (item in rawList) {
            val lang = normalizeLanguage(item)
            if (SUPPORTED_BY_ID.containsKey(lang)) {
                normalized.add(lang)
            }
        }
        return normalized
    }

    fun setSelectedLanguages(languages: Set<String>) {
        val normalized = parseLanguageList(languages)
        _selectedLanguages.value = normalized
        prefs?.edit {
            putString(KEY_PREFERRED_LANGUAGES, normalized.joinToString(","))
        }
    }

    /**
     * Applies cloud-synced language list and returns true if the local selection changed.
     */
    fun setSelectedLanguagesFromCloud(rawLanguages: List<String>): Boolean {
        val normalized = parseLanguageList(rawLanguages)
        if (normalized == _selectedLanguages.value) return false
        setSelectedLanguages(normalized)
        return true
    }

    fun clearToAllLanguages() {
        setSelectedLanguages(emptySet())
    }

    fun isAllLanguagesSelected(selected: Set<String> = current): Boolean = selected.isEmpty()

    fun selectionSignature(selected: Set<String> = current): String {
        if (selected.isEmpty()) return "all"
        return selected.sorted().joinToString("_")
    }

    fun selectedOptions(selected: Set<String> = current): List<MusicLanguageOption> {
        if (selected.isEmpty()) return emptyList()
        return SUPPORTED_LANGUAGES.filter { selected.contains(it.id) }
    }

    fun formatSelectionSummary(selected: Set<String> = current): String {
        if (selected.isEmpty()) return "All Languages"
        val names = SUPPORTED_LANGUAGES
            .filter { selected.contains(it.id) }
            .map { it.displayName }
        return when (names.size) {
            0 -> "All Languages"
            1 -> names[0]
            2 -> "${names[0]}, ${names[1]}"
            else -> "${names[0]}, ${names[1]} +${names.size - 2} more"
        }
    }

    fun queryMentionsAnyLanguage(query: String): Boolean {
        val tokens = query.lowercase(Locale.US)
            .split(Regex("[^a-z0-9]+"))
            .filter { it.isNotBlank() }
        return tokens.any { QUERY_LANGUAGE_TOKENS.contains(it) }
    }

    fun matchesSong(
        song: Song,
        selected: Set<String> = current,
        allowUnknown: Boolean = false
    ): Boolean {
        if (selected.isEmpty()) return true
        val normalizedSongLang = normalizeLanguage(song.language)
        if (normalizedSongLang.isNotBlank()) {
            return selected.contains(normalizedSongLang)
        }
        val combinedMeta = "${song.mood} ${song.album} ${song.title}".lowercase(Locale.US)
        val tokens = combinedMeta.split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
        val mentionedSupported = tokens.mapNotNull { token ->
            val norm = normalizeLanguage(token)
            if (SUPPORTED_BY_ID.containsKey(norm)) norm else null
        }.toSet()

        if (mentionedSupported.isNotEmpty()) {
            return mentionedSupported.any { selected.contains(it) }
        }
        return allowUnknown
    }

    fun filterSongs(
        songs: List<Song>,
        selected: Set<String> = current,
        allowUnknownFallback: Boolean = true
    ): List<Song> {
        if (selected.isEmpty() || songs.isEmpty()) return songs
        val strict = songs.filter { matchesSong(it, selected, allowUnknown = false) }
        if (strict.isNotEmpty()) {
            if (strict.size >= 3 || !allowUnknownFallback) return strict
            val soft = songs.filter { matchesSong(it, selected, allowUnknown = true) }
            return soft.ifEmpty { strict }
        }
        return if (allowUnknownFallback) {
            songs.filter { matchesSong(it, selected, allowUnknown = true) }
        } else {
            emptyList()
        }
    }

    fun buildChartQueries(selected: Set<String> = current): List<String> {
        val opts = selectedOptions(selected)
        if (opts.isEmpty()) return listOf("Top 50 Global Hits", "Hindi Top 50 Hits")
        return opts.map { it.chartQuery }.take(4)
    }

    fun buildNewReleaseQueries(selected: Set<String> = current): List<String> {
        val opts = selectedOptions(selected)
        if (opts.isEmpty()) return listOf("New Releases Latest Hits 2025", "Latest Bollywood New Releases")
        return opts.map { it.newReleaseQuery }.take(4)
    }

    fun buildRecommendedFallbackQueries(selected: Set<String> = current): List<String> {
        val opts = selectedOptions(selected)
        if (opts.isEmpty()) return listOf("Today's Top Hits", "Global Top 50", "Top Trending Hits")
        val queries = mutableListOf<String>()
        opts.take(3).forEach { opt ->
            queries.add(opt.chartQuery)
            queries.add(opt.discoverQuery)
        }
        return queries.distinct()
    }

    fun buildDiscoverQueries(selected: Set<String> = current): List<String> {
        val opts = selectedOptions(selected)
        if (opts.isEmpty()) {
            return listOf("Fresh Finds Indie", "New Music Friday Global", "Emerging Artists Chill")
        }
        val queries = mutableListOf<String>()
        opts.take(3).forEach { opt ->
            queries.add(opt.newReleaseQuery)
            queries.add("${opt.displayName} Indie Fresh Hits")
        }
        return queries.distinct()
    }

    fun buildTrendingQueries(selected: Set<String> = current): List<String> {
        val opts = selectedOptions(selected)
        if (opts.isEmpty()) return listOf("Viral Hits Worldwide", "Top Trending Charts")
        return opts.take(3).map { it.discoverQuery }
    }

    fun buildHiddenGemQueries(selected: Set<String> = current): List<String> {
        val opts = selectedOptions(selected)
        if (opts.isEmpty()) {
            return listOf("Late Night Acoustic Soul", "Indie Dream Pop Chill", "Midnight Lofi Grooves")
        }
        return opts.take(3).map { "${it.displayName} Acoustic Chill Soul" }
    }

    fun buildDailyMixFallbackQueries(mixNumber: Int, daySeed: Int, selected: Set<String> = current): List<String> {
        val opts = selectedOptions(selected)
        if (opts.isEmpty()) {
            return when (mixNumber) {
                1 -> listOf("Today's Top Hits", "Global Viral Pop")
                2 -> if (daySeed % 2 == 0) listOf("Indie Acoustic Chill", "Prateek Kuhad") else listOf("Lo-Fi Chill Beats", "Acoustic Soul")
                else -> listOf("Hip Hop Workout Energy", "R&B Midnight Grooves")
            }
        }
        val opt = opts[(mixNumber - 1) % opts.size]
        return when (mixNumber) {
            1 -> listOf(opt.chartQuery, opt.discoverQuery)
            2 -> listOf("${opt.displayName} Acoustic Chill", "${opt.displayName} Romantic Soul")
            else -> listOf("${opt.displayName} Party Workout", "${opt.displayName} Midnight Vibes")
        }
    }
}
