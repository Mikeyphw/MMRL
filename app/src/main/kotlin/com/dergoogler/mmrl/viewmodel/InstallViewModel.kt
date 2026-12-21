package com.dergoogler.mmrl.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.dergoogler.mmrl.BuildConfig
import com.dergoogler.mmrl.R
import com.dergoogler.mmrl.app.Const.CLEAR_CMD
import com.dergoogler.mmrl.app.Event
import com.dergoogler.mmrl.compat.MediaStoreCompat.copyToDir
import com.dergoogler.mmrl.compat.MediaStoreCompat.getPathForUri
import com.dergoogler.mmrl.datastore.UserPreferencesRepository
import com.dergoogler.mmrl.ext.nullable
import com.dergoogler.mmrl.ext.tmpDir
import com.dergoogler.mmrl.ext.toFormattedDateSafely
import com.dergoogler.mmrl.model.local.LocalModule
import com.dergoogler.mmrl.model.online.Blacklist
import com.dergoogler.mmrl.platform.PlatformManager
import com.dergoogler.mmrl.platform.content.BulkModule
import com.dergoogler.mmrl.platform.file.SuFile
import com.dergoogler.mmrl.platform.file.SuFile.Companion.toFormattedFileSize
import com.dergoogler.mmrl.repository.LocalRepository
import com.dergoogler.mmrl.repository.ModulesRepository
import com.topjohnwu.superuser.CallbackList
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.mmrlx.terminal.newSuperUserPty
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.time.LocalDateTime
import javax.inject.Inject

