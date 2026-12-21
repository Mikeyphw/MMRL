package com.dergoogler.mmrl.model.local

import com.dergoogler.mmrl.model.ModuleIdentity
import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable
enum class ModuleVersionPolicyMode {
    FOLLOW_LATEST,
    IGNORE_UPDATES,
    PIN_CURRENT,
    MAX_VERSION_CODE,
}

@Serializable
data class ModuleVersionPolicy(
    val moduleId: String,
    val mode: ModuleVersionPolicyMode = ModuleVersionPolicyMode.FOLLOW_LATEST,
    val lockedVersion: String? = null,
    val lockedVersionCode: Int? = null,
    val maxVersionCode: Int? = null,
    val reason: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    val normalizedModuleId: String
        get() = ModuleIdentity.normalize(moduleId)

    val isLocked: Boolean
        get() = mode != ModuleVersionPolicyMode.FOLLOW_LATEST

    fun blocks(candidateVersionCode: Int): Boolean = when (mode) {
        ModuleVersionPolicyMode.FOLLOW_LATEST -> false
        ModuleVersionPolicyMode.IGNORE_UPDATES -> true
        ModuleVersionPolicyMode.PIN_CURRENT -> candidateVersionCode < 0 || lockedVersionCode?.let { candidateVersionCode > it } != false
        ModuleVersionPolicyMode.MAX_VERSION_CODE -> candidateVersionCode < 0 || maxVersionCode?.let { candidateVersionCode > it } != false
    }

    fun validate(): ModuleVersionPolicy {
        require(ModuleIdentity.isSafeId(moduleId)) { "Invalid module policy ID" }
        when (mode) {
            ModuleVersionPolicyMode.PIN_CURRENT -> require(lockedVersionCode != null && lockedVersionCode >= 0) { "A pin requires a valid version code" }
            ModuleVersionPolicyMode.MAX_VERSION_CODE -> require(maxVersionCode != null && maxVersionCode >= 0) { "A cap requires a valid version code" }
            else -> Unit
        }
        return this
    }

    fun permits(candidateVersionCode: Int?): Boolean =
        mode == ModuleVersionPolicyMode.FOLLOW_LATEST || (candidateVersionCode != null && candidateVersionCode >= 0 && !blocks(candidateVersionCode))

    fun statusLabel(candidateVersion: String? = null): String = when (mode) {
        ModuleVersionPolicyMode.FOLLOW_LATEST -> "Following latest"
        ModuleVersionPolicyMode.IGNORE_UPDATES -> "Updates ignored"
        ModuleVersionPolicyMode.PIN_CURRENT -> buildString {
            append("Locked")
            lockedVersion?.takeIf(String::isNotBlank)?.let { append(" at ").append(it) }
            candidateVersion?.takeIf(String::isNotBlank)?.let { append(" · newer ").append(it) }
        }
        ModuleVersionPolicyMode.MAX_VERSION_CODE -> buildString {
            append("Max")
            maxVersionCode?.let { append(" ").append(it) }
            candidateVersion?.takeIf(String::isNotBlank)?.let { append(" · newer ").append(it) }
        }
    }

    companion object {
        fun follow(moduleId: String) = ModuleVersionPolicy(
            moduleId = ModuleIdentity.normalize(moduleId),
            mode = ModuleVersionPolicyMode.FOLLOW_LATEST,
        )

        fun ignore(moduleId: String) = ModuleVersionPolicy(
            moduleId = ModuleIdentity.normalize(moduleId),
            mode = ModuleVersionPolicyMode.IGNORE_UPDATES,
            reason = "Ignored from Installed modules",
        )

        fun pinCurrent(
            moduleId: String,
            version: String,
            versionCode: Int,
        ) = ModuleVersionPolicy(
            moduleId = ModuleIdentity.normalize(moduleId),
            mode = ModuleVersionPolicyMode.PIN_CURRENT,
            lockedVersion = version,
            lockedVersionCode = versionCode,
            maxVersionCode = versionCode,
            reason = "Pinned current stable version",
        )

        fun maxCurrent(
            moduleId: String,
            version: String,
            versionCode: Int,
        ) = ModuleVersionPolicy(
            moduleId = ModuleIdentity.normalize(moduleId),
            mode = ModuleVersionPolicyMode.MAX_VERSION_CODE,
            lockedVersion = version,
            lockedVersionCode = versionCode,
            maxVersionCode = versionCode,
            reason = "Allowed only up to this version",
        )
    }
}

