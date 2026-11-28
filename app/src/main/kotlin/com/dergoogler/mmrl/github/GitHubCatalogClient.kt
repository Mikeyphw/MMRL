package com.dergoogler.mmrl.github

import io.github.mikeyphw.mmrl.shared.*
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import java.time.Instant
import kotlinx.serialization.json.*

/** No raw provider text or credentials are persisted or reported. All API paths are constructed locally. */
internal class GitHubCatalogClient(private val token: String? = null,
    private val fixtureTransport: ((String) -> Pair<String, String?>)? = null) {
    init { require(token == null || Regex("[A-Za-z0-9_-]{1,512}").matches(token)) }
    private class Budget(var bytes: Long = 0, var calls: Int = 0, var items: Int = 0)
    private fun get(slug: String, suffix: String, budget: Budget): Pair<String, String?> {
        require(RepositoryIdentity.parse(slug) != null && suffix.length <= 512 && (suffix.isEmpty() || suffix.startsWith('/')) &&
            suffix.none { it.isISOControl() || it == '#' || it == '\\' } && !suffix.contains(".."))
        require(++budget.calls <= 24 && budget.bytes < RepositoryMetadataLimits.MAX_TOTAL_BYTES)
        val uri = URL("https://api.github.com/repos/$slug$suffix")
        fixtureTransport?.let { transport ->
            val (text, link) = transport(uri.toString())
            val checked = RepositoryMetadataLimits.readPage(text.byteInputStream(Charsets.UTF_8), RepositoryMetadataLimits.MAX_TOTAL_BYTES.toLong() - budget.bytes)
            budget.bytes += checked.toByteArray(Charsets.UTF_8).size
            return checked to link
        }
        val connection = uri.openConnection() as HttpsURLConnection
        connection.instanceFollowRedirects = false; connection.connectTimeout = 15000; connection.readTimeout = 20000
        connection.useCaches = false; connection.requestMethod = "GET"
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("Accept-Encoding", "identity")
        connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        connection.setRequestProperty("User-Agent", "MMRL-module-catalog")
        token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
        try {
            val status = connection.responseCode
            if (status != 200) throw IOException(if (status == 429 || status == 403) "GitHub rate or access limit" else "GitHub metadata unavailable (HTTP $status)")
            require(connection.contentEncoding == null || connection.contentEncoding.equals("identity", true))
            val remaining = RepositoryMetadataLimits.MAX_TOTAL_BYTES.toLong() - budget.bytes
            val text = connection.inputStream.use { RepositoryMetadataLimits.readPage(it, remaining) }
            budget.bytes += text.toByteArray(Charsets.UTF_8).size
            return text to connection.getHeaderField("Link")
        } finally { connection.disconnect() }
    }
    private fun objectAt(slug: String, path: String, b: Budget): JsonObject = Json.parseToJsonElement(get(slug, path, b).first).jsonObject
    private fun pages(slug: String, path: String, field: String?, b: Budget): List<JsonObject> {
        val results = ArrayList<JsonObject>()
        val separator = if ('?' in path) '&' else '?'
        for (page in 1..RepositoryMetadataLimits.MAX_PAGES) {
            val (raw, link) = get(slug, "$path${separator}per_page=100&page=$page", b)
            val rows = if (field == null) Json.parseToJsonElement(raw).jsonArray else Json.parseToJsonElement(raw).jsonObject.array(field)
            require(rows.size <= RepositoryMetadataLimits.MAX_ITEMS_PER_PAGE && b.items <= RepositoryMetadataLimits.MAX_CANDIDATES - rows.size)
            b.items += rows.size
            for (i in 0 until rows.size) results.add(rows[i].jsonObject)
            // Never follow provider-supplied URLs; request the next exact locally constructed page.
            val hasNext = link?.contains("rel=\"next\"") == true
            if (!hasNext) return results
            require(page < RepositoryMetadataLimits.MAX_PAGES) { "GitHub listing exceeds metadata page limit" }
        }
        throw IOException("GitHub metadata page limit exceeded")
    }
    private fun JsonObject.obj(name: String): JsonObject = getValue(name).jsonObject
    private fun JsonObject.optionalObject(name: String): JsonObject? = get(name) as? JsonObject
    private fun JsonObject.array(name: String): JsonArray = getValue(name).jsonArray
    private fun JsonObject.id(name: String): Long {
        val raw = getValue(name).jsonPrimitive
        require(!raw.isString)
        return requireNotNull(RepositoryMetadataLimits.positiveId(raw.content)) { "Non-integer provider identity" }
    }
    private fun JsonObject.text(name: String): String = getValue(name).jsonPrimitive.let {
        require(it.isString && it.content.length <= 8192); it.content
    }
    private fun JsonObject.flag(name: String): Boolean = getValue(name).jsonPrimitive.let {
        require(!it.isString); requireNotNull(it.booleanOrNull)
    }
    private fun JsonObject.time(name: String): Long = Instant.parse(text(name)).toEpochMilli()
    private fun JsonObject.digest(): Sha256Digest? = (get("digest") as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(RepositoryMetadataLimits::digest)

    private fun bind(slug: String, b: Budget): RepositoryBinding {
        val requested = requireNotNull(RepositoryIdentity.parse(slug))
        val metadata = objectAt(slug, "", b)
        return requireNotNull(RepositoryIdentity.bind(requested, metadata.text("full_name"), metadata.id("id"))) { "Repository identity differs" }
    }
    fun bind(slug: String): RepositoryBinding = bind(slug, Budget())
    private fun bind(settings: GitHubSourceSettings, b: Budget): RepositoryBinding = bind(settings.slug, b).also {
        require(settings.policy().repository.matches(it)) { "Saved repository identity differs" }
    }
    private fun release(policy: RepositorySourcePolicy, binding: RepositoryBinding, release: JsonObject, asset: JsonObject): ReleaseCandidate? {
        val checksum = asset.digest() ?: return null // no checksum => no verified queue admission
        require(asset.text("state") == "uploaded")
        return ReleaseCandidate.of(policy, binding, release.id("id"), asset.id("id"), release.text("tag_name"), asset.text("name"),
            asset.text("browser_download_url"), release.flag("draft"), release.flag("prerelease"), asset.time("updated_at"), asset.id("size"), checksum)
    }
    private fun runIdentity(policy: RepositorySourcePolicy, binding: RepositoryBinding, run: JsonObject): GitHubRunIdentity? {
        if (run.text("event") != "push" || run.text("status") != "completed" || run.text("conclusion") != "success") return null
        if (run.obj("head_repository").id("id") != binding.repositoryId || run.obj("repository").id("id") != binding.repositoryId) return null
        if (!binding.repository.fullName.equals(run.obj("head_repository").text("full_name"), true)) return null
        val branch = run.text("head_branch")
        if (policy.actions?.allows(run.id("workflow_id"), branch) != true) return null
        val attempt = run.id("run_attempt"); if (attempt > Int.MAX_VALUE) return null
        return GitHubRunIdentity.of(binding.repository, run.id("id"), attempt.toInt(), run.text("head_sha"), "push", branch)
    }
    private data class RunObservation(val identity: GitHubRunIdentity, val workflow: Long, val started: Long, val ended: Long)
    private fun exactRun(policy: RepositorySourcePolicy, binding: RepositoryBinding, id: Long, b: Budget): RunObservation {
        val slug = binding.repository.fullName
        val run = objectAt(slug, "/actions/runs/$id", b)
        val identity = requireNotNull(runIdentity(policy, binding, run)); require(identity.runId == id)
        val attempt = objectAt(slug, "/actions/runs/$id/attempts/${identity.attempt}", b)
        require(runIdentity(policy, binding, attempt) == identity && attempt.id("workflow_id") == run.id("workflow_id")) { "Exact run attempt changed" }
        val started = attempt.time("run_started_at"); val ended = attempt.time("updated_at")
        require(started in 1..ended && ended <= System.currentTimeMillis())
        return RunObservation(identity, run.id("workflow_id"), started, ended)
    }
    private fun artifact(policy: RepositorySourcePolicy, binding: RepositoryBinding, observation: RunObservation,
                         a: JsonObject, now: Long): ActionsCandidate? {
        val run = observation.identity; val workflowId = observation.workflow
        // An artifact from an earlier attempt of the same run must not be relabeled as current.
        if (a.time("created_at") !in observation.started..observation.ended) return null
        val checksum = a.digest() ?: return null
        val owner = a.optionalObject("workflow_run") ?: return null
        if (owner.id("repository_id") != binding.repositoryId || owner.id("head_repository_id") != binding.repositoryId || owner.text("head_branch") != run.branch) return null
        return ActionsCandidate.of(policy, binding, workflowId, run, "completed", "success", binding.repositoryId,
            a.id("id"), a.text("name"), a.text("archive_download_url"), owner.id("id"), owner.text("head_sha"), owner.id("repository_id"),
            a.flag("expired"), a.time("expires_at"), now, a.time("created_at"), a.id("size_in_bytes"), checksum)
    }
    fun refresh(settings: GitHubSourceSettings): GitHubSourceCache {
        val b = Budget(); val binding = bind(settings, b); val policy = settings.policy()
        val slug = binding.repository.fullName; val now = System.currentTimeMillis()
        val candidates = ArrayList<RepositoryCandidate>()
        for (r in pages(slug, "/releases", null, b)) {
            if (r.flag("draft") || r.flag("prerelease") && !settings.prereleases) continue
            val assets = r.array("assets"); require(assets.size <= 100)
            require(b.items <= RepositoryMetadataLimits.MAX_CANDIDATES - assets.size); b.items += assets.size
            for (i in 0 until assets.size) release(policy, binding, r, assets[i].jsonObject)?.let(candidates::add)
        }
        if (policy.actions != null) {
            val listed = pages(slug, "/actions/runs?event=push&status=success", "workflow_runs", b)
                .mapNotNull { r -> runIdentity(policy, binding, r)?.let { it to r.id("workflow_id") } }
                .distinctBy { it.first.runId }.take(3) // Explicit latest-three-run inventory bound.
            for ((listedRun, listedWorkflow) in listed) {
                val observed = exactRun(policy, binding, listedRun.runId, b)
                val run = observed.identity; val workflow = observed.workflow
                require(run == listedRun && workflow == listedWorkflow) { "Run identity changed during listing" }
                for (a in pages(slug, "/actions/runs/${run.runId}/artifacts", "artifacts", b))
                    artifact(policy, binding, observed, a, now)?.let(candidates::add)
                require(exactRun(policy, binding, run.runId, b) == observed) { "Run changed during artifact listing" }
            }
        }
        val fetched = System.currentTimeMillis().coerceAtLeast(now)
        val ranked = RepositoryCandidatePolicy.rank(policy, candidates, fetched)
        return GitHubSourceCache(settings, fetched, ranked.map(GitHubCandidateRecord::from))
    }
    /** A cache row is never an authorization. Read actual repository and exact current asset/run before dispatch. */
    fun revalidate(settings: GitHubSourceSettings, record: GitHubCandidateRecord): RepositoryCandidate {
        val now = System.currentTimeMillis(); val old = requireNotNull(record.candidate(settings, now)); val b = Budget()
        val binding = bind(settings, b); val policy = settings.policy(); val slug = binding.repository.fullName
        return when (old) {
            is ReleaseCandidate -> {
                val r = objectAt(slug, "/releases/${old.releaseId}", b)
                require(r.id("id") == old.releaseId)
                val a = objectAt(slug, "/releases/assets/${old.assetId}", b)
                val entries = r.array("assets"); require(entries.size <= 100)
                require((0 until entries.size).map { entries[it].jsonObject.id("id") }.count { it == old.assetId } == 1)
                val fresh = requireNotNull(release(policy, binding, r, a)); require(old.revalidate(fresh)); fresh
            }
            is ActionsCandidate -> {
                val observed = exactRun(policy, binding, old.run.runId, b)
                val run = observed.identity; val workflow = observed.workflow
                require(run == old.run && workflow == old.workflowId)
                val a = objectAt(slug, "/actions/artifacts/${old.artifactId}", b)
                val fresh = requireNotNull(artifact(policy, binding, observed, a, now))
                require(old.revalidate(fresh, System.currentTimeMillis()))
                require(exactRun(policy, binding, run.runId, b) == observed) { "Run changed during revalidation" }
                fresh
            }
        }
    }
}
