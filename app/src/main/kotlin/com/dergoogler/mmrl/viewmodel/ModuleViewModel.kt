package com.dergoogler.mmrl.viewmodel

import android.app.Application
import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.dergoogler.mmrl.R
import com.dergoogler.mmrl.database.entity.Repo
import com.dergoogler.mmrl.database.entity.Repo.Companion.UPDATE_JSON
import com.dergoogler.mmrl.database.entity.Repo.Companion.toRepo
import com.dergoogler.mmrl.datastore.UserPreferencesRepository
import com.dergoogler.mmrl.model.json.UpdateJson
import com.dergoogler.mmrl.model.local.LocalModule
import com.dergoogler.mmrl.model.local.State
import com.dergoogler.mmrl.model.online.OnlineModule
import com.dergoogler.mmrl.model.online.OtherSources
import com.dergoogler.mmrl.model.online.TrackJson
import com.dergoogler.mmrl.model.online.VersionItem
import com.dergoogler.mmrl.model.state.OnlineState
import com.dergoogler.mmrl.model.state.OnlineState.Companion.createState
import com.dergoogler.mmrl.platform.PlatformManager
import com.dergoogler.mmrl.platform.model.ModId
import com.dergoogler.mmrl.platform.stub.IModuleOpsCallback
import com.dergoogler.mmrl.repository.LocalRepository
import com.dergoogler.mmrl.repository.ModulesRepository
import com.dergoogler.mmrl.service.DownloadService
import com.dergoogler.mmrl.utils.Utils
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File

data class ModuleOps(
    val isOpsRunning: Boolean,
    val toggle: (Boolean) -> Unit,
    val change: () -> Unit,
)

