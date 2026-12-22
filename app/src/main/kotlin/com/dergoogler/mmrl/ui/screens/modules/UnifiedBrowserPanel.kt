package com.dergoogler.mmrl.ui.screens.modules

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dergoogler.mmrl.R
import com.dergoogler.mmrl.model.local.LocalModule
import com.dergoogler.mmrl.model.local.State
import com.dergoogler.mmrl.model.online.VersionItem
import com.dergoogler.mmrl.model.unified.*
import com.dergoogler.mmrl.network.NetworkPolicy
import com.dergoogler.mmrl.ui.providable.LocalDestinationsNavigator
import com.dergoogler.mmrl.ui.providable.LocalHazeState
import com.dergoogler.mmrl.ui.providable.LocalMainScreenInnerPaddings
import com.dergoogler.mmrl.ui.providable.LocalUserPreferences
import com.dergoogler.mmrl.datastore.model.Option
import com.dergoogler.mmrl.platform.content.LocalModule.Companion.hasAction
import com.dergoogler.mmrl.platform.content.LocalModule.Companion.hasWebUI
import com.dergoogler.mmrl.ui.providable.LocalModule as CurrentLocalModule
import com.dergoogler.mmrl.viewmodel.ModulesViewModel
import com.ramcosta.composedestinations.generated.destinations.NewViewScreenDestination
import com.ramcosta.composedestinations.generated.destinations.RepositoriesScreenDestination
import dev.chrisbanes.haze.hazeSource
import java.util.Locale

private fun BrowserRepository.displaySource(): String =
    runCatching { com.dergoogler.mmrl.github.GitHubSourceSpec.fromSourceUrl(repo.url)?.repoUrl }.getOrNull()
        ?: NetworkPolicy.safeRequestOrigin(repo.url)

