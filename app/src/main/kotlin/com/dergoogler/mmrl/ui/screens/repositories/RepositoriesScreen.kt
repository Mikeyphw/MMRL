package com.dergoogler.mmrl.ui.screens.repositories

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.AlertDialog
import com.dergoogler.mmrl.github.GitHubSourceSpec
import com.dergoogler.mmrl.github.GitHubSourceMode
import com.dergoogler.mmrl.github.GitHubArtifactStrategy
import com.dergoogler.mmrl.repository.normalizeRepositoryUrlInput
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults.Indicator
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dergoogler.mmrl.R
import com.dergoogler.mmrl.datastore.model.RepositoriesMenu
import com.dergoogler.mmrl.ext.currentScreenWidth
import com.dergoogler.mmrl.ext.isScrollingUp
import com.dergoogler.mmrl.ext.none
import com.dergoogler.mmrl.ext.rememberSaveableLazyListState
import com.dergoogler.mmrl.ext.systemBarsPaddingEnd
import com.dergoogler.mmrl.model.local.BulkModule
import com.dergoogler.mmrl.ui.activity.terminal.install.InstallActivity
import com.dergoogler.mmrl.ui.animate.slideInTopToBottom
import com.dergoogler.mmrl.ui.animate.slideOutBottomToTop
import com.dergoogler.mmrl.ui.component.Loading
import com.dergoogler.mmrl.ui.component.LocalScreenProvider
import com.dergoogler.mmrl.ui.component.PageIndicator
import com.dergoogler.mmrl.ui.component.TopAppBarEventIcon
import com.dergoogler.mmrl.ui.component.dialog.TextFieldDialog
import com.dergoogler.mmrl.ui.component.scaffold.Scaffold
import com.dergoogler.mmrl.ui.component.toolbar.BlurToolbar
import com.dergoogler.mmrl.ui.providable.LocalBulkInstall
import com.dergoogler.mmrl.ui.providable.LocalDestinationsNavigator
import com.dergoogler.mmrl.ui.providable.LocalMainScreenInnerPaddings
import com.dergoogler.mmrl.ui.providable.LocalUserPreferences
import com.dergoogler.mmrl.ui.screens.repositories.items.BulkBottomSheet
import com.dergoogler.mmrl.viewmodel.RepositoriesViewModel
import com.ramcosta.composedestinations.annotation.Destination
import com.ramcosta.composedestinations.annotation.RootGraph
import com.ramcosta.composedestinations.generated.destinations.SearchScreenDestination
import timber.log.Timber
import kotlin.reflect.KFunction1

