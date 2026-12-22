package com.dergoogler.mmrl.model.unified

import java.util.Locale
import com.dergoogler.mmrl.database.entity.Repo
import com.dergoogler.mmrl.github.GitHubSourceSpec
import com.dergoogler.mmrl.model.ModuleIdentity
import com.dergoogler.mmrl.model.local.LocalModule
import com.dergoogler.mmrl.model.local.ModuleVersionPolicy
import com.dergoogler.mmrl.model.local.State
import com.dergoogler.mmrl.model.online.OnlineModule
import com.dergoogler.mmrl.model.online.VersionItem
import com.dergoogler.mmrl.platform.Platform
import com.dergoogler.mmrl.repository.ModuleUpdateSelection

enum class BrowserView { ALL, INSTALLED, REPOSITORIES, UPDATES, PROBLEMS, GITHUB }
enum class BrowserSource { INSTALLED, CATALOG, KERNELSU, GITHUB_RELEASE, GITHUB_NIGHTLY, UPDATE_JSON }
enum class BrowserSort { NAME, INSTALLED, UPDATES, PROBLEMS, RECENT }
enum class BrowserProblem { AMBIGUOUS_ID, INVALID_ID, NO_SOURCE, DIRECT_UNAVAILABLE, SOURCE_DISABLED, SOURCE_INCOMPATIBLE, NO_VERSIONS, DEVICE_INCOMPATIBLE, UPDATE_PENDING, DISABLED, REMOVAL_PENDING, POLICY_BLOCKED, BLACKLISTED, PROVIDER_OFFLINE }
data class BrowserDevice(val sdk: Int, val model: String, val abis: List<String>, val platform: Platform, val managerVersion: Int?, val alive: Boolean)

// Repo equality is URL-only: keep the mutable catalog attributes in the evidence identity.
data class BrowserRepository(
    val repo: Repo,
    val modules: List<OnlineModule>,
    val enabled: Boolean = repo.enable,
    val compatible: Boolean = repo.isCompatible,
    val title: String = repo.name,
    val generation: Float = repo.metadata.timestamp,
    val kind: BrowserSource = classify(repo),
) {
    companion object {
        fun classify(repo: Repo): BrowserSource {
            val spec = runCatching { GitHubSourceSpec.fromSourceUrl(repo.url) }.getOrNull()
            return when {
                spec?.mode?.name == "NIGHTLY" -> BrowserSource.GITHUB_NIGHTLY
                spec != null -> BrowserSource.GITHUB_RELEASE
                repo.name in setOf("KernelSU-compatible Modules", "KernelSU Next Modules Repo") -> BrowserSource.KERNELSU
                else -> BrowserSource.CATALOG
            }
        }
    }
}

data class BrowserVariant(val repository: BrowserRepository, val module: OnlineModule, val deviceCompatible: Boolean) {
    val usable get() = repository.enabled && repository.compatible && deviceCompatible &&
        ModuleIdentity.isSafeId(module.id) && module.versions.isNotEmpty()
}
data class BrowserRow(
    val key: String,
    val id: String,
    val name: String,
    val installed: List<LocalModule>,
    val variants: List<BrowserVariant>,
    val directUrl: String?,
    val direct: VersionItem?,
    val policy: ModuleVersionPolicy?,
    val latest: VersionItem?,
    val update: VersionItem?,
    val problems: Set<BrowserProblem>,
    val sourceOnly: BrowserRepository? = null,
    val legacyIgnored: Boolean = false,
    val policyUnavailable: Boolean = false,
) {
    val local get() = installed.singleOrNull()
    val sources: Set<BrowserSource> get() = buildSet {
        if (installed.isNotEmpty()) add(BrowserSource.INSTALLED)
        variants.forEach { add(it.repository.kind) }
        if (directUrl != null) add(BrowserSource.UPDATE_JSON)
        sourceOnly?.let { add(it.kind) }
    }
    val isGitHub get() = sources.any { it == BrowserSource.GITHUB_RELEASE || it == BrowserSource.GITHUB_NIGHTLY }
    val manageable get() = local != null && BrowserProblem.AMBIGUOUS_ID !in problems && BrowserProblem.INVALID_ID !in problems && BrowserProblem.PROVIDER_OFFLINE !in problems
    val canUpdate get() = manageable && local?.state in listOf(State.ENABLE, State.DISABLE) && update != null && BrowserProblem.BLACKLISTED !in problems
}