private fun Enum<*>.label() = name.lowercase(Locale.ROOT).replace('_', ' ').replaceFirstChar { it.uppercase() }
private fun BrowserSource.sourceLabel() = when (this) {
    BrowserSource.CATALOG -> "MMRL repository"
    BrowserSource.GITHUB_RELEASE -> "GitHub releases"
    BrowserSource.GITHUB_NIGHTLY -> "GitHub nightlies"
    BrowserSource.KERNELSU -> "KernelSU"
    BrowserSource.UPDATE_JSON -> "Update JSON"
    BrowserSource.INSTALLED -> "Installed"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UnifiedBrowserPanel(
    innerPadding: PaddingValues,
    query: String,
    viewModel: ModulesViewModel,
    onDownload: (LocalModule, VersionItem, Boolean) -> Unit,
) {
    val rows by viewModel.browserRows.collectAsStateWithLifecycle()
    var view by rememberSaveable { mutableStateOf(BrowserView.INSTALLED) }
    var source by rememberSaveable { mutableStateOf<BrowserSource?>(null) }
    var state by rememberSaveable { mutableStateOf<State?>(null) }
    var problem by rememberSaveable { mutableStateOf<BrowserProblem?>(null) }
    var problemsOnly by rememberSaveable { mutableStateOf(false) }
    var sort by rememberSaveable { mutableStateOf(BrowserSort.NAME) }
    var compact by rememberSaveable { mutableStateOf(false) }
    var filtersOpen by rememberSaveable { mutableStateOf(false) }
    val menu = LocalUserPreferences.current.modulesMenu
    val filtered = remember(rows, view, query, source, state, problem, problemsOnly, sort, menu) {
        val result = UnifiedBrowser.filter(rows, if (problemsOnly) BrowserView.PROBLEMS else view, query, source, state, problem, sort)
        if (problemsOnly || view != BrowserView.INSTALLED || sort != BrowserSort.NAME) result else {
            val comparator = when (menu.option) {
                Option.Name -> compareBy<BrowserRow> { it.name.lowercase(Locale.ROOT) }
                Option.Size -> compareBy<BrowserRow> { it.local?.size ?: 0L }
                Option.UpdatedTime -> compareByDescending<BrowserRow> { it.local?.lastUpdated ?: 0L }
            }
            var ordered = result.sortedWith(if (menu.descending) comparator.reversed() else comparator)
            if (menu.pinEnabled) ordered = ordered.sortedByDescending { it.local?.state == State.ENABLE }
            if (menu.pinAction) ordered = ordered.sortedByDescending { it.manageable && it.local?.hasAction == true }
            if (menu.pinWebUI) ordered = ordered.sortedByDescending { it.manageable && it.local?.hasWebUI == true }
            ordered
        }
    }
    val nav = LocalDestinationsNavigator.current
    val context = LocalContext.current
    val mainPadding = LocalMainScreenInnerPaddings.current
    val updates = rows.count { it.canUpdate }
    val issueCount = rows.count { it.problems.isNotEmpty() }
    val activeFilters = source != null || state != null || problem != null || problemsOnly || sort != BrowserSort.NAME
    if (filtersOpen) {
        AlertDialog(
            onDismissRequest = { filtersOpen = false },
            title = { Text("Module filters") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    BrowserChoice("Source", source, BrowserSource.entries, { source = it }, { it.sourceLabel() })
                    BrowserChoice("State", state, State.entries, { state = it })
                    BrowserChoice("Problem", problem, BrowserProblem.entries, { problem = it; if (it != null) problemsOnly = true })
                    BrowserChoice("Sort", sort, BrowserSort.entries, { sort = it ?: BrowserSort.NAME })
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = problemsOnly, onCheckedChange = { problemsOnly = it; if (!it) problem = null })
                        Text("Show problems across all modules")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = compact, onCheckedChange = { compact = it })
                        Text("Compact descriptions")
                    }
                    TextButton(onClick = { source = null; state = null; problem = null; problemsOnly = false; sort = BrowserSort.NAME }) { Text("Clear filters") }
                    TextButton(onClick = { filtersOpen = false; nav.navigate(RepositoriesScreenDestination) }) { Text("Manage sources") }
                }
            },
            confirmButton = { TextButton(onClick = { filtersOpen = false }) { Text("Done") } },
        )
    }
    LazyColumn(
        state = viewModel.listState,
        modifier = Modifier.fillMaxSize().hazeSource(state = LocalHazeState.current),
        contentPadding = PaddingValues(top = innerPadding.calculateTopPadding() + 8.dp,
            bottom = mainPadding.calculateBottomPadding() + 88.dp, start = 12.dp, end = 12.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
    ) {
        item(key = "controls") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        BrowserPresentation.primaryViews.forEach { tab ->
                            val label = when (tab) {
                                BrowserView.REPOSITORIES -> "Explore"
                                BrowserView.UPDATES -> if (updates > 0) "Updates ($updates)" else "Updates"
                                else -> "Installed"
                            }
                            FilterChip(selected = view == tab && !problemsOnly, onClick = {
                                view = tab; problemsOnly = false; problem = null; state = null; source = null
                            }, label = { Text(label) })
                        }
                    }
                    IconButton(onClick = { filtersOpen = true }) {
                        Icon(painterResource(R.drawable.filter_outlined),
                            contentDescription = if (activeFilters) "Module filters active" else "Module filters",
                            tint = if (activeFilters) MaterialTheme.colorScheme.primary else LocalContentColor.current)
                    }
                }
                if (view == BrowserView.REPOSITORIES && !problemsOnly || activeFilters || issueCount > 0) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (view == BrowserView.REPOSITORIES && !problemsOnly) {
                            BrowserChoice("Source", source, BrowserSource.entries.filter { it != BrowserSource.INSTALLED }, { source = it }, { it.sourceLabel() })
                        }
                        if (issueCount > 0 || problemsOnly) FilterChip(selected = problemsOnly, onClick = {
                            problemsOnly = !problemsOnly; problem = null; source = null; state = null
                        }, label = { Text(if (issueCount > 0) "Problems ($issueCount)" else "Problems") })
                        if (activeFilters) TextButton(onClick = { source = null; state = null; problem = null; problemsOnly = false; sort = BrowserSort.NAME }) { Text("Clear filters") }
                    }
                }
                if (filtered.isEmpty()) Text(when {
                    query.isNotBlank() || activeFilters -> "No matching modules."
                    view == BrowserView.INSTALLED -> "No installed modules."
                    view == BrowserView.UPDATES -> "No updates available."
                    else -> "No modules in your repositories."
                }, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(12.dp))
            }
        }
        items(filtered, key = { it.key }) { row ->
            UnifiedBrowserCard(row, compact, viewModel, onDownload,
                onOpen = { variant, done -> viewModel.openVariant(variant) { repo, module ->
                    done()
                    nav.navigate(NewViewScreenDestination(repo, module))
                } },
                onRepositories = { nav.navigate(RepositoriesScreenDestination) },
                onCopy = { copyEvidence(context, row) })
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ModuleBadges(row: BrowserRow, onAction: (BrowserBadgeAction) -> Unit) {
    FlowRow(Modifier.padding(horizontal = 8.dp)) {
        BrowserPresentation.badges(row).forEach { badge ->
            val icon = when (badge.action) {
                BrowserBadgeAction.INSTALLED -> R.drawable.circle_check_filled
                BrowserBadgeAction.POLICY -> when (row.policy?.mode) {
                    com.dergoogler.mmrl.model.local.ModuleVersionPolicyMode.IGNORE_UPDATES -> R.drawable.shield_off
                    com.dergoogler.mmrl.model.local.ModuleVersionPolicyMode.MAX_VERSION_CODE -> R.drawable.shield
                    com.dergoogler.mmrl.model.local.ModuleVersionPolicyMode.PIN_CURRENT -> R.drawable.shield_lock
                    else -> R.drawable.shield_off
                }
                BrowserBadgeAction.UPDATE -> R.drawable.device_mobile_down
                BrowserBadgeAction.SOURCES -> if (badge.label.startsWith("GitHub")) R.drawable.brand_github
                    else if (row.sources.count { it != BrowserSource.INSTALLED } == 1 && BrowserSource.UPDATE_JSON in row.sources) R.drawable.link
                    else R.drawable.stack_3
                BrowserBadgeAction.PROBLEMS -> R.drawable.alert_triangle
            }
            ModuleStatusIcon(icon, badge.label, badge.tone) { onAction(badge.action) }
        }
    }
}

@Composable
internal fun ModuleStatusIcon(icon: Int, label: String, tone: BrowserBadgeTone, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val tint = when (tone) {
        BrowserBadgeTone.NORMAL -> colors.onSurfaceVariant
        BrowserBadgeTone.ACCENT -> colors.primary
        BrowserBadgeTone.WARNING -> colors.tertiary
    }
    IconButton(onClick = onClick) {
        Icon(painterResource(icon), contentDescription = label, tint = tint, modifier = Modifier.size(22.dp))
    }
}

@Composable
private fun UnifiedBrowserCard(
    row: BrowserRow,
    compact: Boolean,
    viewModel: ModulesViewModel,
    onDownload: (LocalModule, VersionItem, Boolean) -> Unit,
    onOpen: (BrowserVariant, () -> Unit) -> Unit,
    onRepositories: () -> Unit,
    onCopy: () -> Unit,
) {
    var dialog by rememberSaveable(row.key) { mutableStateOf<BrowserBadgeAction?>(null) }
    var overflow by remember { mutableStateOf(false) }
    val local = row.local
    val selected = row.variants.firstOrNull()
    val installed = row.installed.isNotEmpty()
    val canManage = BrowserPresentation.cardKind(row, viewModel.isProviderAlive) == BrowserCardKind.INSTALLED
    val installable = BrowserPresentation.installable(row)
    val canEditPolicy = row.id.isNotBlank() && row.problems.none { it == BrowserProblem.AMBIGUOUS_ID || it == BrowserProblem.INVALID_ID }
    if (canManage && local != null) {
        // Exactly one card: the original root-aware card renders the unified badges itself.
        CompositionLocalProvider(CurrentLocalModule provides local) {
            InstalledModuleCard(onDownload, viewModel, true, row.update.takeIf { row.canUpdate }, true,
                row = row, compact = compact, onBadgeAction = { dialog = it }, onCopyEvidence = onCopy)
        }
    } else {
        // Remote, offline, source-only and ambiguous rows never instantiate root-dependent controls.
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            Column(Modifier.padding(vertical = if (compact) 6.dp else 10.dp)) {
                Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(row.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val version = local?.let { "${it.version} (${it.versionCode}) · ${it.author}" }
                            ?: selected?.module?.let { "${it.versionDisplay} · ${it.author}" }
                        if (version != null) Text(version, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Box {
                        IconButton(onClick = { overflow = true }) {
                            Icon(painterResource(R.drawable.dots_vertical), contentDescription = "Module options")
                        }
                        DropdownMenu(expanded = overflow, onDismissRequest = { overflow = false }) {
                            DropdownMenuItem(text = { Text("Details") }, onClick = { overflow = false; dialog = BrowserBadgeAction.INSTALLED })
                            if (canEditPolicy) DropdownMenuItem(text = { Text("Version policy") }, onClick = { overflow = false; dialog = BrowserBadgeAction.POLICY })
                            if (row.variants.isNotEmpty() || row.sourceOnly != null || row.directUrl != null)
                                DropdownMenuItem(text = { Text("Sources") }, onClick = { overflow = false; dialog = BrowserBadgeAction.SOURCES })
                            DropdownMenuItem(text = { Text("Copy evidence") }, onClick = { overflow = false; onCopy() })
                        }
                    }
                }
                val description = local?.description ?: selected?.module?.description
                if (!description.isNullOrBlank()) Text(description, Modifier.padding(horizontal = 12.dp),
                    style = MaterialTheme.typography.bodySmall, maxLines = if (compact) 2 else 4, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                ModuleBadges(row) { dialog = it }
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.End) {
                    if (!installed && installable.isNotEmpty() && viewModel.isProviderAlive) {
                        Button(onClick = {
                            if (installable.size == 1) onOpen(installable.single()) {}
                            else dialog = BrowserBadgeAction.SOURCES
                        }) { Text("Install") }
                    } else if (row.sourceOnly != null) {
                        TextButton(onClick = { dialog = BrowserBadgeAction.SOURCES }) { Text("Source details") }
                    } else {
                        TextButton(onClick = { dialog = if (!installed && selected != null) BrowserBadgeAction.SOURCES else BrowserBadgeAction.INSTALLED }) { Text("Details") }
                    }
                }
            }
        }
    }
    when (dialog) {
        BrowserBadgeAction.POLICY -> if (canEditPolicy) VersionPolicyDialog(
            row.id, row.name, local, row.policy, viewModel.policyStore.policyError,
            onDismiss = { dialog = null }, onSave = { viewModel.setVersionPolicy(it) },
        ) else DetailsDialog(row, false) { dialog = null }
        BrowserBadgeAction.SOURCES -> SourcesDialog(row, viewModel, onOpen = { variant ->
            onOpen(variant) { dialog = null }
        }, onRepositories = { dialog = null; onRepositories() }, onClose = { dialog = null })
        BrowserBadgeAction.INSTALLED -> DetailsDialog(row, false) { dialog = null }
        BrowserBadgeAction.PROBLEMS -> DetailsDialog(row, true, onRepositories = { dialog = null; onRepositories() }) { dialog = null }
        BrowserBadgeAction.UPDATE -> DetailsDialog(row, false) { dialog = null } // Offline/stale row: never invoke an installer.
        null -> Unit
    }
}

@Composable
private fun SourcesDialog(row: BrowserRow, viewModel: ModulesViewModel, onOpen: (BrowserVariant) -> Unit,
                          onRepositories: () -> Unit, onClose: () -> Unit) {
    AlertDialog(onDismissRequest = onClose, title = { Text("Sources · ${row.name}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                row.directUrl?.let {
                    Text("Update JSON", style = MaterialTheme.typography.titleSmall)
                    Text(NetworkPolicy.safeRequestOrigin(it))
                    Text(row.direct?.versionDisplay ?: "Metadata unavailable")
                }
                row.variants.forEach { variant ->
                    HorizontalDivider()
                    val repo = variant.repository
                    Text(repo.title, style = MaterialTheme.typography.titleSmall)
                    Text("${repo.kind.sourceLabel()} · ${repo.displaySource()}", style = MaterialTheme.typography.bodySmall)
                    Text("${variant.module.id} · ${variant.module.author}")
                    if (variant.module.versions.isNotEmpty()) Text(variant.module.versions.joinToString(", ") { it.versionDisplay })
                    else Text("No versions available")
                    if (!repo.enabled || !repo.compatible || !variant.deviceCompatible) Text("Unavailable for direct updates", color = MaterialTheme.colorScheme.error)
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        TextButton(enabled = repo.enabled && repo.compatible && row.problems.none { it == BrowserProblem.AMBIGUOUS_ID || it == BrowserProblem.INVALID_ID }, onClick = { onOpen(variant) }) { Text("Open details / install") }
                        SourceRefresh(repo, viewModel)
                    }
                }
                row.sourceOnly?.let {
                    Text(it.displaySource())
                    Text("No cached modules")
                    SourceRefresh(it, viewModel)
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
        dismissButton = { TextButton(onClick = onRepositories) { Text("Repositories") } },
    )
}

@Composable
private fun DetailsDialog(row: BrowserRow, problemsOnly: Boolean, onRepositories: (() -> Unit)? = null, onClose: () -> Unit) {
    AlertDialog(onDismissRequest = onClose, title = { Text(if (problemsOnly) "Problems · ${row.name}" else row.name) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (row.id.isNotBlank()) Text("ID: ${row.id}")
            row.installed.forEach { Text("${it.id.id}: ${it.version} (${it.versionCode}) · ${it.state.label()}") }
            if (!problemsOnly && row.installed.isNotEmpty() && row.variants.isEmpty() && row.directUrl == null)
                Text("No associated repository or update URL", color = MaterialTheme.colorScheme.onSurfaceVariant)
            row.policy?.let { Text(it.statusLabel(row.latest?.version)) }
            if (row.legacyIgnored) Text("Legacy update notifications disabled")
            row.latest?.let { Text("Latest available: ${it.versionDisplay}") }
            row.update?.let { Text("Eligible update: ${it.versionDisplay}") }
            row.problems.forEach { Text(it.label(), color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
        dismissButton = { if (onRepositories != null) TextButton(onClick = onRepositories) { Text("Repositories") } },
    )
}

private fun copyEvidence(context: Context, row: BrowserRow) {
    val evidence = buildString {
        appendLine(row.name); appendLine(row.id)
        row.installed.forEach { appendLine("Installed ${it.id.id}: ${it.versionCode} ${it.state}") }
        row.variants.forEach { appendLine("${it.repository.title}: ${it.module.id} ${it.module.versionCode} (${it.repository.displaySource()})") }
        row.sourceOnly?.let { appendLine(it.displaySource()) }
        row.directUrl?.let { appendLine("Direct: ${NetworkPolicy.safeRequestOrigin(it)}") }
        appendLine(row.problems.joinToString { it.label() })
    }
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Module evidence", evidence))
}

@Composable
private fun SourceRefresh(repo: BrowserRepository, viewModel: ModulesViewModel) {
    TextButton(enabled = repo.enabled && !viewModel.isRefreshingSource(repo.repo.url),
        onClick = { viewModel.refreshSource(repo.repo.url) }) { Text(if (viewModel.isRefreshingSource(repo.repo.url)) "Refreshing…" else "Refresh source") }
}

@Composable
private fun <T : Enum<T>> BrowserChoice(title: String, selected: T?, values: List<T>, choose: (T?) -> Unit,
                                        label: (T) -> String = { it.label() }) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(selected = selected != null, onClick = { open = true }, label = { Text("$title: ${selected?.let(label) ?: "Any"}") })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Any") }, onClick = { choose(null); open = false })
            values.forEach { value ->
                DropdownMenuItem(text = { Text(label(value)) }, onClick = { choose(value); open = false })
            }
        }
    }
}
