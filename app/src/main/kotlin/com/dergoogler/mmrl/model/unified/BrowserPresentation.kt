package com.dergoogler.mmrl.model.unified

import com.dergoogler.mmrl.model.local.ModuleVersionPolicyMode

/** Compact card decisions are independent of Compose and retain the domain's safety gates. */
enum class BrowserCardKind { INSTALLED, SUMMARY }
enum class BrowserBadgeAction { INSTALLED, POLICY, UPDATE, SOURCES, PROBLEMS }
enum class BrowserBadgeTone { NORMAL, ACCENT, WARNING }
data class BrowserBadge(val label: String, val action: BrowserBadgeAction, val tone: BrowserBadgeTone = BrowserBadgeTone.NORMAL)

object BrowserPresentation {
    val primaryViews = listOf(BrowserView.INSTALLED, BrowserView.REPOSITORIES, BrowserView.UPDATES)

    fun cardKind(row: BrowserRow, providerAlive: Boolean): BrowserCardKind =
        if (row.manageable && providerAlive) BrowserCardKind.INSTALLED else BrowserCardKind.SUMMARY

    fun badges(row: BrowserRow): List<BrowserBadge> = buildList {
        if (row.installed.isNotEmpty()) add(BrowserBadge("Installed", BrowserBadgeAction.INSTALLED))
        val policy = when (row.policy?.mode) {
            ModuleVersionPolicyMode.PIN_CURRENT -> "Pinned"
            ModuleVersionPolicyMode.MAX_VERSION_CODE -> "Max v${row.policy?.maxVersionCode}"
            ModuleVersionPolicyMode.IGNORE_UPDATES -> "Ignored"
            else -> if (row.legacyIgnored) "Updates muted" else null
        }
        if (policy != null) add(BrowserBadge(policy, BrowserBadgeAction.POLICY, BrowserBadgeTone.WARNING))
        if (row.canUpdate) add(BrowserBadge("Update available", BrowserBadgeAction.UPDATE, BrowserBadgeTone.ACCENT))
        val count = row.variants.map { it.repository.repo.url }.distinct().size +
            (if (row.directUrl != null) 1 else 0) + (if (row.sourceOnly != null) 1 else 0)
        if (count > 0) {
            val kind = row.sources.firstOrNull { it != BrowserSource.INSTALLED }
            val label = if (count > 1) "$count sources" else when (kind) {
                BrowserSource.GITHUB_RELEASE -> "GitHub release"
                BrowserSource.GITHUB_NIGHTLY -> "GitHub nightly"
                BrowserSource.KERNELSU -> "KernelSU"
                BrowserSource.UPDATE_JSON -> "Update JSON"
                else -> "Repository"
            }
            add(BrowserBadge(label, BrowserBadgeAction.SOURCES))
        }
        if (row.problems.isNotEmpty()) {
            val label = if (row.problems.size == 1) when (row.problems.single()) {
                BrowserProblem.DISABLED -> "Disabled"
                BrowserProblem.UPDATE_PENDING -> "Reboot pending"
                BrowserProblem.REMOVAL_PENDING -> "Removal pending"
                BrowserProblem.BLACKLISTED -> "Blacklisted"
                BrowserProblem.AMBIGUOUS_ID -> "Conflict"
                BrowserProblem.PROVIDER_OFFLINE -> "Root offline"
                BrowserProblem.NO_SOURCE -> "No source"
                else -> "1 issue"
            } else "${row.problems.size} issues"
            add(BrowserBadge(label, BrowserBadgeAction.PROBLEMS, BrowserBadgeTone.WARNING))
        }
    }

    fun installable(row: BrowserRow): List<BrowserVariant> =
        if (row.policyUnavailable || row.installed.isNotEmpty() || row.problems.any {
                it == BrowserProblem.AMBIGUOUS_ID || it == BrowserProblem.INVALID_ID || it == BrowserProblem.BLACKLISTED
            }) emptyList()
        else row.variants.filter { variant -> variant.usable && variant.module.versions.any {
            it.repoUrl == variant.repository.repo.url && row.policy?.permits(it.versionCode) != false
        } }
}
