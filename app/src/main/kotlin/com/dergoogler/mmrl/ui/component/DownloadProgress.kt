package com.dergoogler.mmrl.ui.component

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.dergoogler.mmrl.R

/** Queued, indeterminate, verification and active transfer all have a cancellation affordance. */
@Composable
fun DownloadProgress(progress: Float, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    if (progress == 0f) return
    Column(modifier) {
        if (progress < 0f) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        else LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        TextButton(onClick = onCancel) { Text(stringResource(R.string.dialog_cancel)) }
    }
}
