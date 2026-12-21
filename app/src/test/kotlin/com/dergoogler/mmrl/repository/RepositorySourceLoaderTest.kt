package com.dergoogler.mmrl.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RepositorySourceLoaderTest {
    @Test fun directAndConventionalUrls() {
        assertEquals("https://example.org/repo/json/modules.json", RepositorySourceLoader.resolveModulesUrl("example.org/repo"))
        assertEquals("https://example.org/modules.json?x=1", RepositorySourceLoader.resolveModulesUrl("https://example.org/modules.json?x=1"))
        assertEquals("https://example.org/repo/json/modules.json?x=1", RepositorySourceLoader.resolveModulesUrl("https://example.org/repo?x=1"))
        assertThrows(IllegalArgumentException::class.java) { RepositorySourceLoader.resolveModulesUrl("https://user:pass@example.org") }
    }
}
