package com.dergoogler.mmrl.download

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
import java.util.UUID

internal enum class DownloadState { QUEUED, RUNNING, RETRY_WAIT, PUBLISHING, SUCCEEDED, FAILED, CANCELLED, INTERRUPTED, RECONCILIATION_REQUIRED }

/** Public identity only; signed URLs and credentials never enter this snapshot. */
internal data class DownloadEntry(
    val id: String, val source: String, val filename: String, val key: Int,
    val state: DownloadState = DownloadState.QUEUED, val attempt: Int = 0,
    val activity: String = "", val target: String = "", val bytes: Long = 0,
    val digest: String = "", val expectedSize: Long = 0, val expectedDigest: String = "",
) {
    init {
        require(UUID.fromString(id).toString() == id && Sha256Digest.parse(source) != null)
        require(filename.isNotBlank() && filename.toByteArray(Charsets.UTF_8).size <= 255 &&
            filename.endsWith(".zip", true) && !filename.startsWith('.') && filename.none { it == '/' || it == '\\' || it.isISOControl() })
        require(attempt in 0..3 && bytes in 0..LIMIT && expectedSize in 0..LIMIT)
        require(activity.isEmpty() || Regex("activity:[a-f0-9-]{36}").matches(activity))
        require(listOf(target, digest, expectedDigest).all { it.isEmpty() || Sha256Digest.parse(it) != null })
        require(state !in setOf(DownloadState.PUBLISHING, DownloadState.SUCCEEDED, DownloadState.RECONCILIATION_REQUIRED) ||
            target.isNotEmpty() && digest.isNotEmpty() && bytes > 0 && activity.isNotEmpty())
    }
    companion object { const val LIMIT = 1024L * 1024 * 1024 }
}