object UnifiedBrowser {
    fun compatible(module: OnlineModule, device: BrowserDevice): Boolean {
        val manager = module.manager(device.platform)
        return (module.minApi == null || device.sdk >= module.minApi) &&
            (module.maxApi == null || device.sdk <= module.maxApi) &&
            (manager.devices.isNullOrEmpty() || manager.devices.any { it.equals(device.model, true) }) &&
            (manager.arch.isNullOrEmpty() || device.abis.firstOrNull()?.let { abi -> manager.arch.any { it.equals(abi, true) } } == true) &&
            (manager.min != -1 && (manager.min == null || device.managerVersion == null || device.managerVersion >= manager.min))
    }

    fun build(
        installed: List<LocalModule>, repositories: List<BrowserRepository>,
        direct: Map<Pair<String, String>, VersionItem>, policies: Map<String, ModuleVersionPolicy>,
        ignored: Set<String>, blacklisted: Set<String>, policyError: Boolean, device: BrowserDevice,
    ): List<BrowserRow> {
        val localGroups = installed.groupBy { ModuleIdentity.canonical(it.id.id) }
        val variants = repositories.flatMap { repo ->
            repo.modules.map { BrowserVariant(repo, it, compatible(it, device)) }
        }.groupBy { ModuleIdentity.canonical(it.module.id) }
        val rows = (localGroups.keys + variants.keys).map { id ->
            val locals = localGroups[id].orEmpty()
            val local = locals.singleOrNull()
            val sources = variants[id].orEmpty().sortedWith(compareByDescending<BrowserVariant> { it.usable }
                .thenByDescending { it.module.versionCode }.thenBy { it.repository.repo.url }.thenBy { it.module.id })
            val url = local?.updateJson?.takeIf { it.isNotBlank() }
            val directItem = url?.let { direct[id to it] }
            val valid = locals.all { ModuleIdentity.isSafeId(it.id.id) } && sources.all { ModuleIdentity.isSafeId(it.module.id) }
            val candidates = sources.filter { it.usable }.flatMap { variant -> variant.module.versions.filter { it.repoUrl == variant.repository.repo.url } } + listOfNotNull(directItem)
            val latest = ModuleUpdateSelection.select(local?.versionCode ?: -1, candidates, null)
            val update = if (local != null && valid) ModuleUpdateSelection.select(local.versionCode, candidates, policies[id], !policyError && id !in ignored) else null
            val problems = buildSet {
                if (locals.size > 1 || sources.groupBy { it.repository.repo.url }.any { it.value.size > 1 }) add(BrowserProblem.AMBIGUOUS_ID)
                if (!valid) add(BrowserProblem.INVALID_ID)
                if (locals.isNotEmpty() && sources.isEmpty() && url == null) add(BrowserProblem.NO_SOURCE)
                if (url != null && directItem == null) add(BrowserProblem.DIRECT_UNAVAILABLE)
                if (sources.any { !it.repository.enabled }) add(BrowserProblem.SOURCE_DISABLED)
                if (sources.any { !it.repository.compatible }) add(BrowserProblem.SOURCE_INCOMPATIBLE)
                if (sources.any { !it.deviceCompatible }) add(BrowserProblem.DEVICE_INCOMPATIBLE)
                if (sources.any { it.module.versions.isEmpty() }) add(BrowserProblem.NO_VERSIONS)
                if (locals.any { it.state == State.UPDATE }) add(BrowserProblem.UPDATE_PENDING)
                if (locals.any { it.state == State.DISABLE }) add(BrowserProblem.DISABLED)
                if (locals.any { it.state == State.REMOVE }) add(BrowserProblem.REMOVAL_PENDING)
                if (policyError || (local != null && latest != null && update != latest)) add(BrowserProblem.POLICY_BLOCKED)
                if (id in blacklisted) add(BrowserProblem.BLACKLISTED)
                if (locals.isNotEmpty() && !device.alive) add(BrowserProblem.PROVIDER_OFFLINE)
            }
            BrowserRow("module:$id", id, local?.name ?: locals.firstOrNull()?.name ?: sources.first().module.name,
                locals, sources, url, directItem, policies[id], latest, update.takeUnless { BrowserProblem.AMBIGUOUS_ID in problems }, problems, legacyIgnored = id in ignored, policyUnavailable = policyError)
        }
        return rows + repositories.filter { it.modules.isEmpty() }.map { repo ->
            BrowserRow("source:${repo.repo.url}", "", repo.title, emptyList(), emptyList(), null, null, null, null, null,
                buildSet {
                    add(BrowserProblem.NO_VERSIONS)
                    if (!repo.enabled) add(BrowserProblem.SOURCE_DISABLED)
                    if (!repo.compatible) add(BrowserProblem.SOURCE_INCOMPATIBLE)
                }, repo)
        }
    }

