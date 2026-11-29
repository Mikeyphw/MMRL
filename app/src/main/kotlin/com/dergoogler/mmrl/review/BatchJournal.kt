package com.dergoogler.mmrl.review

import android.content.Context
import com.dergoogler.mmrl.download.DownloadEntry
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/** One app-process owner; the durable journal owns all state, never a screen or listener. */
internal object BatchJournal {
    private var store: DurableInstallBatch? = null
    private val urls = mutableMapOf<String, String>()
    val batches = MutableStateFlow<List<InstallBatch>>(emptyList())
    @Synchronized fun <T> use(context: Context, action: (DurableInstallBatch) -> T): T {
        val journal = store ?: DurableInstallBatch(File(context.filesDir, "install-batches")).also { store = it }
        return try { action(journal) } finally { batches.value = journal.snapshot() }
    }
    @Synchronized fun remember(item: String, url: String) { urls[item] = url }
    @Synchronized fun source(item: String): String? = urls[item]
    @Synchronized fun forget(item: String) { urls.remove(item) }
    fun sync(context: Context, downloads: () -> List<DownloadEntry>) = use(context) { it.syncTransfers(downloads()) }
    fun retainTransfer(context: Context, id: String, downloads: () -> List<DownloadEntry>) = use(context) { journal ->
        journal.syncTransfers(downloads())
        require(journal.snapshot().flatMap { it.items }.none { it.transferId == id && it.state in setOf(BatchItemState.DOWNLOADING, BatchItemState.PUBLICATION_UNKNOWN) }) { "Transfer is still bound to an unresolved batch" }
    }
}
