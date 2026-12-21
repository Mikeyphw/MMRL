package com.dergoogler.mmrl.github

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class GitHubIntegrationTest {
    @get:Rule val temp = TemporaryFolder()

    private fun zip(file: File, entries: Map<String, ByteArray>): File {
        ZipOutputStream(file.outputStream()).use { output ->
            entries.forEach { (name, value) ->
                output.putNextEntry(ZipEntry(name))
                output.write(value)
                output.closeEntry()
            }
        }
        return file
    }

    @Test fun realZipMaterialization() {
        val prop = "id=test\nname=Test\nversion=1\nversionCode=1\n".toByteArray()
        val direct = zip(temp.newFile(), mapOf("module.prop" to prop))
        val fake = zip(temp.newFile(), mapOf("readme" to "no module".toByteArray()))
        val nested = zip(temp.newFile(), mapOf("release.zip" to fake.readBytes(), "module.zip" to direct.readBytes()))
        val wrapped = zip(temp.newFile(), mapOf("folder/module.prop" to prop))
        for (archive in listOf(direct, nested, wrapped)) {
            val output = GitHubArtifactArchivePolicy.materializeModuleZip(archive, temp.root, "test")
            GitHubArtifactArchivePolicy.validateModuleZip(output.file)
        }
        val unsafe = zip(temp.newFile(), mapOf("module.prop" to prop, "../escape" to prop))
        assertThrows(IllegalArgumentException::class.java) { GitHubArtifactArchivePolicy.validateModuleZip(unsafe) }
        val ambiguous = zip(temp.newFile(), mapOf("first/module.prop" to prop, "second/module.prop" to prop))
        assertThrows(IllegalArgumentException::class.java) {
            GitHubArtifactArchivePolicy.materializeModuleZip(ambiguous, temp.root, "test")
        }
    }

    @Test fun strictSourceOptions() {
        val root = "https://github.com/Owner/Repo"
        val spec = GitHubSourceSpec.fromSourceUrl("$root?mmrlSource=nightly&artifactRegex=module&artifactStrategy=nestedZip")!!
        assertEquals(spec, GitHubSourceSpec.fromSourceUrl(spec.sourceUrl))
        for (suffix in listOf("token=secret", "artifactRegex=%5B", "mmrlSource=x", "artifactStrategy=x", "regex=a&regex=b")) {
            assertThrows(IllegalArgumentException::class.java) { GitHubSourceSpec.fromSourceUrl("$root?$suffix") }
        }
        assertNull(GitHubSourceSpec.fromSourceUrl("http://github.com/Owner/Repo"))
        assertNull(GitHubSourceSpec.fromDownloadUrl("https://api.github.com/repos/owner/repo/releases/assets/1/extra"))
    }

    @Test fun releaseResolutionBindsAssetToSource() = runBlocking {
        val resolver = GitHubModuleResolver(requestText = { url, token ->
            assertTrue(url.startsWith("https://api.github.com/repos/owner/repo/releases?"))
            assertEquals("configured-token", token)
            """[{"id":2,"tag_name":"v2","prerelease":true,"assets":[{"id":20,"name":"module.zip","url":"ignored"}]},
                {"id":1,"tag_name":"v1","assets":[{"id":10,"name":"module.zip","url":"ignored",
                "browser_download_url":"https://github.com/other/repo/releases/download/v1/module.zip"}]}]"""
        }, supportedAbis = emptyList())
        val result = resolver.resolve(GitHubModuleRequest("https://github.com/Owner/Repo", GitHubSourceMode.RELEASE, false, "", "configured-token"))
        assertEquals("v1", result.recommended!!.version)
        assertEquals("https://api.github.com/repos/owner/repo/releases/assets/10", result.recommended.downloadUrl)
    }

    @Test fun nightlyResolutionUsesSuccessfulRunAndExactArtifact() = runBlocking {
        val sha = "a".repeat(40)
        val resolver = GitHubModuleResolver(requestText = { url, _ ->
            when {
                "/actions/runs?" in url -> """{"workflow_runs":[{"id":7,"name":"CI","head_sha":"$sha","head_branch":"main","conclusion":"success","artifacts_url":"https://evil.example/","run_number":3}]}"""
                "/actions/runs/7/artifacts?" in url -> """{"artifacts":[{"id":8,"name":"debug","archive_download_url":"ignored","expired":true},{"id":9,"name":"module","archive_download_url":"https://evil.example/"}]}"""
                else -> error("Unexpected request $url")
            }
        }, supportedAbis = emptyList())
        val result = resolver.resolve(GitHubModuleRequest("https://github.com/Owner/Repo", GitHubSourceMode.NIGHTLY, false, "", null, artifactRegex = "module", branchRegex = "main"))
        assertEquals(sha, result.recommended!!.sourceCommit)
        assertEquals("https://api.github.com/repos/owner/repo/actions/artifacts/9/zip", result.recommended.downloadUrl)
    }
}
