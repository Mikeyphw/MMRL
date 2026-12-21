package com.dergoogler.mmrl.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.dergoogler.mmrl.R
import com.dergoogler.mmrl.app.utils.NotificationUtils
import com.dergoogler.mmrl.database.AppDatabase
import com.dergoogler.mmrl.network.NetworkPolicy
import com.dergoogler.mmrl.repository.ModulesRepository
import com.dergoogler.mmrl.repository.ModuleUpdateSelection
import com.dergoogler.mmrl.datastore.UserPreferencesRepository
import com.dergoogler.mmrl.ui.activity.MainActivity
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

@EntryPoint
@InstallIn(SingletonComponent::class)
interface ModuleRefreshEntryPoint {
    fun database(): AppDatabase
    fun localRepository(): com.dergoogler.mmrl.repository.LocalRepository
    fun modulesRepository(): ModulesRepository
    fun userPreferencesRepository(): UserPreferencesRepository
}

class ModuleRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val entry = EntryPointAccessors.fromApplication(applicationContext, ModuleRefreshEntryPoint::class.java)
        if (!entry.userPreferencesRepository().data.first().moduleServiceEnabled) return@withContext Result.success()
        val failures = entry.modulesRepository().getRepoAll(onlyEnable = true).count { it.isFailure }
        val database = entry.database()
        val policies = entry.modulesRepository().policyStore
        val pending = PendingIntent.getActivity(applicationContext, 0, Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val inventory = database.localDao().getAll().groupBy { com.dergoogler.mmrl.model.ModuleIdentity.canonical(it.id) }
        for (local in inventory.values.flatten()) {
            if (inventory[com.dergoogler.mmrl.model.ModuleIdentity.canonical(local.id)]?.size != 1) {
                NotificationManagerCompat.from(applicationContext).cancel(local.id.hashCode())
                continue
            }
            val newest = ModuleUpdateSelection.eligible(entry.localRepository(), local.toModule(), policies)
            if (newest == null || !policies.permits(local.id, newest.versionCode)) {
                NotificationManagerCompat.from(applicationContext).cancel(local.id.hashCode())
                continue
            }
            val notification = NotificationCompat.Builder(applicationContext, NotificationUtils.CHANNEL_ID_MODULE)
                .setSmallIcon(R.drawable.file_3d)
                .setContentTitle(applicationContext.getString(R.string.has_a_new_update, local.name))
                .setContentText(applicationContext.getString(R.string.update_available_from_to,
                    local.version, local.versionCode, newest.version, newest.versionCode))
                .setContentIntent(pending).setAutoCancel(true).setOnlyAlertOnce(true).build()
            policies.withPolicyLock {
                if (policies.permits(local.id, newest.versionCode)) {
                    runCatching { NotificationManagerCompat.from(applicationContext).notify(local.id.hashCode(), notification) }
                } else NotificationManagerCompat.from(applicationContext).cancel(local.id.hashCode())
            }
        }
        when {
            failures > 0 && runAttemptCount < 2 -> Result.retry()
            failures > 0 -> Result.failure()
            else -> Result.success()
        }
    }
}

/** Preserve the settings entry points; WorkManager owns execution and restores it after reboot. */
object ModuleService {
    private const val NAME = "mmrl-module-update-periodic"
    fun start(context: Context, interval: Long) {
        val request = PeriodicWorkRequestBuilder<ModuleRefreshWorker>(
            NetworkPolicy.clampRefreshIntervalHours(interval), TimeUnit.HOURS,
        ).setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }
    fun stop(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(NAME)
    }
}
