package com.dergoogler.mmrl.service

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.AtomicFile
import androidx.core.net.toUri
import com.dergoogler.mmrl.app.Const
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import org.json.JSONObject

/**
 * Private active journal and digest receipts. No terminal operation history is retained.
 * A journal is durable before public bytes are written, and removed only after the receipt
 * is durable. A restarted worker can reconcile a publication without downloading it again.
 */
internal class DownloadStorage(private val context: Context, private val checkpoint: (String) -> Unit = {}) {
    private val root = File(context.noBackupFilesDir, "module-downloads-v2").apply { mkdirs() }
    private val receipts = File(root, "receipts").apply { mkdirs() }
    private val resolver = context.contentResolver
    private val collection get() = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    fun directory(id: UUID): File = File(root, id.toString()).apply { mkdirs() }
    private fun journal(id: UUID) = AtomicFile(File(directory(id), "publication.json"))
    fun activeIds(): List<UUID> = root.listFiles().orEmpty().filter { it.isDirectory }.mapNotNull {
        runCatching { UUID.fromString(it.name) }.getOrNull()
    }

    private fun read(file: AtomicFile): JSONObject? =
        if (!file.baseFile.exists()) null else JSONObject(file.readFully().toString(Charsets.UTF_8))

    private fun write(file: AtomicFile, value: JSONObject) {
        val output = file.startWrite()
        try {
            output.write(value.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (error: Throwable) {
            file.failWrite(output)
            throw error
        }
        check(file.readFully().toString(Charsets.UTF_8) == value.toString()) { "Download journal was not committed" }
    }

    private fun receipt(identity: String) = AtomicFile(File(receipts, "$identity.json"))
    private fun JSONObject.digest() = DownloadPolicy.Digest(getString("sha256"), getLong("size"))
    private fun digest(uri: Uri, checkActive: () -> Unit) =
        checkNotNull(resolver.openInputStream(uri)) { "Published artifact cannot be opened" }.use {
            DownloadPolicy.digest(it, checkActive)
        }

    fun reuse(identity: String, target: File, checkActive: () -> Unit): Uri? {
        val saved = read(receipt(identity)) ?: return null
        val uri = saved.getString("uri").toUri()
        if (Build.VERSION.SDK_INT >= 29) {
            val current = row(uri) ?: return null
            if (current.pending || current.path != relative(target.parentFile!!)) return null
        } else if (uri.scheme != "file" || File(uri.path ?: return null).canonicalFile.parentFile != target.parentFile) return null
        val actual = try { digest(uri, checkActive) } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) { return null }
        return uri.takeIf { DownloadPolicy.reusable(identity, saved.getString("identity"), saved.digest(), actual) }
    }

    /** Downloaded artifacts must still match their receipt when copied for root execution. */
    fun verifyStaged(uri: Uri, actual: DownloadPolicy.Digest) {
        val saved = read(uriReceipt(uri)) ?: return
        require(saved.getString("uri") == uri.toString() && saved.digest() == actual) {
            "Downloaded module content changed after publication"
        }
    }

    private fun uriReceipt(uri: Uri) = AtomicFile(File(receipts, "uri-${DownloadPolicy.identity(uri.toString())}.json"))

    private fun record(identity: String, uri: Uri, digest: DownloadPolicy.Digest) {
        val payload = JSONObject().put("identity", identity).put("uri", uri.toString())
            .put("sha256", digest.sha256).put("size", digest.size)
        write(uriReceipt(uri), payload)
        write(receipt(identity), payload)
    }

    private fun relative(directory: File): String {
        val sub = directory.relativeTo(Const.PUBLIC_DOWNLOADS.canonicalFile).invariantSeparatorsPath
        return Environment.DIRECTORY_DOWNLOADS + "/" + if (sub.isEmpty()) "" else "$sub/"
    }

    private data class Row(val uri: Uri, val name: String, val path: String, val pending: Boolean)
    private fun row(uri: Uri): Row? = resolver.query(uri, arrayOf(
        MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
        MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
    ), null, null, null)?.use { c ->
        if (!c.moveToFirst() || c.getString(3) != context.packageName) null
        else Row(uri, c.getString(0), c.getString(1), c.getInt(2) != 0)
    }

    private fun marker(id: UUID) = "mmrl-pending-$id.zip"
    private fun findPending(id: UUID, path: String): Uri? {
        // The unique marker also closes the insert-before-journal crash window.
        val query = android.os.Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION,
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?")
            putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(marker(id), path))
        }
        if (Build.VERSION.SDK_INT < 30) {
            @Suppress("DEPRECATION")
            val pending = MediaStore.setIncludePending(collection)
            return resolver.query(pending, arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?", arrayOf(marker(id), path), null)?.use {
                if (it.moveToFirst()) android.content.ContentUris.withAppendedId(collection, it.getLong(0)).takeIf { uri -> row(uri)?.pending == true } else null
            }
        }
        return resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID), query, null)?.use {
            if (it.moveToFirst()) android.content.ContentUris.withAppendedId(collection, it.getLong(0)).takeIf { uri -> row(uri)?.pending == true } else null
        }
    }

    /** Recover a published artifact only if its recorded bytes still match. Delete only owned pending rows. */
    fun recover(id: UUID, identity: String, checkActive: () -> Unit): Uri? {
        val entry = read(journal(id)) ?: return null
        require(entry.getString("identity") == identity) { "Download recovery identity mismatch" }
        val target = File(entry.getString("target"))
        val expected = entry.digest()
        val uri = if (Build.VERSION.SDK_INT >= 29) {
            val saved = entry.optString("uri").takeIf { it.isNotEmpty() }?.toUri()
            val current = saved?.let(::row)
            if (current?.pending == false) {
                require(current.path == relative(target.parentFile!!)) { "Published download moved unexpectedly" }
                current.uri
            } else {
                val pending = current?.takeIf { it.pending && it.path == relative(target.parentFile!!) }?.uri
                    ?: findPending(id, relative(target.parentFile!!))
                pending?.let { check(resolver.delete(it, null, null) == 1) { "Cannot remove interrupted pending download" } }
                null
            }
        } else {
            val holding = File(entry.getString("holding"))
            check(!holding.exists() || holding.delete()) { "Cannot remove interrupted temporary download" }
            target.takeIf { it.isFile }?.toUri()
        }
        if (uri != null) {
            require(digest(uri, checkActive) == expected) { "Recovered artifact digest mismatch" }
            record(identity, uri, expected)
        }
        journal(id).delete()
        return uri
    }

    fun publish(id: UUID, identity: String, source: File, requested: File, checkActive: () -> Unit): Uri {
        val expected = source.inputStream().use { DownloadPolicy.digest(it, checkActive) }
        val parent = checkNotNull(requested.parentFile)
        // Pre-scoped-storage publication uses an unguessable destination, avoiding overwrite of
        // unrelated files even when another application is writing to Downloads.
        val target = if (requested.exists() || Build.VERSION.SDK_INT < 29)
            File(parent, DownloadPolicy.conflictName(requested.name, UUID.randomUUID().toString().take(12)))
        else requested
        val entry = JSONObject().put("identity", identity).put("target", target.path)
            .put("sha256", expected.sha256).put("size", expected.size)
        val holding = File(parent, ".mmrl-${UUID.randomUUID()}.tmp")
        if (Build.VERSION.SDK_INT < 29) entry.put("holding", holding.path)
        write(journal(id), entry)
        val uri = if (Build.VERSION.SDK_INT >= 29) {
            val path = relative(parent)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, marker(id))
                put(MediaStore.MediaColumns.RELATIVE_PATH, path)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val pending = checkNotNull(resolver.insert(collection, values)) { "Cannot reserve pending download" }
            checkpoint("pending-inserted")
            entry.put("uri", pending.toString())
            write(journal(id), entry)
            val original = checkNotNull(row(pending))
            require(original.pending && original.name == marker(id) && original.path == path) { "Pending download identity mismatch" }
            val fd = checkNotNull(resolver.openFileDescriptor(pending, "w"))
            android.os.ParcelFileDescriptor.AutoCloseOutputStream(fd).use { output ->
                source.inputStream().use { input -> copy(input, output, checkActive) }
                output.fd.sync()
            }
            require(digest(pending, checkActive) == expected) { "Pending download digest mismatch" }
            checkActive()
            // MediaStore owns collision handling. Its actual URI is authoritative, not a guessed path.
            check(resolver.update(pending, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, target.name)
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null) == 1) { "Cannot publish pending download" }
            val published = checkNotNull(row(pending))
            require(!published.pending && published.path == path) { "Download was not published at the requested directory" }
            pending
        } else {
            check(parent.isDirectory || parent.mkdirs()) { "Cannot create download directory" }
            check(holding.createNewFile()) { "Cannot reserve temporary download" }
            FileOutputStream(holding).use { output ->
                source.inputStream().use { input -> copy(input, output, checkActive) }
                output.fd.sync()
            }
            require(holding.inputStream().use { DownloadPolicy.digest(it, checkActive) } == expected) { "Temporary download digest mismatch" }
            checkActive()
            check(!target.exists()) { "Download destination collision" }
            Files.move(holding.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            target.toUri()
        }
        checkpoint("published")
        // From here on the artifact is committed; do not delete a visible file on interruption.
        record(identity, uri, expected)
        journal(id).delete()
        return uri
    }

    fun cleanup(id: UUID, identity: String) {
        // Reconcile even on cancellation: preserve a completed publication, remove only private
        // staging and owned pending rows. If I/O fails retain the journal for next startup.
        recover(id, identity) {}
        File(root, id.toString()).deleteRecursively()
    }

    fun cleanupTerminal(id: UUID) {
        val entry = read(journal(id))
        if (entry != null) cleanup(id, entry.getString("identity"))
        else File(root, id.toString()).deleteRecursively()
    }

    private fun copy(input: java.io.InputStream, output: java.io.OutputStream, checkActive: () -> Unit) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            checkActive()
            val count = input.read(buffer)
            if (count < 0) break
            if (count > 0) output.write(buffer, 0, count)
        }
        output.flush()
    }
}
