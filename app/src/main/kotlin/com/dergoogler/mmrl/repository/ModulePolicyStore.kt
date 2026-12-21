package com.dergoogler.mmrl.repository

import android.content.Context
import android.os.Build
import android.util.AtomicFile
import com.dergoogler.mmrl.model.ModuleIdentity
import com.dergoogler.mmrl.model.local.ModuleSnapshot
import com.dergoogler.mmrl.model.local.ModuleSnapshotItem
import com.dergoogler.mmrl.model.local.ModuleVersionPolicy
import com.dergoogler.mmrl.model.local.ModuleVersionPolicyMode
import com.dergoogler.mmrl.model.local.State
import com.dergoogler.mmrl.platform.Platform
import com.dergoogler.mmrl.platform.content.LocalModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

class ModulePolicyStore internal constructor(context: Context) {
    private val mutex = kotlinx.coroutines.sync.Mutex()
    private val root = File(context.filesDir, "module-governor").apply { mkdirs() }
    private val policiesFile = AtomicFile(File(root, "version-policies.json"))
    private val snapshotsFile = AtomicFile(File(root, "snapshots.json"))
    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private val initialPolicies = runCatching { loadPolicies() }
    @Volatile var policyError = initialPolicies.exceptionOrNull()?.let { "Version policy file is unreadable; changes and installs are blocked until recovered" }
        private set
    private val policiesFlow = MutableStateFlow(initialPolicies.getOrDefault(emptyMap()))
    val policies = policiesFlow.asStateFlow()

    private val initialSnapshots = runCatching { loadSnapshots() }
    val snapshotError = initialSnapshots.exceptionOrNull()?.let { "Snapshot file is unreadable; capture and deletion are blocked until recovered" }
    private val snapshotsFlow = MutableStateFlow(initialSnapshots.getOrDefault(emptyList()))
    val snapshots = snapshotsFlow.asStateFlow()

    suspend fun <T> withPolicyLock(block: suspend () -> T): T = mutex.withLock { block() }

    fun policy(id: String): ModuleVersionPolicy? = policies.value[ModuleIdentity.canonical(id)]

    fun permits(id: String, versionCode: Int?): Boolean =
        policyError == null && (policy(id)?.permits(versionCode) != false)

    fun requireAllowed(id: String, code: Int?) {
        check(policyError == null) { checkNotNull(policyError) }
        check(permits(id, code)) { "Version policy blocks $id (version code ${code ?: "unknown"}): ${policy(id)?.statusLabel()}" }
    }

    fun requireArtifactAllowed(moduleId: String, advertisedCode: Int?, props: Map<String, String>) {
        val id = props["id"]
        require(id != null && ModuleIdentity.isSafeId(id) && ModuleIdentity.matches(moduleId, id)) {
            "Downloaded ZIP does not match the selected module identity"
        }
        requireAllowed(moduleId, advertisedCode)
        requireAllowed(id, props["versionCode"]?.toIntOrNull())
    }

    suspend fun setPolicy(policy: ModuleVersionPolicy, clearLegacy: suspend () -> Unit = {}) = withContext(Dispatchers.IO) { mutex.withLock {
        check(policyError == null) { checkNotNull(policyError) }
        policy.validate()
        clearLegacy()
        val normalizedId = ModuleIdentity.normalize(policy.moduleId)
        val updated = policiesFlow.value.toMutableMap()
        if (policy.mode == ModuleVersionPolicyMode.FOLLOW_LATEST) {
            updated.remove(normalizedId)
        } else {
            updated[normalizedId] = policy.copy(moduleId = normalizedId)
        }
        try {
            persistPolicies(updated)
            policiesFlow.value = updated.toMap()
        } catch (failure: Exception) {
            policyError = "Version policy write failed; restart after recovering the file"
            throw failure
        }
    } }

    suspend fun saveSnapshot(
        label: String,
        inventory: suspend () -> Triple<Platform, List<LocalModule>, Set<String>>,
    ): ModuleSnapshot = withContext(Dispatchers.IO) { mutex.withLock {
        check(snapshotError == null) { checkNotNull(snapshotError) }
        check(policyError == null) { checkNotNull(policyError) }
        require(label.length <= 120) { "Snapshot label too long" }
        val (platform, modules, disabled) = inventory()
        val policies = policiesFlow.value
        val now = System.currentTimeMillis()
        val snapshot = ModuleSnapshot(
            id = UUID.randomUUID().toString(),
            label = label.ifBlank { "Known-good modules" },
            createdAt = now,
            manager = platform.snapshotName(),
            androidSdk = Build.VERSION.SDK_INT,
            metadataOnly = true,
            cachedZipCount = 0,
            modules = snapshotItems(modules, policies, disabled),
        )
        val updated = listOf(snapshot) + snapshotsFlow.value.filterNot { it.id == snapshot.id }
        val trimmed = updated.take(MAX_SNAPSHOTS)
        persistSnapshots(trimmed)
        snapshotsFlow.value = trimmed
        snapshot
    } }

