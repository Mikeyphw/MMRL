package com.dergoogler.mmrl.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleIdentityTest {
    @Test
    fun `identity ignores case and surrounding whitespace`() {
        assertTrue(ModuleIdentity.matches("  Tricky_Store ", "tricky_store"))
    }

    @Test
    fun `different module ids never match`() {
        assertFalse(ModuleIdentity.matches("module_a", "module_b"))
    }

    @Test
    fun `physical ids reject traversal and whitespace`() {
        for (id in listOf("", ".", "..", "../module", "a/b", "a\\b", " a", "a b", "a%2fb")) {
            assertFalse(id, ModuleIdentity.isSafeId(id))
        }
        for (id in listOf("Tricky_Store", "module.a-1", "123")) {
            assertTrue(id, ModuleIdentity.isSafeId(id))
        }
    }

    @Test
    fun `ordinary module identity has no hidden alias expansion`() {
        assertEquals("example.module", ModuleIdentity.canonical("  EXAMPLE.MODULE "))
        assertEquals(setOf("example.module"), ModuleIdentity.aliasesFor(" Example.Module "))
    }
}
