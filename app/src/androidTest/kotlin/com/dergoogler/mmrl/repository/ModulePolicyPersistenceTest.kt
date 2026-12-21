package com.dergoogler.mmrl.repository

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.dergoogler.mmrl.model.local.ModuleVersionPolicy
import com.dergoogler.mmrl.platform.Platform
import com.dergoogler.mmrl.platform.content.LocalModule
import com.dergoogler.mmrl.platform.content.State
import com.dergoogler.mmrl.platform.model.ModId
import java.io.File
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ModulePolicyPersistenceTest {
    private fun withStore(block: suspend (Context, ModulePolicyStore) -> Unit) = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(app.cacheDir, "policy-test-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) { override fun getFilesDir() = dir }
        try { block(context, ModulePolicyStore(context)) } finally { dir.deleteRecursively() }
    }

    @Test fun concurrentPolicyWritesAndArchiveAuthorizationSurviveReload() = withStore { context, store ->
        kotlinx.coroutines.coroutineScope {
            (0..9).map { n -> async { store.setPolicy(ModuleVersionPolicy.pinCurrent("module$n", "v10", 10)) } }.awaitAll()
        }
        val reloaded = ModulePolicyStore(context)
        assertEquals(10, reloaded.policies.value.size)
        reloaded.requireArtifactAllowed("MODULE2", 10, mapOf("id" to "module2", "versionCode" to "10"))
        assertThrows(IllegalStateException::class.java) {
            reloaded.requireArtifactAllowed("module2", 10, mapOf("id" to "module2", "versionCode" to "11"))
        }
        assertThrows(IllegalStateException::class.java) {
            reloaded.requireArtifactAllowed("module2", 11, mapOf("id" to "module2", "versionCode" to "10"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            reloaded.requireArtifactAllowed("module2", 10, mapOf("id" to "other", "versionCode" to "10"))
        }
        reloaded.setPolicy(ModuleVersionPolicy.follow("MODULE2"))
        assertNull(ModulePolicyStore(context).policy("module2"))
    }

    @Test fun snapshotsCaptureCompleteInventoryAndPersistDeletion() = withStore { context, store ->
        val module = LocalModule(ModId("Module"), "Module", "v10", 10, "Author", "Desc", "", State.UPDATE, 1L, 2L)
        store.setPolicy(ModuleVersionPolicy.ignore("Module"))
        val saved = store.saveSnapshot("Known good") { Triple(Platform.Magisk, listOf(module), setOf("module")) }
        val reloaded = ModulePolicyStore(context)
        assertEquals(saved, reloaded.snapshots.value.single())
        assertEquals("UPDATE", saved.modules.single().state)
        assertFalse(saved.modules.single().notificationsEnabled)
        assertNotNull(saved.modules.single().policy)
        assertTrue(saved.metadataOnly)
        val empty = reloaded.saveSnapshot("Empty") { Triple(Platform.Magisk, emptyList(), emptySet()) }
        assertTrue(empty.modules.isEmpty())
        reloaded.deleteSnapshot(saved.id)
        assertEquals(listOf(empty.id), ModulePolicyStore(context).snapshots.value.map { it.id })
    }

    @Test fun corruptPolicyFileFailsClosedAndIsNotOverwritten() = withStore { context, store ->
        store.setPolicy(ModuleVersionPolicy.ignore("m"))
        val file = File(context.filesDir, "module-governor/version-policies.json")
        file.writeText("broken")
        val reloaded = ModulePolicyStore(context)
        assertNotNull(reloaded.policyError)
        assertFalse(reloaded.permits("m", 1))
        assertThrows(IllegalStateException::class.java) { reloaded.requireAllowed("m", 1) }
        assertEquals("broken", file.readText())
    }
}
