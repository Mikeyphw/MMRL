package com.dergoogler.mmrl.download

import io.github.mikeyphw.mmrl.shared.Sha256Digest
import io.github.mikeyphw.mmrl.shared.StreamDigest
import io.github.mikeyphw.mmrl.shared.TransferRequest
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption

/** Cancellation and the irreversible publication boundary have one linearization point. */
internal class TransferControl(private val checkOwner: () -> Unit = {}) {
    private var cancelled = false
    private var publishing = false
    private var abort: (() -> Unit)? = null

    @Synchronized fun attach(action: () -> Unit) {
        if (cancelled) action() else abort = action
    }
    @Synchronized fun cancel(): Boolean {
        if (publishing || cancelled) return false
        cancelled = true
        abort?.invoke()
        return true
    }
    @Synchronized fun check() {
        if (cancelled) throw IOException("Download cancelled")
        checkOwner()
    }
    @Synchronized fun isCancelled(): Boolean = cancelled
    @Synchronized fun publicationStarted(): Boolean = publishing
    @Synchronized fun beginPublication() {
        check()
        check(!publishing) { "Publication already started" }
        publishing = true
        abort = null
    }
}

internal object ModuleZipTransfer {
    private const val MAX_EXPANDED = 4L * TransferRequest.MAX_BYTES
    private const val MAX_ENTRIES = 65536

    fun destination(root: File, directory: File, name: String): File {
        require(name.isNotBlank() && name.toByteArray(Charsets.UTF_8).size <= 255 &&
            name.endsWith(".zip", ignoreCase = true) && !name.startsWith('.') &&
            name.none { it == '/' || it == '\\' || it.isISOControl() }) { "Invalid ZIP filename" }
        val base = root.canonicalFile
        val absoluteDirectory = directory.absoluteFile
        val parent = directory.canonicalFile
        // The external-storage root may itself be an Android emulation alias;
        // no additional symlink or traversal is permitted beneath that root.
        val relative = absoluteDirectory.toRelativeString(root.absoluteFile)
        require(relative.split(File.separatorChar).none { it == ".." || it == "." } &&
            parent == File(base, relative).absoluteFile &&
            (parent == base || parent.path.startsWith(base.path + File.separator))) { "Unsafe download directory" }
        val target = File(parent, name)
        require(target.canonicalFile == target) { "Unsafe destination" }
        return target
    }

    class Stage internal constructor(val file: File, val identity: StreamDigest) : Closeable {
        override fun close() { if (file.exists() && !file.delete()) throw IOException("Private transfer cleanup failed") }
        fun verify(input: InputStream) = input.use {
            if (Sha256Digest.calculateBounded(it, identity.bytes) != identity) throw IOException("Published bytes differ")
        }
    }

    fun stage(privateDir: File, input: InputStream, expectedLength: Long?, control: TransferControl,
              progress: (Float) -> Unit, maxBytes: Long = TransferRequest.MAX_BYTES): Stage {
        require(maxBytes in 1..TransferRequest.MAX_BYTES && (expectedLength == null || expectedLength in 1..maxBytes))
        check(privateDir.isDirectory || privateDir.mkdirs()) { "Private transfer directory unavailable" }
        val file = File.createTempFile("module-", ".part", privateDir)
        try {
            var total = 0L
            FileOutputStream(file).use { output ->
                val buffer = ByteArray(65536)
                while (true) {
                    control.check()
                    val count = input.read(buffer)
                    if (count == -1) break
                    if (count !in 1..buffer.size || count.toLong() > maxBytes - total ||
                        (expectedLength != null && count.toLong() > expectedLength - total)) throw IOException("Download size exceeds expected bound")
                    output.write(buffer, 0, count)
                    total += count
                    if (expectedLength != null) progress((total.toDouble() / expectedLength).toFloat().coerceAtMost(0.99f))
                }
                if (total == 0L || (expectedLength != null && total != expectedLength)) throw IOException("Incomplete download")
                output.fd.sync()
            }
            validateZip(file, control)
            val identity = file.inputStream().use { Sha256Digest.calculateBounded(it, maxBytes) }
            check(identity.bytes == total)
            control.check()
            return Stage(file, identity)
        } catch (failure: Throwable) {
            if (!file.delete() && file.exists()) failure.addSuppressed(IOException("Private stage cleanup failed"))
            throw failure
        }
    }

