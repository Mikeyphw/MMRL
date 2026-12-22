package com.dergoogler.mmrl.model.online

import com.dergoogler.mmrl.datastore.model.Option
import com.dergoogler.mmrl.datastore.model.RepositoryMenu
import com.dergoogler.mmrl.datastore.model.RepositoryStatusFilter
import com.dergoogler.mmrl.model.ModuleIdentity
import com.dergoogler.mmrl.model.local.LocalModule
import com.dergoogler.mmrl.model.local.ModuleVersionPolicy
import com.dergoogler.mmrl.model.state.OnlineState
import com.dergoogler.mmrl.model.state.OnlineState.Companion.createState
import java.util.Locale

enum class RepositoryLabel { LICENSE, INSTALLED, ANTIFEATURES, CATEGORY, UPDATABLE }

/** One projection for individual repository lists and repository previews. */
object RepositoryListing {
    fun project(modules: List<OnlineModule>, inventory: List<LocalModule>,
                policies: Map<String, ModuleVersionPolicy>, ignored: Set<String>, policyError: Boolean,
                direct: Map<Pair<String, String>, VersionItem>): List<Pair<OnlineState, OnlineModule>> {
        val locals = inventory.groupBy { ModuleIdentity.canonical(it.id.id) }
        return modules.map { module ->
            val id = ModuleIdentity.canonical(module.id)
            val local = locals[id]?.singleOrNull()
            val item = local?.let { direct[id to it.updateJson] }
            // Direct metadata participates in update eligibility without replacing source-owned versions.
            val state = module.copy(versions = module.versions + listOfNotNull(item)).createState(
                local, !policyError && id !in ignored, policies[id])
            state to module
        }
    }

    fun select(rows: List<Pair<OnlineState, OnlineModule>>, menu: RepositoryMenu, query: String,
               applyStatusFilter: Boolean = true): List<Pair<OnlineState, OnlineModule>> {
        val base = when (menu.option) {
            Option.Name -> compareBy<Pair<OnlineState, OnlineModule>> { it.second.name.lowercase(Locale.ROOT) }
            Option.UpdatedTime -> compareByDescending<Pair<OnlineState, OnlineModule>> { it.first.lastUpdated }
            Option.Size -> compareBy<Pair<OnlineState, OnlineModule>> { it.second.size ?: it.second.versions.firstOrNull()?.size ?: -1 }
        }
        val comparator = (if (menu.descending) base.reversed() else base)
            .thenBy { it.second.id }.thenBy { it.second.repoUrl }
        var selected = rows.filter { (state, module) ->
            val statusMatches = !applyStatusFilter || when (menu.statusFilter) {
                RepositoryStatusFilter.ALL -> true
                RepositoryStatusFilter.INSTALLED -> state.installed
                RepositoryStatusFilter.NOT_INSTALLED -> !state.installed
                RepositoryStatusFilter.UPDATES -> state.updatable
            }
            statusMatches && matches(module, query)
        }.sortedWith(comparator)
        if (menu.pinInstalled) selected = selected.sortedByDescending { it.first.installed }
        if (menu.pinUpdatable) selected = selected.sortedByDescending { it.first.updatable }
        return selected
    }

    fun visibleLabels(module: OnlineModule, state: OnlineState, menu: RepositoryMenu): List<RepositoryLabel> = buildList {
        if (module.hasLicense && menu.showLicense) add(RepositoryLabel.LICENSE)
        if (state.installed) add(RepositoryLabel.INSTALLED)
        if (module.track.hasAntifeatures && menu.showAntiFeatures) add(RepositoryLabel.ANTIFEATURES)
        if (module.categories.orEmpty().isNotEmpty() && menu.showCategory) add(RepositoryLabel.CATEGORY)
        if (state.updatable) add(RepositoryLabel.UPDATABLE)
    }

    fun matches(module: OnlineModule, query: String): Boolean {
        val text = query.trim()
        if (text.isEmpty()) return true
        val field = text.substringBefore(':').lowercase(Locale.ROOT)
        val value = text.substringAfter(':', "").trim()
        if (':' in text && field in setOf("id", "name", "author", "category", "desc", "description")) {
            if (value.isBlank()) return true
            return when (field) {
                "id" -> module.id.equals(value, true)
                "name" -> module.name.equals(value, true)
                "author" -> module.author.equals(value, true)
                "category" -> module.categories.orEmpty().any { it.equals(value, true) }
                else -> module.description.orEmpty().contains(value, true)
            }
        }
        return listOf(module.id, module.name, module.author, module.description.orEmpty())
            .plus(module.categories.orEmpty()).any { it.contains(text, true) }
    }
}
