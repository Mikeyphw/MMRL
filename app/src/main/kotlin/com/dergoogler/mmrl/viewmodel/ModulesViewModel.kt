package com.dergoogler.mmrl.viewmodel

import android.app.Application
import android.os.Build
import com.dergoogler.mmrl.model.unified.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.dergoogler.mmrl.R
import com.dergoogler.mmrl.datastore.UserPreferencesRepository
import com.dergoogler.mmrl.datastore.model.ModulesMenu
import com.dergoogler.mmrl.datastore.model.Option
import com.dergoogler.mmrl.model.json.UpdateJson
import com.dergoogler.mmrl.model.local.LocalModule
import com.dergoogler.mmrl.model.local.State
import com.dergoogler.mmrl.model.online.VersionItem
import com.dergoogler.mmrl.platform.PlatformManager
import com.dergoogler.mmrl.platform.content.LocalModule.Companion.hasAction
import com.dergoogler.mmrl.platform.content.LocalModule.Companion.hasWebUI
import com.dergoogler.mmrl.platform.content.ModuleCompatibility
import com.dergoogler.mmrl.platform.model.ModId
import com.dergoogler.mmrl.platform.stub.IModuleOpsCallback
import com.dergoogler.mmrl.repository.LocalRepository
import com.dergoogler.mmrl.repository.snapshotName
import com.dergoogler.mmrl.repository.ModulesRepository
import com.dergoogler.mmrl.service.DownloadService
import com.dergoogler.mmrl.utils.Utils
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import timber.log.Timber
import java.io.File
import javax.inject.Inject

data class ModulesScreenState(
    val items: List<LocalModule> = listOf(),
    val isRefreshing: Boolean = false,
)

