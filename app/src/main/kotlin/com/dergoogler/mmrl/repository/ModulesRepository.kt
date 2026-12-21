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
