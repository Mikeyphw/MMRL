package com.dergoogler.mmrl.viewmodel

import android.app.Application
import android.content.Context
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.CancellationException
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.dergoogler.mmrl.R
import com.dergoogler.mmrl.datastore.UserPreferencesRepository
import com.dergoogler.mmrl.model.local.BulkModule
import com.dergoogler.mmrl.model.online.VersionItem
import com.dergoogler.mmrl.repository.LocalRepository
import com.dergoogler.mmrl.repository.ModulesRepository
import com.dergoogler.mmrl.service.DownloadService
import com.dergoogler.mmrl.utils.Utils
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import javax.inject.Inject

@HiltViewModel
class BulkInstallViewModel
    @Inject
    constructor(
        application: Application,
        localRepository: LocalRepository,
        modulesRepository: ModulesRepository,
        userPreferencesRepository: UserPreferencesRepository,
    ) : MMRLViewModel(application, localRepository, modulesRepository, userPreferencesRepository) {
        private val bulkModulesFlow = MutableStateFlow(listOf<BulkModule>())
        val bulkModules get() = bulkModulesFlow.asStateFlow()

        fun addBulkModule(
            module: BulkModule,
            onSuccess: () -> Unit,
            onFailure: (error: String) -> Unit,
        ) {
            if (!policyStore.permits(module.id, module.versionItem.versionCode)) {
                onFailure("Version policy blocks ${module.name}")
                return
            }
            val currentModules = bulkModulesFlow.value
            if (currentModules.contains(module)) {
                onFailure(context.getString(R.string.bulk_install_module_already_added))
            } else {
                bulkModulesFlow.value = currentModules + module
                onSuccess()
            }
        }

        fun removeBulkModule(module: BulkModule) {
            bulkModulesFlow.value -= module
        }

        fun clearBulkModules() {
            bulkModulesFlow.value = listOf()
        }

        /**
         * Submit all items to the shared two-slot queue, not one network loop per caller.
         * Preserve input order and launch install only if every requested artifact succeeded.
         */
        private var batchActive = false

        fun downloadMultiple(
            context: Context,
            items: List<BulkModule>,
            onAllSuccess: (List<Uri>) -> Unit,
            onFailure: (Throwable) -> Unit,
        ) {
            if (batchActive) return
            batchActive = true
            viewModelScope.launch {
                try {
                    require(items.isNotEmpty()) { "No modules selected" }
                    require(items.map { com.dergoogler.mmrl.model.ModuleIdentity.canonical(it.id) }.distinct().size == items.size) { "Duplicate module IDs in batch" }
                    items.forEach { policyStore.requireAllowed(it.id, it.versionItem.versionCode) }
                    DownloadService.ensurePermission(context)
                    val path = userPreferencesRepository.data.first().downloadPath
                    val results = supervisorScope {
                        items.map { module ->
                            async {
                                val item = module.versionItem
                                try {
                                    Result.success(DownloadService.download(
                                        context,
                                        DownloadService.TaskItem(
                                            key = DownloadService.key(item, module.id),
                                            url = item.zipUrl,
                                            sourceUrl = item.repoUrl,
                                            sourceProvenance = item.sourceProvenance,
                                            expectedModuleId = module.id,
                                            expectedVersionCode = item.versionCode,
                                            filename = Utils.getFilename(module.name, item.version, item.versionCode, "zip"),
                                            title = module.name,
                                            desc = item.versionDisplay,
                                        ),
                                        path,
                                    ))
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    Result.failure<Uri>(error)
                                }
                            }
                        }.awaitAll()
                    }
                    val failures = results.mapIndexedNotNull { index, result ->
                        result.exceptionOrNull()?.let { "${items[index].name}: ${it.message ?: "Download failed"}" }
                    }
                    if (failures.isEmpty()) onAllSuccess(results.map { it.getOrThrow() })
                    else onFailure(java.io.IOException("${failures.size}/${items.size} downloads failed: ${failures.joinToString("; ")}"))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    onFailure(error)
                } finally {
                    batchActive = false
                }
            }
        }

        @Composable
        fun getProgress(item: VersionItem, moduleId: String): Float {
            val key = DownloadService.key(item, moduleId)
            val progress by androidx.compose.runtime.remember(key) { DownloadService.getProgressByKey(key) }
                .collectAsStateWithLifecycle(initialValue = 0f)

            return progress
        }
    }
