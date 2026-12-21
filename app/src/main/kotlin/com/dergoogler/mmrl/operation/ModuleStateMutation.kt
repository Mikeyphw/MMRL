package com.dergoogler.mmrl.operation

import android.content.Context
import com.dergoogler.mmrl.platform.PlatformManager
import com.dergoogler.mmrl.platform.content.State
import com.dergoogler.mmrl.platform.model.ModId
import com.dergoogler.mmrl.platform.stub.IModuleOpsCallback
import com.dergoogler.mmrl.repository.ModulesRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable

/** A process-owned explicit mutation survives UI detachment, never runs twice for the same ID. */
internal object ModuleStateMutation {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun execute(context: Context, repository: ModulesRepository, id: ModId, target: State, useShell: Boolean) {
        scope.async {
            val app = context.applicationContext
            ActiveModuleOperations.begin(app, id.id, "state", target.name)
            var known = false
            try {
                val acknowledged = CompletableDeferred<Boolean>()
                val callback = object : IModuleOpsCallback.Stub() {
                    override fun onSuccess(actual: ModId) {
                        if (actual == id) acknowledged.complete(true)
                    }
                    override fun onFailure(actual: ModId, msg: String?) {
                        if (actual == id) acknowledged.complete(false)
                    }
                }
                val manager = PlatformManager.moduleManager
                when (target) {
                    State.ENABLE -> manager.enable(id, useShell, callback)
                    State.DISABLE -> manager.disable(id, useShell, callback)
                    State.REMOVE -> manager.remove(id, useShell, callback)
                    State.UPDATE -> error("Update is not a module state toggle")
                }
                val accepted = withTimeout(60_000) { acknowledged.await() }
                val observed = manager.getModuleById(id)
                val matches = observed?.state == target || (target == State.REMOVE && observed == null)
                known = true // backend returned, and an authoritative observation was obtained
                check(accepted && matches) { "Module state change was not confirmed by the root backend" }
            } finally {
                withContext(NonCancellable) {
                    ActiveModuleOperations.end(app, id.id, known)
                    runCatching { repository.getLocalAll() }.onFailure { timber.log.Timber.w(it, "Module state reconciliation deferred") }
                }
            }
        }.await()
    }
}
