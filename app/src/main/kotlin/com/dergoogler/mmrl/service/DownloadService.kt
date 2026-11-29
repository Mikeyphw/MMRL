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
import com.dergoogler.mmrl.download.DurableDownloadQueue
import com.dergoogler.mmrl.download.DownloadEntry
import com.dergoogler.mmrl.download.DownloadState
import com.dergoogler.mmrl.download.ResumableModuleTransfer
import com.dergoogler.mmrl.download.ReadTransferFailure
import com.dergoogler.mmrl.download.RestartModuleTransfer
import io.github.mikeyphw.mmrl.shared.TransferFailure
import io.github.mikeyphw.mmrl.shared.TransferRetryPolicy
import io.github.mikeyphw.mmrl.shared.RepositoryCandidate
import io.github.mikeyphw.mmrl.shared.RepositoryRedirectPolicy
import io.github.mikeyphw.mmrl.shared.ActionsCandidate
import com.dergoogler.mmrl.github.GitHubCatalogClient
import com.dergoogler.mmrl.github.GitHubSourceStore
import com.dergoogler.mmrl.github.GitHubSourceSettings
import com.dergoogler.mmrl.github.GitHubCandidateRecord
import com.dergoogler.mmrl.download.ArchiveChoiceRequired
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import java.net.URI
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
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

