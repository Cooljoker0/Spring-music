package com.example

import android.app.Application
import android.graphics.Bitmap
import android.os.SystemClock
import coil.Coil
import coil.EventListener
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.DataSource
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.example.core.network.AdaptiveNetworkManager
import com.example.core.network.OptimizedNetworkStack
import com.example.core.perf.DataSaverPreferences
import com.example.core.perf.MusicLanguagePreferences
import com.example.core.perf.PerformanceMonitor
import com.example.data.firestore.FirestoreSyncManager
import com.example.data.local.SpringDatabase
import com.example.data.repository.MusicRepository
import com.example.data.sync.DeltaSyncScheduler
import com.example.player.PlayerManager
import com.example.ui.theme.AiThemeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SpringApplication : Application(), ImageLoaderFactory {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var database: SpringDatabase
        private set

    lateinit var firestoreSyncManager: FirestoreSyncManager
        private set

    lateinit var repository: MusicRepository
        private set

    lateinit var playerManager: PlayerManager
        private set

    override fun onCreate() {
        PerformanceMonitor.markAppCreateStart()
        super.onCreate()
        OptimizedNetworkStack.init(this)
        DataSaverPreferences.init(this)
        MusicLanguagePreferences.init(this)
        AdaptiveNetworkManager.init(this)
        AiThemeManager.init(this)

        database = SpringDatabase.getInstance(this)
        firestoreSyncManager = FirestoreSyncManager(this, database.playlistDao())
        repository = MusicRepository(database.songDao(), database.playlistDao(), this, firestoreSyncManager)
        playerManager = PlayerManager(this)

        // Defer non-essential background work & connectivity scheduling off the main startup path
        appScope.launch {
            DeltaSyncScheduler.startConnectivityObserver(this@SpringApplication)
            DeltaSyncScheduler.schedulePeriodicSync(this@SpringApplication)
        }
        PerformanceMonitor.markAppCreateEnd()
    }

    fun refreshImageLoaderConfig() {
        Coil.setImageLoader(newImageLoader())
    }

    override fun newImageLoader(): ImageLoader {
        val diskCacheBytes = DataSaverPreferences.current.imageCacheLimitMb.toLong() * 1024L * 1024L
        return ImageLoader.Builder(this)
            .okHttpClient(OptimizedNetworkStack.imageClient)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.18)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(diskCacheBytes)
                    .build()
            }
            .eventListener(object : EventListener {
                private val startTimes = java.util.concurrent.ConcurrentHashMap<ImageRequest, Long>()

                override fun onStart(request: ImageRequest) {
                    startTimes[request] = SystemClock.elapsedRealtime()
                }

                override fun onSuccess(request: ImageRequest, result: SuccessResult) {
                    val start = startTimes.remove(request) ?: return
                    val elapsed = (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
                    val estimatedBytes = if (result.dataSource == DataSource.NETWORK) {
                        val b = result.drawable
                        ((b.intrinsicWidth.coerceAtLeast(64) * b.intrinsicHeight.coerceAtLeast(64)) / 6L).coerceAtLeast(4_096L)
                    } else {
                        0L
                    }
                    PerformanceMonitor.recordArtworkLoad(elapsed, estimatedBytes)
                }

                override fun onCancel(request: ImageRequest) {
                    startTimes.remove(request)
                }

                override fun onError(request: ImageRequest, result: coil.request.ErrorResult) {
                    startTimes.remove(request)
                }
            })
            .bitmapConfig(Bitmap.Config.RGB_565)
            .respectCacheHeaders(false)
            .crossfade(160)
            .build()
    }
}
