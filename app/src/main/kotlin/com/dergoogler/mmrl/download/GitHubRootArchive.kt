package com.dergoogler.mmrl.download

import java.io.File
import java.io.IOException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry
import io.github.mikeyphw.mmrl.shared.TransferRequest

/** An outer Actions artifact is not itself installable merely because it is a ZIP.
 * Caller has verified outer digest and bounded ZIP contents before entering here.
 */
internal class ArchiveChoiceRequired(val choices: List<String>) : IOException("Select exact module from artifact")

internal object GitHubRootArchive {
    fun requireModuleRoot(file: File) {
        ZipFile(file).use { zip ->
            val prop = zip.getEntry("module.prop") ?: throw IOException("Missing root module.prop")
            require(!prop.isDirectory && prop.size in 1..65536) { "Invalid module.prop" }
            val text = zip.getInputStream(prop).use { it.readBytes() }.decodeToString(throwOnInvalidSequence = true)
            require(text.lineSequence().any { Regex("id=[A-Za-z][A-Za-z0-9._-]{0,127}").matches(it.trim()) }) { "Invalid root module identity" }
        }
    }
    fun materialize(archive: ModuleZipTransfer.Stage, directory: File, control: TransferControl, selected: String?): ModuleZipTransfer.Stage {
        val output = File.createTempFile("module-materialized-", ".part", directory)
        try {
            ZipFile(archive.file).use { zip ->
                val entries = zip.entries().asSequence().filterNot { it.isDirectory }.toList()
                val roots = entries.filter { it.name == "module.prop" || it.name.endsWith("/module.prop") }.map { it.name.removeSuffix("module.prop") }
                val nested = entries.filter { it.name.endsWith(".zip", true) }
                val choices = roots.map { "root:$it" } + nested.map { "zip:${it.name}" }
                require(choices.isNotEmpty() && choices.size <= 64 && choices.all { it.length <= 512 && it.none(Char::isISOControl) }) { "Missing or excessive artifact choices" }
                val choice = if (selected.isNullOrBlank()) choices.singleOrNull() ?: throw ArchiveChoiceRequired(choices)
                    else requireNotNull(selected.takeIf { it in choices }) { "Selected artifact entry changed" }
                var total = 0L
                fun copy(input: java.io.InputStream, target: java.io.OutputStream) {
                    input.use {
                        val buffer = ByteArray(65536)
                        while (true) {
                            control.check(); val n = it.read(buffer); if (n == -1) break
                            require(n > 0 && n <= TransferRequest.MAX_BYTES - total) { "Artifact expansion exceeds bound" }
                            target.write(buffer, 0, n); total += n
                        }
                    }
                }
                if (choice.startsWith("zip:")) {
                    val entry = nested.single { it.name == choice.removePrefix("zip:") }
                    output.outputStream().use { copy(zip.getInputStream(entry), it) }
                } else {
                    val root = choice.removePrefix("root:")
                    if (root.isEmpty()) archive.file.inputStream().use { stream -> output.outputStream().use { copy(stream, it) } }
                    else ZipOutputStream(output.outputStream().buffered()).use { out ->
                        for (entry in entries.filter { it.name.startsWith(root) }) {
                            val name = entry.name.removePrefix(root)
                            require(name.isNotEmpty() && !name.startsWith('/'))
                            out.putNextEntry(ZipEntry(name)); copy(zip.getInputStream(entry), out); out.closeEntry()
                        }
                    }
                }
            }
            java.io.RandomAccessFile(output, "rw").use { it.fd.sync() }
            val stage = ModuleZipTransfer.verifiedStage(output, control)
            requireModuleRoot(stage.file)
            return stage
        } catch (failure: Throwable) { if (!output.delete() && output.exists()) failure.addSuppressed(IOException("Materialized stage cleanup failed")); throw failure }
    }
}
