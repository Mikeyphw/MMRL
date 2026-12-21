package com.dergoogler.mmrl.ui.screens.modules

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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

@Composable
internal fun UnifiedBrowserPanel(
    innerPadding: PaddingValues,
    query: String,
    viewModel: ModulesViewModel,
    onDownload: (LocalModule, VersionItem, Boolean) -> Unit,
) {
    val rows by viewModel.browserRows.collectAsStateWithLifecycle()
    var view by rememberSaveable { mutableStateOf(BrowserView.ALL) }
    var source by rememberSaveable { mutableStateOf<BrowserSource?>(null) }
    var state by rememberSaveable { mutableStateOf<State?>(null) }
    var problem by rememberSaveable { mutableStateOf<BrowserProblem?>(null) }
    var sort by rememberSaveable { mutableStateOf(BrowserSort.NAME) }
    var compact by rememberSaveable { mutableStateOf(false) }
    var classic by rememberSaveable { mutableStateOf(true) }
    val menu = LocalUserPreferences.current.modulesMenu
    val filtered = remember(rows, view, query, source, state, problem, sort, menu) {
        val result = UnifiedBrowser.filter(rows, view, query, source, state, problem, sort)
        if (view != BrowserView.INSTALLED || sort != BrowserSort.NAME) result else {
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
    LazyColumn(
        state = viewModel.listState,
        modifier = Modifier.fillMaxSize().hazeSource(state = LocalHazeState.current),
        contentPadding = PaddingValues(top = innerPadding.calculateTopPadding() + 12.dp,
            bottom = mainPadding.calculateBottomPadding() + 88.dp, start = 16.dp, end = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "controls") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BrowserView.entries.forEach { tab ->
                        FilterChip(selected = view == tab, onClick = { view = tab },
                            label = { Text(if (tab == BrowserView.GITHUB) "GitHub sources" else tab.label()) })
                    }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BrowserChoice("Source", source, BrowserSource.entries, { source = it })
                    BrowserChoice("State", state, State.entries, { state = it })
                    BrowserChoice("Problem", problem, BrowserProblem.entries, { problem = it })
                    BrowserChoice("Sort", sort, BrowserSort.entries, { sort = it ?: BrowserSort.NAME })
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = compact, onClick = { compact = !compact }, label = { Text("Compact") })
                    if (view == BrowserView.INSTALLED) FilterChip(selected = classic, onClick = { classic = !classic }, label = { Text("Full installed controls") })
                    TextButton(onClick = { source = null; state = null; problem = null; sort = BrowserSort.NAME }) { Text("Clear filters") }
                    TextButton(onClick = { nav.navigate(RepositoriesScreenDestination) }) { Text("Manage sources") }
                }
                Text("${filtered.size} results", style = MaterialTheme.typography.labelMedium)
                if (filtered.isEmpty()) Text("No matching modules or sources. Refresh inventory, add a repository, or clear filters.")
            }
        }
        items(filtered, key = { it.key }) { row ->
            var expanded by rememberSaveable(row.key) { mutableStateOf(!compact) }
            var manage by rememberSaveable(row.key) { mutableStateOf(false) }
            val local = row.local
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(row.name, style = MaterialTheme.typography.titleMedium)
                    if (row.id.isNotEmpty()) Text(row.id, style = MaterialTheme.typography.labelMedium)
                    Text(row.sources.joinToString(" · ") { it.label() })
                    if (row.installed.isNotEmpty()) Text(row.installed.joinToString("\n") { "${it.id.id}: ${it.version} (${it.versionCode}) · ${it.state.label()}" })
                    row.policy?.let { Text(it.statusLabel(row.latest?.version)) }
                    row.latest?.let { Text("Latest available: ${it.versionDisplay}") }
                    row.update?.let { Text("Eligible update: ${it.versionDisplay}") }
                    if (row.problems.isNotEmpty()) Text(row.problems.joinToString(" · ") { it.label() }, color = MaterialTheme.colorScheme.error)
                    if (expanded || !compact) {
                        row.directUrl?.let { Text("Direct update metadata: ${NetworkPolicy.safeRequestOrigin(it)}") }
                        row.variants.forEach { variant ->
                            val repo = variant.repository
                            HorizontalDivider()
                            Text("${repo.title} · ${variant.module.id} · ${variant.module.versionDisplay}")
                            Text("${variant.module.author} · ${repo.kind.label()} · ${repo.displaySource()}",
                                style = MaterialTheme.typography.bodySmall)
                            if (!repo.enabled || !repo.compatible || !variant.deviceCompatible) {
                                Text("Unavailable for direct updates", style = MaterialTheme.typography.labelMedium)
                            }
                            if (variant.module.versions.isNotEmpty()) {
                                Text(variant.module.versions.joinToString(", ") { it.versionDisplay }, style = MaterialTheme.typography.bodySmall)
                            }
                            Row(Modifier.horizontalScroll(rememberScrollState())) {
                                TextButton(enabled = repo.enabled && repo.compatible, onClick = {
                                    viewModel.openVariant(variant) { currentRepo, module -> nav.navigate(NewViewScreenDestination(currentRepo, module)) }
                                }) { Text("Details / install") }
                                SourceRefresh(repo, viewModel)
                            }
                        }
                        row.sourceOnly?.let { repo ->
                            Text(repo.displaySource())
                            SourceRefresh(repo, viewModel)
                        }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        if (compact) TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Less" else "Sources") }
                        if (row.manageable) TextButton(onClick = { manage = !manage }) { Text(if (manage) "Hide controls" else "Manage installed") }
                        if (row.problems.isNotEmpty() || row.sourceOnly != null) TextButton(onClick = { nav.navigate(RepositoriesScreenDestination) }) { Text("Repositories") }
                        TextButton(onClick = {
                            val evidence = buildString {
                                appendLine(row.name); appendLine(row.id)
                                row.installed.forEach { appendLine("Installed ${it.id.id}: ${it.versionCode} ${it.state}") }
                                row.variants.forEach { appendLine("${it.repository.title}: ${it.module.id} ${it.module.versionCode} (${it.repository.displaySource()})") }
                                row.sourceOnly?.let { appendLine(it.displaySource()) }
                                row.directUrl?.let { appendLine("Direct: ${NetworkPolicy.safeRequestOrigin(it)}") }
                                appendLine(row.problems.joinToString { it.label() })
                            }
                            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                                .setPrimaryClip(ClipData.newPlainText("Module evidence", evidence))
                        }) { Text("Copy evidence") }
                    }
                }
            }
            if (local != null && row.manageable && (manage || (view == BrowserView.INSTALLED && classic) || view == BrowserView.UPDATES)) {
                CompositionLocalProvider(CurrentLocalModule provides local) {
                    InstalledModuleCard(onDownload, viewModel, viewModel.isProviderAlive, row.update.takeIf { row.canUpdate }, true)
                }
            }
        }
    }
}

@Composable
private fun SourceRefresh(repo: BrowserRepository, viewModel: ModulesViewModel) {
    TextButton(enabled = repo.enabled && !viewModel.isRefreshingSource(repo.repo.url),
        onClick = { viewModel.refreshSource(repo.repo.url) }) { Text(if (viewModel.isRefreshingSource(repo.repo.url)) "Refreshing…" else "Refresh source") }
}

@Composable
private fun <T : Enum<T>> BrowserChoice(title: String, selected: T?, values: List<T>, choose: (T?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(selected = selected != null, onClick = { open = true }, label = { Text("$title: ${selected?.label() ?: "Any"}") })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Any") }, onClick = { choose(null); open = false })
            values.forEach { value ->
                DropdownMenuItem(text = { Text(value.label()) }, onClick = { choose(value); open = false })
            }
        }
    }
}
