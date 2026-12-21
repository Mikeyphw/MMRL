package com.dergoogler.mmrl.service

import android.content.Context

/** Compatibility entry point for settings and the boot receiver. WorkManager owns actual refreshes. */
object RepositoryService {
    fun start(context: Context, interval: Long) = RepositoryRefreshWorker.schedule(context, interval)
    fun stop(context: Context) = RepositoryRefreshWorker.cancel(context)
}
