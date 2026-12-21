package com.dergoogler.mmrl.operation

import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.dergoogler.mmrl.R
import com.dergoogler.mmrl.app.utils.NotificationUtils
import com.dergoogler.mmrl.model.ModuleIdentity
import com.dergoogler.mmrl.platform.content.LocalModule
import org.json.JSONObject

/**
 * Active-only mutation guard. A command is never replayed on process death. An interrupted
 * command is reconciled against a fresh root inventory and its unknown outcome is reported.
 * Finished commands are removed; no operation history or Activity feature is introduced.
 */
internal object ActiveModuleOperations {
    private val live = mutableSetOf<String>()
    private fun prefs(context: Context) = context.getSharedPreferences("active_module_operations_v1", Context.MODE_PRIVATE)
    private fun key(id: String) = ModuleIdentity.canonical(id)

    @Synchronized
    fun <T> withStableInventory(context: Context, read: () -> T): T {
        check(live.isEmpty() && prefs(context).all.isEmpty()) { "Module operations are active or awaiting reconciliation; refresh and retry" }
        return read()
    }

    @Synchronized
    fun begin(context: Context, id: String, action: String, expected: String? = null) {
        require(ModuleIdentity.isSafeId(id)) { "Invalid module identity" }
        val key = key(id)
        check(key !in live && !prefs(context).contains(key)) { "A module operation is active or awaiting reconciliation" }
        val json = JSONObject().put("id", id).put("action", action).put("expected", expected ?: "")
        check(prefs(context).edit().putString(key, json.toString()).commit()) { "Cannot record active module operation" }
        live.add(key)
    }

    @Synchronized
    fun end(context: Context, id: String, knownOutcome: Boolean) {
        val key = key(id)
        live.remove(key)
        if (knownOutcome) check(prefs(context).edit().remove(key).commit()) { "Cannot clear completed operation" }
    }

    @Synchronized
    fun reconcile(context: Context, modules: List<LocalModule>) {
        val store = prefs(context)
        for ((key, value) in store.all) {
            if (key in live) continue
            val entry = JSONObject(value as String)
            val id = entry.getString("id")
            val matches = modules.filter { ModuleIdentity.matches(it.id.id, id) }
            if (matches.size > 1) continue
            val observed = matches.singleOrNull()
            // Even an observed expected state is not proof that the interrupted command completed.
            val message = if (observed == null) "Module not present" else
                "Observed ${observed.state.name.lowercase()}: ${observed.version} (${observed.versionCode})"
            runCatching {
                NotificationManagerCompat.from(context).notify(0x40100000 xor key.hashCode(),
                    NotificationCompat.Builder(context, NotificationUtils.CHANNEL_ID_MODULE)
                        .setSmallIcon(R.drawable.file_3d)
                        .setContentTitle("Interrupted module operation: $id")
                        .setContentText("$message. Command not replayed.")
                        .setStyle(NotificationCompat.BigTextStyle().bigText("$message. Previous operation outcome cannot be proven; review the current module before retrying."))
                        .setAutoCancel(true).build())
            }
            // This is an observation, not a success receipt. The fresh inventory now governs
            // subsequent explicit user actions.
            check(store.edit().remove(key).commit()) { "Cannot clear reconciled operation" }
        }
    }
}
