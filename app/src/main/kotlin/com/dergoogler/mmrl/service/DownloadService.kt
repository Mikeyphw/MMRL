package com.dergoogler.mmrl.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.content.Context
import android.content.ContentValues
import android.provider.MediaStore
import android.os.Environment
import java.nio.file.Files
import android.content.Intent
import android.os.Build
import android.os.Parcelable
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.dergoogler.mmrl.R
import com.dergoogler.mmrl.app.Const
import com.dergoogler.mmrl.app.utils.NotificationUtils
import com.dergoogler.mmrl.compat.MediaStoreCompat.createDownloadUri
import com.dergoogler.mmrl.network.NetworkUtils
import com.dergoogler.mmrl.github.GitHubTokenStore
import com.dergoogler.mmrl.github.GitHubArtifactArchivePolicy
import com.dergoogler.mmrl.github.GitHubSourceSpec
import com.dergoogler.mmrl.github.GitHubArtifactStrategy
import com.dergoogler.mmrl.model.ModuleIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import com.dergoogler.mmrl.compat.PermissionCompat
import com.dergoogler.mmrl.datastore.UserPreferencesRepository
import com.dergoogler.mmrl.ext.parcelable
import dagger.hilt.android.AndroidEntryPoint
import dev.dergoogler.mmrl.compat.BuildCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.parcelize.Parcelize
import timber.log.Timber
import java.io.File
import javax.inject.Inject

@AndroidEntryPoint
class DownloadService : LifecycleService() {
    @Inject lateinit var userPreferencesRepository: UserPreferencesRepository

    private val tasks = mutableListOf<TaskItem>()

    init {
        lifecycleScope.launch {
            while (isActive) {
                delay(10_000L)
                if (tasks.isEmpty()) stopSelf()
            }
        }

        progressFlow
            .drop(1)
            .sample(500)
            .flowOn(Dispatchers.IO)
            .onEach { (item, progress) ->
                if (progress != 0f) {
                    onProgressChanged(item, progress)
                }
            }.launchIn(lifecycleScope)
    }

    override fun onCreate() {
        Timber.d("onCreate")
        super.onCreate()

        setForeground()
    }

