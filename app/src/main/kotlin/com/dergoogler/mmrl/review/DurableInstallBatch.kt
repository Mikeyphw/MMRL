package com.dergoogler.mmrl.review

import com.dergoogler.mmrl.download.DownloadEntry
import com.dergoogler.mmrl.download.DownloadState
import io.github.mikeyphw.mmrl.shared.Sha256Digest
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.UUID

internal enum class BatchItemState {
    PLANNED, REQUESTING, DOWNLOADING, INTERRUPTED, DOWNLOAD_FAILED, CANCELLED,
    PUBLICATION_UNKNOWN, DOWNLOADED, REVIEWING, REVIEW_FAILED, INSTALLING, INSTALL_RETURNED, INSTALL_UNKNOWN,
}
internal data class BatchSelection(val moduleId: String, val filename: String, val source: String, val estimate: Long = 0) {
    init {
        require(ModuleInstallReview.moduleId.matches(moduleId) && !moduleId.contains(".."))
        require(Sha256Digest.parse(source)?.hex == source)
        require(filename.isNotBlank() && filename.toByteArray().size <= 255 && filename.endsWith(".zip", true) &&
            !filename.startsWith('.') && filename.none { it in listOf('/', '\\') || it.isISOControl() })
        require(estimate in 0..DownloadEntry.LIMIT)
    }
}
internal data class BatchItem(val id: String, val selection: BatchSelection, val state: BatchItemState = BatchItemState.PLANNED,
    val transferId: String = "", val transferActivity: String = "", val target: String = "", val digest: String = "",
    val bytes: Long = 0, val installActivity: String = "", val attemptId: String = "", val acknowledged: Boolean = false) {
    init {
        require(UUID.fromString(id).toString() == id)
        require(transferId.isEmpty() || UUID.fromString(transferId).toString() == transferId)
        require(attemptId.isEmpty() || UUID.fromString(attemptId).toString() == attemptId)
        if (state in setOf(BatchItemState.REQUESTING, BatchItemState.DOWNLOADING)) require(attemptId.isNotEmpty())
        require(listOf(transferActivity, installActivity).all { it.isEmpty() || Regex("activity:[a-f0-9-]{36}").matches(it) })
        require(listOf(target, digest).all { it.isEmpty() || Sha256Digest.parse(it)?.hex == it })
        require(bytes in 0..DownloadEntry.LIMIT)
        require(!acknowledged || state in setOf(BatchItemState.INSTALL_RETURNED, BatchItemState.INSTALL_UNKNOWN))
        if (state in setOf(BatchItemState.DOWNLOADED, BatchItemState.REVIEWING, BatchItemState.REVIEW_FAILED,
                BatchItemState.INSTALLING, BatchItemState.INSTALL_RETURNED, BatchItemState.INSTALL_UNKNOWN)) {
            require(transferId.isNotEmpty() && transferActivity.isNotEmpty() && target.isNotEmpty() && digest.isNotEmpty() && bytes > 0)
        }
        if (state in setOf(BatchItemState.INSTALLING, BatchItemState.INSTALL_RETURNED, BatchItemState.INSTALL_UNKNOWN)) require(installActivity.isNotEmpty())
    }
}
internal data class InstallBatch(val id: String, val activity: String, val items: List<BatchItem>) {
    init {
        require(UUID.fromString(id).toString() == id && Regex("activity:[a-f0-9-]{36}").matches(activity))
        require(items.size in 1..32 && items.map { it.id }.distinct().size == items.size)
        require(items.map { it.selection.moduleId.lowercase(Locale.ROOT) }.distinct().size == items.size)
        require(items.map { it.selection.filename.lowercase(Locale.ROOT) }.distinct().size == items.size)
        require(items.map { it.selection.source }.distinct().size == items.size)
    }
    val returned get() = items.count { it.state == BatchItemState.INSTALL_RETURNED }
    val needsReconciliation get() = items.any { !it.acknowledged && it.state in setOf(BatchItemState.INSTALLING, BatchItemState.INSTALL_UNKNOWN, BatchItemState.INSTALL_RETURNED, BatchItemState.PUBLICATION_UNKNOWN) }
    val canClose get() = !needsReconciliation && items.all { it.state in setOf(BatchItemState.CANCELLED, BatchItemState.INSTALL_RETURNED, BatchItemState.INSTALL_UNKNOWN, BatchItemState.DOWNLOAD_FAILED, BatchItemState.REVIEW_FAILED) }
}

