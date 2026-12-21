package com.dergoogler.mmrl.model.local

import com.dergoogler.mmrl.model.online.VersionItem
import com.dergoogler.mmrl.repository.ModuleUpdateSelection
import org.junit.Assert.*
import org.junit.Test

class VersionPolicyIntegrationTest {
    private fun version(code: Int, source: String) = VersionItem(repoUrl = source, timestamp = 0f, version = "v$code",
        versionCode = code, zipUrl = "https://example.org/$source.zip")

    @Test fun selectHighestAllowedAcrossAllSourceTypes() {
        val candidates = listOf(version(30, "github"), version(22, "kernelsu"), version(25, "mmrl"), version(24, "updateJson"))
        val cap = ModuleVersionPolicy("m", ModuleVersionPolicyMode.MAX_VERSION_CODE, maxVersionCode = 24)
        assertEquals(24, ModuleUpdateSelection.select(20, candidates, cap)?.versionCode)
        assertEquals(30, ModuleUpdateSelection.select(20, candidates, null)?.versionCode)
        assertNull(ModuleUpdateSelection.select(20, candidates, ModuleVersionPolicy.ignore("m")))
        assertNull(ModuleUpdateSelection.select(20, candidates, ModuleVersionPolicy.pinCurrent("m", "v20", 20)))
        assertNull(ModuleUpdateSelection.select(20, candidates, null, enabled = false))
    }

    @Test fun rejectMalformedOrUnknownRestrictiveVersions() {
        val missingCap = ModuleVersionPolicy("m", ModuleVersionPolicyMode.MAX_VERSION_CODE)
        assertThrows(IllegalArgumentException::class.java) { missingCap.validate() }
        assertFalse(missingCap.permits(1))
        val pin = ModuleVersionPolicy.pinCurrent("M", "v10", 10)
        assertTrue(pin.permits(9))
        assertTrue(pin.permits(10))
        assertFalse(pin.permits(11))
        assertFalse(pin.permits(null))
        assertFalse(pin.permits(-1))
        assertTrue(ModuleVersionPolicy.follow("m").permits(null))
    }

    private fun item(id: String, code: Int = 10, state: String = "ENABLE", policy: ModuleVersionPolicy? = null) =
        ModuleSnapshotItem(id, id, "v$code", code, "Author", "Desc", state in setOf("ENABLE", "UPDATE"), state, 1, 2, policy)

    @Test fun snapshotReportsSimultaneousAndNonBooleanStateChanges() {
        val saved = ModuleSnapshot("snapshot", "Saved", 1, "Magisk", 35, modules =
            listOf(item("A", policy = ModuleVersionPolicy.pinCurrent("a", "v10", 10)), item("B"), item("missing")))
        val now = listOf(item("a", 12, "DISABLE", ModuleVersionPolicy.ignore("a")), item("B", state = "UPDATE"), item("extra"))
        val diff = ModuleSnapshotPlanner.compare(saved, now).associateBy { it.moduleId }
        assertEquals(ModuleSnapshotPlanStatus.VERSION_CHANGED, diff["a"]?.status)
        assertTrue(diff["a"]!!.summary.contains("State:"))
        assertTrue(diff["a"]!!.summary.contains("Policy:"))
        assertEquals(ModuleSnapshotPlanStatus.STATE_CHANGED, diff["b"]?.status)
        assertEquals(ModuleSnapshotPlanStatus.MISSING, diff["missing"]?.status)
        assertEquals(ModuleSnapshotPlanStatus.EXTRA, diff["extra"]?.status)
    }

    @Test fun duplicateCanonicalIdentityIsNotSilentlyCollapsed() {
        val saved = ModuleSnapshot("snapshot", "Saved", 1, "Magisk", 35, modules = listOf(item("M")))
        val result = ModuleSnapshotPlanner.compare(saved, listOf(item("M"), item("m")))
        assertEquals(ModuleSnapshotPlanStatus.REVIEW, result.single().status)
    }

    @Test fun timestampsAndPolicyReasonsDoNotInventPolicyChanges() {
        val pin = ModuleVersionPolicy.pinCurrent("m", "v10", 10)
        val saved = ModuleSnapshot("s", "Saved", 1, "Magisk", 35, modules = listOf(item("m", policy = pin)))
        val result = ModuleSnapshotPlanner.compare(saved, listOf(item("m", policy = pin.copy(updatedAt = 99, reason = "Other"))))
        assertEquals(ModuleSnapshotPlanStatus.CURRENT, result.single().status)
    }
}
