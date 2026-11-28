package com.dergoogler.mmrl.download

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.BaseColumns
import androidx.annotation.RequiresApi
import com.dergoogler.mmrl.platform.file.AtomicFilePublication
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/** MediaStore owns modern scoped-storage rows; legacy volumes use native no-replace. */
internal object ModuleDownloadPublisher {
    fun publish(context: Context, root: File, target: File, stage: ModuleZipTransfer.Stage,
                control: TransferControl): File = if (Build.VERSION.SDK_INT >= 30) {
        publishMediaStore(context, root, target, stage, control)
    } else ModuleZipTransfer.publish(stage, target, control, AtomicFilePublication::publish)

    /** Reuse only after the caller has matched a prior source-bound receipt. */
    fun matchesPublished(context: Context, root: File, target: File, size: Long, digest: String): Boolean = runCatching {
        val expected = io.github.mikeyphw.mmrl.shared.Sha256Digest.parse(digest) ?: return false
        if (!Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS) || target.canonicalFile != target || target.length() != size) return false
        val actual = Files.newInputStream(target.toPath(), LinkOption.NOFOLLOW_LINKS).use {
            io.github.mikeyphw.mmrl.shared.Sha256Digest.calculateBounded(it, size)
        }
        if (actual.bytes != size || actual.digest != expected) return false
        if (Build.VERSION.SDK_INT >= 30) matchesMediaStore(context, root, target, size, expected) else true
    }.getOrDefault(false)

    @RequiresApi(30)
    private fun matchesMediaStore(context: Context, root: File, target: File, size: Long,
                                  digest: io.github.mikeyphw.mmrl.shared.Sha256Digest): Boolean {
        val relative = requireNotNull(target.parentFile).toRelativeString(root.canonicalFile)
        val relativePath = Environment.DIRECTORY_DOWNLOADS + "/" + if (relative.isEmpty()) "" else "$relative/"
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.query(collection, arrayOf(BaseColumns._ID, MediaStore.MediaColumns.IS_PENDING),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
            arrayOf(target.name, relativePath), null)?.use {
            if (!it.moveToFirst() || it.getInt(1) != 0) return false
            val row = android.content.ContentUris.withAppendedId(collection, it.getLong(0))
            if (it.moveToNext()) return false
            row
        } ?: return false
        val actual = resolver.openInputStream(uri)?.use { io.github.mikeyphw.mmrl.shared.Sha256Digest.calculateBounded(it, size) } ?: return false
        return actual.bytes == size && actual.digest == digest
    }

    @RequiresApi(30)
    private fun publishMediaStore(context: Context, root: File, target: File, stage: ModuleZipTransfer.Stage,
                                  control: TransferControl): File {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val parent = requireNotNull(target.parentFile)
        val relative = parent.toRelativeString(root.canonicalFile)
        val relativePath = Environment.DIRECTORY_DOWNLOADS + "/" + if (relative.isEmpty()) "" else "$relative/"
        val name = target.name
        val columns = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.IS_PENDING)
        fun checkRow(uri: Uri, pending: Int) {
            val cursor = resolver.query(uri, columns, null, null, null) ?: throw IOException("Download row unavailable")
            cursor.use {
                if (!it.moveToFirst() || it.getString(0) != name || it.getString(1) != relativePath ||
                    it.getInt(2) != pending || it.moveToNext()) throw IOException("Download row identity differs")
            }
        }
        control.check()
        if (target.exists()) throw IOException("Destination already exists")
        resolver.query(collection, arrayOf(BaseColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
            arrayOf(name, relativePath), null)?.use {
            if (it.moveToFirst()) throw IOException("Destination already exists")
        } ?: throw IOException("Download inventory unavailable")
        val uri = resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: throw IOException("Cannot create pending download")
        var published = false
        try {
            checkRow(uri, 1)
            val descriptor = resolver.openFileDescriptor(uri, "w") ?: throw IOException("Pending download unavailable")
            ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
                stage.file.inputStream().use { input ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        control.check()
                        val count = input.read(buffer)
                        if (count == -1) break
                        output.write(buffer, 0, count)
                    }
                }
                output.flush()
                output.fd.sync()
            }
            stage.verify(resolver.openInputStream(uri) ?: throw IOException("Pending download readback unavailable"))
            checkRow(uri, 1)
            control.beginPublication()
            if (resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) != 1)
                throw IOException("Download publication failed")
            checkRow(uri, 0)
            stage.verify(resolver.openInputStream(uri) ?: throw IOException("Published download readback unavailable"))
            // Current installer consumes the exact public File, not an arbitrary content URI.
            if (target.canonicalFile != target || !target.isFile) throw IOException("Published download path unavailable")
            stage.verify(Files.newInputStream(target.toPath(), LinkOption.NOFOLLOW_LINKS))
            published = true
            return target
        } finally {
            if (!published && resolver.delete(uri, null, null) != 1) throw IOException("Download row cleanup needs reconciliation")
        }
    }
}