    override fun onDestroy() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)

        Timber.d("onDestroy")
        super.onDestroy()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        lifecycleScope.launch {
            val item = intent?.taskItemOrNull ?: return@launch
            val userPreferences = userPreferencesRepository.data.first()
            val downloadPath = userPreferences.downloadPath
            val file = File(downloadPath, item.filename)

            val githubSource = runCatching { GitHubSourceSpec.fromSourceUrl(item.sourceUrl) }.getOrNull()
            val githubArtifact = GitHubArtifactArchivePolicy.isActionsArtifactArchive(item.url)
            val githubDownload = githubSource != null || githubArtifact ||
                item.sourceProvenance?.startsWith("mode=") == true
            if (githubDownload && (item.filename != file.name || file.name in setOf(".", "..") ||
                    !file.canonicalFile.toPath().startsWith(Const.PUBLIC_DOWNLOADS.canonicalFile.toPath()) ||
                    tasks.any { it.filename == item.filename })) {
                listeners[item]?.onFailure(IllegalArgumentException("Unsafe or busy download destination"))
                return@launch
            }
            if (file.exists() && githubDownload) {
                // Never reuse an unqualified existing file for a GitHub source.
                listeners[item]?.onFailure(IllegalStateException("A file already exists at the download destination; choose a different name or remove it first"))
                return@launch
            }
            if (file.exists()) {
                Timber.d("File already exists: ${file.absolutePath}")
                listeners[item]?.onFileExists()
                listeners[item]?.onSuccess()
                return@launch
            }

            val listener =
                object : IDownloadListener {
                    override fun getProgress(value: Float) {
                        listeners[item]?.getProgress(value)
                        progressFlow.value = item to value
                    }

                    override fun onSuccess() {
                        listeners[item]?.onSuccess()
                        progressFlow.value = item to 0f

                        onDownloadSucceeded(item)
                        tasks.remove(item)
                    }

                    override fun onFailure(e: Throwable) {
                        listeners[item]?.onFailure(e)
                        progressFlow.value = item to 0f

                        Timber.e(e)
                        onDownloadFailed(item, e.message)
                        tasks.remove(item)
                    }
                }

            if (githubDownload) {
                tasks.add(item)
                try {
                    val token = GitHubTokenStore(this@DownloadService).getToken()
                    val temporary = withContext(Dispatchers.IO) {
                        java.nio.file.Files.createTempDirectory(cacheDir.toPath(), "github-download-").toFile()
                    }
                    try {
                        val archive = File(temporary, "download.zip")
                        NetworkUtils.downloader(item.url, archive.outputStream(), listener::getProgress, token).getOrThrow()
                        val prepared = withContext(Dispatchers.IO) {
                            if (githubArtifact) GitHubArtifactArchivePolicy.materializeModuleZip(
                                archive, temporary, "module", forcedStrategy = githubSource?.artifactStrategy ?: GitHubArtifactStrategy.AUTO,
                            ).file else {
                                GitHubArtifactArchivePolicy.validateModuleZip(archive)
                                archive
                            }
                        }
                        withContext(Dispatchers.IO) {
                            item.expectedModuleId?.let { expected ->
                                val actual = GitHubArtifactArchivePolicy.moduleProperties(prepared)["id"]
                                require(actual != null && ModuleIdentity.isSafeId(actual) && ModuleIdentity.matches(actual, expected)) {
                                    "Downloaded ZIP does not match the selected module identity"
                                }
                            }
                            publishVerifiedGitHubZip(prepared, file)

                        }
                        listener.onSuccess()
                    } finally {
                        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { temporary.deleteRecursively() }
                    }
                } catch (cancelled: CancellationException) {
                    tasks.remove(item)
                    throw cancelled
                } catch (error: Exception) {
                    listener.onFailure(error)
                }
                return@launch
            }

            val output =
                try {
                    val uri =
                        createDownloadUri(
                            path = file.toRelativeString(Const.PUBLIC_DOWNLOADS),
                            mimeType = "android/zip",
                        )
                    checkNotNull(contentResolver.openOutputStream(uri))
                } catch (e: Throwable) {
                    listener.onFailure(e)
                    return@launch
                }

            tasks.add(item)
            NetworkUtils
                .downloader(
                    url = item.url,
                    output = output,
                    onProgress = listener::getProgress,
                ).onSuccess {
                    listener.onSuccess()
                }.onFailure {
                    listener.onFailure(it)
                }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    /** A new GitHub module appears at the requested path only after verified content is copied. */
    private fun publishVerifiedGitHubZip(prepared: File, file: File) {
        check(!file.exists()) { "Download destination already exists" }
        if (Build.VERSION.SDK_INT >= 29) {
            val relative = Environment.DIRECTORY_DOWNLOADS + "/" +
                file.parentFile!!.toRelativeString(Const.PUBLIC_DOWNLOADS).trim('/').let { if (it.isEmpty()) "" else "$it/" }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = checkNotNull(contentResolver.insert(
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values,
            )) { "Cannot create pending download" }
            try {
                checkNotNull(contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)).use { cursor ->
                    check(cursor.moveToFirst() && cursor.getString(0) == file.name && cursor.getString(1) == relative) {
                        "Download destination collision"
                    }
                }
                checkNotNull(contentResolver.openOutputStream(uri, "w")).use { output ->
                    prepared.inputStream().use { it.copyTo(output) }
                }
                check(contentResolver.update(uri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null) == 1) { "Cannot publish download" }
            } catch (error: Throwable) {
                contentResolver.delete(uri, null, null)
                throw error
            }
        } else {
            val parent = checkNotNull(file.parentFile)
            check(parent.isDirectory || parent.mkdirs()) { "Cannot create download directory" }
            val holding = Files.createTempFile(parent.toPath(), ".mmrl-", ".tmp")
            try {
                holding.toFile().outputStream().use { output ->
                    prepared.inputStream().use { it.copyTo(output) }
                }
                Files.move(holding, file.toPath())
            } finally {
                Files.deleteIfExists(holding)
            }
        }
    }

    private fun onProgressChanged(
        item: TaskItem,
        progress: Float,
    ) {
        val notification =
            baseNotificationBuilder()
                .setContentTitle(item.title)
                .setSubText(item.desc)
                .setSilent(true)
                .setOngoing(true)
                .setGroup(GROUP_KEY)
                .setProgress(100, (progress.coerceIn(0f, 1f) * 100).toInt(), progress < 0f)
                .build()

        notify(item.key, notification)
    }

    private fun onDownloadSucceeded(item: TaskItem) {
        val notification =
            baseNotificationBuilder()
                .setContentTitle(item.title)
                .setSubText(item.desc)
                .setContentText(getString(R.string.message_download_success))
                .setSilent(true)
                .build()

        notify(item.key, notification)
    }

    private fun onDownloadFailed(
        item: TaskItem,
        message: String?,
    ) {
        val notification =
            baseNotificationBuilder()
                .setContentTitle(item.title)
                .setSubText(item.desc)
                .setContentText(message ?: getString(R.string.unknown_error))
                .build()

        notify(item.key, notification)
    }

    private fun setForeground() {
        val notification =
            baseNotificationBuilder()
                .setContentTitle(getString(R.string.notification_name_download))
                .setSilent(true)
                .setOngoing(true)
                .setGroup(GROUP_KEY)
                .setGroupSummary(true)
                .build()

        startForeground(NotificationUtils.NOTIFICATION_ID_DOWNLOAD, notification)
    }

    private fun baseNotificationBuilder() =
        NotificationCompat
            .Builder(this, NotificationUtils.CHANNEL_ID_DOWNLOAD)
            .setSmallIcon(R.drawable.launcher_outline)

    @SuppressLint("MissingPermission")
    private fun notify(
        id: Int,
        notification: Notification,
    ) {
        val granted =
            if (BuildCompat.atLeastT) {
                PermissionCompat
                    .checkPermissions(
                        this,
                        listOf(Manifest.permission.POST_NOTIFICATIONS),
                    ).allGranted
            } else {
                true
            }

        NotificationManagerCompat.from(this).apply {
            if (granted) notify(id, notification)
        }
    }

    @Parcelize
    data class TaskItem(
        val key: Int,
        val url: String,
        val filename: String,
        val title: String?,
        val desc: String?,
        val sourceUrl: String? = null,
        val sourceProvenance: String? = null,
        val expectedModuleId: String? = null,
    ) : Parcelable {
        companion object {
            fun empty() =
                TaskItem(
                    key = -1,
                    url = "",
                    filename = "",
                    title = null,
                    desc = null,
                )
        }
    }

    interface IDownloadListener {
        fun getProgress(value: Float) {}

        fun onFileExists() {}

        fun onSuccess() {}

        fun onFailure(e: Throwable) {}
    }

    companion object {
        private const val GROUP_KEY = "DOWNLOAD_SERVICE_GROUP_KEY"
        private const val EXTRA_TASK = "com.dergoogler.mmrl.extra.TASK"
        private val Intent.taskItemOrNull: TaskItem? get() = parcelable(EXTRA_TASK)

        private val listeners = hashMapOf<TaskItem, IDownloadListener>()
        private val progressFlow = MutableStateFlow(TaskItem.empty() to 0f)

        fun getProgressByKey(key: Int): Flow<Float> =
            progressFlow
                .filter { (item, _) ->
                    item.key == key
                }.map { (_, progress) ->
                    progress
                }

        fun start(
            context: Context,
            task: TaskItem,
            listener: IDownloadListener,
        ) {
            val permissions = mutableListOf<String>()
            if (Build.VERSION.SDK_INT <= 29) {
                permissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
            if (BuildCompat.atLeastT) {
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }

            PermissionCompat.requestPermissions(context, permissions) { state ->
                if (state.allGranted) {
                    val intent = Intent(context, DownloadService::class.java)
                    intent.putExtra(EXTRA_TASK, task)

                    listeners[task] = listener
                    context.startService(intent)
                }
            }
        }
    }
}
