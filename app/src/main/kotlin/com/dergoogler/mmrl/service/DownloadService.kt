package com.dergoogler.mmrl.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Parcelable
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.dergoogler.mmrl.R
import com.dergoogler.mmrl.app.Const
import com.dergoogler.mmrl.app.utils.NotificationUtils
import com.dergoogler.mmrl.compat.NetworkCompat
import com.dergoogler.mmrl.compat.PermissionCompat
import com.dergoogler.mmrl.database.activity.ActivityHistoryRepository
import com.dergoogler.mmrl.datastore.UserPreferencesRepository
import com.dergoogler.mmrl.download.ModuleDownloadPublisher
import com.dergoogler.mmrl.download.ModuleZipTransfer
import com.dergoogler.mmrl.download.TransferControl
import com.dergoogler.mmrl.ext.parcelable
import dagger.hilt.android.AndroidEntryPoint
import dev.dergoogler.mmrl.compat.BuildCompat
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

@AndroidEntryPoint
class DownloadService : LifecycleService() {
    @Inject lateinit var userPreferencesRepository: UserPreferencesRepository
    @Inject lateinit var activityHistoryRepository: ActivityHistoryRepository
    private data class RunningTask(val control: TransferControl, var job: Job? = null, var admitted: Boolean = false)
    private val tasks = mutableMapOf<String, RunningTask>()
    private val permits = Semaphore(2)
    private var lastStartId = 0

    override fun onCreate() {
        super.onCreate()
        startForeground(NotificationUtils.NOTIFICATION_ID_DOWNLOAD, baseNotificationBuilder()
            .setContentTitle(getString(R.string.notification_name_download))
            .setSilent(true).setOngoing(true).setGroup(GROUP_KEY).setGroupSummary(true).build())
    }

