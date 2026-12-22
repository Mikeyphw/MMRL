package com.dergoogler.mmrl.model.unified

import com.dergoogler.mmrl.database.entity.Repo
import com.dergoogler.mmrl.model.local.LocalModule
import com.dergoogler.mmrl.model.local.ModuleVersionPolicy
import com.dergoogler.mmrl.model.local.State
import com.dergoogler.mmrl.model.online.Blacklist
import com.dergoogler.mmrl.model.online.OnlineModule
import com.dergoogler.mmrl.model.online.TrackJson
import com.dergoogler.mmrl.model.online.VersionItem
import com.dergoogler.mmrl.platform.Platform
import com.dergoogler.mmrl.platform.model.ModId.Companion.toModId
import org.junit.Assert.*
import org.junit.Test

class UnifiedBrowserTest {
    private val device = BrowserDevice(35, "test", listOf("arm64-v8a"), Platform.Magisk, 28000, true)
    private fun local(id: String = "mod", url: String = "", state: State = State.ENABLE) =
        LocalModule(id.toModId(), "Shared name", "1", 1, "Local author", "Description", url, state, 0, 1)
    private fun repo(url: String, code: Int = 2, id: String = "mod", enabled: Boolean = true, minApi: Int? = null): BrowserRepository {
        val item = VersionItem(url, 1f, "$code", code, "https://example.org/$code.zip")
        val module = OnlineModule(url, id, "Shared name", "$code", code, "Remote author", track = TrackJson("GIT"), versions = listOf(item), minApi = minApi)
        return BrowserRepository(Repo(url, enable = enabled), listOf(module))
    }
    private fun rows(locals: List<LocalModule> = listOf(local()), repos: List<BrowserRepository> = emptyList(),
                     direct: Map<Pair<String, String>, VersionItem> = emptyMap(), policies: Map<String, ModuleVersionPolicy> = emptyMap(),
                     ignored: Set<String> = emptySet(), blacklisted: Set<String> = emptySet(), error: Boolean = false, d: BrowserDevice = device) =
        UnifiedBrowser.build(locals, repos, direct, policies, ignored, blacklisted, error, d)

    @Test fun identityUsesIdNotTitleAndRetainsExactSource() {
        val a = repo("https://example.org/a", 2, "MOD")
        val b = repo("https://github.com/owner/repo?mmrlSource=nightly", 3)
        val c = repo("https://example.org/c", 9, "other")
        val result = rows(repos = listOf(a, b, c))
        assertEquals(2, result.size)
        val merged = result.first { it.id == "mod" }
        assertEquals(setOf("MOD", "mod"), merged.variants.map { it.module.id }.toSet())
        assertEquals(b.repo.url, merged.update!!.repoUrl)
        assertEquals(setOf(BrowserSource.INSTALLED, BrowserSource.CATALOG, BrowserSource.GITHUB_NIGHTLY), merged.sources)
        assertTrue(merged.canUpdate)
        assertEquals(listOf(merged), UnifiedBrowser.filter(result, BrowserView.GITHUB, "id:mod"))
        assertEquals(2, UnifiedBrowser.filter(result, BrowserView.ALL, "author:remote").size)
    }

    @Test fun disabledIncompatibleAndPolicyRestrictedVersionsNeverWin() {
        val active = repo("https://example.org/active", 2)
        val disabled = repo("https://example.org/disabled", 20, enabled = false)
        val incompatible = repo("https://example.org/incompatible", 30, minApi = 99)
        val high = repo("https://example.org/high", 4)
        val cap = ModuleVersionPolicy.maxCurrent("mod", "2", 2)
        val row = rows(repos = listOf(active, disabled, incompatible, high), policies = mapOf("mod" to cap)).single()
        assertEquals(4, row.latest!!.versionCode)
        assertEquals(2, row.update!!.versionCode)
        assertEquals(4, row.variants.size)
        assertTrue(row.problems.containsAll(listOf(BrowserProblem.SOURCE_DISABLED, BrowserProblem.DEVICE_INCOMPATIBLE, BrowserProblem.POLICY_BLOCKED)))
        assertNull(rows(repos = listOf(active), ignored = setOf("mod")).single().update)
        assertNull(rows(repos = listOf(active), error = true).single().update)
        assertFalse(rows(repos = listOf(active), blacklisted = setOf("mod")).single().canUpdate)
    }

