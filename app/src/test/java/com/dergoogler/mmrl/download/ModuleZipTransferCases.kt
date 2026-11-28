package com.dergoogler.mmrl.download

import io.github.mikeyphw.mmrl.shared.Sha256Digest
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object ModuleZipTransferCases {
    private val zip = archive("module.prop", "id=test\nname=Module\n".toByteArray())
    private fun archive(name: String, data: ByteArray): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { output ->
            val crc = CRC32().apply { update(data) }
            output.putNextEntry(ZipEntry(name).apply {
                method = ZipEntry.STORED
                size = data.size.toLong()
                compressedSize = size
                this.crc = crc.value
            })
            output.write(data)
            output.closeEntry()
        }
    }.toByteArray()
    private fun reject(block: () -> Unit) { check(runCatching(block).isFailure) { "Unsafe operation succeeded" } }
    private fun stage(dir: File, data: ByteArray = zip, length: Long? = data.size.toLong(),
                      control: TransferControl = TransferControl(), max: Long = 1024 * 1024): ModuleZipTransfer.Stage =
        ModuleZipTransfer.stage(dir, ByteArrayInputStream(data), length, control, {}, max)
    private fun noReplace(source: File, target: File) {
        Files.createLink(target.toPath(), source.toPath())
        Files.delete(source.toPath())
    }
    @JvmStatic fun main(args: Array<String>) {
        val root = Files.createTempDirectory("mmrl-m2b1-").toFile().canonicalFile
        val privateDir = File(root, "private").apply { mkdir() }
        val downloads = File(root, "Download").apply { mkdir() }
        fun group(name: String, body: () -> Unit) {
            body()
            check(privateDir.listFiles()?.isEmpty() == true)
            println("M2_B1_PASS=$name")
        }
        try {
            group("safeDestination") {
                check(ModuleZipTransfer.destination(downloads, File(downloads, "modules"), "模块.zip") == File(downloads, "modules/模块.zip"))
                reject { ModuleZipTransfer.destination(downloads, root, "module.zip") }
                reject { ModuleZipTransfer.destination(downloads, downloads, "../module.zip") }
                reject { ModuleZipTransfer.destination(downloads, downloads, "bad\n.zip") }
                val link = File(downloads, "link")
                Files.createSymbolicLink(link.toPath(), privateDir.toPath())
                reject { ModuleZipTransfer.destination(downloads, link, "module.zip") }
                link.delete()
            }
            group("validAndUnknownSize") {
                stage(privateDir).use { check(it.identity.bytes == zip.size.toLong()); it.verify(ByteArrayInputStream(zip)) }
                stage(privateDir, length = null).use { check(it.identity.digest == Sha256Digest.calculate(zip)) }
            }
            group("invalidLengthAndBounds") {
                reject { stage(privateDir, length = zip.size + 1L) }
                reject { stage(privateDir, length = zip.size - 1L) }
                reject { stage(privateDir, length = null, max = zip.size - 1L) }
                reject { stage(privateDir, data = ByteArray(0), length = null) }
            }
            group("invalidZipAndDigest") {
                reject { stage(privateDir, data = "not a zip".toByteArray()) }
                reject { stage(privateDir, data = archive("../module.prop", byteArrayOf(1))) }
                val corrupted = zip.copyOf()
                val offset = 30 + "module.prop".length
                corrupted[offset] = (corrupted[offset].toInt() xor 1).toByte()
                reject { stage(privateDir, data = corrupted) }
                val nameMismatch = zip.copyOf()
                nameMismatch[30] = 'X'.code.toByte()
                reject { stage(privateDir, data = nameMismatch) }
                stage(privateDir).use { reject { it.verify(ByteArrayInputStream(corrupted)) } }
            }
            group("cancellationAndIoFailure") {
                val control = TransferControl()
                var aborted = false
                control.attach { aborted = true }
                check(control.cancel() && aborted)
                reject { stage(privateDir, control = control) }
                val broken = object : InputStream() { override fun read(): Int = throw IOException("read fault") }
                reject { ModuleZipTransfer.stage(privateDir, broken, null, TransferControl(), {}) }
            }
            group("publicationAndExistingConflict") {
                val target = File(downloads, "module.zip")
                stage(privateDir).use { check(ModuleZipTransfer.publish(it, target, TransferControl(), ::noReplace) == target) }
                check(target.readBytes().contentEquals(zip))
                stage(privateDir).use { reject { ModuleZipTransfer.publish(it, target, TransferControl(), ::noReplace) } }
                check(target.readBytes().contentEquals(zip))
                check(downloads.listFiles()?.map { it.name } == listOf("module.zip"))
                target.delete()
            }
            group("publicationRaceAndCancellation") {
                val pool = Executors.newFixedThreadPool(2)
                val gate = CountDownLatch(2)
                val target = File(downloads, "race.zip")
                try {
                    val futures = (1..2).map {
                        pool.submit<Boolean> {
                            stage(privateDir).use { staged ->
                                runCatching { ModuleZipTransfer.publish(staged, target, TransferControl()) { src, dst ->
                                    gate.countDown(); check(gate.await(5, TimeUnit.SECONDS)); noReplace(src, dst)
                                } }.isSuccess
                            }
                        }
                    }
                    check(futures.map { it.get(10, TimeUnit.SECONDS) }.count { it } == 1)
                    check(target.readBytes().contentEquals(zip))
                } finally { pool.shutdownNow() }
                val control = TransferControl().apply { cancel() }
                stage(privateDir).use { reject { ModuleZipTransfer.publish(it, File(downloads, "cancel.zip"), control, ::noReplace) } }
                check(!File(downloads, "cancel.zip").exists())
                val publishing = TransferControl().apply { beginPublication() }
                check(!publishing.cancel())
                check(downloads.listFiles()?.map { it.name } == listOf("race.zip"))
            }
        } finally { root.deleteRecursively() }
    }
}
