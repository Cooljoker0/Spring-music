package com.example.core.network

import android.content.Context
import android.util.Log
import com.example.core.perf.PerformanceMonitor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import okhttp3.Cache
import okhttp3.CacheControl
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.random.Random

/**
 * Coalesces identical concurrent suspend requests so duplicate callers share one HTTP flight.
 */
class RequestDeduplicator {
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Any?>>()

    @Suppress("UNCHECKED_CAST")
    suspend fun <T> execute(key: String, block: suspend () -> T): T {
        val newDeferred = CompletableDeferred<Any?>()
        val existing = inFlight.putIfAbsent(key, newDeferred)
        if (existing != null) {
            PerformanceMonitor.recordDeduplicatedRequest()
            return existing.await() as T
        }
        return try {
            val result = block()
            newDeferred.complete(result)
            result
        } catch (t: Throwable) {
            newDeferred.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(key, newDeferred)
        }
    }
}

object OptimizedNetworkStack {
    private const val TAG = "OptimizedNetworkStack"
    private const val HTTP_CACHE_SIZE_BYTES = 24L * 1024L * 1024L // 24 MB HTTP disk cache
    private const val MAX_RETRY_ATTEMPTS = 2 // up to 3 total tries on idempotent GET/HEAD

    val deduplicator = RequestDeduplicator()

    private val sharedConnectionPool = ConnectionPool(6, 5, TimeUnit.MINUTES)

    private val apiDispatcher = Dispatcher().apply {
        maxRequests = 16
        maxRequestsPerHost = 6
    }

    private val imageDispatcher = Dispatcher().apply {
        maxRequests = 10
        maxRequestsPerHost = 3
    }

    @Volatile
    private var cacheDirRef: File? = null

    private val httpCache: Cache? by lazy {
        val dir = cacheDirRef ?: return@lazy null
        runCatching {
            val cacheFolder = File(dir, "http_api_cache").apply { mkdirs() }
            Cache(cacheFolder, HTTP_CACHE_SIZE_BYTES)
        }.getOrNull()
    }

    /**
     * Normalizes upstream HTTP caching headers on JSON/API responses so conditional ETags
     * and short-lived responses remain eligible for OkHttp disk caching & offline stale fallback.
     */
    private val cachePolicyNetworkInterceptor = Interceptor { chain ->
        val request = chain.request()
        val response = chain.proceed(request)
        if (request.method.equals("GET", ignoreCase = true) && response.isSuccessful) {
            val hasEtagOrLastMod = !response.header("ETag").isNullOrBlank() ||
                !response.header("Last-Modified").isNullOrBlank()
            val cacheControl = response.header("Cache-Control").orEmpty()
            if (cacheControl.isBlank() || cacheControl.contains("no-store", ignoreCase = true)) {
                val maxAgeSec = if (hasEtagOrLastMod) 60 else 180
                return@Interceptor response.newBuilder()
                    .removeHeader("Pragma")
                    .header("Cache-Control", "public, max-age=$maxAgeSec")
                    .build()
            }
        }
        response
    }