@HiltViewModel
class InstallViewModel
@Inject
constructor(
    application: Application,
    localRepository: LocalRepository,
    modulesRepository: ModulesRepository,
    userPreferencesRepository: UserPreferencesRepository,
) : TerminalViewModel(application, localRepository, modulesRepository, userPreferencesRepository) {
    val logfile get() = "Install_${LocalDateTime.now()}.log"

    init {
        Timber.d("InstallViewModel initialized")
    }

    private val stdoutCallbackList =
        object : CallbackList<String?>() {
            override fun onAddElement(msg: String?) {
                if (msg == null) return

                viewModelScope.launch {
                    log(msg)
                }
            }
        }

    private val stderrCallbackList =
        object : CallbackList<String?>() {
            override fun onAddElement(msg: String?) {
                if (msg == null) return

                viewModelScope.launch {
                    devLog(msg)
                }
            }
        }

    suspend fun installModules(uris: List<Uri>) {
        if (!platformReadyDeferred.await() || !PlatformManager.isAlive) {
            log(R.string.platform_not_alive_cannot_install)
            event = Event.FAILED
            return
        }
        val stage = withContext(Dispatchers.IO) {
            java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "install-").toFile()
        }
        try {
            val preferences = userPreferencesRepository.data.first()
            val prepared = withContext(Dispatchers.IO) {
                val job = coroutineContext
                val items = uris.mapIndexed { index, uri ->
                    val file = File(stage, "module-$index.zip")
                    checkNotNull(context.contentResolver.openInputStream(uri)) { "Cannot open selected module ZIP" }.use { input ->
                        file.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var size = 0L
                            while (true) {
                                job.ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (count == 0) continue
                                size = com.dergoogler.mmrl.network.NetworkPolicy.addReceivedBytes(size, count)
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    com.dergoogler.mmrl.github.GitHubArtifactArchivePolicy.validateModuleZip(file) { job.ensureActive() }
                    val digest = file.inputStream().use { com.dergoogler.mmrl.service.DownloadPolicy.digest(it) { job.ensureActive() } }
                    com.dergoogler.mmrl.service.DownloadStorage(context).verifyStaged(uri, digest)
                    val props = com.dergoogler.mmrl.github.GitHubArtifactArchivePolicy.moduleProperties(file)
                    val archiveId = props["id"]
                    require(archiveId != null && com.dergoogler.mmrl.model.ModuleIdentity.isSafeId(archiveId)) { "Invalid archive module ID" }
                    policyStore.requireAllowed(archiveId, props["versionCode"]?.toIntOrNull())
                    val info = checkNotNull(PlatformManager.moduleManager.getModuleInfo(file.path)) { "Cannot inspect module ZIP" }
                    policyStore.requireAllowed(archiveId, info.versionCode)
                    require(info.id.id == archiveId && com.dergoogler.mmrl.model.ModuleIdentity.isSafeId(info.id.id)) { "Invalid module ID" }
                    require(!Blacklist.blocksModule(preferences.blacklistAlerts,
                        localRepository.getAllBlacklistEntriesAsFlow().first(), info.id.id)) {
                        "Installation blocked by module blacklist"
                    }
                    Triple(uri, file, info)
                }
                require(items.isNotEmpty()) { "No module ZIPs selected" }
                require(items.map { com.dergoogler.mmrl.model.ModuleIdentity.canonical(it.third.id.id) }.distinct().size == items.size) {
                    "Duplicate module IDs in installation batch"
                }
                items
            }
            val bulk = prepared.map { BulkModule(id = it.third.id.id, name = it.third.name) }
            event = Event.LOADING
            var succeeded = true
            for ((uri, file, module) in prepared) {
                if (preferences.clearInstallTerminal && prepared.size > 1) log(CLEAR_CMD)
                if (!install(file.path, bulk, module)) {
                    succeeded = false
                    log(R.string.installation_aborted_due_to_an_error)
                    break
                }
                if (preferences.deleteZipFile) withContext(Dispatchers.IO) {
                    runCatching {
                        if (uri.scheme == "file") {
                            val path = checkNotNull(uri.path)
                            PlatformManager.fileManager.deleteOnExit(path)
                        } else context.contentResolver.delete(uri, null, null)
                    }.onFailure { Timber.w(it, "Unable to remove installed source ZIP") }
                }
            }
            event = if (succeeded) Event.SUCCEEDED else Event.FAILED
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            event = Event.FAILED
            throw cancelled
        } catch (error: Exception) {
            log(error.message ?: "Installation failed")
            event = Event.FAILED
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { stage.deleteRecursively() }
        }
    }

    private suspend fun install(
        zipPath: String,
        allBulkModulesInBatch: List<BulkModule>,
        module: LocalModule? = null,
    ): Boolean =
        withContext(Dispatchers.Default) {
            val zipFile = File(zipPath)
            val userPreferences = userPreferencesRepository.data.first()

            val installCommand = PlatformManager.moduleManager.getInstallCommand(zipPath)
            if (installCommand.isNullOrBlank()) {
                withContext(Dispatchers.Main) {
                    log("Error: Failed to get install command for ${zipFile.name}")
                }
                return@withContext false
            }

            val env = mapOf(
                "ASH_STANDALONE" to "1",
                "MMRL" to "true",
                "MMRL_VER" to BuildConfig.VERSION_NAME,
                "MMRL_VER_CODE" to BuildConfig.VERSION_CODE.toString(),
                "BULK_MODULES" to allBulkModulesInBatch.joinToString(" ") { it.id },
            )

            withContext(Dispatchers.Main) {
                log(R.string.install_view_installing, zipFile.name)
            }

            /*if (!shell.isAlive) {
                withContext(Dispatchers.Main) {
                    log("Error: Shell is not alive. Cannot execute installation.")
                }
                return@withContext false
            }*/

            val emu = emulatorReady.await()
            val moduleId = module?.id?.id ?: return@withContext false
            policyStore.withPolicyLock {
                require(!Blacklist.blocksModule(userPreferencesRepository.data.first().blacklistAlerts,
                    localRepository.getAllBlacklistEntriesAsFlow().first(), moduleId)) {
                    "Installation blocked by module blacklist"
                }
                policyStore.requireAllowed(moduleId, checkNotNull(module).versionCode)
                policyStore.requireAllowed(moduleId, com.dergoogler.mmrl.github.GitHubArtifactArchivePolicy.moduleProperties(zipFile)["versionCode"]?.toIntOrNull())
                com.dergoogler.mmrl.operation.ActiveModuleOperations.begin(context, moduleId, "install", checkNotNull(module).versionCode.toString())
            }
            var known = false
            try {
                val result = emu.newSuperUserPty(installCommand, env)
                val success = result.isSuccess
                known = success
                if (!success) {
                    withContext(Dispatchers.Main) {
                        log("Installation failed or was interrupted. Existing staged root files were preserved.")
                        result.onFailure { devLog("Shell Error: $it") }
                    }
                }
                return@withContext success
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    com.dergoogler.mmrl.operation.ActiveModuleOperations.end(context, moduleId, known)
                    runCatching { modulesRepository.getLocalAll() }.onFailure { Timber.w(it, "Install reconciliation deferred") }
                }
            }
        }

}