    @Test fun directMetadataBindsExactInstalledUrlAndCanCompeteWithCatalog() {
        val url = "https://example.org/update.json"
        val item = VersionItem(timestamp = 1f, version = "5", versionCode = 5, zipUrl = "https://example.org/mod.zip")
        val row = rows(locals = listOf(local(url = url)), repos = listOf(repo("https://example.org/a")),
            direct = mapOf(("mod" to url) to item)).single()
        assertEquals(item, row.update)
        assertTrue(BrowserSource.UPDATE_JSON in row.sources)
        val stale = rows(locals = listOf(local(url = url)), direct = mapOf(("mod" to "old") to item)).single()
        assertNull(stale.update)
        assertTrue(BrowserProblem.DIRECT_UNAVAILABLE in stale.problems)
    }

    @Test fun collisionAndPendingOrOfflineStateCannotMutateOrInstall() {
        val source = repo("https://example.org/a")
        val collision = rows(locals = listOf(local("mod"), local("MOD")), repos = listOf(source)).single()
        assertEquals(2, collision.installed.size)
        assertFalse(collision.manageable)
        assertNull(collision.update)
        assertFalse(rows(locals = listOf(local(state = State.UPDATE)), repos = listOf(source)).single().canUpdate)
        assertFalse(rows(repos = listOf(source), d = device.copy(alive = false)).single().manageable)
        assertTrue(rows().single().problems.isEmpty())
    }

    @Test fun emptyGitHubSourceDoesNotInventModuleIdentity() {
        val repo = BrowserRepository(Repo("https://github.com/mod/mod?mmrlSource=release"), emptyList())
        val result = rows(repos = listOf(repo))
        val source = UnifiedBrowser.filter(result, BrowserView.GITHUB, "").single()
        assertEquals("", source.id)
        assertNull(source.local)
        assertFalse(source.canUpdate)
        assertEquals(2, result.size)
        assertNotEquals(repo, repo.copy(enabled = false))
    }
    @Test fun blacklistUsesCanonicalIdentityConsistentlyForBrowserAndExecution() {
        val entries = listOf(
            Blacklist("MOD", "https://example.org"),
            Blacklist("mod", "https://example.org", antifeatures = listOf("NoSourceSince")),
            Blacklist("notice", "https://example.org", antifeatures = listOf("NoSourceSince")),
            Blacklist("invalid", ""),
        )
        val blocked = Blacklist.blockedIds(true, entries)
        assertEquals(setOf("mod"), blocked)
        assertTrue(Blacklist.blocksModule(true, entries, "Mod"))
        assertFalse(Blacklist.blocksModule(true, entries, "notice"))
        assertFalse(Blacklist.blocksModule(true, entries, "invalid"))
        assertFalse(Blacklist.blocksModule(true, entries, "other"))
        assertFalse(Blacklist.blocksModule(false, entries, "mod"))
        assertTrue(Blacklist.blockedIds(false, entries).isEmpty())
        val source = repo("https://example.org/a")
        assertFalse(rows(locals = listOf(local("Mod")), repos = listOf(source), blacklisted = blocked).single().canUpdate)
        assertTrue(rows(locals = listOf(local("Mod")), repos = listOf(source), blacklisted = Blacklist.blockedIds(false, entries)).single().canUpdate)
    }

    @Test fun oneCardKindKeepsInstalledControlsIndependentOfTab() {
        val source = repo("https://example.org/a")
        val row = rows(repos = listOf(source)).single()
        for (tab in BrowserPresentation.primaryViews) {
            val displayed = UnifiedBrowser.filter(listOf(row), tab, "").single()
            assertEquals(BrowserCardKind.INSTALLED, BrowserPresentation.cardKind(displayed, true))
        }
        assertEquals(BrowserCardKind.SUMMARY, BrowserPresentation.cardKind(row, false))
        val collision = rows(locals = listOf(local("mod"), local("MOD")), repos = listOf(source)).single()
        assertEquals(BrowserCardKind.SUMMARY, BrowserPresentation.cardKind(collision, true))
        assertEquals(BrowserCardKind.SUMMARY, BrowserPresentation.cardKind(rows(locals = emptyList(), repos = listOf(source)).single(), true))
    }