@AndroidEntryPoint
class DownloadService : LifecycleService() {
    @Inject lateinit var userPreferencesRepository: UserPreferencesRepository
    @Inject lateinit var activityHistoryRepository: ActivityHistoryRepository
    private data class RunningTask(val control: TransferControl, var job: Job? = null)
    private val tasks = mutableMapOf<String, RunningTask>()
    private var lastStartId = 0
    private val policy = TransferRetryPolicy(maxAttempts = 3)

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
            request?.let { id ->
                val task = tasks[id]
                if (task != null) {
                    if (task.control.cancel()) task.job?.cancel()
                } else if (listeners.containsKey(id)) pendingCancellation.add(id)
            }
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
        if (pendingCancellation.remove(request)) control.cancel()
        tasks[request] = task
        notifyProgress(request, item, null)
        task.job = lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var file: File? = null
            var error: Throwable? = null
            var activityId: String? = null
            var transfer: ResumableModuleTransfer? = null
            val store = queue(this@DownloadService)
            try {
                permits.withPermit {
                    control.check()
                    val prefs = userPreferencesRepository.data.first()
                    val target = ModuleZipTransfer.destination(Const.PUBLIC_DOWNLOADS, File(prefs.downloadPath), item.filename)
                    val targetId = DurableDownloadQueue.identity(target.path)
                    val initial = store.entry(request)
                    require(initial.target.isEmpty() || initial.target == targetId) { "Download destination changed" }
                    transfer = ResumableModuleTransfer(partialRoot(this@DownloadService), initial)
                    // Each retry has its own Activity ID, linked to the previous attempt.
                    for (attempt in 1..policy.maxAttempts) {
                        control.check()
                        val previous = store.entry(request)
                        withContext(NonCancellable) {
                            activityId = activityHistoryRepository.beginDownload(previous.activity.takeIf { it.isNotEmpty() && (attempt > 1 || listener.parentActivity() == null) } ?: listener.parentActivity())
                            change(this@DownloadService, request, setOf(DownloadState.QUEUED, DownloadState.RETRY_WAIT)) {
                                it.copy(state = DownloadState.RUNNING, attempt = attempt, activity = checkNotNull(activityId), target = targetId)
                            }
                        }
                        val id = checkNotNull(activityId)
                        try {
                            if (target.exists()) {
                                withContext(Dispatchers.IO) { validatedCandidate(request) }
                                val prior = store.snapshot().lastOrNull { it.id != request && it.state == DownloadState.SUCCEEDED &&
                                    it.source == initial.source && it.target == targetId && it.filename == initial.filename &&
                                    it.expectedSize == initial.expectedSize && it.expectedDigest == initial.expectedDigest }
                                if (prior == null || !withContext(Dispatchers.IO) { ModuleDownloadPublisher.matchesPublished(this@DownloadService, Const.PUBLIC_DOWNLOADS, target, prior.bytes, prior.digest) }) {
                                    runCatching { listener.onFileExists() }
                                    throw IOException("Destination already exists without verified source-bound receipt")
                                }
                                // Existing bytes are reused only after exact source-bound whole-file readback.
                                control.check()
                                change(this@DownloadService, request, setOf(DownloadState.RUNNING)) { it.copy(bytes = prior.bytes, digest = prior.digest) }
                                file = target
                                break
                            }
                            file = withContext(Dispatchers.IO + NonCancellable) {
                                var last = -1
                                var lastBytes = 0L
                                val stage = stageDownload(request, item, checkNotNull(transfer), control) { value, bytes ->
                                    if (bytes - lastBytes >= 1024 * 1024 || bytes < lastBytes) {
                                        lastBytes = bytes
                                        change(this@DownloadService, request, setOf(DownloadState.RUNNING)) { it.copy(bytes = bytes) }
                                    }
                                    // Restarting a representation may lower byte progress; Activity must stay monotonic.
                                    val percentage = (value * 100).toInt()
                                    if (percentage > last) {
                                        last = percentage
                                        kotlinx.coroutines.runBlocking {
                                            activityHistoryRepository.progress(id, percentage)
                                            withContext(Dispatchers.Main) {
                                                progressFlow.update { it + (item.key to value) }
                                                runCatching { listener.getProgress(value) }
                                                notifyProgress(request, item, value)
                                            }
                                        }
                                    }
                                }
                                stage.use {
                                    control.check()
                                    // Journal the proof BEFORE even a pending MediaStore row is created.
                                    change(this@DownloadService, request, setOf(DownloadState.RUNNING)) { row ->
                                        row.copy(state = DownloadState.PUBLISHING, bytes = it.identity.bytes, digest = it.identity.digest.hex)
                                    }
                                    activityHistoryRepository.downloadPublishing(id)
                                    ModuleDownloadPublisher.publish(this@DownloadService, Const.PUBLIC_DOWNLOADS, target, it, control)
                                }
                            }
                            break
                        } catch (failure: Throwable) {
                            val row = store.entry(request)
                            if (row.state == DownloadState.PUBLISHING || control.isCancelled()) throw failure
                            val retry = (failure as? ReadTransferFailure)?.let { policy.delayMillis(attempt, it.reason, it.retryAfter) }
                            withContext(Dispatchers.IO + NonCancellable) { checkNotNull(transfer).retainAfter(failure) }
                            if (retry == null) throw failure
                            withContext(NonCancellable) {
                                activityHistoryRepository.failed(id, "DOWNLOAD_FAILED")
                                activityId = null
                                change(this@DownloadService, request, setOf(DownloadState.RUNNING)) { it.copy(state = DownloadState.RETRY_WAIT) }
                            }
                            delay(retry)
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
                    try {
                        val row = store.entry(request)
                        val uncertain = row.state == DownloadState.PUBLISHING && (completed == null || terminalError != null)
                        if (id != null) {
                            if (completed != null && terminalError == null) activityHistoryRepository.success(id)
                            else if (uncertain || control.publicationStarted()) activityHistoryRepository.needsReconciliation(id)
                            else if (control.isCancelled()) activityHistoryRepository.cancelled(id)
                            else activityHistoryRepository.failed(id, "DOWNLOAD_FAILED")
                        }
                        change(this@DownloadService, request, DurableDownloadQueue.LIVE) {
                            val next = when {
                                completed != null && terminalError == null -> DownloadState.SUCCEEDED
                                uncertain || control.publicationStarted() -> DownloadState.RECONCILIATION_REQUIRED
                                control.isCancelled() -> DownloadState.CANCELLED
                                else -> DownloadState.FAILED
                            }
                            it.copy(state = next)
                        }
                        if (control.isCancelled()) withContext(Dispatchers.IO) { transfer?.discard() }
                    } catch (failure: Exception) {
                        terminalError = IOException("Download journal unavailable; result needs review", failure)
                        if (id != null) runCatching { activityHistoryRepository.needsReconciliation(id) }
                        runCatching { change(this@DownloadService, request, setOf(DownloadState.PUBLISHING)) { it.copy(state = DownloadState.RECONCILIATION_REQUIRED) } }
                    }
                    progressFlow.update { it - item.key }
                    tasks.remove(request)
                    release(request, item.key)
                    val success = completed != null && terminalError == null
                    if (success) runCatching { listener.onSuccess(requireNotNull(completed)) }
                    else if (terminalError is ArchiveChoiceRequired) runCatching { listener.onArchiveChoices((terminalError as ArchiveChoiceRequired).choices) }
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

    private fun validatedCandidate(request: String): RepositoryCandidate? = sources[request]?.let { auth ->
        val catalog = GitHubSourceStore(File(filesDir, "github-sources"))
        require(catalog.read().any { it.settings == auth.settings }) { "GitHub source configuration changed" }
        GitHubCatalogClient(auth.token).revalidate(auth.settings, auth.record).also {
            require(it.stableIdentity == auth.candidate.stableIdentity && it.expectedDigest == auth.candidate.expectedDigest && it.expectedSize == auth.candidate.expectedSize)
            require(catalog.read().any { cached -> cached.settings == auth.settings })
        }
    }

    /** Explicit bounded HTTPS redirects; credentials never follow redirects. */
    private fun stageDownload(request: String, item: TaskItem, transfer: ResumableModuleTransfer,
                              control: TransferControl, progress: (Float, Long) -> Unit): ModuleZipTransfer.Stage {
        val authorization = sources[request]
        val candidate = validatedCandidate(request)
        val initial = if (candidate is io.github.mikeyphw.mmrl.shared.ReleaseCandidate && authorization?.token != null) candidate.apiAssetUrl
            else candidate?.downloadUrl ?: item.url
        // A mismatched range can restart once, with no append and no mutation.
        repeat(2) { restart ->
            var url = initial
            try {
                for (hop in 0..3) {
                    control.check()
                    val uri = URI(url)
                    require(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null && uri.rawFragment == null && uri.port in setOf(-1, 443))
                    if (candidate != null) require(RepositoryRedirectPolicy.allow(candidate, url, hop))
                    val headers = transfer.headers(url).toMutableMap()
                    if (candidate != null && RepositoryRedirectPolicy.attachToken(candidate, url, hop)) {
                        authorization?.token?.let { headers["Authorization"] = "Bearer $it" }
                        headers["Accept"] = "application/octet-stream"
                    }
                    val call = NetworkCompat.moduleDownloadCall(url, headers, explicitRedirects = true)
                    control.attach(call::cancel)
                    val response = try { call.execute() } catch (e: java.net.SocketTimeoutException) {
                        throw ReadTransferFailure(TransferFailure.TIMEOUT)
                    } catch (e: java.net.UnknownHostException) {
                        throw ReadTransferFailure(TransferFailure.OFFLINE)
                    } catch (e: java.net.ConnectException) {
                        throw ReadTransferFailure(TransferFailure.OFFLINE)
                    }
                    response.use {
                        if (it.code in setOf(301, 302, 303, 307, 308)) {
                            require(hop < 3) { "Too many redirects" }
                            url = it.request.url.resolve(it.header("Location") ?: error("Redirect lacks location"))?.toString()
                                ?: error("Invalid redirect")
                        } else {
                            if (it.code == 429 || it.code == 503) {
                                val seconds = it.header("Retry-After")?.toLongOrNull()
                                throw ReadTransferFailure(if (it.code == 429) TransferFailure.RATE_LIMIT else TransferFailure.HTTP_TRANSIENT,
                                    seconds?.let { value -> if (value in 0..60) value * 1000 else Long.MAX_VALUE })
                            }
                            val body = it.body ?: throw IOException("Empty download response")
                            val stage = transfer.receive(url, it.code, it.header("Content-Range"), body.contentLength(),
                                it.header("Content-Encoding"), it.header("ETag"), body.byteStream(), control, progress)
                            return if (candidate is ActionsCandidate) {
                                stage.use { archive -> com.dergoogler.mmrl.download.GitHubRootArchive.materialize(archive, partialRoot(this), control, authorization?.nestedEntry) }
                            } else {
                                if (candidate != null) {
                                    try { com.dergoogler.mmrl.download.GitHubRootArchive.requireModuleRoot(stage.file) }
                                    catch (failure: Throwable) { stage.close(); throw failure }
                                }
                                stage
                            }
                        }
                    }
                }
                throw IOException("Redirect limit exceeded")
            } catch (failure: RestartModuleTransfer) {
                if (restart != 0) throw failure
            }
        }
        throw IOException("Representation restart exhausted")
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
        .setContentIntent(PendingIntent.getActivity(this, 0,
            Intent(this, com.dergoogler.mmrl.ui.activity.DownloadQueueActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))

    @SuppressLint("MissingPermission")
    private fun notify(request: String, notification: Notification) {
        val granted = !BuildCompat.atLeastT || PermissionCompat.checkPermissions(
            this, listOf(Manifest.permission.POST_NOTIFICATIONS)).allGranted
        if (granted) runCatching { NotificationManagerCompat.from(this).notify(request, 1, notification) }
    }

    @Parcelize
    data class TaskItem(val key: Int, val url: String, val filename: String, val title: String?, val desc: String?) : Parcelable

    interface IDownloadListener {
        fun parentActivity(): String? = null
        fun onAdmitted(id: String) {}
        fun getProgress(value: Float) {}
        fun onFileExists() {}
        fun onSuccess(file: File) {}
        fun onFailure(e: Throwable) {}
        fun onArchiveChoices(choices: List<String>) { onFailure(IOException("Artifact needs an explicit module selection")) }
    }

    internal data class SourceAuthorization(val candidate: RepositoryCandidate, val settings: GitHubSourceSettings,
        val record: GitHubCandidateRecord, val token: String?, val nestedEntry: String?)

    companion object {
        private const val GROUP_KEY = "DOWNLOAD_SERVICE_GROUP_KEY"
        private const val EXTRA_TASK = "com.dergoogler.mmrl.extra.TASK"
        private const val EXTRA_REQUEST = "com.dergoogler.mmrl.extra.DOWNLOAD_REQUEST"
        private const val ACTION_CANCEL = "com.dergoogler.mmrl.action.CANCEL_DOWNLOAD"
        private const val MAX_REQUESTS = 64
        private val listeners = ConcurrentHashMap<String, IDownloadListener>()
        private val keys = mutableSetOf<Int>()
        private val sources = ConcurrentHashMap<String, SourceAuthorization>()
        private val pendingCancellation = ConcurrentHashMap.newKeySet<String>()
        private val progressFlow = MutableStateFlow<Map<Int, Float>>(emptyMap())
        private val queueFlow = MutableStateFlow<List<DownloadEntry>>(emptyList())
        private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var store: DurableDownloadQueue? = null
        private val reconciliationLock = Mutex()
        private val permits = Semaphore(2)
        private fun partialRoot(context: Context) = File(context.filesDir, "module-transfer-v2")
        @Synchronized private fun queue(context: Context): DurableDownloadQueue = store ?: DurableDownloadQueue(partialRoot(context)).also {
            store = it; queueFlow.value = it.snapshot()
        }
        @Synchronized private fun change(context: Context, id: String, expected: Set<DownloadState>, transform: (DownloadEntry) -> DownloadEntry): DownloadEntry =
            queue(context).transition(id, expected, transform).also { queueFlow.value = queue(context).snapshot() }
        internal suspend fun reconcileEntry(context: Context, id: String, preferences: UserPreferencesRepository,
                                            history: ActivityHistoryRepository): Boolean = withContext(Dispatchers.IO + NonCancellable) {
            reconciliationLock.withLock {
                val row = queue(context).entry(id)
                require(row.state == DownloadState.RECONCILIATION_REQUIRED)
                val prefs = preferences.data.first()
                val target = ModuleZipTransfer.destination(Const.PUBLIC_DOWNLOADS, File(prefs.downloadPath), row.filename)
                if (DurableDownloadQueue.identity(target.path) != row.target ||
                    !ModuleDownloadPublisher.matchesPublished(context, Const.PUBLIC_DOWNLOADS, target, row.bytes, row.digest)) return@withLock false
                history.confirmRecoveredDownload(row.activity)
                change(context, id, setOf(DownloadState.RECONCILIATION_REQUIRED)) { it.copy(state = DownloadState.SUCCEEDED) }
                true
            }
        }
        internal fun entries(): Flow<List<DownloadEntry>> = queueFlow
        internal fun currentEntries(context: Context): List<DownloadEntry> = queue(context).snapshot()
        internal fun retryLegacy(context: Context, row: DownloadEntry, url: String, listener: IDownloadListener) {
            require(row.expectedDigest.isEmpty() && row.state in setOf(DownloadState.INTERRUPTED, DownloadState.FAILED, DownloadState.CANCELLED))
            require(DurableDownloadQueue.identity(url) == row.source) { "Original source identity differs" }
            start(context, TaskItem(row.key, url, row.filename, row.filename, null), listener)
        }
        internal suspend fun loadQueue(context: Context) = withContext(Dispatchers.IO) { queue(context).snapshot(); Unit }
        internal suspend fun removeEntry(context: Context, id: String) = withContext(Dispatchers.IO) {
            com.dergoogler.mmrl.review.BatchJournal.retainTransfer(context, id) { currentEntries(context) }
            synchronized(this@Companion) {
                queue(context).remove(id) { ResumableModuleTransfer(partialRoot(context), it).discard() }
                queueFlow.value = queue(context).snapshot()
            }
        }
        internal suspend fun cancelEntry(context: Context, id: String) {
            if (listeners.containsKey(id)) context.startService(Intent(context, DownloadService::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_REQUEST, id))
            else withContext(Dispatchers.IO) {
                    synchronized(this@Companion) {
                        val row = queue(context).entry(id)
                        require(row.state in setOf(DownloadState.INTERRUPTED, DownloadState.FAILED))
                        ResumableModuleTransfer(partialRoot(context), row).discard()
                        change(context, id, setOf(row.state)) { it.copy(state = DownloadState.CANCELLED) }
                    }
            }
        }
        @Synchronized private fun reserve(context: Context, item: TaskItem, listener: IDownloadListener, source: SourceAuthorization?): String {
            require(listeners.size < MAX_REQUESTS && item.key !in keys)
            val candidate = source?.candidate
            val digest = candidate?.expectedDigest?.hex.orEmpty()
            val identity = DurableDownloadQueue.identity(candidate?.let { "${it.stableIdentity}:${source?.nestedEntry.orEmpty()}" } ?: item.url)
            val row = queue(context).admit(identity, item.filename, item.key, candidate?.expectedSize ?: 0L, digest)
            check(keys.add(item.key)); listeners[row.id] = listener
            if (source != null) sources[row.id] = source
            queueFlow.value = queue(context).snapshot(); return row.id
        }
        @Synchronized private fun release(request: String, key: Int) {
            sources.remove(request)
            pendingCancellation.remove(request)
            if (listeners.remove(request) != null) keys.remove(key)
        }
        fun getProgressByKey(key: Int): Flow<Float> = progressFlow.map { it[key] ?: 0f }.distinctUntilChanged()

        fun start(context: Context, task: TaskItem, listener: IDownloadListener) = startAuthorized(context, task, listener, null)
        internal fun startCandidate(context: Context, task: TaskItem, listener: IDownloadListener, source: SourceAuthorization) {
            require(source.candidate.expectedDigest != null) { "Expected checksum is required" }
            startAuthorized(context, task, listener, source)
        }
        private fun startAuthorized(context: Context, task: TaskItem, listener: IDownloadListener, source: SourceAuthorization?) {
            val permissions = mutableListOf<String>()
            if (Build.VERSION.SDK_INT <= 29) permissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            if (BuildCompat.atLeastT) permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            PermissionCompat.requestPermissions(context, permissions) { state ->
                if (!state.allGranted) {
                    listener.onFailure(IOException("Download permission denied"))
                } else ioScope.launch {
                    var request: String? = null
                    try {
                        request = reserve(context.applicationContext, task, listener, source)
                        listener.onAdmitted(request)
                        withContext(Dispatchers.Main) {
                            ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java).putExtra(EXTRA_TASK, task)
                                .putExtra(EXTRA_REQUEST, request))
                        }
                    } catch (_: Exception) {
                        request?.let { id ->
                            runCatching { change(context, id, setOf(DownloadState.QUEUED)) { it.copy(state = DownloadState.FAILED) } }
                            release(id, task.key)
                        }
                        withContext(Dispatchers.Main) { listener.onFailure(IOException("Unable to queue download; check queue and storage")) }
                    }
                }
            }
        }
    }
}
