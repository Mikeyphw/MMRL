package com.dergoogler.mmrl.repository

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import com.dergoogler.mmrl.github.GitHubTokenStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.dergoogler.mmrl.database.entity.Repo
import com.dergoogler.mmrl.network.NetworkPolicy
import com.dergoogler.mmrl.network.runRequest
import com.dergoogler.mmrl.platform.PlatformManager
import com.dergoogler.mmrl.platform.model.ModId
import com.dergoogler.mmrl.stub.IMMRLApiManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.MutableStateFlow
import com.dergoogler.mmrl.model.ModuleIdentity
import com.dergoogler.mmrl.model.json.UpdateJson
import com.dergoogler.mmrl.model.online.VersionItem
import com.dergoogler.mmrl.operation.ActiveModuleOperations
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ModulesRepository
    @Inject
    constructor(
        private val localRepository: LocalRepository,
        @ApplicationContext private val context: Context,
    ) {
        private val githubTokenStore = GitHubTokenStore(context)
        private val refreshMutex = Mutex()
        private val inventoryMutex = Mutex()
        val policyStore by lazy { ModulePolicyStore.get(context) }
        private val updateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val refreshGeneration = MutableStateFlow(0)
        fun refreshUpdateCandidates() { refreshGeneration.value++ }
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        val directUpdates by lazy {
            combine(localRepository.getLocalAllAsFlow(), refreshGeneration) { modules, _ -> modules }
                .mapLatest { modules ->
                    val result = mutableMapOf<Pair<String, String>, VersionItem>()
                    for (module in modules) {
                        UpdateJson.loadToVersionItem(module.updateJson)?.let { result[ModuleIdentity.canonical(module.id.id) to module.updateJson] = it }
                    }
                    result.toMap()
                }.stateIn(updateScope, SharingStarted.WhileSubscribed(5000), emptyMap())
        }
        fun repositoryRows(url: String) = combine(
            if (url.isBlank()) localRepository.getOnlineAllAsFlow() else localRepository.getOnlineAllByUrlAsFlow(url),
            localRepository.getLocalAllAsFlow(), policyStore.policies,
            localRepository.getUpdatableTagsAsFlow(), directUpdates,
        ) { modules, inventory, policies, tags, direct ->
            val ignored = tags.filterNot { it.updatable }.map { ModuleIdentity.canonical(it.id) }.toSet()
            com.dergoogler.mmrl.model.online.RepositoryListing.project(modules, inventory, policies, ignored, policyStore.policyError != null, direct)
        }

        val eligibleUpdates by lazy {
            combine(localRepository.getLocalAllAsFlow(), localRepository.getEnabledVersionsAsFlow(),
                localRepository.getUpdatableTagsAsFlow(), policyStore.policies, directUpdates) { modules, versions, tags, policies, direct ->
                val catalog = versions.groupBy { ModuleIdentity.canonical(it.id) }
                val disabled = tags.filterNot { it.updatable }.map { ModuleIdentity.canonical(it.id) }.toSet()
                val result = mutableMapOf<String, VersionItem>()
                val unique = modules.groupBy { ModuleIdentity.canonical(it.id.id) }.filterValues { it.size == 1 }
                for ((id, rows) in unique) {
                    if (id in disabled || policyStore.policyError != null) continue
                    val module = rows.single()
                    val item = ModuleUpdateSelection.select(module.versionCode, listOfNotNull(direct[id to module.updateJson]) +
                        catalog[id].orEmpty().map { it.toItem() }, policies[id])
                    if (item != null) result[id] = item
                }
                result.toMap()
            }.stateIn(updateScope, SharingStarted.WhileSubscribed(5000), emptyMap())
        }

        suspend fun freshSnapshotInventory(): Triple<com.dergoogler.mmrl.platform.Platform, List<com.dergoogler.mmrl.platform.content.LocalModule>, Set<String>> =
            withContext(Dispatchers.IO) {
                inventoryMutex.withLock {
                    val disabled = localRepository.disabledUpdateTags()
                    ActiveModuleOperations.withStableInventory(context) {
                        check(PlatformManager.isAlive) { "Root inventory unavailable" }
                        val platform = PlatformManager.platform
                        val modules = PlatformManager.moduleManager.modules
                        check(PlatformManager.isAlive && PlatformManager.platform == platform) { "Root manager changed during inventory" }
                        Triple(platform, modules, disabled)
                    }
                }
            }

        suspend fun setVersionPolicy(policy: com.dergoogler.mmrl.model.local.ModuleVersionPolicy) {
            policyStore.setPolicy(policy) {
                // Pin means current installed version, not a stale card or cached Room row.
                if (policy.mode == com.dergoogler.mmrl.model.local.ModuleVersionPolicyMode.PIN_CURRENT) {
                    val (_, modules, _) = freshSnapshotInventory()
                    val current = modules.singleOrNull { ModuleIdentity.matches(it.id.id, policy.moduleId) }
                    check(current != null && current.versionCode == policy.lockedVersionCode && current.version == policy.lockedVersion) {
                        "Installed version changed; refresh before pinning"
                    }
                }
                localRepository.clearLegacyUpdateTag(policy.moduleId)
            }
            val physicalId = localRepository.getLocalByIdOrNull(policy.moduleId)?.id?.id ?: policy.moduleId
            context.getSystemService(android.app.NotificationManager::class.java)?.cancel(physicalId.hashCode())
        }

        suspend fun getLocalAll() =
            withContext(Dispatchers.IO) {
                inventoryMutex.withLock {
                    check(PlatformManager.isAlive) { "Root inventory unavailable" }
                    val modules = PlatformManager.moduleManager.modules
                    localRepository.replaceLocalInventory(modules)
                    com.dergoogler.mmrl.operation.ActiveModuleOperations.reconcile(context, modules)
                }
            }

        suspend fun getLocal(id: ModId) =
            withContext(Dispatchers.IO) {
                val module = PlatformManager.moduleManager.getModuleById(id)
                localRepository.insertLocal(module)
            }

        suspend fun getRepoAll(onlyEnable: Boolean = true) =
            localRepository
                .getRepoAll()
                .filter {
                    if (onlyEnable) it.enable else true
                }.map {
                    getRepo(it)
                }

        suspend fun getRepo(repo: Repo, allowCreate: Boolean = false) =
            withContext(Dispatchers.IO) {
                refreshMutex.withLock {
                try {
                    val generation = RepositorySourceLoader.loadGeneration(repo.url, githubTokenStore.getToken()).getOrThrow()
                    localRepository.replaceCatalog(repo, generation.catalog, allowCreate, generation.complete)
                    if (!generation.complete) Result.failure(IllegalStateException("Partial catalog refresh: ${generation.failures} entries unavailable; cached modules retained"))
                    else Result.success(generation.catalog)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Timber.e("getRepo failed: %s (%s)", NetworkPolicy.safeRequestOrigin(repo.url), error.javaClass.simpleName)
                    Result.failure(error)
                }
                }
            }

        suspend fun getBlacklist() =
            withContext(Dispatchers.IO) {
                runRequest {
                    val api = IMMRLApiManager.build()
                    return@runRequest api.blacklist.execute()
                }.onSuccess { blacklist ->
                    blacklist.map {
                        localRepository.deleteBlacklistById(it.id)
                        localRepository.insertBlacklist(it)
                    }
                }.onFailure {
                    Timber.e(it, "getBlacklist: Failed to get blacklist")
                }
            }
    }
