package com.dergoogler.mmrl.repository

import com.dergoogler.mmrl.app.moshi
import com.dergoogler.mmrl.model.online.ModulesJson
import com.dergoogler.mmrl.network.NetworkPolicy
import com.dergoogler.mmrl.network.NetworkUtils
import kotlinx.coroutines.CancellationException
import java.net.URI

/** Common catalog ingress. Additional formats will normalize into ModulesJson. */
internal object RepositorySourceLoader {
    internal fun resolveModulesUrl(input: String): String {
        val url = normalizeRepositoryUrlInput(input)
        val uri = URI(url)
        if (uri.path.endsWith(".json", ignoreCase = true)) return url
        val base = url.substringBefore('?').trimEnd('/')
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return "$base/json/modules.json$query"
    }

    internal fun bindSource(catalog: ModulesJson, repoUrl: String): ModulesJson =
        RepositoryIngestionPolicy.validateModulesJson(catalog).let { verified ->
            verified.copy(modules = verified.modules.map { module ->
                module.copy(repoUrl = repoUrl, versions = module.versions.map { it.copy(repoUrl = repoUrl) })
            })
        }

    suspend fun load(repoUrl: String): Result<ModulesJson> {
        return try {
            val result = NetworkUtils.request(resolveModulesUrl(repoUrl)) { body, _ ->
                val document = NetworkPolicy.readUtf8Bounded(
                    body, NetworkPolicy.MAX_REPOSITORY_JSON_BYTES, "repository catalog",
                )
                val catalog = moshi.adapter(ModulesJson::class.java).fromJson(document)
                    ?: error("Empty repository catalog")
                bindSource(catalog, repoUrl)
            }
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
