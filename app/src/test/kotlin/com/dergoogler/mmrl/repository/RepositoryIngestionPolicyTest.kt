package com.dergoogler.mmrl.repository

import com.dergoogler.mmrl.model.online.ModulesJsonMetadata
import com.dergoogler.mmrl.model.online.VersionItem
import com.dergoogler.mmrl.model.online.ModulesJson
import com.dergoogler.mmrl.model.online.OnlineModule
import com.dergoogler.mmrl.model.online.TrackJson
import org.junit.Assert.assertSame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RepositoryIngestionPolicyTest {
    private fun module(id: String) = OnlineModule(
        id = id,
        name = id,
        version = "1",
        versionCode = 1,
        author = "test",
        track = TrackJson(typeName = "ONLINE_JSON"),
        versions = emptyList(),
    )

    private fun catalog(vararg ids: String) =
        ModulesJson(name = "test", metadata = ModulesJsonMetadata(1, 0f), modules = ids.map(::module))

    @Test
    fun `valid distinct module ids are preserved exactly`() {
        val source = catalog("module_A", "module-b")
        assertSame(source, RepositoryIngestionPolicy.validateModulesJson(source))
    }

    @Test
    fun `source ownership is derived from requested repository not payload`() {
        val item = VersionItem(repoUrl = "other", timestamp = 0f, version = "1", versionCode = 1, zipUrl = "https://example.org/a.zip")
        val catalog = catalog("a").copy(modules = listOf(module("a").copy(repoUrl = "other", versions = listOf(item))))
        val bound = RepositorySourceLoader.bindSource(catalog, "https://example.org/catalog")
        assertEquals("https://example.org/catalog", bound.modules.single().repoUrl)
        assertEquals("https://example.org/catalog", bound.modules.single().versions.single().repoUrl)
    }

    @Test
    fun `unsupported formats and unsafe version URLs are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            RepositoryIngestionPolicy.validateModulesJson(catalog("a").copy(metadata = ModulesJsonMetadata(2, 0f)))
        }
        val item = VersionItem(timestamp = 0f, version = "1", versionCode = 1, zipUrl = "http://example.org/a.zip")
        assertThrows(IllegalArgumentException::class.java) {
            RepositoryIngestionPolicy.validateModulesJson(catalog("a").copy(modules = listOf(module("a").copy(versions = listOf(item)))))
        }
        val safe = item.copy(zipUrl = "https://example.org/a.zip")
        assertThrows(IllegalArgumentException::class.java) {
            RepositoryIngestionPolicy.validateModulesJson(catalog("a").copy(modules = listOf(module("a").copy(versions = listOf(safe, safe)))))
        }
    }

    @Test
    fun `case insensitive duplicate identities are refused`() {
        assertThrows(IllegalArgumentException::class.java) {
            RepositoryIngestionPolicy.validateModulesJson(catalog("module_A", "MODULE_a"))
        }
    }

    @Test
    fun `unsafe directory identifiers are refused`() {
        for (id in listOf("../module", ".", "..", "a/b", "a b")) {
            assertThrows(IllegalArgumentException::class.java) {
                RepositoryIngestionPolicy.validateModulesJson(catalog(id))
            }
        }
    }
}