    /** Revalidate all bytes of an owned resumed stage before publication. */
    fun verifiedStage(file: File, control: TransferControl, expectedDigest: String = ""): Stage {
        require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) && file.length() in 1..TransferRequest.MAX_BYTES)
        validateZip(file, control)
        val identity = Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { Sha256Digest.calculateBounded(it, TransferRequest.MAX_BYTES) }
        if (expectedDigest.isNotEmpty() && identity.digest != Sha256Digest.parse(expectedDigest)) throw IOException("Expected checksum differs")
        control.check()
        return Stage(file, identity)
    }

    private fun validateZip(file: File, control: TransferControl) {
        data class EntryIdentity(val name: String, val size: Long, val crc: Long, val directory: Boolean)
        val directory = LinkedHashMap<String, EntryIdentity>()
        var declared = 0L
        ZipFile(file).use { zip ->
            if (zip.size() !in 1..MAX_ENTRIES) throw IOException("ZIP entry count exceeds bound")
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                control.check()
                val entry = entries.nextElement()
                val name = entry.name.removeSuffix("/")
                if (name.isBlank() || name.startsWith('/') || name.contains('\\') || name.contains(':') ||
                    name.any { it.isISOControl() } || name.split('/').any { it.isEmpty() || it == "." || it == ".." } ||
                    directory.containsKey(name)) throw IOException("Unsafe ZIP entry")
                if (entry.size < 0 || entry.size > MAX_EXPANDED - declared || entry.crc < 0 ||
                    (entry.isDirectory && entry.size != 0L)) throw IOException("Invalid ZIP size or CRC")
                directory[name] = EntryIdentity(entry.name, entry.size, entry.crc, entry.isDirectory)
                declared += entry.size
            }
        }
        if (directory.values.none { !it.directory }) throw IOException("Empty ZIP")
        // Validate local headers as well as the central directory. Installers that
        // stream local entries must not observe a different name or byte count.
        ZipInputStream(file.inputStream().buffered()).use { stream ->
            val buffer = ByteArray(65536)
            val seen = HashSet<String>()
            while (true) {
                control.check()
                val local = stream.nextEntry ?: break
                val name = local.name.removeSuffix("/")
                val expected = directory[name] ?: throw IOException("ZIP local entry missing from directory")
                if (!seen.add(name) || local.name != expected.name || local.isDirectory != expected.directory)
                    throw IOException("ZIP local entry differs from directory")
                val crc = CRC32()
                var size = 0L
                while (true) {
                    control.check()
                    val count = stream.read(buffer)
                    if (count == -1) break
                    if (count !in 1..buffer.size || count.toLong() > expected.size - size) throw IOException("ZIP entry exceeds declared size")
                    crc.update(buffer, 0, count)
                    size += count
                }
                if (size != expected.size || crc.value != expected.crc || local.crc != expected.crc)
                    throw IOException("ZIP CRC or size mismatch")
                stream.closeEntry()
            }
            if (seen != directory.keys) throw IOException("ZIP local entry count differs from directory")
        }
    }

    /** The writer must implement no-replacement, not a check-then-rename. */
    fun publish(stage: Stage, target: File, control: TransferControl, writer: (File, File) -> Unit): File {
        control.check()
        if (target.exists()) throw IOException("Destination already exists")
        val parent = checkNotNull(target.parentFile)
        check(parent.isDirectory || parent.mkdirs()) { "Download directory unavailable" }
        check(parent.canonicalFile == parent && target.canonicalFile == target)
        val temporary = File.createTempFile(".mmrl-", ".part", parent)
        try {
            FileChannel.open(temporary.toPath(), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
                val output = Channels.newOutputStream(channel)
                stage.file.inputStream().use { input ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        control.check()
                        val count = input.read(buffer)
                        if (count == -1) break
                        output.write(buffer, 0, count)
                    }
                }
                channel.force(true)
            }
            stage.verify(Files.newInputStream(temporary.toPath(), LinkOption.NOFOLLOW_LINKS))
            control.beginPublication()
            writer(temporary, target)
            stage.verify(Files.newInputStream(target.toPath(), LinkOption.NOFOLLOW_LINKS))
            return target
        } finally {
            if (temporary.exists() && !temporary.delete()) throw IOException("Publication stage cleanup failed")
        }
    }
}
