package com.dergoogler.mmrl.github

import io.github.mikeyphw.mmrl.shared.ReleaseCandidate
import io.github.mikeyphw.mmrl.shared.ActionsCandidate
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class GitHubCatalogTest {
    private val root = "https://api.github.com/repos/owner/module"
    private val digest = "a".repeat(64)
    private val asset = """{"id":20,"state":"uploaded","name":"module.zip","browser_download_url":"https://github.com/owner/module/releases/download/v1/module.zip","updated_at":"2025-01-01T00:00:00Z","size":100,"digest":"sha256:$digest"}"""
    private val release = """{"id":10,"tag_name":"v1","draft":false,"prerelease":false,"assets":[$asset]}"""
    private val settings = GitHubSourceSettings("owner/module",1,1,false,emptyList(),emptyList(),emptyList(),emptySet(),emptySet())
    private fun fixture(overrides: Map<String,String> = emptyMap(), extra: Map<String,String> = emptyMap()): GitHubCatalogClient {
        val responses = mapOf(root to """{"id":1,"full_name":"owner/module"}""", "$root/releases?per_page=100&page=1" to "[$release]",
            "$root/releases/10" to release, "$root/releases/assets/20" to asset) + extra + overrides
        return GitHubCatalogClient(fixtureTransport = { url -> requireNotNull(responses[url]) { "Unexpected URL: $url" } to null })
    }
    @Test fun releaseIdentityDigestAndCacheGeneration() {
        val dir = Files.createTempDirectory("mmrl-sources-").toFile().canonicalFile
        try {
            val store = GitHubSourceStore(dir)
            val saved = store.save(settings).single().settings
            val cache = fixture().refresh(saved)
            assertEquals(1,cache.records.size)
            val record = cache.records.single()
            assertTrue(fixture().revalidate(saved, record) is ReleaseCandidate)
            assertEquals(cache,store.refresh(cache).single())
            assertEquals(cache,GitHubSourceStore(dir).read().single())
            assertTrue(runCatching { fixture(mapOf(root to """{"id":2,"full_name":"owner/module"}""")).revalidate(saved,record) }.isFailure)
            assertTrue(runCatching { fixture(mapOf("$root/releases/assets/20" to asset.replace(digest,"b".repeat(64)))).revalidate(saved,record) }.isFailure)
            assertTrue(runCatching { fixture(mapOf(root to """{"id":"1","full_name":"owner/module"}""")).refresh(saved) }.isFailure)
            assertTrue(fixture(mapOf("$root/releases?per_page=100&page=1" to "[${release.replace("sha256:$digest", "") }]")).refresh(saved).records.isEmpty())
            store.remove(1); val next = store.save(settings).single().settings
            assertNotEquals(saved.generation,next.generation)
            assertTrue(runCatching { store.refresh(cache) }.isFailure)
        } finally { dir.deleteRecursively() }
    }
    @Test fun exactActionsAttemptAndExpiry() {
        val actions = settings.copy(workflows = setOf(7),branches = setOf("main"))
        val commit = "c".repeat(40)
        val run = """{"id":5,"event":"push","status":"completed","conclusion":"success","repository":{"id":1},"head_repository":{"id":1,"full_name":"owner/module"},"head_branch":"main","workflow_id":7,"run_attempt":2,"head_sha":"$commit","run_started_at":"2025-01-01T00:00:00Z","updated_at":"2025-01-01T01:00:00Z"}"""
        val artifact = """{"id":9,"name":"root","archive_download_url":"$root/actions/artifacts/9/zip","created_at":"2025-01-01T00:30:00Z","expires_at":"2099-01-01T00:00:00Z","expired":false,"size_in_bytes":100,"digest":"sha256:$digest","workflow_run":{"id":5,"repository_id":1,"head_repository_id":1,"head_branch":"main","head_sha":"$commit"}}"""
        val extra = mapOf("$root/actions/runs?event=push&status=success&per_page=100&page=1" to """{"workflow_runs":[$run]}""", "$root/actions/runs/5" to run,
            "$root/actions/runs/5/attempts/2" to run,"$root/actions/runs/5/artifacts?per_page=100&page=1" to """{"artifacts":[$artifact]}""", "$root/actions/artifacts/9" to artifact)
        val record = fixture(extra = extra).refresh(actions).records.single { it.kind == "actions" }
        assertTrue(fixture(extra=extra).revalidate(actions, record) is ActionsCandidate)
        val changedAttempt = extra + ("$root/actions/runs/5" to run.replace("\"run_attempt\":2","\"run_attempt\":3"))
        assertTrue(runCatching { fixture(extra=changedAttempt).revalidate(actions, record) }.isFailure)
        val expired = extra + ("$root/actions/artifacts/9" to artifact.replace("\"expired\":false","\"expired\":true"))
        assertTrue(runCatching { fixture(extra=expired).revalidate(actions,record) }.isFailure)
        val earlier = extra + ("$root/actions/artifacts/9" to artifact.replace("2025-01-01T00:30:00Z","2024-12-31T23:59:59Z"))
        assertTrue(runCatching { fixture(extra=earlier).revalidate(actions,record) }.isFailure)
    }
}
