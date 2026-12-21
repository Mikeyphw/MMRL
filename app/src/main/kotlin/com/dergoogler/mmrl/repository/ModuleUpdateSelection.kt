package com.dergoogler.mmrl.repository

import com.dergoogler.mmrl.model.json.UpdateJson
import com.dergoogler.mmrl.model.local.LocalModule
import com.dergoogler.mmrl.model.online.VersionItem
import com.dergoogler.mmrl.model.local.ModuleVersionPolicy

/** One candidate rule for installed list, badge, repository UI and scheduled checks. */
object ModuleUpdateSelection {
    fun select(installedCode: Int, candidates: List<VersionItem>, policy: ModuleVersionPolicy?, enabled: Boolean = true): VersionItem? =
        if (!enabled) null else candidates.asSequence()
            .filter { it.versionCode > installedCode && (policy?.permits(it.versionCode) != false) }
            .sortedWith(compareByDescending<VersionItem> { it.versionCode }.thenByDescending { it.timestamp }.thenBy { it.repoUrl }.thenBy { it.zipUrl })
            .firstOrNull()

    suspend fun candidates(repository: LocalRepository, module: LocalModule): List<VersionItem> {
        val catalog = repository.getVersionById(module.id.id)
        val direct = UpdateJson.loadToVersionItem(module.updateJson)
        return listOfNotNull(direct) + catalog
    }

    suspend fun eligible(repository: LocalRepository, module: LocalModule, store: ModulePolicyStore): VersionItem? {
        if (store.policyError != null || !repository.hasUpdatableTag(module.id.id)) return null
        val policy = store.policy(module.id.id)
        if (policy?.mode == com.dergoogler.mmrl.model.local.ModuleVersionPolicyMode.IGNORE_UPDATES) return null
        return select(module.versionCode, candidates(repository, module), policy)
    }
}
