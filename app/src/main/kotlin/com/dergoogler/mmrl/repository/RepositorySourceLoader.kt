package com.dergoogler.mmrl.repository

import com.dergoogler.mmrl.app.moshi
import com.dergoogler.mmrl.github.GitHubModuleRequest
import com.dergoogler.mmrl.github.GitHubModuleResolver
import com.dergoogler.mmrl.github.GitHubSourceMode
import com.dergoogler.mmrl.github.GitHubSourceSpec
import com.dergoogler.mmrl.model.ModuleIdentity
import com.dergoogler.mmrl.model.online.ModulesJson
import com.dergoogler.mmrl.model.online.ModulesJsonMetadata
import com.dergoogler.mmrl.model.online.OnlineModule
import com.dergoogler.mmrl.model.online.TrackJson
import com.dergoogler.mmrl.model.online.TrackType
import com.dergoogler.mmrl.model.online.VersionItem
import com.dergoogler.mmrl.network.NetworkPolicy
import com.dergoogler.mmrl.network.NetworkUtils
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Types
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

internal data class CatalogGeneration(val catalog: ModulesJson, val failures: Int = 0) {
    val complete get() = failures == 0
}

/** Native MMRL objects, KernelSU catalog arrays, and persistent GitHub source specifications. */
internal object RepositorySourceLoader {
    private val catalogAdapter by lazy {
        moshi.adapter<List<KernelSuCatalogEntry>>(Types.newParameterizedType(List::class.java, KernelSuCatalogEntry::class.java))
    }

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

    suspend fun load(repoUrl: String, githubToken: String? = null): Result<ModulesJson> =
        loadGeneration(repoUrl, githubToken).map { it.catalog }

    suspend fun loadGeneration(repoUrl: String, githubToken: String? = null): Result<CatalogGeneration> =
        try {
            val normalized = normalizeRepositoryUrlInput(repoUrl)
            val spec = GitHubSourceSpec.fromSourceUrl(normalized)
            val generation = if (spec != null) {
                CatalogGeneration(githubCatalog(spec, githubToken))
            } else {
                val url = resolveModulesUrl(normalized)
                val text = fetchText(url, null)
                when (text.firstOrNull { !it.isWhitespace() }) {
                    '{' -> CatalogGeneration(moshi.adapter(ModulesJson::class.java).fromJson(text)
                        ?: error("Empty repository catalog"))
                    '[' -> kernelSuCatalog(url, text, githubToken)
                    else -> error("Unsupported repository catalog format")
                }
            }
            Result.success(generation.copy(catalog = bindSource(generation.catalog, repoUrl)))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }

    private suspend fun githubCatalog(spec: GitHubSourceSpec, token: String?): ModulesJson {
        val module = resolveGitHubModule(spec, token)
        return catalog("GitHub: ${spec.owner}/${spec.repository}", spec.repoUrl, listOf(module))
    }