@Destination<RootGraph>
@Composable
fun RepositoriesScreen() =
    LocalScreenProvider {
        val viewModel = hiltViewModel<RepositoriesViewModel>()

        val userPrefs = LocalUserPreferences.current
        val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
        val list by viewModel.repos.collectAsStateWithLifecycle()
        val bulkInstallViewModel = LocalBulkInstall.current
        val bulkModules by bulkInstallViewModel.bulkModules.collectAsStateWithLifecycle()

        val state by viewModel.screenState.collectAsStateWithLifecycle()
        val progress by viewModel.progress.collectAsStateWithLifecycle()

        val pullToRefreshState = rememberPullToRefreshState()
        
        // Use rememberSaveable to persist scroll position across navigation
        val listState = rememberSaveableLazyListState(key = "repositories_list")

        val showFab by listState.isScrollingUp()

        var repoUrl by remember { mutableStateOf("") }
        var message: String by remember { mutableStateOf("") }

        var failure by remember { mutableStateOf(false) }
        if (failure) {
            FailureDialog(
                name = repoUrl,
                message = message,
                onClose = {
                    failure = false
                    message = ""
                },
            )
        }

        var add by remember { mutableStateOf(false) }
        if (add) {
            AddDialog(
                onClose = { add = false },
                onAdd = {
                    repoUrl = it
                    viewModel.insert(it) { e ->
                        failure = true
                        message = e.message ?: "Repository operation failed"
                    }
                },
            )
        }

        val context = LocalContext.current
        var bulkInstallBottomSheet by remember { mutableStateOf(false) }

        val bulkDownload: (List<BulkModule>, Boolean) -> Unit = { item, install ->
            bulkInstallViewModel.downloadMultiple(
                context = context,
                items = item,
                onAllSuccess = {
                    bulkInstallViewModel.clearBulkModules()
                    bulkInstallBottomSheet = false
                    if (install) {
                        InstallActivity.start(
                            context = context,
                            uri = it,
                        )
                    }
                },
                onFailure = {
                    Timber.e(it)
                    android.widget.Toast.makeText(context, it.message ?: "Download failed", android.widget.Toast.LENGTH_LONG).show()
                },
            )
        }

        if (bulkInstallBottomSheet) {
            BulkBottomSheet(
                onClose = {
                    bulkInstallBottomSheet = false
                },
                modules = bulkModules,
                onDownload = bulkDownload,
                bulkInstallViewModel = bulkInstallViewModel,
            )
        }

        Scaffold(
            modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
            topBar = {
                TopBar(
                    setMenu = viewModel::setRepositoriesMenu,
                    onAdd = { add = true },
                    scrollBehavior = scrollBehavior,
                )
            },
            contentWindowInsets = WindowInsets.none,
            floatingActionButton = {
                AnimatedVisibility(
                    visible = showFab,
                    enter =
                        scaleIn(
                            animationSpec = tween(100),
                            initialScale = 0.8f,
                        ),
                    exit =
                        scaleOut(
                            animationSpec = tween(100),
                            targetScale = 0.8f,
                        ),
                ) {
                    FloatingButton(
                        onClick = {
                            bulkInstallBottomSheet = true
                        },
                    )
                }
            },
        ) { innerPadding ->

            if (viewModel.isLoading) {
                Loading()
            }

            if (list.isEmpty() && !viewModel.isLoading) {
                PageIndicator(
                    icon = R.drawable.git_pull_request,
                    text = R.string.repo_empty,
                )
            }

            PullToRefreshBox(
                state = pullToRefreshState,
                isRefreshing = state.isRefreshing,
                onRefresh = { viewModel.getRepoAll { e -> failure = true; message = e.message.orEmpty() } },
                indicator = {
                    Indicator(
                        modifier =
                            Modifier.align(Alignment.TopCenter).let {
                                if (!userPrefs.enableBlur) {
                                    it.padding(top = innerPadding.calculateTopPadding())
                                } else {
                                    it
                                }
                            },
                        isRefreshing = state.isRefreshing,
                        state = pullToRefreshState,
                    )
                },
            ) {
                this@Scaffold.RepositoriesList(
                    innerPadding = innerPadding,
                    list = list,
                    state = listState,
                    delete = viewModel::delete,
                    getUpdate = viewModel::getUpdate,
                )
            }

            AnimatedVisibility(
                visible = progress,
                enter = slideInTopToBottom(),
                exit = slideOutBottomToTop(),
            ) {
                LinearProgressIndicator(
                    modifier =
                        Modifier.fillMaxWidth().let {
                            if (!userPrefs.enableBlur) {
                                it.padding(top = innerPadding.calculateTopPadding())
                            } else {
                                it
                            }
                        },
                    strokeCap = StrokeCap.Round,
                )
            }
        }
    }