@HiltViewModel(assistedFactory = ModuleViewModel.Factory::class)
class ModuleViewModel
    @AssistedInject
    constructor(
        @Assisted val repo: Repo,
        @Assisted val module: OnlineModule,
        localRepository: LocalRepository,
        modulesRepository: ModulesRepository,
        userPreferencesRepository: UserPreferencesRepository,
        application: Application,
    ) : MMRLViewModel(
            localRepository = localRepository,
            modulesRepository = modulesRepository,
            userPreferencesRepository = userPreferencesRepository,
            application = application,
        ) {
        var installConfirm by mutableStateOf(false)
        var menuExpanded by mutableStateOf(false)
        var versionSelectBottomSheet by mutableStateOf(false)
        var viewTrackBottomSheet by mutableStateOf(false)

        val version: String
            get() =
                PlatformManager.get("") {
                    with(moduleManager) { version }
                }

        val versionCode: Int
            get() =
                PlatformManager.get(0) {
                    with(moduleManager) { versionCode }
                }

        var online: OnlineModule by mutableStateOf(OnlineModule.example())
            private set
        var selectedPolicy by mutableStateOf(policyStore.policy(module.id))
            private set
        val lastVersionItem by derivedStateOf {
            versions.asSequence().filter { (_, item) ->
                policyStore.policyError == null && selectedPolicy?.permits(item.versionCode) != false
            }.maxByOrNull { it.second.versionCode }?.second
        }
        val isEmptyAbout
            get() =
                online.homepage.orEmpty().isBlank() &&
                    online.track.source.isBlank() &&
                    online.support.orEmpty().isBlank()

        val isEmptyReadme get() = !online.hasReadme
        val readme get() = online.readme.orEmpty()
        var local: LocalModule? by mutableStateOf(null)
            private set

        private val installed get() = local?.let { com.dergoogler.mmrl.model.ModuleIdentity.matches(it.id.id, online.id) } ?: false
        var notifyUpdates by mutableStateOf(false)
            private set

        val localVersionCode
            get() =
                if (notifyUpdates && installed) local!!.versionCode else Int.MAX_VALUE
        val updatableSize by derivedStateOf {
            versions.count { it.second.versionCode > localVersionCode && selectedPolicy?.permits(it.second.versionCode) != false && policyStore.policyError == null }
        }

        val otherSources = mutableStateListOf<OtherSources>()
        val versions = mutableStateListOf<Pair<Repo, VersionItem>>()
        val tracks = mutableStateListOf<Pair<Repo, TrackJson>>()

        init {
            Timber.d("ModuleViewModel init: ${module.id}")
            loadData()
            modulesAll()
            viewModelScope.launch {
                policyStore.policies.collect {
                    selectedPolicy = it[com.dergoogler.mmrl.model.ModuleIdentity.canonical(module.id)]
                    notifyUpdates = localRepository.hasUpdatableTag(module.id) &&
                        selectedPolicy?.mode != com.dergoogler.mmrl.model.local.ModuleVersionPolicyMode.IGNORE_UPDATES
                }
            }
        }

        private fun loadData() =
            viewModelScope.launch {
                localRepository.getOnlineByIdAndUrl(module.id, repo.url).let {
                    online = it
                }

                localRepository.getLocalByIdOrNull(module.id)?.let {
                    local = it
                    notifyUpdates = localRepository.hasUpdatableTag(module.id) && selectedPolicy?.mode != com.dergoogler.mmrl.model.local.ModuleVersionPolicyMode.IGNORE_UPDATES
                }

                localRepository.getVersionByIdAndUrl(module.id, repo.url).forEach {
                    val repo = localRepository.getRepoByUrl(it.repoUrl)

                    val item = repo to it
                    val track =
                        repo to
                            localRepository
                                .getOnlineByIdAndUrl(
                                    id = online.id,
                                    repoUrl = it.repoUrl,
                                ).track

                    versions.add(item)
                    if (track !in tracks) tracks.add(track)
                }

                if (installed) {
                    UpdateJson.loadToVersionItem(local!!.updateJson)?.let {
                        versions.add(0, UPDATE_JSON.toRepo() to it)
                    }
                }
            }

        private val onlineAllFlow = MutableStateFlow(listOf<Pair<OnlineState, OnlineModule>>())
        val onlineAll get() = onlineAllFlow.asStateFlow()

        private fun modulesAll() {
            combine(
                localRepository.getOnlineAllAsFlow(duplicates = true),
                policyStore.policies,
                localRepository.getLocalAllAsFlow(),
                localRepository.getUpdatableTagsAsFlow(),
            ) { list, policies, inventory, tags ->
                val locals = inventory.groupBy { com.dergoogler.mmrl.model.ModuleIdentity.canonical(it.id.id) }
                val ignored = tags.filterNot { it.updatable }.map { com.dergoogler.mmrl.model.ModuleIdentity.canonical(it.id) }.toSet()
                local = locals[com.dergoogler.mmrl.model.ModuleIdentity.canonical(module.id)]?.singleOrNull()
                onlineAllFlow.value =
                    list.map {
                        it.createState(
                            local = locals[com.dergoogler.mmrl.model.ModuleIdentity.canonical(it.id)]?.singleOrNull(),
                            hasUpdatableTag = policyStore.policyError == null && com.dergoogler.mmrl.model.ModuleIdentity.canonical(it.id) !in ignored,
                            policy = policies[com.dergoogler.mmrl.model.ModuleIdentity.canonical(it.id)],
                        ) to it
                    }
                otherSources.clear()
                otherSources.addAll(onlineAllFlow.value.filter { (_, onlineModule) ->
                    com.dergoogler.mmrl.model.ModuleIdentity.matches(onlineModule.id, module.id) && onlineModule.repoUrl != repo.url
                }.map { (state, onlineModule) -> OtherSources(localRepository.getRepoByUrl(onlineModule.repoUrl), onlineModule, state) })
            }.launchIn(viewModelScope)
        }

        fun setUpdatesTag(updatable: Boolean) = setVersionPolicy(
            if (updatable) com.dergoogler.mmrl.model.local.ModuleVersionPolicy.follow(module.id)
            else com.dergoogler.mmrl.model.local.ModuleVersionPolicy.ignore(module.id)
        )

        fun setVersionPolicy(policy: com.dergoogler.mmrl.model.local.ModuleVersionPolicy) {
            viewModelScope.launch {
                try {
                    modulesRepository.setVersionPolicy(policy)
                    notifyUpdates = policy.mode != com.dergoogler.mmrl.model.local.ModuleVersionPolicyMode.IGNORE_UPDATES
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) { Toast.makeText(context, error.message ?: "Policy change failed", Toast.LENGTH_LONG).show() }
            }
        }

        private val activeDownloads = mutableSetOf<String>()

        fun downloader(
            context: Context,
            item: VersionItem,
            onSuccess: (android.net.Uri) -> Unit,
        ) {
            val key = DownloadService.key(item, online.id)
            if (!activeDownloads.add(key)) return
            viewModelScope.launch {
                try {
                    DownloadService.ensurePermission(context)
                    val uri = DownloadService.download(
                        context,
                        DownloadService.TaskItem(
                            key = DownloadService.key(item, online.id),
                            url = item.zipUrl,
                            sourceUrl = item.repoUrl,
                            sourceProvenance = item.sourceProvenance,
                            expectedModuleId = online.id,
                            expectedVersionCode = item.versionCode,
                            filename = Utils.getFilename(online.name, item.version, item.versionCode, "zip"),
                            title = online.name,
                            desc = item.versionDisplay,
                        ),
                        userPreferencesRepository.data.first().downloadPath,
                    )
                    onSuccess(uri)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Timber.w(error, "Module download failed")
                    Toast.makeText(context, error.message ?: "Download failed", Toast.LENGTH_LONG).show()
                } finally {
                    activeDownloads.remove(key)
                }
            }
        }

        fun cancelDownload(item: VersionItem?) = DownloadService.cancelByKey(DownloadService.key(item, online.id))

        @Composable
        fun getProgress(item: VersionItem): Float {
            val key = DownloadService.key(item, online.id)
            val progress by androidx.compose.runtime.remember(key) { DownloadService.getProgressByKey(key) }
                .collectAsStateWithLifecycle(initialValue = 0f)

            return progress
        }

        private val opsTasks = mutableStateListOf<ModId>()
        private fun mutateModule(module: LocalModule, target: State, useShell: Boolean) {
            if (opsTasks.contains(module.id)) return
            opsTasks.add(module.id)
            viewModelScope.launch {
                try {
                    com.dergoogler.mmrl.operation.ModuleStateMutation.execute(context, modulesRepository, module.id, target, useShell)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Timber.w(error, "Module state mutation failed")
                    Toast.makeText(context, error.message ?: "Module state change failed", Toast.LENGTH_LONG).show()
                } finally {
                    opsTasks.remove(module.id)
                }
            }
        }

        fun createModuleOps(
            useShell: Boolean,
            module: LocalModule,
        ) = when (module.state) {
            State.ENABLE ->
                ModuleOps(
                    isOpsRunning = opsTasks.contains(module.id),
                    toggle = {
                        mutateModule(module, State.DISABLE, useShell)
                    },
                    change = {
                        Timber.d("Pressed ENABLE")
                        mutateModule(module, State.REMOVE, useShell)
                    },
                )

            State.DISABLE ->
                ModuleOps(
                    isOpsRunning = opsTasks.contains(module.id),
                    toggle = {
                        mutateModule(module, State.ENABLE, useShell)
                    },
                    change = {
                        Timber.d("Pressed DISABLE")
                        mutateModule(module, State.REMOVE, useShell)
                    },
                )

            State.REMOVE ->
                ModuleOps(
                    isOpsRunning = opsTasks.contains(module.id),
                    toggle = {},
                    change = {
                        Timber.d("Pressed REMOVE")
                        mutateModule(module, State.ENABLE, useShell)
                    },
                )

            State.UPDATE ->
                ModuleOps(
                    isOpsRunning = opsTasks.contains(module.id),
                    toggle = {},
                    change = {},
                )
        }

        @AssistedFactory
        interface Factory {
            fun create(
                repo: Repo,
                module: OnlineModule,
            ): ModuleViewModel
        }

        companion object {
            @Composable
            fun build(
                repo: Repo,
                module: OnlineModule,
            ): ModuleViewModel =
                hiltViewModel<ModuleViewModel, Factory> { factory ->
                    factory.create(repo, module)
                }
        }
    }
