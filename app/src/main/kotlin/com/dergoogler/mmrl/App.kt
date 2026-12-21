package com.dergoogler.mmrl

import android.app.Application
import android.content.Context
import com.dergoogler.mmrl.app.utils.NotificationUtils
import com.dergoogler.mmrl.network.NetworkUtils
import com.dergoogler.mmrl.platform.PlatformManager
import com.toxicbakery.logging.Arbor
import com.toxicbakery.logging.LogCatSeedling
import dagger.hilt.android.HiltAndroidApp
import dagger.hilt.android.EntryPointAccessors
import com.dergoogler.mmrl.service.RepositoryRefreshEntryPoint
import com.dergoogler.mmrl.service.RepositoryService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import timber.log.Timber

@HiltAndroidApp
class App : Application() {
    init {
        Arbor.sow(LogCatSeedling())
    }

    override fun onCreate() {
        super.onCreate()
        app = this

        PlatformManager.setHiddenApiExemptions()

        NotificationUtils.init(this)
        NetworkUtils.setCacheDir(cacheDir)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val preferences = EntryPointAccessors.fromApplication(this@App, RepositoryRefreshEntryPoint::class.java)
                    .userPreferencesRepository().data.first()
                if (preferences.repositoryServiceEnabled) RepositoryService.start(this@App, preferences.autoUpdateReposInterval)
                else RepositoryService.stop(this@App)
            } catch (error: Exception) {
                Timber.e(error, "Unable to restore repository refresh schedule")
            }
        }
    }

    companion object {
        private lateinit var app: App
        val context: Context get() = app
    }
}