    override fun onDestroy() {
        tasks.values.forEach { it.control.cancel() }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        lastStartId = startId
        val request = intent?.getStringExtra(EXTRA_REQUEST)
        if (intent?.action == ACTION_CANCEL) {
            request?.let { tasks[it]?.let { task ->
                if (task.control.cancel() && !task.admitted) task.job?.cancel()
            } }
            if (tasks.isEmpty()) stopSelfResult(lastStartId)
            return START_NOT_STICKY
        }
        val item = intent?.parcelable<TaskItem>(EXTRA_TASK)
        val listener = request?.let(listeners::get)
        if (request == null || item == null || listener == null || request in tasks) {
            if (tasks.isEmpty()) stopSelfResult(lastStartId)
            return START_NOT_STICKY
        }
        val control = TransferControl()
        val task = RunningTask(control)
        tasks[request] = task
        notifyProgress(request, item, null)
        task.job = lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var activityId: String? = null
            var file: File? = null
            var error: Throwable? = null
            try {
                withContext(NonCancellable) { activityId = activityHistoryRepository.beginDownload() }
                val id = checkNotNull(activityId)
                permits.withPermit {
                    task.admitted = true
                    control.check()
                    val prefs = userPreferencesRepository.data.first()
                    val target = ModuleZipTransfer.destination(Const.PUBLIC_DOWNLOADS, File(prefs.downloadPath), item.filename)
                    if (target.exists()) {
                        runCatching { listener.onFileExists() }
                        throw IOException("Destination already exists; remove or rename it before downloading")
                    }
                    val call = NetworkCompat.moduleDownloadCall(item.url)
                    control.attach(call::cancel)
                    // The blocking call has an explicit cancellation action and a hard timeout.
                    // Once publication begins, complete verification before recording any result.
                    file = withContext(Dispatchers.IO + NonCancellable) {
                        control.check()
                        call.execute().use { response ->
                            if (response.code != 200 || !response.request.url.isHttps ||
                                response.header("Content-Range") != null ||
                                response.header("Content-Encoding")?.equals("identity", true) == false)
                                throw IOException("Invalid module download response")
                            val body = response.body ?: throw IOException("Empty download response")
                            var last = -1
                            ModuleZipTransfer.stage(File(cacheDir, "module-transfer"), body.byteStream(),
                                body.contentLength().takeIf { it >= 0 }, control, { value ->
                                    val percentage = (value * 100).toInt()
                                    if (percentage != last) {
                                        last = percentage
                                        // Serial progress writes are ordered before terminal Activity transitions.
                                        kotlinx.coroutines.runBlocking {
                                            activityHistoryRepository.progress(id, percentage)
                                            withContext(Dispatchers.Main) {
                                                progressFlow.update { it + (item.key to value) }
                                                runCatching { listener.getProgress(value) }
                                                notifyProgress(request, item, value)
                                            }
                                        }
                                    }
                                }).use { stage ->
                                ModuleDownloadPublisher.publish(this@DownloadService, Const.PUBLIC_DOWNLOADS, target, stage, control)
                            }
                        }
                    }
                }
            } catch (failure: Throwable) {
                error = failure
            } finally {
                withContext(NonCancellable) {
                    val id = activityId
                    val completed = file
                    var terminalError = error
                    if (id != null) {
                        try {
                            if (completed != null && terminalError == null) activityHistoryRepository.success(id)
                            else if (control.publicationStarted()) activityHistoryRepository.needsReconciliation(id)
                            else if (control.isCancelled()) activityHistoryRepository.cancelled(id)
                            else activityHistoryRepository.failed(id, "DOWNLOAD_FAILED")
                        } catch (failure: Exception) {
                            // A published file with an uncommitted Activity result is not success.
                            terminalError = IOException("Activity persistence unavailable; result needs review", failure)
                            runCatching { activityHistoryRepository.needsReconciliation(id) }
                        }
                    }
                    progressFlow.update { it - item.key }
                    tasks.remove(request)
                    release(request, item.key)
                    val success = completed != null && terminalError == null
                    if (success) runCatching { listener.onSuccess(requireNotNull(completed)) }
                    else runCatching { listener.onFailure(IOException(if (control.isCancelled()) "Download cancelled" else if (control.publicationStarted()) "Download result needs review" else "Download failed")) }
                    notify(request, baseNotificationBuilder().setContentTitle(item.title).setSubText(item.desc)
                        .setContentText(getString(if (success) R.string.message_download_success else R.string.unknown_error))
                        .setSilent(success).build())
                    if (tasks.isEmpty()) stopSelfResult(lastStartId)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun notifyProgress(request: String, item: TaskItem, progress: Float?) {
        val cancel = Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL)
            .setData(Uri.parse("mmrl-download://cancel/$request")).putExtra(EXTRA_REQUEST, request)
        val action = PendingIntent.getService(this, 0, cancel, PendingIntent.FLAG_IMMUTABLE)
        notify(request, baseNotificationBuilder().setContentTitle(item.title).setSubText(item.desc)
            .setSilent(true).setOngoing(true).setGroup(GROUP_KEY)
            .setProgress(100, ((progress ?: 0f) * 100).toInt(), progress == null)
            .addAction(0, getString(android.R.string.cancel), action).build())
    }

    private fun baseNotificationBuilder() = NotificationCompat.Builder(this, NotificationUtils.CHANNEL_ID_DOWNLOAD)
        .setSmallIcon(R.drawable.launcher_outline)

    @SuppressLint("MissingPermission")
    private fun notify(request: String, notification: Notification) {
        val granted = !BuildCompat.atLeastT || PermissionCompat.checkPermissions(
            this, listOf(Manifest.permission.POST_NOTIFICATIONS)).allGranted
        if (granted) runCatching { NotificationManagerCompat.from(this).notify(request, 1, notification) }
    }

    @Parcelize
    data class TaskItem(val key: Int, val url: String, val filename: String, val title: String?, val desc: String?) : Parcelable

    interface IDownloadListener {
        fun getProgress(value: Float) {}
        fun onFileExists() {}
        fun onSuccess(file: File) {}
        fun onFailure(e: Throwable) {}
    }

    companion object {
        private const val GROUP_KEY = "DOWNLOAD_SERVICE_GROUP_KEY"
        private const val EXTRA_TASK = "com.dergoogler.mmrl.extra.TASK"
        private const val EXTRA_REQUEST = "com.dergoogler.mmrl.extra.DOWNLOAD_REQUEST"
        private const val ACTION_CANCEL = "com.dergoogler.mmrl.action.CANCEL_DOWNLOAD"
        private const val MAX_REQUESTS = 64
        private val listeners = ConcurrentHashMap<String, IDownloadListener>()
        private val keys = mutableSetOf<Int>()
        private val progressFlow = MutableStateFlow<Map<Int, Float>>(emptyMap())

        @Synchronized private fun reserve(request: String, item: TaskItem, listener: IDownloadListener): Boolean {
            if (listeners.size >= MAX_REQUESTS || !keys.add(item.key)) return false
            listeners[request] = listener
            return true
        }
        @Synchronized private fun release(request: String, key: Int) {
            if (listeners.remove(request) != null) keys.remove(key)
        }
        fun getProgressByKey(key: Int): Flow<Float> = progressFlow.map { it[key] ?: 0f }.distinctUntilChanged()

        fun start(context: Context, task: TaskItem, listener: IDownloadListener) {
            val permissions = mutableListOf<String>()
            if (Build.VERSION.SDK_INT <= 29) permissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            if (BuildCompat.atLeastT) permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            PermissionCompat.requestPermissions(context, permissions) { state ->
                if (!state.allGranted) {
                    listener.onFailure(IOException("Download permission denied"))
                } else {
                    val request = UUID.randomUUID().toString()
                    if (!reserve(request, task, listener)) listener.onFailure(IOException("Download already active or queue full"))
                    else try {
                        ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java).putExtra(EXTRA_TASK, task)
                            .putExtra(EXTRA_REQUEST, request))
                    } catch (_: Exception) {
                        release(request, task.key)
                        listener.onFailure(IOException("Unable to start download service"))
                    }
                }
            }
        }
    }
}
