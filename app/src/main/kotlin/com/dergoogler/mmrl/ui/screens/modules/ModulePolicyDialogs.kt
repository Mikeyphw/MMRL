package com.dergoogler.mmrl.ui.screens.modules

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dergoogler.mmrl.model.local.*
import com.dergoogler.mmrl.viewmodel.ModulesViewModel
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun VersionPolicyDialog(
    moduleId: String,
    moduleName: String,
    installed: LocalModule?,
    policy: ModuleVersionPolicy?,
    error: String?,
    onDismiss: () -> Unit,
    onSave: (ModuleVersionPolicy) -> Unit,
) {
    var mode by remember(moduleId, policy) { mutableStateOf(policy?.mode ?: ModuleVersionPolicyMode.FOLLOW_LATEST) }
    var cap by remember(moduleId, policy) { mutableStateOf((policy?.maxVersionCode ?: installed?.versionCode ?: 0).toString()) }
    val valid = error == null && when (mode) {
        ModuleVersionPolicyMode.PIN_CURRENT -> installed != null && installed.versionCode >= 0
        ModuleVersionPolicyMode.MAX_VERSION_CODE -> cap.toIntOrNull()?.let { it >= 0 } == true
        else -> true
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Version policy: ${moduleName}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(if (installed == null) "Not installed. Policy applies to future ZIP installs in MMRL." else "Installed: ${installed.version} (${installed.versionCode}). Applies across sources and ZIP installs in MMRL.")
                for (choice in ModuleVersionPolicyMode.entries) {
                    val label = when (choice) {
                        ModuleVersionPolicyMode.FOLLOW_LATEST -> "Follow latest"
                        ModuleVersionPolicyMode.IGNORE_UPDATES -> "Ignore updates (block version installs)"
                        ModuleVersionPolicyMode.PIN_CURRENT -> "Pin current (block newer version codes)"
                        ModuleVersionPolicyMode.MAX_VERSION_CODE -> "Maximum allowed version code"
                    }
                    Row {
                        val enabled = choice != ModuleVersionPolicyMode.PIN_CURRENT || installed != null
                        RadioButton(selected = mode == choice, onClick = { mode = choice }, enabled = enabled)
                        TextButton(onClick = { mode = choice }, enabled = enabled) { Text(label) }
                    }
                }
                if (mode == ModuleVersionPolicyMode.MAX_VERSION_CODE) {
                    OutlinedTextField(value = cap, onValueChange = { cap = it }, label = { Text("Maximum version code") },
                        singleLine = true, isError = cap.toIntOrNull()?.let { it < 0 } != false)
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = {
                val id = moduleId
                val selected = when (mode) {
                    ModuleVersionPolicyMode.FOLLOW_LATEST -> ModuleVersionPolicy.follow(id)
                    ModuleVersionPolicyMode.IGNORE_UPDATES -> ModuleVersionPolicy.ignore(id)
                    ModuleVersionPolicyMode.PIN_CURRENT -> ModuleVersionPolicy.pinCurrent(id, checkNotNull(installed).version, installed.versionCode)
                    ModuleVersionPolicyMode.MAX_VERSION_CODE -> ModuleVersionPolicy(id, mode, maxVersionCode = checkNotNull(cap.toIntOrNull()))
                }
                onSave(selected)
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun ModuleSnapshotsDialog(viewModel: ModulesViewModel, onDismiss: () -> Unit) {
    val snapshots by viewModel.policyStore.snapshots.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var label by remember { mutableStateOf("") }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var comparison by remember { mutableStateOf<Pair<Boolean, List<ModuleSnapshotPlanItem>>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var comparing by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val selected = snapshots.firstOrNull { it.id == selectedId } ?: snapshots.firstOrNull()
    var confirmDelete by remember { mutableStateOf<ModuleSnapshot?>(null) }

    LaunchedEffect(selected?.id, revision) {
        comparison = null
        if (selected == null) return@LaunchedEffect
        comparing = true
        error = null
        try { comparison = viewModel.compareSnapshot(selected) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "Cannot read root inventory" }
        finally { comparing = false }
    }

    if (confirmDelete != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete snapshot?") },
            text = { Text(confirmDelete!!.label) },
            confirmButton = { TextButton(onClick = {
                val id = confirmDelete!!.id
                confirmDelete = null
                busy = true
                scope.launch {
                    try { viewModel.policyStore.deleteSnapshot(id) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { error = failure.message ?: "Deletion failed" }
                    finally { busy = false }
                }
            }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Module snapshots") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Metadata only. No ZIPs or module files are backed up, and comparison does not change your device. The newest 12 snapshots are kept.")
                OutlinedTextField(value = label, onValueChange = { if (it.length <= 120) label = it },
                    label = { Text("Snapshot label") }, singleLine = true)
                Button(enabled = !busy && !comparing && viewModel.policyStore.snapshotError == null && viewModel.policyStore.policyError == null,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                val snapshot = viewModel.captureSnapshot(label)
                                selectedId = snapshot.id
                                label = ""
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) { error = failure.message ?: "Snapshot capture failed" }
                            finally { busy = false }
                        }
                    }) { Text("Capture current inventory") }
                viewModel.policyStore.snapshotError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (snapshots.isEmpty()) Text("No saved snapshots")
                snapshots.forEach { snapshot ->
                    Row {
                        RadioButton(selected = selected?.id == snapshot.id, onClick = { selectedId = snapshot.id })
                        TextButton(onClick = { selectedId = snapshot.id }) {
                            Text("${snapshot.label} · ${DateFormat.getDateTimeInstance().format(Date(snapshot.createdAt))}")
                        }
                    }
                }
                selected?.let { snapshot ->
                    HorizontalDivider()
                    Text("${snapshot.modules.size} modules · ${snapshot.enabledCount} enabled · ${snapshot.manager} · Android API ${snapshot.androidSdk}")
                    Row {
                        TextButton(enabled = !busy && !comparing, onClick = { revision++ }) { Text("Compare now") }
                        TextButton(enabled = !busy && viewModel.policyStore.snapshotError == null, onClick = { confirmDelete = snapshot }) { Text("Delete") }
                    }
                    if (comparing || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    comparison?.let { (sameEnvironment, changes) ->
                        if (!sameEnvironment) Text("Manager or Android version differs from snapshot.", color = MaterialTheme.colorScheme.tertiary)
                        Text("${changes.count { it.status != ModuleSnapshotPlanStatus.CURRENT }} changed / ${changes.size} module identities (last comparison)")
                        changes.forEach { change ->
                            Text("${change.title} · ${change.status.name.replace('_', ' ').lowercase()}", style = MaterialTheme.typography.titleSmall)
                            Text(change.summary, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

/** Retained policies remain controllable even when a module is no longer installed or catalogued. */
@Composable
fun SavedVersionPoliciesDialog(viewModel: ModulesViewModel, onDismiss: () -> Unit) {
    val policies by viewModel.policyStore.policies.collectAsStateWithLifecycle()
    var reset by remember { mutableStateOf<ModuleVersionPolicy?>(null) }
    reset?.let { policy ->
        AlertDialog(
            onDismissRequest = { reset = null },
            title = { Text("Follow latest again?") },
            text = { Text("Remove the version restriction for ${policy.moduleId}?") },
            confirmButton = { TextButton(onClick = { viewModel.setVersionPolicy(ModuleVersionPolicy.follow(policy.moduleId)); reset = null }) { Text("Remove restriction") } },
            dismissButton = { TextButton(onClick = { reset = null }) { Text("Cancel") } },
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Saved version policies") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                viewModel.policyStore.policyError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (policies.isEmpty()) Text("No saved version restrictions")
                policies.values.sortedBy { it.moduleId }.forEach { policy ->
                    Text(policy.moduleId, style = MaterialTheme.typography.titleSmall)
                    Text(policy.statusLabel())
                    TextButton(enabled = viewModel.policyStore.policyError == null, onClick = { reset = policy }) { Text("Follow latest") }
                    HorizontalDivider()
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