@Serializable
data class ModuleSnapshot(
    val id: String,
    val label: String,
    val createdAt: Long,
    val manager: String,
    val androidSdk: Int,
    val metadataOnly: Boolean = true,
    val cachedZipCount: Int = 0,
    val modules: List<ModuleSnapshotItem>,
) {
    val enabledCount: Int
        get() = modules.count { it.enabled }
}

@Serializable
data class ModuleSnapshotItem(
    val id: String,
    val name: String,
    val version: String,
    val versionCode: Int,
    val author: String,
    val description: String,
    val enabled: Boolean,
    val state: String,
    val size: Long,
    val lastUpdated: Long,
    val policy: ModuleVersionPolicy? = null,
    val notificationsEnabled: Boolean = true,
)

enum class ModuleSnapshotPlanStatus {
    CURRENT,
    VERSION_CHANGED,
    STATE_CHANGED,
    MISSING,
    EXTRA,
    REVIEW,
}

data class ModuleSnapshotPlanItem(
    val moduleId: String,
    val title: String,
    val status: ModuleSnapshotPlanStatus,
    val summary: String,
    val destructive: Boolean = false,
)

object ModuleSnapshotPlanner {
    fun compare(
        snapshot: ModuleSnapshot,
        current: List<ModuleSnapshotItem>,
    ): List<ModuleSnapshotPlanItem> {
        val currentById = current.groupBy { ModuleIdentity.canonical(it.id) }
        val snapshotById = snapshot.modules.groupBy { ModuleIdentity.canonical(it.id) }
        return (currentById.keys + snapshotById.keys).map { id ->
            val present = currentById[id].orEmpty()
            val saved = snapshotById[id].orEmpty()
            val title = (saved.firstOrNull() ?: present.first()).name
            if (present.size > 1 || saved.size > 1) {
                ModuleSnapshotPlanItem(id, title, ModuleSnapshotPlanStatus.REVIEW, "Ambiguous module identity; inspect both inventories.")
            } else if (present.isEmpty()) {
                ModuleSnapshotPlanItem(id, title, ModuleSnapshotPlanStatus.MISSING, "Not installed; saved version ${saved.single().version} (${saved.single().versionCode})")
            } else if (saved.isEmpty()) {
                ModuleSnapshotPlanItem(id, title, ModuleSnapshotPlanStatus.EXTRA, "Installed but absent from snapshot", destructive = true)
            } else {
                val before = saved.single()
                val now = present.single()
                val versionChanged = before.versionCode != now.versionCode || before.version != now.version
                val stateChanged = before.state != now.state || before.enabled != now.enabled
                val policyChanged = before.policy?.semanticKey() != now.policy?.semanticKey()
                val changes = buildList {
                    if (versionChanged) add("Version: ${before.version} (${before.versionCode}) → ${now.version} (${now.versionCode})")
                    if (stateChanged) add("State: ${before.state} → ${now.state}")
                    if (before.notificationsEnabled != now.notificationsEnabled) add("Legacy update notification preference changed")
                    if (policyChanged) add("Policy: ${before.policy?.statusLabel() ?: "Following latest"} → ${now.policy?.statusLabel() ?: "Following latest"}")
                    if (before.name != now.name || before.author != now.author || before.description != now.description) add("Module metadata changed")
                    if (before.size != now.size) add("Size: ${before.size} → ${now.size} bytes")
                    if (before.lastUpdated != now.lastUpdated) add("Last-modified timestamp changed")
                }
                val status = when {
                    versionChanged -> ModuleSnapshotPlanStatus.VERSION_CHANGED
                    stateChanged -> ModuleSnapshotPlanStatus.STATE_CHANGED
                    changes.isNotEmpty() -> ModuleSnapshotPlanStatus.REVIEW
                    else -> ModuleSnapshotPlanStatus.CURRENT
                }
                ModuleSnapshotPlanItem(id, title, status, changes.ifEmpty { listOf("Matches saved version, state and policy") }.joinToString("; "))
            }
        }.sortedWith(compareBy<ModuleSnapshotPlanItem> { it.status == ModuleSnapshotPlanStatus.CURRENT }
            .thenByDescending { it.destructive }.thenBy { it.title.lowercase(Locale.ROOT) }.thenBy { it.moduleId })
    }

    private fun ModuleVersionPolicy.semanticKey(): Pair<ModuleVersionPolicyMode, Int?>? = when (mode) {
        ModuleVersionPolicyMode.FOLLOW_LATEST -> null
        ModuleVersionPolicyMode.IGNORE_UPDATES -> mode to null
        ModuleVersionPolicyMode.PIN_CURRENT -> mode to lockedVersionCode
        ModuleVersionPolicyMode.MAX_VERSION_CODE -> mode to maxVersionCode
    }
}