/** Bounded private atomic snapshot, with one owner and a fail-closed write latch. */
internal class DurableDownloadQueue(private val root: File) : AutoCloseable {
    private val path = File(root, "queue-v2.dat")
    private val channel: FileChannel
    private val lock: java.nio.channels.FileLock
    private var failed = false
    private var rows: List<DownloadEntry>
    init {
        require(root.isDirectory || root.mkdirs())
        require(root.absoluteFile == root.canonicalFile)
        channel = FileChannel.open(File(root, "queue.lock").toPath(), StandardOpenOption.CREATE,
            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
        try { lock = channel.tryLock() ?: throw IOException("Download queue already owned") }
        catch (e: Exception) { channel.close(); throw e }
        try {
            rows = read()
            val recovered = rows.map { row -> when (row.state) {
                DownloadState.QUEUED, DownloadState.RUNNING, DownloadState.RETRY_WAIT -> row.copy(state = DownloadState.INTERRUPTED)
                DownloadState.PUBLISHING -> row.copy(state = DownloadState.RECONCILIATION_REQUIRED)
                else -> row
            } }
            if (recovered != rows) commit(recovered)
        } catch (e: Exception) { close(); throw e }
    }
    private fun read(): List<DownloadEntry> {
        if (!Files.exists(path.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
        require(Files.isRegularFile(path.toPath(), LinkOption.NOFOLLOW_LINKS) && path.length() in 1..MAX_BYTES)
        return DataInputStream(Files.newInputStream(path.toPath(), LinkOption.NOFOLLOW_LINKS).buffered()).use { input ->
            require(input.readInt() == MAGIC)
            val count = input.readInt(); require(count in 0..CAPACITY)
            List(count) { DownloadEntry(input.readUTF(), input.readUTF(), input.readUTF(), input.readInt(),
                DownloadState.valueOf(input.readUTF()), input.readInt(), input.readUTF(), input.readUTF(), input.readLong(),
                input.readUTF(), input.readLong(), input.readUTF()) }.also { values ->
                require(input.read() == -1 && values.map { it.id }.distinct().size == values.size)
            }
        }
    }
    private fun commit(values: List<DownloadEntry>) {
        check(!failed)
        require(values.size <= CAPACITY && values.map { it.id }.distinct().size == values.size)
        val temp = File.createTempFile(".queue-", ".pending", root)
        try {
            FileOutputStream(temp).use { raw ->
                val output = DataOutputStream(raw.buffered()); output.writeInt(MAGIC); output.writeInt(values.size)
                for (r in values) {
                    output.writeUTF(r.id); output.writeUTF(r.source); output.writeUTF(r.filename); output.writeInt(r.key)
                    output.writeUTF(r.state.name); output.writeInt(r.attempt); output.writeUTF(r.activity); output.writeUTF(r.target)
                    output.writeLong(r.bytes); output.writeUTF(r.digest); output.writeLong(r.expectedSize); output.writeUTF(r.expectedDigest)
                }
                output.flush(); raw.fd.sync()
            }
            require(temp.length() <= MAX_BYTES)
            if (Files.exists(path.toPath(), LinkOption.NOFOLLOW_LINKS)) require(Files.isRegularFile(path.toPath(), LinkOption.NOFOLLOW_LINKS))
            Files.move(temp.toPath(), path.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            FileChannel.open(root.toPath(), StandardOpenOption.READ).use { it.force(true) }
            rows = values
        } catch (e: Exception) { failed = true; throw IOException("Queue write failed; restart for reconciliation", e) }
        finally { temp.delete() }
    }
    @Synchronized fun snapshot(): List<DownloadEntry> { check(!failed); return rows.toList() }
    @Synchronized fun entry(id: String): DownloadEntry = snapshot().single { it.id == id }
    @Synchronized fun admit(source: String, filename: String, key: Int, size: Long, digest: String): DownloadEntry {
        val existing = snapshot().lastOrNull { it.source == source && it.filename == filename && it.expectedSize == size && it.expectedDigest == digest &&
            it.state in setOf(DownloadState.FAILED, DownloadState.INTERRUPTED, DownloadState.CANCELLED) }
        require(rows.none { it.id != existing?.id && it.filename.equals(filename, true) &&
            (it.state in LIVE || it.state == DownloadState.INTERRUPTED) }) { "Destination already queued or needs reconciliation" }
        if (existing != null) {
            val next = existing.copy(state = DownloadState.QUEUED, key = key, attempt = 0, bytes = 0, digest = "")
            replace(existing, next); return next
        }
        require(rows.size < CAPACITY) { "Queue full; remove finished entries" }
        val row = DownloadEntry(UUID.randomUUID().toString(), source, filename, key, expectedSize = size, expectedDigest = digest)
        commit(rows + row); return row
    }
    @Synchronized fun transition(id: String, expected: Set<DownloadState>, transform: (DownloadEntry) -> DownloadEntry): DownloadEntry {
        val old = entry(id); require(old.state in expected) { "Download state changed" }
        val next = transform(old)
        val allowed = when (old.state) {
            DownloadState.QUEUED -> setOf(DownloadState.RUNNING, DownloadState.FAILED, DownloadState.CANCELLED)
            DownloadState.RUNNING -> setOf(DownloadState.RUNNING, DownloadState.RETRY_WAIT, DownloadState.PUBLISHING, DownloadState.SUCCEEDED, DownloadState.FAILED, DownloadState.CANCELLED)
            DownloadState.RETRY_WAIT -> setOf(DownloadState.RUNNING, DownloadState.FAILED, DownloadState.CANCELLED)
            DownloadState.PUBLISHING -> setOf(DownloadState.SUCCEEDED, DownloadState.RECONCILIATION_REQUIRED)
            DownloadState.INTERRUPTED, DownloadState.FAILED -> setOf(DownloadState.CANCELLED)
            DownloadState.RECONCILIATION_REQUIRED -> setOf(DownloadState.SUCCEEDED)
            else -> emptySet()
        }
        require(next.state in allowed) { "Unsafe download transition" }
        replace(old, next); return next
    }
    private fun replace(old: DownloadEntry, next: DownloadEntry) {
        require(old.id == next.id && old.source == next.source && old.filename == next.filename &&
            old.expectedSize == next.expectedSize && old.expectedDigest == next.expectedDigest)
        commit(rows.map { if (it.id == old.id) next else it })
    }
    @Synchronized fun remove(id: String, discard: (DownloadEntry) -> Unit) {
        val old = entry(id)
        require(old.state !in LIVE) { "Active or uncertain publication cannot be removed" }
        discard(old); commit(rows.filterNot { it.id == id })
    }
    override fun close() { lock.release(); channel.close() }
    companion object {
        private const val MAGIC = 0x4d324232
        const val CAPACITY = 64
        private const val MAX_BYTES = 256 * 1024L
        val LIVE = setOf(DownloadState.QUEUED, DownloadState.RUNNING, DownloadState.RETRY_WAIT, DownloadState.PUBLISHING, DownloadState.RECONCILIATION_REQUIRED)
        fun identity(value: String): String = Sha256Digest.calculate(value.encodeToByteArray()).hex
    }
}
