package com.example.data.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.workDataOf
import com.example.core.network.AdaptiveNetworkManager
import com.example.core.perf.DataSaverPreferences
import com.example.data.local.SpringDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object DeltaSyncScheduler {
    private const val PERIODIC_WORK_NAME = "spring_periodic_delta_sync"
    private const val IMMEDIATE_DELTA_WORK_NAME = "spring_immediate_delta_sync"

    private val observerStarted = AtomicBoolean(false)
    private val schedulerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun startConnectivityObserver(context: Context) {
        if (!observerStarted.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        schedulerScope.launch {
            AdaptiveNetworkManager.connectivityRestoredEvents.collectLatest {
                val db = SpringDatabase.getInstance(appContext)
                val pending = runCatching { db.cachedFeedDao().getPendingMutations() }.getOrDefault(emptyList())
                if (pending.isNotEmpty()) {
                    enqueueImmediateDeltaSync(appContext)
                }
            }
        }
    }

    fun schedulePeriodicSync(context: Context) {
        val ds = DataSaverPreferences.current
        val intervalHours = if (ds.dataSaverEnabled || ds.reduceBackgroundSync) 12L else 6L
        val requiredNetwork = if (ds.restrictMobileDataUsage) {
            NetworkType.UNMETERED
        } else {
            NetworkType.CONNECTED
        }

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(requiredNetwork)
            .setRequiresBatteryNotLow(true)
            .build()

        val request = PeriodicWorkRequestBuilder<DeltaSyncWorker>(intervalHours, TimeUnit.HOURS)
            .setConstraints(constraints)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .build()

        runCatching {
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }
    }

    fun enqueueImmediateDeltaSync(context: Context) {
        val ds = DataSaverPreferences.current
        val requiredNetwork = if (ds.restrictMobileDataUsage) {
            NetworkType.UNMETERED
        } else {
            NetworkType.CONNECTED
        }

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(requiredNetwork)
            .build()

        val request = OneTimeWorkRequestBuilder<DeltaSyncWorker>()
            .setConstraints(constraints)
            .setInputData(workDataOf(DeltaSyncWorker.KEY_FORCE_DELTA_ONLY to true))
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                15_000L,
                TimeUnit.MILLISECONDS
            )
            .build()

        runCatching {
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                IMMEDIATE_DELTA_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