    fun filter(rows: List<BrowserRow>, view: BrowserView, query: String, source: BrowserSource? = null,
               state: State? = null, problem: BrowserProblem? = null, sort: BrowserSort = BrowserSort.NAME): List<BrowserRow> {
        val field = query.substringBefore(':').lowercase()
        val knownFields = setOf("id", "name", "author", "desc", "source", "repo", "state", "problem")
        val value = (if (field in knownFields && ':' in query) query.substringAfter(':') else query).trim()
        fun matches(values: Iterable<String>) = values.any { it.contains(value, true) }
        return rows.filter { row ->
            val names = listOf(row.name) + row.installed.map { it.name } + row.variants.map { it.module.name }
            val ids = listOf(row.id) + row.installed.map { it.id.id } + row.variants.map { it.module.id }
            val authors = row.installed.map { it.author } + row.variants.map { it.module.author }
            val descriptions = row.installed.map { it.description } + row.variants.map { it.module.description.orEmpty() }
            val repos = row.variants.map { it.repository.title } + listOfNotNull(row.sourceOnly?.title)
            val modes = row.sources.map { it.name }
            val states = row.installed.map { it.state.name }
            val problems = row.problems.map { it.name }
            (when (view) {
                BrowserView.ALL -> true
                BrowserView.INSTALLED -> row.installed.isNotEmpty()
                BrowserView.REPOSITORIES -> row.variants.isNotEmpty() || row.sourceOnly != null
                BrowserView.UPDATES -> row.installed.isNotEmpty() && row.latest != null
                BrowserView.PROBLEMS -> row.problems.isNotEmpty()
                BrowserView.GITHUB -> row.isGitHub
            }) && (source == null || source in row.sources) && (state == null || row.installed.any { it.state == state }) &&
                (problem == null || problem in row.problems) && (query.isBlank() || matches(when (field) {
                    "id" -> ids; "name" -> names; "author" -> authors; "desc" -> descriptions
                    "source", "repo" -> repos + modes; "state" -> states; "problem" -> problems
                    else -> names + ids + authors + descriptions + repos + modes + states + problems
                }))
        }.sortedWith(when (sort) {
            BrowserSort.NAME -> compareBy<BrowserRow> { it.name.lowercase(Locale.ROOT) }
            BrowserSort.INSTALLED -> compareByDescending<BrowserRow> { it.installed.isNotEmpty() }
            BrowserSort.UPDATES -> compareByDescending<BrowserRow> { it.update?.versionCode ?: -1 }
            BrowserSort.PROBLEMS -> compareByDescending<BrowserRow> { it.problems.size }
            BrowserSort.RECENT -> compareByDescending<BrowserRow> { it.installed.maxOfOrNull { m -> m.lastUpdated } ?: (it.variants.maxOfOrNull { variant -> variant.repository.generation } ?: it.sourceOnly?.generation ?: 0f).toLong() * 1000L }
        }.thenBy { it.key })
    }
}