@Composable
private fun SourceRule(label: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, change, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun AddDialog(onClose: () -> Unit, onAdd: (String) -> Unit) {
    var input by remember { mutableStateOf("") }
    var spec by remember { mutableStateOf<GitHubSourceSpec?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var advanced by remember { mutableStateOf(false) }
    val selected = spec
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.repo_add_dialog_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = input, onValueChange = { value ->
                        input = value
                        error = null
                        spec = runCatching {
                            GitHubSourceSpec.fromSourceUrl(normalizeRepositoryUrlInput(value))
                        }.getOrNull()
                    },
                    label = { Text("Repository or GitHub URL") },
                    placeholder = { Text("https://github.com/owner/repo") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (selected != null) {
                    Row {
                        TextButton(onClick = { spec = selected.copy(mode = GitHubSourceMode.RELEASE) }) {
                            Text(if (selected.mode == GitHubSourceMode.RELEASE) "✓ Releases" else "Releases")
                        }
                        TextButton(onClick = { spec = selected.copy(mode = GitHubSourceMode.NIGHTLY) }) {
                            Text(if (selected.mode == GitHubSourceMode.NIGHTLY) "✓ Nightly" else "Nightly")
                        }
                    }
                    if (selected.mode == GitHubSourceMode.RELEASE) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(selected.includePreReleases, onCheckedChange = { spec = selected.copy(includePreReleases = it) })
                            Text("Include pre-releases")
                        }
                    } else {
                        Text("Actions downloads may require a GitHub token in Settings → Other.")
                    }
                    TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "Hide selection rules" else "Selection rules") }
                    if (advanced) {
                        val nightly = selected.mode == GitHubSourceMode.NIGHTLY
                        SourceRule("File regex", selected.regex) { spec = selected.copy(regex = it) }
                        if (nightly) {
                            SourceRule("Artifact regex", selected.artifactRegex) { spec = selected.copy(artifactRegex = it) }
                            SourceRule("Branch regex", selected.branchRegex) { spec = selected.copy(branchRegex = it) }
                            SourceRule("Workflow regex", selected.workflowRegex) { spec = selected.copy(workflowRegex = it) }
                        } else {
                            SourceRule("Asset regex", selected.assetRegex) { spec = selected.copy(assetRegex = it) }
                        }
                        SourceRule("Reject regex", selected.rejectRegex) { spec = selected.copy(rejectRegex = it) }
                        SourceRule("Preferred variant regex", selected.preferredVariantRegex) { spec = selected.copy(preferredVariantRegex = it) }
                        if (nightly) {
                            TextButton(onClick = {
                                val strategies = GitHubArtifactStrategy.entries
                                spec = selected.copy(artifactStrategy = strategies[(selected.artifactStrategy.ordinal + 1) % strategies.size])
                            }) { Text("Archive strategy: ${selected.artifactStrategy.queryValue}") }
                        }
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = input.isNotBlank(), onClick = {
                try {
                    val normalized = normalizeRepositoryUrlInput(input)
                    val source = selected ?: GitHubSourceSpec.fromSourceUrl(normalized)
                    onAdd(source?.sourceUrl ?: normalized)
                    onClose()
                } catch (e: Exception) {
                    error = e.message ?: "Invalid repository URL"
                }
            }) { Text(stringResource(R.string.repo_add_dialog_add)) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.dialog_cancel)) } },
    )
}

@Composable
private fun TopBar(
    onAdd: () -> Unit,
    setMenu: KFunction1<RepositoriesMenu, Unit>,
    scrollBehavior: TopAppBarScrollBehavior,
) {
    val width = currentScreenWidth()
    val navigator = LocalDestinationsNavigator.current

    BlurToolbar(
        scrollBehavior = scrollBehavior,
        title = {
            if (!width.isSmall) return@BlurToolbar

            TopAppBarEventIcon()
        },
        fadeDistance = 50f,
        fade = true,
        actions = {
            IconButton(
                onClick = {
                    navigator.navigate(SearchScreenDestination)
                },
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.search),
                    contentDescription = null,
                )
            }
            IconButton(
                onClick = onAdd,
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.plus),
                    contentDescription = null,
                )
            }

            RepositoriesMenu(
                setMenu = setMenu,
            )
        },
    )
}

@Composable
private fun FloatingButton(onClick: () -> Unit) {
    val paddingValues = LocalMainScreenInnerPaddings.current

    FloatingActionButton(
        modifier =
            Modifier
                .systemBarsPaddingEnd()
                .padding(
                    bottom = paddingValues.calculateBottomPadding(),
                ),
        onClick = onClick,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        containerColor = MaterialTheme.colorScheme.primary,
    ) {
        Icon(
            painter = painterResource(id = R.drawable.package_import),
            contentDescription = null,
        )
    }
}
