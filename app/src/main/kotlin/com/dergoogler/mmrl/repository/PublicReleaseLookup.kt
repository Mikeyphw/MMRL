package com.dergoogler.mmrl.repository

import com.dergoogler.mmrl.github.GitHubCandidate
import com.dergoogler.mmrl.github.GitHubSourceMode
import com.dergoogler.mmrl.github.GitHubSourceSpec
import com.dergoogler.mmrl.network.NetworkPolicy
import com.dergoogler.mmrl.network.NetworkUtils
import com.dergoogler.mmrl.network.awaitResponse
import okhttp3.Request
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

/** Public release lookup for large KernelSU catalogs without a GitHub API token. */
internal object PublicReleaseLookup {
    internal fun releaseTag(spec: GitHubSourceSpec, location: String): String {
        val target = URI(spec.repoUrl + "/").resolve(location)
        require(NetworkPolicy.isHttpsUrl(target.toString()) && target.host.equals("github.com", true) &&
            (target.port == -1 || target.port == 443)) { "Invalid release redirect" }
        val prefix = "/${spec.owner}/${spec.repository}/releases/tag/"
        require(target.rawPath.startsWith(prefix, ignoreCase = true)) { "Release redirect changed repository" }
        val encoded = target.rawPath.substring(prefix.length)
        require(encoded.isNotEmpty() && '/' !in encoded) { "Invalid release tag" }
        return URLDecoder.decode(encoded.replace("+", "%2B"), "UTF-8")
    }

    internal fun assets(spec: GitHubSourceSpec, html: String): List<String> {
        val prefix = "/${spec.owner}/${spec.repository}/releases/download/"
        return Regex("""href=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).map { it.groupValues[1].replace("&amp;", "&") }
            .filter { it.startsWith(prefix, ignoreCase = true) && it.substringBefore('?').endsWith(".zip", true) }
            .map { "https://github.com$it" }.filter(NetworkPolicy::isHttpsUrl).distinct().toList()
    }

    suspend fun latest(spec: GitHubSourceSpec): GitHubCandidate {
        val client = NetworkUtils.createOkHttpClient().newBuilder().followRedirects(false).build()
        val tag = client.newCall(Request.Builder().url("${spec.repoUrl}/releases/latest").build()).awaitResponse { response ->
            require(response.code in 300..399) { "No public latest release (HTTP ${response.code})" }
            releaseTag(spec, response.header("Location") ?: error("Missing release redirect"))
        }.getOrThrow()
        val encoded = URLEncoder.encode(tag, "UTF-8").replace("+", "%20")
        val html = NetworkUtils.requestString("${spec.repoUrl}/releases/expanded_assets/$encoded").getOrThrow()
        val candidates = assets(spec, html).filter { asset ->
            val prefix = "/${spec.owner}/${spec.repository}/releases/download/"
            val rawTag = URI(asset).rawPath.substring(prefix.length).substringBefore('/')
            URLDecoder.decode(rawTag.replace("+", "%2B"), "UTF-8") == tag
        }
        val resolver = com.dergoogler.mmrl.github.GitHubModuleResolver()
        val selected = candidates.maxWithOrNull(compareBy<String> {
            resolver.assetScore(it.substringAfterLast('/')) +
                if ("release" in it.substringAfterLast('/').lowercase(Locale.ROOT)) 30 else 0
        }.thenBy { it }) ?: error("No public ZIP release asset")
        val code = Regex("\\d+").findAll(tag).mapNotNull { it.value.toLongOrNull() }.take(3)
            .fold(0L) { old, value -> (old * 1000 + value.coerceAtMost(999)).coerceAtMost(Int.MAX_VALUE.toLong()) }
            .toInt().coerceAtLeast(1)
        return GitHubCandidate(
            id = "release-$tag", name = selected.substringAfterLast('/'), sourceName = tag,
            version = tag, versionCode = code, downloadUrl = selected, size = null, updatedAt = null,
            mode = GitHubSourceMode.RELEASE, score = 0,
        )
    }
}
