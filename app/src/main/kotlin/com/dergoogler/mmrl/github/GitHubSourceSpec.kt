package com.dergoogler.mmrl.github

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

private val GitHubSourceMode.queryValue: String
    get() =
        when (this) {
            GitHubSourceMode.RELEASE -> "release"
            GitHubSourceMode.NIGHTLY -> "nightly"
        }

data class GitHubSourceSpec(
    val owner: String,
    val repository: String,
    val mode: GitHubSourceMode,
    val includePreReleases: Boolean = false,
    val regex: String = "",
    val assetRegex: String = "",
    val artifactRegex: String = "",
    val rejectRegex: String = "",
    val preferredVariantRegex: String = "",
    val branchRegex: String = "",
    val workflowRegex: String = "",
    val artifactStrategy: GitHubArtifactStrategy = GitHubArtifactStrategy.AUTO,
) {
    val repoUrl: String get() = "https://github.com/$owner/$repository"

    val sourceUrl: String
        get() =
            "$repoUrl?" + buildList {
                add("mmrlSource=${mode.queryValue}")
                if (mode == GitHubSourceMode.RELEASE && includePreReleases) add("includePreReleases=true")
                addEncoded("regex", regex)
                addEncoded("assetRegex", assetRegex)
                addEncoded("artifactRegex", artifactRegex)
                addEncoded("rejectRegex", rejectRegex)
                addEncoded("preferredVariantRegex", preferredVariantRegex)
                addEncoded("branchRegex", branchRegex)
                addEncoded("workflowRegex", workflowRegex)
                if (artifactStrategy != GitHubArtifactStrategy.AUTO) {
                    add("artifactStrategy=${artifactStrategy.queryValue}")
                }
            }.joinToString("&")

    fun withMode(nextMode: GitHubSourceMode): GitHubSourceSpec = copy(mode = nextMode)

    companion object {
        fun fromDownloadUrl(url: String?): GitHubSourceSpec? {
            if (url.isNullOrBlank()) return null
            val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
            if (!validHttps(uri)) return null
            val parts = uri.path.trim('/').split('/').filter(String::isNotBlank)

            if (uri.host.equals("api.github.com", ignoreCase = true) &&
                parts.size in 6..7 &&
                parts[0] == "repos"
            ) {
                val mode =
                    when {
                        parts.size == 7 && parts.last() == "zip" && parts[5].toLongOrNull()?.let { it > 0 } == true && parts.drop(3).take(2) == listOf("actions", "artifacts") -> GitHubSourceMode.NIGHTLY
                        parts.size == 6 && parts[5].toLongOrNull()?.let { it > 0 } == true && parts.drop(3).take(2) == listOf("releases", "assets") -> GitHubSourceMode.RELEASE
                        else -> return null
                    }
                if (!parts.subList(1, 3).all(::safeSegment)) return null
                return GitHubSourceSpec(canonicalSegment(parts[1]), canonicalSegment(parts[2]), mode)
            }

            if (uri.host.equals("github.com", ignoreCase = true) && parts.size >= 6 && parts.take(2).all(::safeSegment)) {
                val mode =
                    when {
                        parts.drop(2).take(2) == listOf("releases", "download") -> GitHubSourceMode.RELEASE
                        else -> return null
                    }
                return GitHubSourceSpec(canonicalSegment(parts[0]), canonicalSegment(parts[1]), mode)
            }

            return null
        }

        fun fromSourceUrl(url: String?): GitHubSourceSpec? {
            if (url.isNullOrBlank()) return null
            val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
            if (!validHttps(uri) || !uri.host.equals("github.com", ignoreCase = true)) return null
            val parts = uri.path.trim('/').split('/').filter(String::isNotBlank)
            if (parts.size != 2 || !parts.all { safeSegment(it) }) return null
            val parameters = parseQuery(uri.rawQuery)
            require(safeSegment(parts[1].removeSuffix(".git"))) { "Invalid GitHub repository name" }
            require(parameters.keys.all { it in setOf("mmrlSource", "includePreReleases", "regex", "assetRegex", "artifactRegex", "rejectRegex", "preferredVariantRegex", "branchRegex", "workflowRegex", "artifactStrategy") }) {
                "Unknown GitHub source option; do not include tokens in URLs"
            }
            require(parameters["mmrlSource"]?.lowercase(Locale.ROOT) in setOf(null, "release", "nightly", "nightlylink", "nightly_link", "nightly-link")) { "Invalid GitHub source mode" }
            require(parameters["includePreReleases"]?.lowercase(Locale.ROOT) in setOf(null, "true", "false")) { "Invalid prerelease option" }
            val strategy = GitHubArtifactStrategy.fromQuery(parameters["artifactStrategy"])
            require(strategy != GitHubArtifactStrategy.AUTO || parameters["artifactStrategy"]?.lowercase(Locale.ROOT) in setOf(null, "auto")) { "Invalid artifact strategy" }
            parameters.filterKeys { it == "regex" || it.endsWith("Regex") }.values.forEach {
                require(it.length <= 240) { "Source regex is too long" }
                Regex(it, RegexOption.IGNORE_CASE)
            }
            val mode =
                when (parameters["mmrlSource"]?.lowercase(Locale.ROOT)) {
                    "nightly", "nightlylink", "nightly_link", "nightly-link" -> GitHubSourceMode.NIGHTLY
                    else -> GitHubSourceMode.RELEASE
                }
            return GitHubSourceSpec(
                owner = canonicalSegment(parts[0]),
                repository = canonicalSegment(parts[1].removeSuffix(".git")),
                mode = mode,
                includePreReleases = parameters["includePreReleases"].equals("true", ignoreCase = true),
                regex = parameters["regex"].orEmpty(),
                assetRegex = parameters["assetRegex"].orEmpty(),
                artifactRegex = parameters["artifactRegex"].orEmpty(),
                rejectRegex = parameters["rejectRegex"].orEmpty(),
                preferredVariantRegex = parameters["preferredVariantRegex"].orEmpty(),
                branchRegex = parameters["branchRegex"].orEmpty(),
                workflowRegex = parameters["workflowRegex"].orEmpty(),
                artifactStrategy = strategy,
            )
        }

        private fun validHttps(uri: URI): Boolean =
            uri.scheme.equals("https", true) && uri.userInfo == null && uri.fragment == null &&
                (uri.port == -1 || uri.port == 443)

        // GitHub owner/repository identity is case-insensitive; asset names, tags and
        // selection rules are not. Normalize only identity segments at every ingress.
        private fun canonicalSegment(value: String): String = value.lowercase(Locale.ROOT)

        private fun safeSegment(value: String): Boolean =
            value.isNotEmpty() && value != "." && value != ".." &&
                value.matches(Regex("[A-Za-z0-9._-]+"))

        internal fun parseQuery(rawQuery: String?): Map<String, String> = buildMap {
            if (rawQuery.isNullOrEmpty()) return@buildMap
            for (item in rawQuery.split('&')) {
                val key = decode(item.substringBefore('=', ""))
                require(key.isNotBlank() && key !in this) { "Duplicate or empty GitHub source option" }
                put(key, decode(item.substringAfter('=', "")))
            }
        }

        private fun decode(value: String): String =
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
    }
}

private fun MutableList<String>.addEncoded(key: String, value: String) {
    value.trim().takeIf(String::isNotBlank)?.let {
        add("$key=${URLEncoder.encode(it, StandardCharsets.UTF_8.name())}")
    }
}
