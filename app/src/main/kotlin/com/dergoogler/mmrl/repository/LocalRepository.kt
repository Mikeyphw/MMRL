package com.dergoogler.mmrl.repository

import androidx.room.withTransaction
import com.dergoogler.mmrl.database.AppDatabase
import com.dergoogler.mmrl.database.dao.BlacklistDao
import com.dergoogler.mmrl.database.dao.JoinDao
import com.dergoogler.mmrl.database.dao.LocalDao
import com.dergoogler.mmrl.database.dao.OnlineDao
import com.dergoogler.mmrl.database.dao.RepoDao
import com.dergoogler.mmrl.database.dao.VersionDao
import com.dergoogler.mmrl.database.entity.Repo
import com.dergoogler.mmrl.database.entity.VersionItemEntity
import com.dergoogler.mmrl.database.entity.local.LocalModuleEntity
import com.dergoogler.mmrl.database.entity.local.LocalModuleUpdatable
import com.dergoogler.mmrl.database.entity.online.BlacklistEntity
import com.dergoogler.mmrl.database.entity.online.OnlineModuleEntity
import com.dergoogler.mmrl.ext.merge
import com.dergoogler.mmrl.model.local.LocalModule
import com.dergoogler.mmrl.model.online.Blacklist
import com.dergoogler.mmrl.model.online.OnlineModule
import com.dergoogler.mmrl.model.online.ModulesJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LocalRepository
    @Inject
    constructor(
        private val database: AppDatabase,
        private val repoDao: RepoDao,
        private val onlineDao: OnlineDao,
        private val versionDao: VersionDao,
        private val localDao: LocalDao,
        private val joinDao: JoinDao,
        private val blacklistDao: BlacklistDao,
    ) {
        fun getLocalAllAsFlow() =
            localDao.getAllAsFlow().map { list ->
                list.map { it.toModule() }
            }

        fun getEnabledVersionsAsFlow() = joinDao.getEnabledVersionsAsFlow()
        fun getUpdatableTagsAsFlow() = localDao.getUpdatableTagsAsFlow()
        suspend fun disabledUpdateTags() = localDao.getUpdatableTagAll().filterNot { it.updatable }.map { com.dergoogler.mmrl.model.ModuleIdentity.canonical(it.id) }.toSet()

        fun getLocalAll() = localDao.getAll()

        fun getLocalByIdOrNullAsFlow(id: String) =
            localDao.getByIdOrNullAsFlow(id).map {
                it?.toModule()
            }

        suspend fun getLocalByIdOrNull(id: String) =
            withContext(Dispatchers.IO) {
                localDao.getByCanonicalId(id).singleOrNull()?.toModule()
            }

        suspend fun insertLocal(value: LocalModule) =
            withContext(Dispatchers.IO) {
                localDao.insert(LocalModuleEntity(value))
            }

        suspend fun insertBlacklist(value: Blacklist) =
            withContext(Dispatchers.IO) {
                blacklistDao.insert(BlacklistEntity(value))
            }

        suspend fun deleteBlacklistById(id: String) =
            withContext(Dispatchers.IO) {
                blacklistDao.deleteById(id)
            }

        suspend fun getBlacklistById(id: String) =
            withContext(Dispatchers.IO) {
                blacklistDao.getBlacklistEntry(id)?.toBlacklist()
            }

        fun getBlacklistByIdOrNullAsFlow(id: String) =
            blacklistDao.getBlacklistEntryAsFlow(id).map {
                it?.toBlacklist()
            }

        fun getAllBlacklistEntriesAsFlow() =
            blacklistDao.getAllBlacklistEntriesAsFlow().map {
                it.map { entity -> entity.toBlacklist() }
            }

        suspend fun insertLocal(list: List<LocalModule>) =
            withContext(Dispatchers.IO) {
                localDao.insert(list.map { LocalModuleEntity(it) })
            }

        suspend fun replaceLocalInventory(modules: List<LocalModule>) = database.withTransaction {
            localDao.deleteAll()
            localDao.insert(modules.map { LocalModuleEntity(it) })
            clearUpdatableTag(modules.map { it.id.id })
        }

        suspend fun deleteLocalAll() =
            withContext(Dispatchers.IO) {
                localDao.deleteAll()
            }

        suspend fun insertUpdatableTag(
            id: String,
            updatable: Boolean,
        ) = withContext(Dispatchers.IO) {
            localDao.insertUpdatableTag(
                LocalModuleUpdatable(
                    id = id,
                    updatable = updatable,
                ),
            )
        }

        suspend fun clearLegacyUpdateTag(id: String) = withContext(Dispatchers.IO) { localDao.clearUpdatableTagForId(id) }

        suspend fun hasUpdatableTag(id: String) =
            withContext(Dispatchers.IO) {
                id.let { com.dergoogler.mmrl.model.ModuleIdentity.canonical(it) } !in disabledUpdateTags()
            }

        suspend fun clearUpdatableTag(new: List<String>) =
            withContext(Dispatchers.IO) {
                val removed = localDao.getUpdatableTagAll().filter { it.id !in new }
                localDao.deleteUpdatableTag(removed)
            }

        fun getRepoAllAsFlow() = repoDao.getAllAsFlow()

        fun browserCatalogAsFlow() =
            database.invalidationTracker.createFlow("repos", "onlineModules", "versions").map {
                database.withTransaction {
                    repoDao.getAll().map { repo ->
                        com.dergoogler.mmrl.model.unified.BrowserRepository(repo,
                            onlineDao.getAllByUrl(repo.url).map { module ->
                                module.toModule(versionDao.getByIdAndUrl(module.id, repo.url).map { it.toItem() })
                            })
                    }
                }
            }


        suspend fun getRepoAll() =
            withContext(Dispatchers.IO) {
                repoDao.getAll()
            }

        suspend fun getRepoByUrl(url: String) =
            withContext(Dispatchers.IO) {
                repoDao.getByUrl(url)
            }

        fun getRepoByUrlAsFlow(url: String) = repoDao.getByUrlAsFlow(url)

        suspend fun insertRepo(value: Repo) =
            withContext(Dispatchers.IO) {
                repoDao.insert(value)
            }

        suspend fun deleteRepo(value: Repo) =
            withContext(Dispatchers.IO) {
                repoDao.delete(value)
            }

        fun getOnlineAllAsFlow(duplicates: Boolean = false) =
            joinDao.getOnlineAllAsFlow().map { list ->
                val selected = if (duplicates) list else selectCatalogRepresentatives(list)
                selected.map { it.toModule(getVersionByIdAndUrl(it.id, it.repoUrl)) }
            }

        fun getOnlineAllByUrlAsFlow(repoUrl: String) =
            joinDao.getOnlineAllByUrlAsFlow(repoUrl).map { list ->
                list.map { it.toModule(getVersionByIdAndUrl(it.id, repoUrl)) }
            }

        suspend fun getOnlineByIdAndUrl(
            id: String,
            repoUrl: String,
        ) = withContext(Dispatchers.IO) {
            joinDao.getOnlineByIdAndUrl(id, repoUrl).toModule(getVersionByIdAndUrl(id, repoUrl))
        }

        suspend fun getOnlineAllById(id: String) =
            withContext(Dispatchers.IO) {
                joinDao.getOnlineAllById(id).map { it.toModule(getVersionByIdAndUrl(it.id, it.repoUrl)) }
            }

        suspend fun getOnlineAllByUrl(url: String) =
            withContext(Dispatchers.IO) {
                onlineDao.getAllByUrl(url).map { it.toModule(getVersionByIdAndUrl(it.id, url)) }
            }

        suspend fun getOnlineAllByIdAndUrl(
            id: String,
            repoUrl: String,
        ) = withContext(Dispatchers.IO) {
            onlineDao.getAllByIdAndUrl(id, repoUrl).map { it.toModule(getVersionByIdAndUrl(it.id, repoUrl)) }
        }

        /** Persist metadata and all source-owned rows together, or retain the prior catalog. */
        suspend fun replaceCatalog(repo: Repo, catalog: ModulesJson, allowCreate: Boolean = false, complete: Boolean = true) = database.withTransaction {
            val current = repoDao.getAll().firstOrNull { it.url == repo.url }
            check(current != null || allowCreate) { "Repository was removed before refresh completed" }
            val previous = if (complete) emptyList() else onlineDao.getAllByUrl(repo.url).map {
                it.toModule(versionDao.getByIdAndUrl(it.id, repo.url).map { version -> version.toItem() })
            }
            val merged = mergePartialCatalog(previous, catalog.modules, complete)
            val effective = catalog.copy(modules = merged)
            repoDao.insert((current ?: repo).copy(effective))
            deleteOnlineByUrl(repo.url)
            insertOnline(merged, repo.url)
        }

        suspend fun removeCatalog(repo: Repo) = database.withTransaction {
            deleteOnlineByUrl(repo.url)
            repoDao.delete(repo)
        }

        private suspend fun insertOnline(
            list: List<OnlineModule>,
            repoUrl: String,
        ) = withContext(Dispatchers.IO) {
            val versions =
                list
                    .map { module ->
                        module.versions.map {
                            VersionItemEntity(
                                original = it,
                                id = module.id,
                                repoUrl = repoUrl,
                            )
                        }
                    }.merge()

            versionDao.insert(versions)
            onlineDao.insert(
                list.map {
                    OnlineModuleEntity(
                        original = it,
                        repoUrl = repoUrl,
                        blacklist = getBlacklistById(it.id) ?: Blacklist.EMPTY,
                    )
                },
            )
        }

        private suspend fun deleteOnlineByUrl(repoUrl: String) =
            withContext(Dispatchers.IO) {
                versionDao.deleteByUrl(repoUrl)
                onlineDao.deleteByUrl(repoUrl)
            }

        suspend fun getVersionById(id: String) =
            withContext(Dispatchers.IO) {
                joinDao.getVersionById(id).map { it.toItem() }
            }

        suspend fun getVersionByIdAndUrl(
            id: String,
            repoUrl: String,
        ) = withContext(Dispatchers.IO) {
            joinDao.getVersionByIdAndUrl(id, repoUrl).map { it.toItem() }
        }
    }