/** A bounded atomic journal. No source URL, token, ZIP path or approval is persisted. */
internal class DurableInstallBatch(private val root: File) : AutoCloseable {
    private val path = File(root, "batch-v1.dat")
    private val channel: FileChannel
    private val lock: java.nio.channels.FileLock
    private var failed = false
    private var rows: List<InstallBatch>
    init {
        require(root.isDirectory || root.mkdirs()); require(root.canonicalFile == root.absoluteFile)
        channel = FileChannel.open(File(root, "batch.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
        try { lock = channel.tryLock() ?: throw IOException("Batch store already owned") } catch (e: Exception) { channel.close(); throw e }
        try {
            rows = read()
            val recovered = rows.map { batch -> batch.copy(items = batch.items.map { item -> when (item.state) {
                BatchItemState.REQUESTING -> item.copy(state = BatchItemState.INTERRUPTED)
                BatchItemState.REVIEWING -> item.copy(state = BatchItemState.DOWNLOADED)
                BatchItemState.INSTALLING -> item.copy(state = BatchItemState.INSTALL_UNKNOWN)
                else -> item
            } }) }
            if (recovered != rows) commit(recovered)
        } catch (e: Exception) { close(); throw e }
    }
    private fun read(): List<InstallBatch> {
        if (!Files.exists(path.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
        require(Files.isRegularFile(path.toPath(), LinkOption.NOFOLLOW_LINKS) && path.length() in 1..MAX_BYTES)
        return DataInputStream(Files.newInputStream(path.toPath(), LinkOption.NOFOLLOW_LINKS).buffered()).use { input ->
            require(input.readInt() == MAGIC); val count = input.readInt(); require(count in 0..MAX_BATCHES)
            List(count) {
                val id = input.readUTF(); val activity = input.readUTF(); val size = input.readInt(); require(size in 1..32)
                InstallBatch(id, activity, List(size) {
                    val item = input.readUTF(); val selection = BatchSelection(input.readUTF(), input.readUTF(), input.readUTF(), input.readLong())
                    BatchItem(item, selection, BatchItemState.valueOf(input.readUTF()), input.readUTF(), input.readUTF(), input.readUTF(), input.readUTF(), input.readLong(), input.readUTF(), input.readUTF(), input.readBoolean())
                })
            }.also { require(input.read() == -1 && it.map { row -> row.id }.distinct().size == it.size) }
        }
    }
    private fun commit(values: List<InstallBatch>) {
        check(!failed); require(values.size <= MAX_BATCHES && values.map { it.id }.distinct().size == values.size)
        val temp = File.createTempFile(".batch-", ".pending", root)
        try {
            FileOutputStream(temp).use { raw ->
                val out = DataOutputStream(raw.buffered()); out.writeInt(MAGIC); out.writeInt(values.size)
                for (batch in values) {
                    out.writeUTF(batch.id); out.writeUTF(batch.activity); out.writeInt(batch.items.size)
                    for (item in batch.items) {
                        out.writeUTF(item.id); out.writeUTF(item.selection.moduleId); out.writeUTF(item.selection.filename); out.writeUTF(item.selection.source); out.writeLong(item.selection.estimate)
                        out.writeUTF(item.state.name); out.writeUTF(item.transferId); out.writeUTF(item.transferActivity); out.writeUTF(item.target); out.writeUTF(item.digest); out.writeLong(item.bytes); out.writeUTF(item.installActivity); out.writeUTF(item.attemptId); out.writeBoolean(item.acknowledged)
                    }
                }
                out.flush(); raw.fd.sync()
            }
            require(temp.length() <= MAX_BYTES)
            if (Files.exists(path.toPath(), LinkOption.NOFOLLOW_LINKS)) require(Files.isRegularFile(path.toPath(), LinkOption.NOFOLLOW_LINKS))
            Files.move(temp.toPath(), path.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            FileChannel.open(root.toPath(), StandardOpenOption.READ).use { it.force(true) }; rows = values
        } catch (e: Exception) { failed = true; throw IOException("Batch journal unavailable; restart for reconciliation", e) }
        finally { temp.delete() }
    }
    @Synchronized fun snapshot(): List<InstallBatch> { check(!failed); return rows.toList() }
    @Synchronized fun batch(id: String) = snapshot().single { it.id == id }
    @Synchronized fun item(batchId: String, id: String) = batch(batchId).items.single { it.id == id }
    @Synchronized fun create(activity: String, selections: List<BatchSelection>): InstallBatch {
        require(selections.size in 1..32 && rows.size < MAX_BATCHES)
        require(findSelection(selections) == null) { "Existing batch with this selection" }
        require(rows.flatMap { it.items }.none { item -> selections.any { it.filename.equals(item.selection.filename, true) || it.source == item.selection.source } }) { "Selection overlaps an existing batch; use its item" }
        val id = UUID.randomUUID().toString()
        val result = InstallBatch(id, activity, selections.map { BatchItem(UUID.nameUUIDFromBytes("$id:${it.moduleId}".encodeToByteArray()).toString(), it) })
        commit(rows + result); return result
    }
    @Synchronized fun findSelection(selections: List<BatchSelection>): InstallBatch? = snapshot().firstOrNull { it.items.map { row -> row.selection }.toSet() == selections.toSet() }
    private fun replace(batch: InstallBatch, old: BatchItem, next: BatchItem): BatchItem {
        require(old.id == next.id && old.selection == next.selection)
        val updated = batch.copy(items = batch.items.map { if (it.id == old.id) next else it })
        commit(rows.map { if (it.id == batch.id) updated else it }); return next
    }
    @Synchronized fun request(batchId: String, id: String, source: String): BatchItem {
        val batch = batch(batchId); val old = item(batchId,id)
        require(old.state in setOf(BatchItemState.PLANNED, BatchItemState.INTERRUPTED, BatchItemState.DOWNLOAD_FAILED, BatchItemState.CANCELLED) && old.digest.isEmpty() && old.installActivity.isEmpty())
        require(old.selection.source == Sha256Digest.calculate(source.encodeToByteArray()).hex)
        require(rows.flatMap { it.items }.none { it.id != id && it.selection.filename.equals(old.selection.filename, true) && it.state in setOf(BatchItemState.REQUESTING, BatchItemState.DOWNLOADING, BatchItemState.PUBLICATION_UNKNOWN) })
        require(rows.flatMap { it.items }.count { it.state in setOf(BatchItemState.REQUESTING, BatchItemState.DOWNLOADING) } < 2)
        return replace(batch, old, old.copy(state = BatchItemState.REQUESTING, transferId = "", transferActivity = "", attemptId = UUID.randomUUID().toString()))
    }
    @Synchronized fun admitted(batchId: String, id: String, attempt: String, requestId: String) {
        val batch = batch(batchId); val old = item(batchId,id); require(old.state == BatchItemState.REQUESTING && old.attemptId == attempt)
        replace(batch, old, old.copy(state = BatchItemState.DOWNLOADING, transferId = requestId))
    }
    @Synchronized fun admissionFailed(batchId: String, id: String, attempt: String) {
        val batch = batch(batchId); val old = item(batchId,id)
        if (old.state == BatchItemState.REQUESTING && old.attemptId == attempt) replace(batch, old, old.copy(state = BatchItemState.DOWNLOAD_FAILED))
    }
    @Synchronized fun syncTransfers(downloads: List<DownloadEntry>) {
        val next = snapshot().map { batch -> batch.copy(items = batch.items.map { old ->
            if (old.state !in setOf(BatchItemState.DOWNLOADING, BatchItemState.PUBLICATION_UNKNOWN)) old else {
                val row = downloads.singleOrNull { it.id == old.transferId && it.source == old.selection.source && it.filename == old.selection.filename && it.expectedDigest.isEmpty() }
                when (row?.state) {
                    DownloadState.SUCCEEDED -> old.copy(state = BatchItemState.DOWNLOADED, transferActivity = row.activity, target = row.target, digest = row.digest, bytes = row.bytes)
                    DownloadState.FAILED -> if (old.state == BatchItemState.PUBLICATION_UNKNOWN) old else old.copy(state = BatchItemState.DOWNLOAD_FAILED)
                    DownloadState.CANCELLED -> if (old.state == BatchItemState.PUBLICATION_UNKNOWN) old else old.copy(state = BatchItemState.CANCELLED)
                    DownloadState.INTERRUPTED -> if (old.state == BatchItemState.PUBLICATION_UNKNOWN) old else old.copy(state = BatchItemState.INTERRUPTED)
                    DownloadState.RECONCILIATION_REQUIRED, null -> old.copy(state = BatchItemState.PUBLICATION_UNKNOWN)
                    else -> old
                }
            }
        }) }
        if (next != rows) commit(next)
    }
    @Synchronized fun cancel(batchId: String, id: String) {
        val batch = batch(batchId); val old = item(batchId,id)
        require(old.state in setOf(BatchItemState.PLANNED, BatchItemState.REQUESTING, BatchItemState.INTERRUPTED, BatchItemState.DOWNLOAD_FAILED, BatchItemState.DOWNLOADED, BatchItemState.REVIEW_FAILED))
        replace(batch, old, old.copy(state = BatchItemState.CANCELLED))
    }
    @Synchronized fun beginReview(batchId: String, id: String): BatchItem {
        val batch = batch(batchId); val old = item(batchId,id)
        require(old.state in setOf(BatchItemState.DOWNLOADED, BatchItemState.REVIEW_FAILED))
        require(rows.flatMap { it.items }.none { it.state in setOf(BatchItemState.REVIEWING, BatchItemState.INSTALLING) }) { "Another item is under review or installation" }
        return replace(batch, old, old.copy(state = BatchItemState.REVIEWING))
    }
    @Synchronized fun endReview(batchId: String, id: String, failed: Boolean) {
        val batch = batch(batchId); val old = item(batchId,id)
        if (old.state == BatchItemState.REVIEWING) replace(batch, old, old.copy(state = if (failed) BatchItemState.REVIEW_FAILED else BatchItemState.DOWNLOADED))
    }
    @Synchronized fun beginInstall(batchId: String, id: String, activity: String, digest: String, module: String) {
        val batch = batch(batchId); val old = item(batchId,id)
        require(old.state == BatchItemState.REVIEWING && old.digest == digest && old.selection.moduleId == module)
        replace(batch, old, old.copy(state = BatchItemState.INSTALLING, installActivity = activity))
    }
    @Synchronized fun abortBeforeDispatch(batchId: String, id: String, activity: String) {
        val batch = batch(batchId); val old = item(batchId,id)
        require(old.state == BatchItemState.INSTALLING && old.installActivity == activity)
        replace(batch, old, old.copy(state = BatchItemState.REVIEW_FAILED, installActivity = ""))
    }
    @Synchronized fun endInstall(batchId: String, id: String, returned: Boolean) {
        val batch = batch(batchId); val old = item(batchId,id); require(old.state == BatchItemState.INSTALLING)
        replace(batch, old, old.copy(state = if (returned) BatchItemState.INSTALL_RETURNED else BatchItemState.INSTALL_UNKNOWN))
    }
    @Synchronized fun acknowledgeInstall(batchId: String, id: String, activity: String) {
        val batch = batch(batchId); val old = item(batchId,id)
        require(old.state in setOf(BatchItemState.INSTALL_RETURNED, BatchItemState.INSTALL_UNKNOWN) && old.installActivity == activity)
        if (!old.acknowledged) replace(batch, old, old.copy(acknowledged = true))
    }
    @Synchronized fun remove(batchId: String) {
        val batch = batch(batchId); require(batch.canClose)
        // Unknown install outcomes and historical receipts must not be silently erased.
        require(!batch.needsReconciliation)
        commit(rows.filterNot { it.id == batchId })
    }
    override fun close() { lock.release(); channel.close() }
    companion object { private const val MAGIC = 0x4d354231; const val MAX_BATCHES = 16; private const val MAX_BYTES = 512 * 1024L }
}
