package com.dergoogler.mmrl.service

import android.Manifest
import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.core.net.toUri
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.dergoogler.mmrl.App
import com.dergoogler.mmrl.app.Const
import com.dergoogler.mmrl.compat.PermissionCompat
import com.dergoogler.mmrl.model.online.VersionItem
import com.dergoogler.mmrl.network.NetworkPolicy
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** API for module downloads. WorkManager owns durable requests, not an Activity or service instance. */
object DownloadService {
    data class TaskItem(
        val key: String,
        val url: String,
        val filename: String,
        val title: String?,
        val desc: String?,
        val sourceUrl: String? = null,
        val sourceProvenance: String? = null,
        val expectedModuleId: String? = null,
        val expectedVersionCode: Int? = null,
    )

    private val enqueueLock = Mutex()
    private fun tag(key: String) = "mmrl-download:$key"

    fun key(item: VersionItem?, moduleId: String): String = if (item == null) "none" else DownloadPolicy.identity(
        moduleId, item.repoUrl, item.zipUrl, item.version, item.versionCode.toString(), item.timestamp.toString(),
        item.sourceProvenance, item.size?.toString(),
    )

    suspend fun ensurePermission(context: Context) {
        if (Build.VERSION.SDK_INT >= 29) return
        val permissions = listOf(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val granted = suspendCancellableCoroutine { continuation ->
            try {
                PermissionCompat.requestPermissions(context, permissions) {
                    if (continuation.isActive) continuation.resume(it.allGranted)
                }
            } catch (error: Exception) {
                if (continuation.isActive) continuation.resume(false)
            }
        }
        check(granted) { "Storage permission required to download modules" }
    }

    /** Submit/join one immutable request, and return the actual URI only after durable publication. */
    suspend fun download(context: Context, task: TaskItem, configuredPath: String): Uri {
        val manager = WorkManager.getInstance(context.applicationContext)
        val id = withContext(Dispatchers.IO) {
            val moduleId = checkNotNull(task.expectedModuleId) { "Missing module identity" }
            com.dergoogler.mmrl.repository.ModulePolicyStore.get(context).requireAllowed(moduleId, task.expectedVersionCode)
            require(NetworkPolicy.isHttpsUrl(task.url)) { "Download requires a safe HTTPS URL" }
            val target = DownloadPolicy.destination(configuredPath, task.filename, Const.PUBLIC_DOWNLOADS)
            val identity = DownloadPolicy.identity(target.path, task.key, task.url, task.sourceUrl,
                task.sourceProvenance, task.expectedModuleId)
            enqueueLock.withLock {
                val name = "mmrl-download-request:$identity"
                // Repeated taps join the in-flight request instead of starting another transfer.
                val active = manager.getWorkInfosForUniqueWork(name).get().firstOrNull { !it.state.isFinished }
                if (active != null) return@withLock active.id
                val request = OneTimeWorkRequestBuilder<DownloadWorker>()
                    .setInputData(workDataOf(
                        "url" to task.url, "target" to target.path, "identity" to identity,
                        "source" to task.sourceUrl, "provenance" to task.sourceProvenance,
                        "module" to task.expectedModuleId, "versionCode" to task.expectedVersionCode, "title" to task.title, "description" to task.desc,
                    ))
                    .addTag(tag(task.key)).addTag(DownloadWorker.TAG)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                    .build()
                manager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request).result.get()
                request.id
            }
        }
        val result = manager.getWorkInfoByIdFlow(id).filterNotNull().first { it.state.isFinished }
        com.dergoogler.mmrl.repository.ModulePolicyStore.get(context).requireAllowed(checkNotNull(task.expectedModuleId), task.expectedVersionCode)
        return when (result.state) {
            WorkInfo.State.SUCCEEDED -> checkNotNull(result.outputData.getString("uri")).toUri()
            WorkInfo.State.CANCELLED -> throw IOException("Download cancelled")
            else -> throw IOException(result.outputData.getString("error") ?: "Download failed")
        }
    }

    fun getProgressByKey(key: String): Flow<Float> =
        WorkManager.getInstance(App.context).getWorkInfosByTagFlow(tag(key)).map { infos ->
            val active = infos.filterNot { it.state.isFinished }
            if (active.isEmpty()) 0f
            else active.map { it.progress.getFloat("progress", -1f) }.maxOrNull() ?: -1f
        }

    fun cancelByKey(key: String) {
        WorkManager.getInstance(App.context).cancelAllWorkByTag(tag(key))
    }

    /** Only clean abandoned terminal journals, never a queued/running worker's files. */
    suspend fun reconcile(context: Context) = withContext(Dispatchers.IO) {
        val storage = DownloadStorage(context.applicationContext)
        val manager = WorkManager.getInstance(context.applicationContext)
        for (id in storage.activeIds()) {
            if (id in DownloadWorker.active) continue
            val info = manager.getWorkInfoById(id).get()
            if (info == null || info.state.isFinished) {
                if (id !in DownloadWorker.active) runCatching { storage.cleanupTerminal(id) }
                    .onFailure { timber.log.Timber.w(it, "Download journal reconciliation deferred") }
            }
        }
    }
}