    /**
     * Serves cached HTTP responses immediately when offline, or falls back to stale cache
     * on transient network errors for idempotent GET requests.
     */
    private val offlineAndAdaptiveInterceptor = Interceptor { chain ->
        var request = chain.request()
        val networkStatus = AdaptiveNetworkManager.currentStatus
        val isGet = request.method.equals("GET", ignoreCase = true)

        val scopedChain = chain
            .withConnectTimeout(networkStatus.connectTimeoutMs, TimeUnit.MILLISECONDS)
            .withReadTimeout(networkStatus.readTimeoutMs, TimeUnit.MILLISECONDS)

        if (!networkStatus.isConnected && isGet) {
            val offlineRequest = request.newBuilder()
                .cacheControl(
                    CacheControl.Builder()
                        .onlyIfCached()
                        .maxStale(7, TimeUnit.DAYS)
                        .build()
                )
                .build()
            val cached = scopedChain.proceed(offlineRequest)
            if (cached.code != 504) {
                PerformanceMonitor.recordApiCall(durationMs = 0L, fromCache = true, bytesDownloaded = 0L)
                return@Interceptor cached
            }
            cached.close()
        }

        val startNs = System.nanoTime()
        var lastException: IOException? = null
        var response: Response? = null

        val maxAttempts = if (isGet || request.method.equals("HEAD", ignoreCase = true)) {
            if (!networkStatus.isConnected) 1 else (MAX_RETRY_ATTEMPTS + 1)
        } else {
            1
        }

        for (attempt in 0 until maxAttempts) {
            try {
                response?.close()
                val attemptResponse = scopedChain.proceed(request)
                val retryableHttp = attemptResponse.code == 429 ||
                    attemptResponse.code == 502 ||
                    attemptResponse.code == 503 ||
                    attemptResponse.code == 504

                if (!retryableHttp || attempt == maxAttempts - 1) {
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    val fromCache = attemptResponse.networkResponse == null && attemptResponse.cacheResponse != null
                    val rawLen = attemptResponse.body?.contentLength() ?: -1L
                    val bytes = if (rawLen >= 0L) {
                        rawLen
                    } else {
                        attemptResponse.header("Content-Length")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    }
                    PerformanceMonitor.recordApiCall(elapsedMs, fromCache, bytes)
                    return@Interceptor attemptResponse
                }

                val retryAfterSec = attemptResponse.header("Retry-After")?.toLongOrNull()
                attemptResponse.close()
                PerformanceMonitor.recordRetry()
                val waitMs = if (retryAfterSec != null && retryAfterSec in 1L..5L) {
                    retryAfterSec * 1000L
                } else {
                    backoffDelayMs(attempt)
                }
                Thread.sleep(waitMs)
            } catch (ioe: IOException) {
                lastException = ioe
                if (attempt < maxAttempts - 1) {
                    PerformanceMonitor.recordRetry()
                    try {
                        Thread.sleep(backoffDelayMs(attempt))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw ioe
                    }
                }
            }
        }

        // Last resort on transient IOException: attempt stale disk cache if available
        if (isGet) {
            val staleReq = request.newBuilder()
                .cacheControl(
                    CacheControl.Builder()
                        .onlyIfCached()
                        .maxStale(14, TimeUnit.DAYS)
                        .build()
                )
                .build()
            val staleResp = runCatching { scopedChain.proceed(staleReq) }.getOrNull()
            if (staleResp != null && staleResp.code != 504) {
                PerformanceMonitor.recordApiCall(
                    durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                    fromCache = true,
                    bytesDownloaded = 0L
                )
                return@Interceptor staleResp
            }
            staleResp?.close()
        }

        throw lastException ?: IOException("Request failed after retries")
    }

    private fun backoffDelayMs(attempt: Int): Long {
        val base = 300L * (1L shl min(attempt, 4))
        val jitter = Random.nextLong(50L, 180L)
        return base + jitter
    }

    @Synchronized
    fun init(context: Context) {
        if (cacheDirRef == null) {
            cacheDirRef = context.applicationContext.cacheDir
        }
    }

    val apiClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedConnectionPool)
            .dispatcher(apiDispatcher)
            .apply { httpCache?.let { cache(it) } }
            .addInterceptor(offlineAndAdaptiveInterceptor)
            .addNetworkInterceptor(cachePolicyNetworkInterceptor)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(22, TimeUnit.SECONDS)
            .followRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    val imageClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedConnectionPool)
            .dispatcher(imageDispatcher)
            .addInterceptor { chain ->
                val networkStatus = AdaptiveNetworkManager.currentStatus
                val req = chain.request().newBuilder()
                    .header("Accept", "image/webp,image/png,image/jpeg,*/*;q=0.8")
                    .build()
                chain
                    .withConnectTimeout(networkStatus.connectTimeoutMs, TimeUnit.MILLISECONDS)
                    .withReadTimeout(networkStatus.readTimeoutMs, TimeUnit.MILLISECONDS)
                    .proceed(req)
            }
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .followRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    val streamClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedConnectionPool)
            .connectTimeout(18, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .followRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun newUpdateClient(cookieJar: CookieJar): OkHttpClient {
        return OkHttpClient.Builder()
            .connectionPool(sharedConnectionPool)
            .cookieJar(cookieJar)
            .connectTimeout(45, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun clearHttpCache() {
        runCatching { httpCache?.evictAll() }
            .onFailure { Log.w(TAG, "Failed to evict HTTP cache: ${it.message}") }
    }

    /**
     * Suspends with exponential backoff for coroutine-level recoverable operations (e.g. ExoPlayer retries).
     */
    suspend fun awaitExponentialBackoff(attempt: Int, baseDelayMs: Long = 500L, maxDelayMs: Long = 4_000L) {
        val exp = (baseDelayMs * (1L shl min(attempt, 4))).coerceAtMost(maxDelayMs)
        val jitter = Random.nextLong(40L, 160L)
        delay(exp + jitter)
    }
}