    @Test fun badgeActionsDoNotExposeVerboseDefaultPolicyOrIneligibleUpdates() {
        val a = repo("https://example.org/a", 2)
        val b = repo("https://github.com/owner/repo?mmrlSource=nightly", 3)
        val row = rows(repos = listOf(a, b)).single()
        val badges = BrowserPresentation.badges(row).associateBy { it.action }
        assertEquals("2 sources", badges[BrowserBadgeAction.SOURCES]?.label)
        assertEquals("Update available", badges[BrowserBadgeAction.UPDATE]?.label)
        assertFalse(badges.containsKey(BrowserBadgeAction.POLICY))
        val capped = rows(repos = listOf(a, b), policies = mapOf("mod" to ModuleVersionPolicy.maxCurrent("mod", "2", 2))).single()
        assertEquals("Max v2", BrowserPresentation.badges(capped).single { it.action == BrowserBadgeAction.POLICY }.label)
        val pinned = rows(repos = listOf(a), policies = mapOf("mod" to ModuleVersionPolicy.pinCurrent("mod", "1", 1))).single()
        val pinBadges = BrowserPresentation.badges(pinned)
        assertEquals("Pinned", pinBadges.single { it.action == BrowserBadgeAction.POLICY }.label)
        assertFalse(pinBadges.any { it.action == BrowserBadgeAction.UPDATE })
        val muted = rows(repos = listOf(a), ignored = setOf("mod")).single()
        assertEquals("Updates muted", BrowserPresentation.badges(muted).single { it.action == BrowserBadgeAction.POLICY }.label)
    }

    @Test fun installButtonOnlyOffersUsableExactSourceVariants() {
        val a = repo("https://example.org/a", 2)
        val b = repo("https://example.org/b", 4, enabled = false)
        val c = repo("https://example.org/c", 5, minApi = 99)
        val row = rows(locals = emptyList(), repos = listOf(a, b, c)).single()
        assertEquals(listOf(a.repo.url), BrowserPresentation.installable(row).map { it.repository.repo.url })
        assertTrue(BrowserPresentation.installable(rows(locals = emptyList(), repos = listOf(a), error = true).single()).isEmpty())
        assertTrue(BrowserPresentation.installable(rows(locals = emptyList(), repos = listOf(a), blacklisted = setOf("mod")).single()).isEmpty())
        val pinned = rows(locals = emptyList(), repos = listOf(a), policies = mapOf("mod" to ModuleVersionPolicy.pinCurrent("mod", "1", 1))).single()
        assertTrue(BrowserPresentation.installable(pinned).isEmpty())
    }

    @Test fun disabledAndSourcelessModulesAreNormalAndStillFilterableByState() {
        val installedOnly = rows().single()
        val disabled = rows(locals = listOf(local(state = State.DISABLE))).single()
        assertTrue(installedOnly.problems.isEmpty())
        assertTrue(disabled.problems.isEmpty())
        assertTrue(UnifiedBrowser.filter(listOf(installedOnly, disabled), BrowserView.PROBLEMS, "").isEmpty())
        assertEquals(listOf(disabled), UnifiedBrowser.filter(listOf(installedOnly, disabled), BrowserView.INSTALLED, "", state = State.DISABLE))
        assertFalse(BrowserPresentation.badges(disabled).any { it.action == BrowserBadgeAction.PROBLEMS })
        val genuinelyUnavailable = rows(locals = listOf(local(state = State.DISABLE)), d = device.copy(alive = false)).single()
        assertEquals(setOf(BrowserProblem.PROVIDER_OFFLINE), genuinelyUnavailable.problems)
    }
}
