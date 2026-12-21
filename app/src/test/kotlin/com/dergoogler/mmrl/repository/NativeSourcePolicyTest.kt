package com.dergoogler.mmrl.repository

import com.dergoogler.mmrl.github.GitHubSourceSpec
import org.junit.Assert.*
import org.junit.Test

class NativeSourcePolicyTest {
    @Test fun kernelSuCatalogAndMetadata() {
        val entries = RepositorySourceLoader.parseKernelSuCatalog("""[{"name":"Module","repoUrl":"https://github.com/owner/repo","visibility":1},{"name":"Hidden","visibility":0}]""")
        assertEquals(2, entries.size)
        assertEquals("https://github.com/owner/repo", entries.first().repoUrl)
        assertEquals(0, entries.last().visibility)
        assertEquals(mapOf("id" to "test", "description" to "a=b"), RepositorySourceLoader.parseModuleProperties("# comment\nid=test\ndescription=a=b"))
    }

    @Test fun publicReleaseRedirectAndAssetOwnership() {
        val spec = GitHubSourceSpec.fromSourceUrl("https://github.com/owner/repo")!!
        assertEquals("v1+beta", PublicReleaseLookup.releaseTag(spec, "/owner/repo/releases/tag/v1%2Bbeta"))
        assertThrows(IllegalArgumentException::class.java) {
            PublicReleaseLookup.releaseTag(spec, "https://github.com/other/repo/releases/tag/v1")
        }
        val html = """<a href="/other/repo/releases/download/v1/evil.zip"></a><a href="/owner/repo/releases/download/v1/module.zip"></a>"""
        assertEquals(listOf("https://github.com/owner/repo/releases/download/v1/module.zip"), PublicReleaseLookup.assets(spec, html))
    }
}
