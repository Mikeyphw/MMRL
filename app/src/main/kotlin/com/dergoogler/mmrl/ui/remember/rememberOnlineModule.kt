package com.dergoogler.mmrl.ui.remember

import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.dergoogler.mmrl.database.entity.Repo
import com.dergoogler.mmrl.datastore.providable.LocalUserPreferences
import com.dergoogler.mmrl.model.online.OnlineModule
import com.dergoogler.mmrl.model.state.OnlineState
import com.dergoogler.mmrl.platform.model.ModId
import com.dergoogler.mmrl.platform.model.ModId.Companion.toModId

@Composable
fun rememberOnlineModules(
    repo: Repo,
    query: String = "",
    applyStatusFilter: Boolean = true,
): State<List<Pair<OnlineState, OnlineModule>>> {
    val modulesRepository = rememberModulesRepository()
    val rows by remember(modulesRepository, repo.url) { modulesRepository.repositoryRows(repo.url) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val menu = LocalUserPreferences.current.repositoryMenu
    return remember(rows, menu, query, applyStatusFilter) {
        derivedStateOf { com.dergoogler.mmrl.model.online.RepositoryListing.select(rows, menu, query, applyStatusFilter) }
    }
}

@Composable
fun rememberOnlineModule(
    id: ModId,
    repo: Repo,
): State<Pair<OnlineState, OnlineModule>?> {
    val onlineModules by rememberOnlineModules(repo, applyStatusFilter = false)
    return remember(onlineModules, id) {
        derivedStateOf {
            onlineModules.find { it.second.id.toModId() == id }
        }
    }
}