    private suspend fun kernelSuCatalog(url: String, json: String, token: String?): CatalogGeneration {
        val entries = parseKernelSuCatalog(json)
        require(entries.size <= NetworkPolicy.MAX_KERNELSU_CATALOG_ENTRIES) { "KernelSU catalog exceeds entry limit" }
        val visible = entries.filter { it.visibility == 1 }.distinctBy { it.repoUrl.trimEnd('/').lowercase(Locale.ROOT) }
        val semaphore = Semaphore(4)
        val results = coroutineScope {
            visible.map { entry ->
                async {
                    semaphore.withPermit {
                        try {
                            val spec = GitHubSourceSpec.fromSourceUrl(entry.repoUrl)
                                ?: error("Invalid KernelSU entry repository")
                            resolveGitHubModule(spec.copy(mode = GitHubSourceMode.RELEASE), token, entry)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
            }.awaitAll()
        }
        val successful = results.filterNotNull()
        // Alias collisions must not overwrite a different physical module.
        val grouped = successful.groupBy { ModuleIdentity.canonical(it.id) }
        val modules = grouped.values.filter { it.size == 1 }.flatten()
        val failedCount = visible.size - modules.size
        require(modules.isNotEmpty() || failedCount == 0) { "No KernelSU catalog entries could be resolved; cached catalog retained" }
        val name = if (url.contains("KernelSU-Next-Modules-Repo", true)) "KernelSU Next Modules Repo" else "KernelSU-compatible Modules"
        return CatalogGeneration(catalog(name, url, modules), failedCount)
    }

    private suspend fun resolveGitHubModule(
        spec: GitHubSourceSpec,
        token: String?,
        entry: KernelSuCatalogEntry? = null,
    ): OnlineModule {
        val candidate = if (entry != null && token.isNullOrBlank()) {
            // Public KernelSU catalogs can exceed the unauthenticated GitHub API quota.
            PublicReleaseLookup.latest(spec)
        } else {
            GitHubModuleResolver().resolve(
                GitHubModuleRequest(
                    spec.repoUrl, spec.mode, spec.includePreReleases, spec.regex, token,
                    spec.assetRegex, spec.artifactRegex, spec.rejectRegex, spec.preferredVariantRegex,
                    spec.branchRegex, spec.workflowRegex, spec.artifactStrategy,
                )
            ).recommended ?: error("No installable GitHub files")
        }
        val ref = candidate.sourceCommit ?: candidate.version
        val props = moduleProperties(spec, ref, token).let { sourceProps ->
            if (sourceProps["id"]?.let(ModuleIdentity::isSafeId) == true) sourceProps
            else archiveProperties(candidate, spec, token)
        }
        val id = props["id"]?.takeIf(ModuleIdentity::isSafeId)
            ?: error("Selected ZIP has no valid module identity")
        val version = if (spec.mode == GitHubSourceMode.NIGHTLY) candidate.version else props["version"]?.takeIf(String::isNotBlank) ?: candidate.version
        val code = if (spec.mode == GitHubSourceMode.NIGHTLY) candidate.versionCode else
            props["versionCode"]?.toIntOrNull()?.takeIf { it > 0 } ?: candidate.versionCode
        val item = VersionItem(
            timestamp = candidate.updatedAt?.let { runCatching { java.time.Instant.parse(it).epochSecond.toFloat() }.getOrNull() } ?: 0f,
            version = version, versionCode = code,
            zipUrl = if (token.isNullOrBlank()) candidate.downloadUrl else candidate.apiDownloadUrl ?: candidate.downloadUrl,
            size = candidate.size?.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt(),
            changelog = "",
            sourceProvenance = candidate.provenanceSummary(),
        )
        return OnlineModule(
            id = id, name = props["name"]?.takeIf(String::isNotBlank) ?: entry?.name?.takeIf(String::isNotBlank) ?: spec.repository,
            version = version, versionCode = code, author = props["author"]?.takeIf(String::isNotBlank) ?: entry?.author ?: spec.owner,
            description = props["description"] ?: entry?.description,
            track = TrackJson(typeName = TrackType.GIT.name, source = spec.repoUrl),
            versions = listOf(item), homepage = spec.repoUrl, support = "${spec.repoUrl}/issues",
            cover = entry?.bannerUrl, license = entry?.license,
        )
    }

    private suspend fun archiveProperties(
        candidate: com.dergoogler.mmrl.github.GitHubCandidate,
        spec: GitHubSourceSpec,
        token: String?,
    ): Map<String, String> {
        val directory = java.nio.file.Files.createTempDirectory(
            com.dergoogler.mmrl.App.context.cacheDir.toPath(), "source-metadata-",
        ).toFile()
        try {
            val archive = java.io.File(directory, "source.zip")
            val url = if (token.isNullOrBlank()) candidate.downloadUrl else candidate.apiDownloadUrl ?: candidate.downloadUrl
            NetworkUtils.downloader(url, archive.outputStream(), {}, token).getOrThrow()
            val policy = com.dergoogler.mmrl.github.GitHubArtifactArchivePolicy
            val module = if (spec.mode == GitHubSourceMode.NIGHTLY) {
                policy.materializeModuleZip(archive, directory, "metadata", forcedStrategy = spec.artifactStrategy).file
            } else {
                policy.validateModuleZip(archive)
                archive
            }
            return policy.moduleProperties(module)
        } finally {
            directory.deleteRecursively()
        }
    }

    private suspend fun moduleProperties(spec: GitHubSourceSpec, ref: String, token: String?): Map<String, String> {
        val encoded = URLEncoder.encode(ref, StandardCharsets.UTF_8.name()).replace("+", "%20")
        val base = "https://raw.githubusercontent.com/${spec.owner}/${spec.repository}/$encoded"
        for (path in listOf("module.prop", "module/module.prop")) {
            try {
                val text = if (token.isNullOrBlank()) fetchText("$base/$path", null) else {
                    val apiUrl = "https://api.github.com/repos/${spec.owner}/${spec.repository}/contents/$path?ref=$encoded"
                    val document = fetchText(apiUrl, token)
                    val adapter = moshi.adapter<Map<String, Any?>>(Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java))
                    val value = adapter.fromJson(document)?.get("content") as? String ?: error("Missing module metadata")
                    String(java.util.Base64.getMimeDecoder().decode(value), Charsets.UTF_8)
                }
                val props = parseModuleProperties(text)
                if (props.isNotEmpty()) return props
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Missing source metadata is allowed; never associate another ref's module ID.
            }
        }
        return emptyMap()
    }

    private suspend fun fetchText(url: String, token: String?): String =
        NetworkUtils.request(url, githubToken = token) { body, _ ->
            NetworkPolicy.readUtf8Bounded(body, NetworkPolicy.MAX_REPOSITORY_JSON_BYTES, "repository catalog")
        }.getOrThrow()

    internal fun parseKernelSuCatalog(json: String): List<KernelSuCatalogEntry> =
        catalogAdapter.fromJson(json) ?: error("Empty KernelSU catalog")

    internal fun parseModuleProperties(text: String): Map<String, String> =
        text.lineSequence().map(String::trim).filter { it.isNotBlank() && !it.startsWith("#") && '=' in it }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }

    private fun catalog(name: String, website: String, modules: List<OnlineModule>) =
        ModulesJson(name = name, website = website, metadata = ModulesJsonMetadata(ModulesJson.CURRENT_VERSION, System.currentTimeMillis() / 1000f), modules = modules)

    @JsonClass(generateAdapter = true)
    internal data class KernelSuCatalogEntry(
        val name: String = "",
        val description: String? = null,
        val author: String? = null,
        val repoUrl: String = "",
        val license: String? = null,
        val bannerUrl: String? = null,
        val visibility: Int = 1,
    )
}
