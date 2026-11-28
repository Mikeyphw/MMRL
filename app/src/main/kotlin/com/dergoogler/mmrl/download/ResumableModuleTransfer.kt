package com.dergoogler.mmrl.download

import io.github.mikeyphw.mmrl.shared.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

internal class ReadTransferFailure(val reason: TransferFailure, val retryAfter: Long? = null) : IOException(reason.name)
internal class RestartModuleTransfer : IOException("Representation changed; restart from zero")

/** Only private source-bound bytes survive a transient read failure or process death.
 * The raw validator is stored here, never in Activity, logs or public receipts.
 */
internal class ResumableModuleTransfer(private val root: File, private val row: DownloadEntry) {
    private val file = File(root, "${row.id}.part")
    private val meta = File(root, "${row.id}.representation")
    private val identity = OperationId.parse("transfer:${row.source}")!!
    private val request = TransferRequest(OperationId.parse("queue:${row.id}")!!, identity,
        OperationId.parse("module-download")!!, "module.zip", TransferFormat.ROOT_ZIP,
        row.expectedSize.takeIf { it > 0 }, Sha256Digest.parse(row.expectedDigest), TransferRequest.MAX_BYTES)
    private data class Saved(val origin: String, val etag: String, val total: Long)
    init { require(root.isDirectory || root.mkdirs()); require(root.canonicalFile == root.absoluteFile); safe(file); safe(meta) }
    private fun safe(path: File) {
        if (Files.exists(path.toPath(), LinkOption.NOFOLLOW_LINKS)) require(Files.isRegularFile(path.toPath(), LinkOption.NOFOLLOW_LINKS))
    }
    private fun representation(etag: String?, total: Long) = RepresentationIdentity.fromStrongEtag(identity, etag, total)
    private fun saved(): Saved? {
        safe(meta)
        if (!meta.exists()) return null
        require(meta.length() in 1..4096)
        return DataInputStream(Files.newInputStream(meta.toPath(), LinkOption.NOFOLLOW_LINKS)).use { i ->
            require(i.readUTF() == row.source)
            val saved = Saved(i.readUTF(), i.readUTF(), i.readLong())
            require(i.read() == -1 && Sha256Digest.parse(saved.origin) != null && representation(saved.etag, saved.total) != null &&
                (row.expectedSize == 0L || row.expectedSize == saved.total)); saved
        }
    }
    private fun offset(): Long { safe(file); return if (file.exists()) file.length() else 0 }
    fun headers(url: String): Map<String, String> {
        val prior = saved(); val size = offset()
        if (size == 0L) return emptyMap()
        if (prior == null || size !in 1 until prior.total) { discard(); return emptyMap() }
        // Bind to the exact HTTPS representation endpoint, excluding ephemeral signed queries.
        if (endpoint(url) != prior.origin) return emptyMap()
        return mapOf("Range" to "bytes=$size-", "If-Range" to prior.etag)
    }
    private fun endpoint(url: String): String {
        val uri = java.net.URI(url)
        require(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null && uri.rawFragment == null)
        return DurableDownloadQueue.identity("https://${uri.host.lowercase(java.util.Locale.ROOT)}:${uri.port}${uri.rawPath}" + if (row.expectedDigest.isEmpty()) "?${uri.rawQuery.orEmpty()}" else "")
    }
    private fun remember(value: Saved?) {
        safe(meta)
        if (value == null) { if (meta.exists()) check(meta.delete()); return }
        val temp = File.createTempFile(".representation-", ".pending", root)
        try {
            FileOutputStream(temp).use { raw ->
                val out = DataOutputStream(raw); out.writeUTF(row.source); out.writeUTF(value.origin)
                out.writeUTF(value.etag); out.writeLong(value.total); out.flush(); raw.fd.sync()
            }
            Files.move(temp.toPath(), meta.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            FileChannel.open(root.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } finally { temp.delete() }
    }
    fun receive(url: String, status: Int, range: String?, length: Long, encoding: String?, etag: String?,
                input: InputStream, control: TransferControl, progress: (Float, Long) -> Unit): ModuleZipTransfer.Stage {
        control.check()
        val old = saved(); val staged = offset(); val endpoint = endpoint(url)
        if (status == 416 && staged > 0) { discard(); throw RestartModuleTransfer() }
        TransferFailurePolicy.http(status)?.let { throw ReadTransferFailure(it) }
        val unencoded = encoding == null || encoding.equals("identity", true)
        var start = 0L
        val total: Long?
        if (status == 206) {
            val parts = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(range ?: "")
            val declared = parts?.groupValues?.get(3)?.toLongOrNull()
            val prior = old?.let { representation(it.etag, it.total) }
            val current = declared?.let { representation(etag, it) }
            val reply = ResumeResponse(status, current, parts?.groupValues?.get(1)?.toLongOrNull(),
                parts?.groupValues?.get(2)?.toLongOrNull(), length.takeIf { it >= 0 }, unencoded)
            if (old == null || endpoint != old.origin || declared != old.total ||
                TransferResumePolicy.decide(request, prior, staged, reply) != ResumeDecision.APPEND) {
                discard(); throw RestartModuleTransfer()
            }
            start = staged; total = declared
        } else {
            if (status != 200 || range != null || !unencoded || length == 0L || length > request.maxBytes ||
                (row.expectedSize > 0 && length >= 0 && length != row.expectedSize)) throw IOException("Invalid full response")
            discard(); total = if (row.expectedSize > 0) row.expectedSize else length.takeIf { it > 0 }
        }
        if (root.usableSpace < (total ?: minOf(request.maxBytes, start + 65536)) - start) throw IOException("Not enough private download storage")
        val bound = total ?: request.maxBytes
        remember(if (total != null && representation(etag, total) != null) Saved(endpoint, requireNotNull(etag), total) else null)
        safe(file)
        var size = start
        FileOutputStream(file, start > 0).use { out ->
            try {
                val buffer = ByteArray(65536)
                while (true) {
                    control.check()
                    val count = try { input.read(buffer) } catch (e: IOException) { throw ReadTransferFailure(TransferFailure.HTTP_TRANSIENT) }
                    if (count == -1) break
                    if (count !in 1..buffer.size || count.toLong() > bound - size) throw IOException("Transfer byte bound exceeded")
                    out.write(buffer, 0, count); size += count
                    progress(if (total != null) (size.toDouble() / total).toFloat().coerceAtMost(0.99f) else 0f, size)
                }
                if (size <= 0 || total != null && size != total) throw ReadTransferFailure(TransferFailure.HTTP_TRANSIENT)
            } finally { out.fd.sync() }
        }
        // Complete-file verification, never hash only the resumed suffix.
        val result = ModuleZipTransfer.verifiedStage(file, control, row.expectedDigest)
        remember(null)
        return result
    }
    fun retainAfter(error: Throwable): Boolean {
        val prior = saved(); val size = offset()
        if (error is ReadTransferFailure && error.reason.retryable && prior != null && size in 1 until prior.total) return true
        discard(); return false
    }
    fun discard() { safe(file); safe(meta); if (file.exists()) check(file.delete()); if (meta.exists()) check(meta.delete()) }
}