@HiltViewModel
class ModulesViewModel
    @Inject
    constructor(
        localRepository: LocalRepository,
        modulesRepository: ModulesRepository,
        userPreferencesRepository: UserPreferencesRepository,
        application: Application,
    ) : MMRLViewModel(
            application = application,
            localRepository = localRepository,
            modulesRepository = modulesRepository,
            userPreferencesRepository = userPreferencesRepository,
        ) {
        val moduleCompatibility: ModuleCompatibility
            get() =
                PlatformManager.get(
                    ModuleCompatibility(
                        hasMagicMount = false,
                        canRestoreModules = false,
                    ),
                ) {
                    with(moduleManager) {
                        moduleCompatibility
                    }
                }

        fun getBlacklist(id: String?) = runBlocking { getBlacklistById(id) }

        private val modulesMenu
            get() =
                userPreferencesRepository.data
                    .map { it.modulesMenu }

        var isSearch by mutableStateOf(false)
            private set
        private val keyFlow = MutableStateFlow("")
        val query get() = keyFlow.asStateFlow()

        val listState: LazyListState = LazyListState()

        private val cacheFlow = MutableStateFlow(listOf<LocalModule>())
        private val localFlow = MutableStateFlow(listOf<LocalModule>())
        val local get() = localFlow.asStateFlow()

        private var isLoadingFlow = MutableStateFlow(false)
        val isLoading get() = isLoadingFlow.asStateFlow()

        private inline fun <T> T.refreshing(callback: T.() -> Unit) {
            isLoadingFlow.update { true }
            callback()
            isLoadingFlow.update { false }
        }


        private val browserDevice = PlatformManager.isAliveFlow.map { alive ->
            withContext(Dispatchers.IO) {
                BrowserDevice(Build.VERSION.SDK_INT, Build.MODEL, Build.SUPPORTED_ABIS.toList(),
                    PlatformManager.platform, if (alive) runCatching { PlatformManager.get(0) { moduleManager.versionCode } }.getOrNull() else null, alive && PlatformManager.isAlive)
            }
        }

        private val browserInputs = combine(
            localRepository.getLocalAllAsFlow(), localRepository.browserCatalogAsFlow(),
            modulesRepository.directUpdates, policyStore.policies, localRepository.getUpdatableTagsAsFlow(),
        ) { locals, repos, direct, policies, tags ->
            BrowserInputs(locals, repos, direct, policies, tags.filterNot { it.updatable }.map {
                com.dergoogler.mmrl.model.ModuleIdentity.canonical(it.id)
            }.toSet())
        }
        private data class BrowserInputs(
            val locals: List<LocalModule>, val repos: List<BrowserRepository>,
            val direct: Map<Pair<String, String>, VersionItem>,
            val policies: Map<String, com.dergoogler.mmrl.model.local.ModuleVersionPolicy>,
            val ignored: Set<String>,
        )

        val browserRows = combine(browserInputs, browserDevice, localRepository.getAllBlacklistEntriesAsFlow(),
            userPreferencesRepository.data) { inputs, device, blacklist, prefs ->
            withContext(Dispatchers.Default) {
                UnifiedBrowser.build(inputs.locals, inputs.repos, inputs.direct, inputs.policies, inputs.ignored,
                    blacklist.filter { com.dergoogler.mmrl.model.online.Blacklist.isBlacklisted(prefs.blacklistAlerts, it) }
                        .map { com.dergoogler.mmrl.model.ModuleIdentity.canonical(it.id) }.toSet(),
                    policyStore.policyError != null, device)
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

        private val refreshingSources = mutableStateListOf<String>()
        fun isRefreshingSource(url: String) = url in refreshingSources
        fun refreshSource(url: String) {
            if (url in refreshingSources) return
            refreshingSources.add(url)
            viewModelScope.launch {
                try {
                    val repo = localRepository.getRepoAll().singleOrNull { it.url == url }
                    check(repo != null && repo.enable) { "Repository is no longer enabled" }
                    modulesRepository.getRepo(repo).getOrThrow()
                    Toast.makeText(context, "Repository refreshed", Toast.LENGTH_SHORT).show()
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) {
                    Timber.w("Source refresh failed: %s", error.javaClass.simpleName)
                    Toast.makeText(context, "Refresh failed or partial; cached catalog retained", Toast.LENGTH_LONG).show()
                } finally { refreshingSources.remove(url) }
            }
        }

        fun openVariant(variant: BrowserVariant, onOpen: (com.dergoogler.mmrl.database.entity.Repo, com.dergoogler.mmrl.model.online.OnlineModule) -> Unit) {
            viewModelScope.launch {
                try {
                val repo = localRepository.getRepoAll().singleOrNull { it.url == variant.repository.repo.url }
                val current = localRepository.getOnlineAllByIdAndUrl(variant.module.id, variant.repository.repo.url).singleOrNull()
                if (repo == null || !repo.enable || !repo.isCompatible || current == null) {
                    Toast.makeText(context, "Source changed; refresh the browser", Toast.LENGTH_LONG).show()
                    return@launch
                }
                onOpen(repo, current)
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) { Toast.makeText(context, "Cannot open source; refresh the browser", Toast.LENGTH_LONG).show() }
            }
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

        init {
            Timber.d("ModulesViewModel init")
            providerObserver()
            dataObserver()
            keyObserver()
        }

        private fun providerObserver() {
            PlatformManager.isAliveFlow
                .onEach {
                    if (it) getLocalAll()
                }.launchIn(viewModelScope)
        }

        val screenState: StateFlow<ModulesScreenState> =
            localRepository
                .getLocalAllAsFlow()
                .combine(isLoadingFlow) { items, isRefreshing ->
                    ModulesScreenState(items = items, isRefreshing = isRefreshing)
                }.stateIn(
                    scope = viewModelScope,
                    started = SharingStarted.WhileSubscribed(5000),
                    initialValue = ModulesScreenState(),
                )

        private fun dataObserver() {
            combine(
                localRepository.getLocalAllAsFlow(),
                modulesMenu,
            ) { list, menu ->

                cacheFlow.value =
                    list
                        .sortedWith(
                            comparator(menu.option, menu.descending),
                        ).let { v ->
                            val a =
                                if (menu.pinEnabled) {
                                    v.sortedByDescending { it.state == State.ENABLE }
                                } else {
                                    v
                                }

                            val b =
                                if (menu.pinAction) {
                                    a.sortedByDescending { it.hasAction }
                                } else {
                                    a
                                }

                            if (menu.pinWebUI) {
                                b.sortedByDescending { it.hasWebUI }
                            } else {
                                b
                            }
                        }

                isLoadingFlow.update { false }
            }.launchIn(viewModelScope)
        }

        private fun keyObserver() {
            combine(
                keyFlow,
                cacheFlow,
            ) { key, source ->
                val newKey =
                    when {
                        key.startsWith("id:", ignoreCase = true) -> key.removePrefix("id:")
                        key.startsWith("name:", ignoreCase = true) -> key.removePrefix("name:")
                        key.startsWith("author:", ignoreCase = true) -> key.removePrefix("author:")
                        else -> key
                    }.trim()

                localFlow.value =
                    source.filter {
                        if (key.isNotBlank() || newKey.isNotBlank()) {
                            when {
                                key.startsWith("id:", ignoreCase = true) ->
                                    it.id.equals(newKey, ignoreCase = true)

                                key.startsWith("name:", ignoreCase = true) ->
                                    it.name.equals(newKey, ignoreCase = true)

                                key.startsWith("author:", ignoreCase = true) ->
                                    it.author.equals(newKey, ignoreCase = true)

                                else ->
                                    it.name.contains(key, ignoreCase = true) ||
                                        it.author.contains(key, ignoreCase = true) ||
                                        it.description.contains(key, ignoreCase = true)
                            }
                        } else {
                            true
                        }
                    }
            }.launchIn(viewModelScope)
        }

        private fun comparator(
            option: Option,
            descending: Boolean,
        ): Comparator<LocalModule> =
            if (descending) {
                when (option) {
                    Option.Name -> compareByDescending { it.name.lowercase() }
                    Option.UpdatedTime -> compareBy { it.lastUpdated }
                    Option.Size -> compareByDescending { it.size }
                }
            } else {
                when (option) {
                    Option.Name -> compareBy { it.name.lowercase() }
                    Option.UpdatedTime -> compareByDescending { it.lastUpdated }
                    Option.Size -> compareBy { it.size }
                }
            }

        fun search(key: String) {
            keyFlow.value = key
        }

        fun openSearch() {
            isSearch = true
        }

        fun closeSearch() {
            isSearch = false
            keyFlow.value = ""
        }

        fun getLocalAll() =
            viewModelScope.launch {
                isLoadingFlow.value = true
                try {
                    modulesRepository.getLocalAll()
                    modulesRepository.refreshUpdateCandidates()
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) { Timber.w(error, "Cannot refresh module inventory") }
                finally { isLoadingFlow.value = false }
            }

        fun setModulesMenu(value: ModulesMenu) {
            viewModelScope.launch {
                userPreferencesRepository.setModulesMenu(value)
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
                        mutateModule(module, State.REMOVE, useShell)
                    },
                )

            State.REMOVE ->
                ModuleOps(
                    isOpsRunning = opsTasks.contains(module.id),
                    toggle = {},
                    change = {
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

        @Composable
        fun getVersionItem(module: LocalModule): VersionItem? {
            val updates by modulesRepository.eligibleUpdates.collectAsStateWithLifecycle()
            return updates[com.dergoogler.mmrl.model.ModuleIdentity.canonical(module.id.id)]
                ?.takeIf { policyStore.permits(module.id.id, it.versionCode) }
        }

        fun setVersionPolicy(policy: com.dergoogler.mmrl.model.local.ModuleVersionPolicy) =
            viewModelScope.launch {
                try {
                    modulesRepository.setVersionPolicy(policy)
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) { Toast.makeText(context, error.message ?: "Policy change failed", Toast.LENGTH_LONG).show() }
            }

        suspend fun captureSnapshot(label: String): com.dergoogler.mmrl.model.local.ModuleSnapshot {
            return policyStore.saveSnapshot(label) { modulesRepository.freshSnapshotInventory() }
        }

        suspend fun compareSnapshot(snapshot: com.dergoogler.mmrl.model.local.ModuleSnapshot): Pair<Boolean, List<com.dergoogler.mmrl.model.local.ModuleSnapshotPlanItem>> {
            return policyStore.withPolicyLock {
                check(policyStore.policyError == null) { checkNotNull(policyStore.policyError) }
                val (manager, modules, disabled) = modulesRepository.freshSnapshotInventory()
                (snapshot.manager in setOf(manager.name, manager.snapshotName()) && snapshot.androidSdk == android.os.Build.VERSION.SDK_INT) to
                    com.dergoogler.mmrl.model.local.ModuleSnapshotPlanner.compare(snapshot, policyStore.snapshotItems(modules, disabledNotifications = disabled))
            }
        }

        private val activeDownloads = mutableSetOf<String>()

        fun downloader(
            context: Context,
            module: LocalModule,
            item: VersionItem,
            onSuccess: (android.net.Uri) -> Unit,
        ) {
            val key = DownloadService.key(item, module.id.id)
            if (!activeDownloads.add(key)) return
            viewModelScope.launch {
                try {
                    val current = localRepository.getLocalAllAsFlow().first().filter {
                        com.dergoogler.mmrl.model.ModuleIdentity.matches(it.id.id, module.id.id)
                    }.singleOrNull()
                    check(current != null && current.id == module.id && current.versionCode == module.versionCode &&
                        current.state in listOf(State.ENABLE, State.DISABLE)) { "Installed module changed; refresh first" }
                    check(policyStore.permits(module.id.id, item.versionCode) && localRepository.hasUpdatableTag(module.id.id)) { "Version policy no longer permits this update" }
                    check(item.versionCode > current.versionCode) { "Update is no longer newer" }
                    val blacklist = getBlacklistById(module.id.id)
                    check(!Blacklist.isBlacklisted(userPreferencesRepository.data.first().blacklistAlerts, blacklist)) { "Module is blacklisted" }
                    if (item.repoUrl.isNotBlank()) {
                        val source = localRepository.getRepoAll().singleOrNull { it.url == item.repoUrl }
                        check(source != null && source.enable && source.isCompatible) { "Update source is unavailable" }
                        val matches = localRepository.getOnlineAllByUrl(item.repoUrl).filter {
                            com.dergoogler.mmrl.model.ModuleIdentity.matches(it.id, module.id.id)
                        }
                        val device = withContext(Dispatchers.IO) {
                            BrowserDevice(Build.VERSION.SDK_INT, Build.MODEL, Build.SUPPORTED_ABIS.toList(),
                                PlatformManager.platform, if (PlatformManager.isAlive) PlatformManager.get(0) { moduleManager.versionCode } else null,
                                PlatformManager.isAlive)
                        }
                        check(matches.singleOrNull()?.let { it.versions.contains(item) && UnifiedBrowser.compatible(it, device) } == true) { "Update source changed or is incompatible" }
                    } else {
                        check(modulesRepository.directUpdates.value[com.dergoogler.mmrl.model.ModuleIdentity.canonical(module.id.id) to current.updateJson] == item) { "Direct update metadata changed" }
                    }
                    DownloadService.ensurePermission(context)
                    val uri = DownloadService.download(
                        context,
                        DownloadService.TaskItem(
                            key = DownloadService.key(item, module.id.id),
                            url = item.zipUrl,
                            sourceUrl = item.repoUrl,
                            sourceProvenance = item.sourceProvenance,
                            expectedModuleId = module.id.toString(),
                            expectedVersionCode = item.versionCode,
                            filename = Utils.getFilename(module.name, item.version, item.versionCode, "zip"),
                            title = module.name,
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

        @Composable
        fun getProgress(item: VersionItem?, moduleId: String): Float {
            val key = DownloadService.key(item, moduleId)
            val progress by androidx.compose.runtime.remember(key) { DownloadService.getProgressByKey(key) }
                .collectAsStateWithLifecycle(initialValue = 0f)

            return progress
        }

        data class ModuleOps(
            val isOpsRunning: Boolean,
            val toggle: (Boolean) -> Unit,
            val change: () -> Unit,
        )
    }
