package com.dergoogler.mmrl.viewmodel

import android.app.Application
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import com.dergoogler.mmrl.database.entity.Repo
import com.dergoogler.mmrl.datastore.UserPreferencesRepository
import com.dergoogler.mmrl.datastore.model.RepositoryMenu
import com.dergoogler.mmrl.model.online.OnlineModule
import com.dergoogler.mmrl.model.state.OnlineState
import com.dergoogler.mmrl.repository.LocalRepository
import com.dergoogler.mmrl.repository.ModulesRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber

@HiltViewModel(assistedFactory = RepositoryViewModel.Factory::class)
class RepositoryViewModel
    @AssistedInject
    constructor(
        @Assisted val repo: Repo,
        application: Application,
        localRepository: LocalRepository,
        modulesRepository: ModulesRepository,
        userPreferencesRepository: UserPreferencesRepository,
    ) : MMRLViewModel(application, localRepository, modulesRepository, userPreferencesRepository) {
        private val repositoryMenu
            get() =
                userPreferencesRepository.data
                    .map { it.repositoryMenu }

        var isSearch by mutableStateOf(false)
            private set
        private val keyFlow = MutableStateFlow("")
        val query get() = keyFlow.asStateFlow()

        val listState: LazyListState = LazyListState()

        private val cacheFlow = MutableStateFlow(listOf<Pair<OnlineState, OnlineModule>>())
        private val onlineFlow = MutableStateFlow(listOf<Pair<OnlineState, OnlineModule>>())
        val online get() = onlineFlow.asStateFlow()

        var isLoading by mutableStateOf(true)
            private set

        init {
            Timber.d("RepositoryViewModel init")
            dataObserver()
            keyObserver()
        }

        private fun dataObserver() {
            combine(modulesRepository.repositoryRows(repo.url), repositoryMenu) { rows, menu ->
                cacheFlow.value = com.dergoogler.mmrl.model.online.RepositoryListing.select(rows, menu, "", applyStatusFilter = false)
                isLoading = false
            }.launchIn(viewModelScope)
        }

        private fun keyObserver() {
            combine(keyFlow, cacheFlow) { key, source ->
                onlineFlow.value = source.filter { (_, module) ->
                    com.dergoogler.mmrl.model.online.RepositoryListing.matches(module, key)
                }
            }.launchIn(viewModelScope)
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

        fun setRepositoryMenu(value: RepositoryMenu) {
            viewModelScope.launch {
                userPreferencesRepository.setRepositoryMenu(value)
            }
        }

        @AssistedFactory
        interface Factory {
            fun create(repo: Repo): RepositoryViewModel
        }

        companion object {
            @Composable
            fun build(repo: Repo): RepositoryViewModel =
                hiltViewModel<RepositoryViewModel, Factory> { factory ->
                    factory.create(repo)
                }
        }
    }
