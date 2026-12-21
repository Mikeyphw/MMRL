package com.dergoogler.mmrl.service

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.dergoogler.mmrl.datastore.UserPreferencesRepository
import com.dergoogler.mmrl.network.NetworkPolicy
import com.dergoogler.mmrl.repository.ModulesRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

@EntryPoint
@InstallIn(SingletonComponent::class)
interface RepositoryRefreshEntryPoint {
    fun modulesRepository(): ModulesRepository
    fun userPreferencesRepository(): UserPreferencesRepository
}

/** Unique, network-constrained periodic work, restored by WorkManager across process death and reboot. */
class RepositoryRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val entry = EntryPointAccessors.fromApplication(applicationContext, RepositoryRefreshEntryPoint::class.java)
        if (!entry.userPreferencesRepository().data.first().repositoryServiceEnabled) return Result.success()
        val results = entry.modulesRepository().getRepoAll(onlyEnable = true)
        val failures = results.count { it.isFailure }
        return when {
            shouldRetry(failures, runAttemptCount) -> Result.retry()
            failures > 0 -> Result.failure()
            else -> Result.success()
        }
    }

    companion object {
        const val PERIODIC_WORK = "mmrl-repository-refresh-periodic"
        internal fun shouldRetry(failures: Int, attempts: Int): Boolean = failures > 0 && attempts < 2

        fun schedule(context: Context, hours: Long) {
            val request = PeriodicWorkRequestBuilder<RepositoryRefreshWorker>(
                NetworkPolicy.clampRefreshIntervalHours(hours), TimeUnit.HOURS,
            ).setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                PERIODIC_WORK, ExistingPeriodicWorkPolicy.UPDATE, request,
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(PERIODIC_WORK)
        }
    }
}
