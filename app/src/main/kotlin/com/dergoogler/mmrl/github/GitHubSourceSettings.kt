package com.dergoogler.mmrl.github

import io.github.mikeyphw.mmrl.shared.*

/** Saved credential-free configuration. Numeric repository identity prevents renamed/replaced repo substitution. */
internal data class GitHubSourceSettings(
    val slug: String, val repositoryId: Long, val generation: Long,
    val prereleases: Boolean, val include: List<String>, val exclude: List<String>, val prefer: List<String>,
    val workflows: Set<Long>, val branches: Set<String>,
) {
    init {
        require(repositoryId > 0 && generation >= 0)
        policy() // Strict shared literal filters and allowlist validation.
    }
    fun policy(): RepositorySourcePolicy {
        val binding = RepositoryBinding(requireNotNull(RepositoryIdentity.parse(slug)), repositoryId)
        val rules = requireNotNull(CandidateNamePolicy.of(include, exclude, prefer)) { "Invalid literal filename rules" }
        val actions = if (workflows.isEmpty() && branches.isEmpty()) null else requireNotNull(ActionsAllowlist.of(workflows, branches)) { "Actions requires exact workflow IDs and branches" }
        return RepositorySourcePolicy(binding, TransferFormat.ROOT_ZIP,
            if (prereleases) ReleaseChannel.INCLUDE_PRERELEASE else ReleaseChannel.STABLE_ONLY, rules, actions)
    }
}

/** Cache only bounded typed identities, never raw responses, API tokens or signed URLs. */
internal data class GitHubCandidateRecord(
    val kind: String, val name: String, val size: Long, val digest: String, val publishedAt: Long,
    val releaseId: Long = 0, val tag: String = "", val prerelease: Boolean = false,
    val assetId: Long = 0, val workflowId: Long = 0, val runId: Long = 0, val attempt: Int = 0,
    val commit: String = "", val branch: String = "", val expiresAt: Long = 0,
) {
    fun candidate(settings: GitHubSourceSettings, now: Long): RepositoryCandidate? {
        val p = settings.policy(); val r = p.repository
        val checksum = Sha256Digest.parse(digest) ?: return null
        return when (kind) {
            "release" -> {
                if (workflowId != 0L || runId != 0L || attempt != 0 || commit.isNotEmpty() || branch.isNotEmpty() || expiresAt != 0L) return null
                val url = ReleaseAssetIdentity.of(r.repository, tag, name)?.assetUrl ?: return null
                ReleaseCandidate.of(p, r, releaseId, assetId, tag, name, url, false, prerelease, publishedAt, size, checksum)
            }
            "actions" -> {
                if (releaseId != 0L || tag.isNotEmpty() || prerelease) return null
                val run = GitHubRunIdentity.of(r.repository, runId, attempt, commit, "push", branch) ?: return null
                ActionsCandidate.of(p, r, workflowId, run, "completed", "success", r.repositoryId, assetId, name,
                    "https://api.github.com/repos/${r.repository.fullName}/actions/artifacts/$assetId/zip", runId, commit,
                    r.repositoryId, false, expiresAt, now, publishedAt, size, checksum)
            }
            else -> null
        }
    }
    companion object {
        fun from(c: RepositoryCandidate): GitHubCandidateRecord {
            val checksum = requireNotNull(c.expectedDigest).hex
            return when (c) {
                is ReleaseCandidate -> GitHubCandidateRecord("release", c.name, c.expectedSize, checksum, c.publishedAtMillis,
                    releaseId = c.releaseId, tag = c.identity.tag, prerelease = c.prerelease, assetId = c.assetId)
                is ActionsCandidate -> GitHubCandidateRecord("actions", c.name, c.expectedSize, checksum, c.publishedAtMillis,
                    assetId = c.artifactId, workflowId = c.workflowId, runId = c.run.runId, attempt = c.run.attempt,
                    commit = c.run.commitSha, branch = c.run.branch, expiresAt = c.expiresAtMillis)
            }
        }
    }
}

internal data class GitHubSourceCache(val settings: GitHubSourceSettings, val fetchedAt: Long, val records: List<GitHubCandidateRecord>) {
    init { require(fetchedAt >= 0 && records.size <= RepositoryMetadataLimits.MAX_CANDIDATES && records.distinct().size == records.size) }
    fun current(now: Long, online: Boolean): RepositoryCacheStatus = RepositoryCacheStamp(settings.policy().repository,
        settings.generation, fetchedAt, 15 * 60 * 1000L).status(settings.policy().repository, settings.generation, now, online)
}
