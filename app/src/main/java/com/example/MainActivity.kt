package com.example

import android.app.SearchManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.ReportDrawnWhen
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.example.core.perf.PerformanceMonitor
import com.example.ui.MainScreen
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleMediaPlayFromSearch(intent)
        setContent {
            var homeRendered by remember { mutableStateOf(false) }
            ReportDrawnWhen { homeRendered }
            MyApplicationTheme {
                MainScreen(
                    onFirstHomeFrame = {
                        if (!homeRendered) {
                            homeRendered = true
                            PerformanceMonitor.markHomeDisplayed()
                        }
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        PerformanceMonitor.markActivityResumed()
    }

    override fun onStop() {
        super.onStop()
        PerformanceMonitor.markActivityBackgrounded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleMediaPlayFromSearch(intent)
    }

    private fun handleMediaPlayFromSearch(intent: Intent?) {
        if (intent?.action != "android.media.action.MEDIA_PLAY_FROM_SEARCH") return
        val query = intent.getStringExtra(SearchManager.QUERY)?.trim().orEmpty()
        val mediaFocus = intent.getStringExtra(android.provider.MediaStore.EXTRA_MEDIA_FOCUS).orEmpty()
        val playlistExtra = intent.getStringExtra("android.intent.extra.playlist")?.trim().orEmpty()
        val artistExtra = intent.getStringExtra(android.provider.MediaStore.EXTRA_MEDIA_ARTIST)?.trim().orEmpty()
        val effectiveQuery = when {
            query.isNotBlank() -> query
            playlistExtra.isNotBlank() -> playlistExtra
            artistExtra.isNotBlank() -> artistExtra
            else -> ""
        }
        val app = applicationContext as? SpringApplication ?: return
        lifecycleScope.launch {
            if (mediaFocus.contains("playlist", ignoreCase = true) || playlistExtra.isNotBlank()) {
                val targetName = playlistExtra.ifBlank { effectiveQuery }
                val playlists = runCatching { app.repository.getUserPlaylistsSync() }.getOrDefault(emptyList())
                val matchedPlaylist = playlists.firstOrNull {
                    it.songs.isNotEmpty() && (
                        it.title.equals(targetName, ignoreCase = true) ||
                            it.title.contains(targetName, ignoreCase = true)
                        )
                }
                if (matchedPlaylist != null) {
                    app.playerManager.playSong(matchedPlaylist.songs.first(), matchedPlaylist.songs)
                    return@launch
                }
            }
            if (effectiveQuery.isBlank()) {
                val fallback = runCatching { app.repository.getTopChartsSync() }.getOrDefault(emptyList())
                if (fallback.isNotEmpty()) {
                    app.playerManager.playSong(fallback.first(), fallback)
                }
                return@launch
            }
            val results = runCatching { app.repository.searchSongs(effectiveQuery, "Voice Search") }.getOrNull().orEmpty()
            if (results.isNotEmpty()) {
                app.playerManager.playSong(results.first(), results)
            }
        }
    }
}
