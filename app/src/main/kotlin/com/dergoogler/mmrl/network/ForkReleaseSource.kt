package com.dergoogler.mmrl.network

import com.dergoogler.mmrl.model.online.Changelog
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class ForkRelease(
    @Json(name = "tag_name") val tag: String,
    val body: String? = null,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
)

internal object ForkReleaseSource {
    private const val RELEASES = "https://api.github.com/repos/Mikeyphw/MMRL/releases?per_page=100"
    private val tagPattern = Regex("^v([1-9][0-9]*)$")

    internal fun toChangelogs(releases: List<ForkRelease>): List<Changelog> =
        releases.asSequence().filterNot { it.draft }.mapNotNull { release ->
            val code = tagPattern.matchEntire(release.tag)?.groupValues?.get(1)?.toIntOrNull()
                ?: return@mapNotNull null
            Changelog(release.tag, code, release.body.orEmpty(), release.prerelease)
        }.distinctBy { it.versionCode }.sortedByDescending { it.versionCode }.toList()

    suspend fun load(): Result<List<Changelog>> =
        NetworkUtils.requestJson<List<ForkRelease>>(RELEASES).map(::toChangelogs)
}