    suspend fun deleteSnapshot(id: String) = withContext(Dispatchers.IO) { mutex.withLock {
        check(snapshotError == null) { checkNotNull(snapshotError) }
        val updated = snapshotsFlow.value.filterNot { it.id == id }
        persistSnapshots(updated)
        snapshotsFlow.value = updated
    } }

    fun snapshotItems(modules: List<LocalModule>, policies: Map<String, ModuleVersionPolicy> = policiesFlow.value, disabledNotifications: Set<String> = emptySet()): List<ModuleSnapshotItem> =
        modules.map { module ->
            ModuleSnapshotItem(module.id.id, module.name, module.version, module.versionCode, module.author,
                module.description, module.state == State.ENABLE || module.state == State.UPDATE, module.state.name,
                module.size, module.lastUpdated, policies[ModuleIdentity.canonical(module.id.id)],
                ModuleIdentity.canonical(module.id.id) !in disabledNotifications)
        }.sortedBy { it.name.lowercase(java.util.Locale.ROOT) }

    private fun loadPolicies(): Map<String, ModuleVersionPolicy> {
        if (!policiesFile.baseFile.isFile && !File(policiesFile.baseFile.path + ".bak").isFile) return emptyMap()
        val envelope = json.decodeFromString(PolicyEnvelope.serializer(), policiesFile.readFully().toString(Charsets.UTF_8))
        require(envelope.version == 1)
        val policies = envelope.policies.map { it.validate() }.associateBy { ModuleIdentity.canonical(it.moduleId) }
        require(policies.size == envelope.policies.size) { "Duplicate policy identity" }
        return policies
    }

    private fun loadSnapshots(): List<ModuleSnapshot> {
        if (!snapshotsFile.baseFile.isFile && !File(snapshotsFile.baseFile.path + ".bak").isFile) return emptyList()
        val envelope = json.decodeFromString(SnapshotEnvelope.serializer(), snapshotsFile.readFully().toString(Charsets.UTF_8))
        require(envelope.version == 1 && envelope.snapshots.map { it.id }.distinct().size == envelope.snapshots.size)
        return envelope.snapshots.sortedByDescending { it.createdAt }.take(MAX_SNAPSHOTS)
    }

    private fun persistPolicies(policies: Map<String, ModuleVersionPolicy>) {
        writeAtomic(
            policiesFile,
            json.encodeToString(
                PolicyEnvelope.serializer(),
                PolicyEnvelope(policies = policies.values.sortedBy { it.moduleId }),
            ).toByteArray(Charsets.UTF_8),
        )
    }

    private fun persistSnapshots(snapshots: List<ModuleSnapshot>) {
        writeAtomic(
            snapshotsFile,
            json.encodeToString(
                SnapshotEnvelope.serializer(),
                SnapshotEnvelope(snapshots = snapshots.sortedByDescending { it.createdAt }.take(MAX_SNAPSHOTS)),
            ).toByteArray(Charsets.UTF_8),
        )
    }

    private fun writeAtomic(
        file: AtomicFile,
        payload: ByteArray,
    ) {
        val stream = file.startWrite()
        try {
            stream.write(payload)
            stream.flush()
            file.finishWrite(stream)
        } catch (error: Throwable) {
            file.failWrite(stream)
            throw error
        }
        check(file.readFully().contentEquals(payload)) { "Atomic policy store write failed" }
    }

    @Serializable
    private data class PolicyEnvelope(
        val version: Int = 1,
        val policies: List<ModuleVersionPolicy> = emptyList(),
    )

    @Serializable
    private data class SnapshotEnvelope(
        val version: Int = 1,
        val snapshots: List<ModuleSnapshot> = emptyList(),
    )

    companion object {
        private const val MAX_SNAPSHOTS = 12
        @Volatile private var instance: ModulePolicyStore? = null
        fun get(context: Context): ModulePolicyStore = instance ?: synchronized(this) {
            instance ?: ModulePolicyStore(context.applicationContext).also { instance = it }
        }
    }
}

internal fun Platform.snapshotName(): String = when (name) {
    "KsuNext" -> "KernelSU Next"
    "SukiSU" -> "SukiSU Ultra"
    "NonRoot" -> "Non-root"
    else -> name
}
