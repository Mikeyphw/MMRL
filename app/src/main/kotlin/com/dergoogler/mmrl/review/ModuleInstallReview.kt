package com.dergoogler.mmrl.review

import com.dergoogler.mmrl.download.ModuleZipTransfer
import com.dergoogler.mmrl.download.TransferControl
import io.github.mikeyphw.mmrl.shared.Sha256Digest
import io.github.mikeyphw.mmrl.shared.StreamDigest
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipFile

internal enum class ReviewSeverity { INFORMATION, ACKNOWLEDGEMENT }
internal data class ReviewFinding(val code: String, val severity: ReviewSeverity, val detail: String)
internal data class ReviewedMetadata(val id: String, val name: String, val version: String, val versionCode: Int, val author: String, val description: String)
internal data class ReviewedScript(val path: String, val preview: String, val complete: Boolean)

/** One-shot approval of private bytes. Neither persisted authority nor publisher attestation. */
internal class ModuleInstallReview private constructor(
    val file: File, val identity: StreamDigest, val metadata: ReviewedMetadata,
    val findings: List<ReviewFinding>, val scripts: List<ReviewedScript>, private val created: Long,
    private val clock: () -> Long, private val lock: FileLock, private val channel: FileChannel,
) : AutoCloseable {
    private var used = false
    private var closed = false
    private var issued: Approval? = null
    internal class Approval private constructor(internal val owner: ModuleInstallReview, internal val digest: StreamDigest) {
        companion object { internal fun issue(owner: ModuleInstallReview, digest: StreamDigest) = Approval(owner, digest) }
    }
    val requiredAcknowledgements: Set<String> get() = findings.filter { it.severity == ReviewSeverity.ACKNOWLEDGEMENT }.map { it.code }.toSet()
    @Synchronized fun approve(acknowledged: Set<String>): Approval {
        check(!closed && !used && fresh()) { "Review expired or already used" }
        require(acknowledged == requiredAcknowledgements) { "All security findings require acknowledgement" }
        return Approval.issue(this, identity).also { issued = it }
    }
    private fun fresh(): Boolean = clock() >= created && clock() - created <= MAX_AGE_MILLIS
    @Synchronized fun verifyUnchanged() {
        check(!closed && fresh()) { "Review expired" }
        require(file.canonicalFile == file.absoluteFile && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
        val now = Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { Sha256Digest.calculateBounded(it, identity.bytes) }
        require(now == identity && fresh()) { "Reviewed ZIP changed or review expired" }
    }
    @Synchronized fun consume(approval: Approval): File {
        check(!closed && !used && fresh() && approval === issued && approval.owner === this && approval.digest == identity) { "Invalid or stale approval" }
        used = true
        verifyUnchanged()
        return file
    }
    @Synchronized override fun close() {
        if (!closed) { closed = true; try { file.delete(); file.parentFile?.delete() } finally { try { lock.release() } finally { channel.close() } } }
    }
    companion object {
        private const val MAX_AGE_MILLIS = 600000L
        private const val MAX_SCRIPT_BYTES = 128 * 1024L
        private const val MAX_SCRIPTS = 64
        private const val MAX_TEXT_BYTES = 1024 * 1024L
        internal val moduleId = Regex("[A-Za-z][A-Za-z0-9._-]{0,127}")
        private val allowedKeys = Regex("[A-Za-z][A-Za-z0-9._-]{0,63}")
        private val rules = listOf(
            "NETWORK" to Regex("(?i)\\b(curl|wget|aria2c|nc|netcat)\\b|https?://"),
            "SENSITIVE_PATH" to Regex("(?i)/(data/adb|data/system|dev/block|system|vendor|proc|sys)(/|\\b)"),
            "DESTRUCTIVE_COMMAND" to Regex("(?i)\\b(rm|dd|mkfs|format|wipe|flash_image|mount|umount)\\b"),
            "SECURITY_SETTINGS" to Regex("(?i)\\b(setenforce|magiskpolicy|supolicy|resetprop|setprop|chmod|chown|chcon|restorecon)\\b"),
            "REBOOT_COMMAND" to Regex("(?i)\\b(reboot|shutdown)\\b"),
            "DYNAMIC_CODE" to Regex("(?i)\\b(eval|exec|base64|source|sh|bash|su)\\b|\\$\\("),
        )
        fun stage(root: File, input: InputStream, expectedDigest: String? = null, expectedModule: String? = null,
                  control: TransferControl = TransferControl(), clock: () -> Long = { System.nanoTime() / 1_000_000 }): ModuleInstallReview {
            require(root.isDirectory || root.mkdirs()); require(root.canonicalFile == root.absoluteFile)
            val channel = FileChannel.open(File(root, "review.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
            val lock = try { requireNotNull(channel.tryLock()) { "Another review or installer owns the lock" } } catch (e: Throwable) { channel.close(); throw e }
            val directory = File(root, UUID.randomUUID().toString())
            val target = File(directory, "reviewed.zip")
            try {
                require(root.listFiles()?.count { it.isDirectory }?.let { it < 4 } == true) { "Review cache contains unresolved snapshots; inspect Activity" }
                check(directory.mkdir())
                val identity = input.use { stream -> ModuleZipTransfer.stage(directory, stream, null, control, {}).use { staged ->
                    if (expectedDigest != null) require(staged.identity.digest == Sha256Digest.parse(expectedDigest)) { "Download receipt mismatch" }
                    Files.move(staged.file.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    staged.identity
                } }
                require(target.setReadOnly()) { "Cannot protect review snapshot" }
                verifyCentralAttributes(target, control)
                val findings = mutableListOf<ReviewFinding>()
                fun warn(code: String, detail: String) { findings.add(ReviewFinding(code, ReviewSeverity.ACKNOWLEDGEMENT, detail)) }
                warn("ROOT_EXECUTION", "Installers can execute arbitrary privileged code. Static inspection cannot establish safety or publisher authenticity.")
                warn("REBOOT_AND_ROLLBACK", "Changes may activate after reboot. No backup or rollback is established by this review.")
                val scripts = mutableListOf<ReviewedScript>()
                val metadata = ZipFile(target).use { zip ->
                    val entries = zip.entries().asSequence().toList()
                    val names = entries.associate { it.name.removeSuffix("/") to it.isDirectory }
                    for (entry in entries) {
                        control.check()
                        require(entry.name.none { Character.getType(it) == Character.FORMAT.toInt() }) { "Invisible format characters in ZIP path" }
                        var parent = entry.name.removeSuffix("/").substringBeforeLast('/', "")
                        while (parent.isNotEmpty()) {
                            require(names[parent] != false) { "Conflicting ZIP file and directory" }
                            parent = parent.substringBeforeLast('/', "")
                        }
                    }
                    val prop = zip.getEntry("module.prop") ?: error("Missing root module.prop")
                    require(!prop.isDirectory && prop.size in 1..65536)
                    val fields = linkedMapOf<String, String>()
                    val props = zip.getInputStream(prop).use { it.readBytes() }.decodeToString(throwOnInvalidSequence = true)
                    require(props.none { (it.isISOControl() && it !in listOf('\n', '\r', '\t')) || Character.getType(it) == Character.FORMAT.toInt() })
                    for (line in props.lineSequence()) {
                        val clean = line.trim(); if (clean.isEmpty() || clean.startsWith('#')) continue
                        require('=' in clean) { "Malformed module metadata" }
                        val key = clean.substringBefore('=').trim(); val value = clean.substringAfter('=').trim()
                        require(allowedKeys.matches(key) && value.length <= 4096 && key !in fields && value.none { it.isISOControl() }) { "Ambiguous module metadata" }
                        fields[key] = value
                    }
                    val id = requireNotNull(fields["id"]); require(moduleId.matches(id) && !id.contains("..")) { "Unsafe module identifier" }
                    require(expectedModule == null || id == expectedModule) { "Module identity differs from batch selection" }
                    val name = requireNotNull(fields["name"]?.takeIf(String::isNotBlank)); val version = requireNotNull(fields["version"]?.takeIf(String::isNotBlank))
                    val versionCode = requireNotNull(fields["versionCode"]?.toIntOrNull()); require(versionCode >= 0)
                    val files = entries.filterNot { it.isDirectory }
                    fun matches(predicate: (String) -> Boolean) = files.any { predicate(it.name.lowercase(Locale.ROOT)) }
                    if (matches { it.endsWith(".so") || it.startsWith("zygisk/") || it.startsWith("bin/") || it.contains("/bin/") }) warn("NATIVE_CODE", "Native binaries or executable payloads are present; their behavior is not established.")
                    if (matches { it.endsWith("sepolicy.rule") || it.endsWith(".cil") }) warn("SELINUX", "SELinux policy modifications are present.")
                    if (matches { it.endsWith("system.prop") || it.endsWith(".prop") && it != "module.prop" }) warn("PROPERTIES", "System/property changes are present.")
                    if (matches { it.startsWith("system/") || it.startsWith("vendor/") || it.startsWith("product/") || it.startsWith("system_ext/") }) warn("SYSTEM_OVERLAY", "System overlay files are present.")
                    if (matches { it.endsWith("post-fs-data.sh") || it.endsWith("service.sh") || it.endsWith("boot-completed.sh") }) warn("BOOT_SCRIPTS", "Boot-time scripts may execute after installation or reboot.")
                    if (!fields["updateJson"].isNullOrBlank()) warn("UPDATE_REFERENCE", "External update reference present; it has not been contacted.")
                    val candidates = files.filter { e -> val n=e.name.lowercase(Locale.ROOT); n.endsWith(".sh") || n.endsWith("/update-binary") || n.endsWith("/updater-script") || n in setOf("install", "customize", "uninstall", "service", "post-fs-data") }
                    if (candidates.isNotEmpty()) warn("INSTALL_SCRIPTS", "${candidates.size} potential installation or lifecycle script(s); inspect previews below.")
                    var scanned = 0L; val hits = linkedMapOf<String, MutableSet<String>>()
                    var incomplete = candidates.size > MAX_SCRIPTS
                    for (entry in candidates.take(MAX_SCRIPTS)) {
                        control.check()
                        if (entry.size > MAX_SCRIPT_BYTES || entry.size > MAX_TEXT_BYTES - scanned) { incomplete = true; continue }
                        val text = runCatching { zip.getInputStream(entry).use { it.readBytes() }.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
                        scanned += entry.size
                        if (text == null || '\u0000' in text) { incomplete = true; continue }
                        for ((code, rule) in rules) if (rule.containsMatchIn(text)) hits.getOrPut(code) { linkedSetOf() }.add(entry.name)
                        val preview = text.take(4096).map { if (it.isISOControl() && it !in listOf('\n','\t') || Character.getType(it) == Character.FORMAT.toInt()) ' ' else it }.joinToString("")
                        scripts.add(ReviewedScript(entry.name, preview, text.length <= 4096))
                    }
                    for ((code, paths) in hits) warn(code, "Matched static indicators in ${paths.take(5).joinToString()}; other behavior may exist.")
                    if (incomplete) warn("UNINSPECTED_SCRIPT", "One or more scripts were binary, oversized, or outside the bounded scan; review is incomplete.")
                    findings.add(ReviewFinding("COMPATIBILITY", ReviewSeverity.INFORMATION, "Manager, kernel and Android compatibility are not established by ZIP metadata."))
                    ReviewedMetadata(id, name, version, versionCode, fields["author"].orEmpty(), fields["description"].orEmpty())
                }
                control.check()
                return ModuleInstallReview(target, identity, metadata, findings.toList(), scripts.toList(), clock(), clock, lock, channel)
            } catch (e: Throwable) { target.delete(); directory.delete(); try { lock.release() } finally { channel.close() }; throw e }
        }
        private fun verifyCentralAttributes(file: File, control: TransferControl) {
            RandomAccessFile(file, "r").use { r ->
                fun u16(): Int = r.readUnsignedByte() or (r.readUnsignedByte() shl 8)
                fun u32(): Long = u16().toLong() or (u16().toLong() shl 16)
                val end = r.length(); val start = maxOf(0L, end - 65557L)
                var eocd = -1L
                for (pos in end - 22 downTo start) {
                    r.seek(pos); if (u32() != 0x06054b50L) continue
                    r.seek(pos + 20); if (pos + 22 + u16() == end) { eocd = pos; break }
                }
                require(eocd >= 0) { "ZIP end record missing" }
                r.seek(eocd + 4); require(u16() == 0 && u16() == 0) { "Split ZIP unsupported" }
                val diskCount = u16(); val count = u16(); require(count in 1..65534 && diskCount == count)
                val size = u32(); val offset = u32(); require(offset + size == eocd)
                r.seek(offset)
                val localOffsets = HashSet<Long>()
                fun checkExtra(length: Int) {
                    val endExtra = r.filePointer + length
                    while (r.filePointer < endExtra) {
                        require(r.filePointer + 4 <= endExtra); val tag = u16(); val n = u16()
                        require(tag in setOf(0x5455, 0x7875, 0x000a, 0x5855, 0x6375, 0xcafe, 0x7855)) { "Unsupported or ambiguous ZIP extra field" }
                        require(r.filePointer + n <= endExtra); r.seek(r.filePointer + n)
                    }
                }
                repeat(count) {
                    control.check()
                    val pos = r.filePointer; require(pos + 46 <= eocd && u32() == 0x02014b50L)
                    u16(); u16(); val flags = u16(); val method = u16(); require(flags and 0x2041 == 0) { "Encrypted ZIP unsupported" }
                    r.seek(pos + 28); val name = u16(); val extra = u16(); val comment = u16(); require(u16() == 0 && name > 0)
                    u16(); val attrs = u32(); val unix = (attrs ushr 16).toInt(); val mode = unix and 0xf000
                    require(mode in setOf(0, 0x8000, 0x4000) && unix and 0x0c00 == 0) { "ZIP special file, symlink or setuid/setgid mode" }
                    val local = u32(); require(local + 30 <= offset && localOffsets.add(local))
                    val next = pos + 46L + name + extra + comment; require(next <= eocd)
                    val rawName = ByteArray(name).also(r::readFully)
                    require(mode == 0 || (mode == 0x4000) == (rawName.last() == '/'.code.toByte())) { "ZIP mode and path type differ" }
                    checkExtra(extra)
                    r.seek(local); require(u32() == 0x04034b50L); u16(); require(u16() == flags && u16() == method)
                    r.seek(local + 26); val localName = u16(); val localExtra = u16()
                    require(localName == name && local + 30L + localName + localExtra <= offset)
                    require(ByteArray(localName).also(r::readFully).contentEquals(rawName)) { "ZIP local and central paths differ" }
                    checkExtra(localExtra)
                    r.seek(next)
                }
                require(r.filePointer == eocd) { "ZIP central inventory mismatch" }
            }
        }
    }
}
