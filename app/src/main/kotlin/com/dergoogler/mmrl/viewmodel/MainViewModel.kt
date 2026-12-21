package com.dergoogler.mmrl.viewmodel

import android.app.Application
import androidx.compose.runtime.mutableStateMapOf
import androidx.lifecycle.viewModelScope
import com.dergoogler.mmrl.datastore.UserPreferencesRepository
import com.dergoogler.mmrl.model.json.UpdateJson
import com.dergoogler.mmrl.model.online.VersionItem
import com.dergoogler.mmrl.repository.LocalRepository
import com.dergoogler.mmrl.repository.ModulesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class MainViewModel
    @Inject
    constructor(
        application: Application,
        localRepository: LocalRepository,
        modulesRepository: ModulesRepository,
        userPreferencesRepository: UserPreferencesRepository,
    ) : MMRLViewModel(application, localRepository, modulesRepository, userPreferencesRepository) {
        private val _updatableModuleCount = MutableStateFlow(0)
        val updatableModuleCount: StateFlow<Int> = _updatableModuleCount

        val versionItemCache = mutableStateMapOf<String, VersionItem?>()

        init {
            viewModelScope.launch {
                modulesRepository.eligibleUpdates.collect { updates ->
                    versionItemCache.clear()
                    versionItemCache.putAll(updates)
                    _updatableModuleCount.value = updates.size
                }
            }
        }

        fun refreshUpdatableModules() {
            modulesRepository.refreshUpdateCandidates()
        }
    }
