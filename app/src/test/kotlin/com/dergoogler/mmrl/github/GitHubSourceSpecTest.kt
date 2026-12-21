package com.dergoogler.mmrl.github

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class GitHubSourceSpecTest {
    @Test
    fun `release asset api url resolves to release source`() {
        val source = GitHubSourceSpec.fromDownloadUrl(
            "https://api.github.com/repos/Owner/Repo/releases/assets/123",
        )

        assertEquals(GitHubSourceMode.RELEASE, source?.mode)
        assertEquals("https://github.com/owner/repo?mmrlSource=release", source?.sourceUrl)
    }

    @Test
    fun `actions artifact api url resolves to nightly source`() {
        val source = GitHubSourceSpec.fromDownloadUrl(
            "https://api.github.com/repos/Owner/Repo/actions/artifacts/456/zip",
        )

        assertEquals(GitHubSourceMode.NIGHTLY, source?.mode)
        assertEquals("https://github.com/owner/repo?mmrlSource=nightly", source?.sourceUrl)
    }


    @Test
    fun `nightly link artifact url is ignored`() {
        val source = GitHubSourceSpec.fromDownloadUrl(
            "https://nightly.link/Owner/Repo/workflows/core/master/Vector-Release.zip",
        )

        assertNull(source)
    }

    @Test
    fun `legacy nightly link source url parses as github nightly mode`() {
        val source = GitHubSourceSpec.fromSourceUrl(
            "https://github.com/Owner/Repo?mmrlSource=nightlyLink",
        )

        assertEquals(GitHubSourceMode.NIGHTLY, source?.mode)
        assertEquals("https://github.com/owner/repo?mmrlSource=nightly", source?.sourceUrl)
    }

    @Test
    fun `release URL forms share one canonical repository identity`() {
        val expected = GitHubSourceSpec.fromSourceUrl("https://github.com/owner/repo")!!
        assertEquals(expected, GitHubSourceSpec.fromSourceUrl("https://GITHUB.com/OWNER/Repo.git"))
        assertEquals(expected, GitHubSourceSpec.fromDownloadUrl("https://api.github.com/repos/Owner/REPO/releases/assets/12"))
        assertEquals(expected, GitHubSourceSpec.fromDownloadUrl("https://github.com/OWNER/Repo/releases/download/V1/Module.zip"))
        assertEquals(expected, GitHubSourceSpec.fromSourceUrl(expected.sourceUrl))
    }

    @Test
    fun `all legacy nightly modes canonicalize and preserve case sensitive rules`() {
        val canonical = "https://github.com/owner/repo?mmrlSource=nightly"
        val expected = GitHubSourceSpec.fromSourceUrl(canonical)!!
        for (alias in listOf("nightly", "nightlyLink", "NIGHTLY_LINK", "nightly-link")) {
            val source = GitHubSourceSpec.fromSourceUrl("https://github.com/Owner/REPO?mmrlSource=$alias")
            assertEquals(expected, source)
            assertEquals(canonical, source?.sourceUrl)
        }
        assertEquals(expected, GitHubSourceSpec.fromDownloadUrl("https://api.github.com/repos/Owner/Repo/actions/artifacts/7/zip"))
        val withRules = GitHubSourceSpec.fromSourceUrl("$canonical&branchRegex=Feature%2FMain&artifactRegex=ReleaseZIP")!!
        assertEquals("Feature/Main", withRules.branchRegex)
        assertEquals("ReleaseZIP", withRules.artifactRegex)
        assertEquals(withRules, GitHubSourceSpec.fromSourceUrl(withRules.sourceUrl))
    }

    @Test
    fun `identity normalization does not admit unsafe URLs or source options`() {
        for (url in listOf(
            "http://github.com/Owner/Repo",
            "https://user@github.com/Owner/Repo",
            "https://github.com:444/Owner/Repo",
            "https://github.com.evil.example/Owner/Repo",
            "https://github.com/Owner/Repo#fragment",
        )) {
            assertNull(GitHubSourceSpec.fromSourceUrl(url))
        }
        assertNull(GitHubSourceSpec.fromDownloadUrl("https://api.github.com/repos/Owner/Repo/actions/artifacts/0/zip"))
        assertNull(GitHubSourceSpec.fromDownloadUrl("https://api.github.com.evil.example/repos/Owner/Repo/releases/assets/1"))
        assertThrows(IllegalArgumentException::class.java) {
            GitHubSourceSpec.fromSourceUrl("https://github.com/Owner/Repo?mmrlSource=nightly&token=secret")
        }
    }

    @Test
    fun `unrelated url is ignored`() {
        assertNull(GitHubSourceSpec.fromDownloadUrl("https://example.com/module.zip"))
    }
}
