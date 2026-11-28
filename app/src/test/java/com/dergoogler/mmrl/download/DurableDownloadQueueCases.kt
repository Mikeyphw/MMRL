package com.dergoogler.mmrl.download

import io.github.mikeyphw.mmrl.shared.*
import com.dergoogler.mmrl.database.activity.ActivityRecoveryPolicy
import java.io.*
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object DurableDownloadQueueCases {
    private fun reject(action: () -> Unit) = check(runCatching(action).isFailure)
    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { out -> entries.forEach { (name, data) -> out.putNextEntry(ZipEntry(name)); out.write(data); out.closeEntry() } }
    }.toByteArray()
    @JvmStatic fun main(args: Array<String>) {
        val root = Files.createTempDirectory("mmrl-queue-").toFile().canonicalFile
        val source = DurableDownloadQueue.identity("https://example.test/module.zip")
        val url = "https://example.test/module.zip"
        val data = zip("module.prop" to "id=example\nname=Example\n".encodeToByteArray(), "file" to ByteArray(10000) { (it % 239).toByte() })
        val digest = Sha256Digest.calculate(data).hex
        val id = "activity:${UUID.randomUUID()}"
        fun group(name: String, body: (File) -> Unit) {
            val dir = File(root, name).apply { mkdir() }; body(dir); println("M2_B2_PASS=$name")
        }
        fun row() = DownloadEntry(UUID.randomUUID().toString(), source, "module.zip", 1, expectedSize = data.size.toLong(), expectedDigest = digest)
        fun receive(t: ResumableModuleTransfer, bytes: ByteArray, status: Int = 200, range: String? = null, length: Long = data.size.toLong(), etag: String? = "\"v1\"", encoding: String? = null, control: TransferControl = TransferControl()) =
            t.receive(url, status, range, length, encoding, etag, ByteArrayInputStream(bytes), control) { _, _ -> }
        try {
            group("durableRecovery") { dir ->
                lateinit var key: String
                DurableDownloadQueue(dir).use { q ->
                    val r = q.admit(source, "module.zip", 1, data.size.toLong(), digest); key = r.id
                    reject { DurableDownloadQueue(dir).close() }
                    reject { q.admit(source, "MODULE.zip", 2, data.size.toLong(), digest) }
                    q.transition(r.id, setOf(DownloadState.QUEUED)) { it.copy(state = DownloadState.RUNNING, attempt = 1, activity = id) }
                    reject { q.remove(r.id) {} }
                }
                DurableDownloadQueue(dir).use { q ->
                    check(q.entry(key).state == DownloadState.INTERRUPTED)
                    val r = q.admit(source, "module.zip", 2, data.size.toLong(), digest)
                    check(r.id == key && r.activity == id && r.attempt == 0)
                    reject { q.transition(key, setOf(DownloadState.QUEUED)) { it.copy(state = DownloadState.PUBLISHING, activity = id, target = source, digest = digest, bytes = data.size.toLong()) } }
                    q.transition(key, setOf(DownloadState.QUEUED)) { it.copy(state = DownloadState.RUNNING, attempt = 1, activity = id) }
                    q.transition(key, setOf(DownloadState.RUNNING)) { it.copy(state = DownloadState.PUBLISHING, activity = id, target = source, digest = digest, bytes = data.size.toLong()) }
                }
                DurableDownloadQueue(dir).use { q ->
                    check(q.entry(key).state == DownloadState.RECONCILIATION_REQUIRED)
                    reject { q.admit(source, "module.zip", 3, data.size.toLong(), digest) }
                    reject { q.remove(key) {} }
                    q.transition(key, setOf(DownloadState.RECONCILIATION_REQUIRED)) { it.copy(state = DownloadState.SUCCEEDED) }
                    q.remove(key) {}; check(q.snapshot().isEmpty())
                }
            }
            group("boundedAndCorrupt") { dir ->
                DurableDownloadQueue(dir).use { q ->
                    repeat(DurableDownloadQueue.CAPACITY) { q.admit(source, "m$it.zip", it, 0, "") }
                    reject { q.admit(source, "extra.zip", 100, 0, "") }
                    reject { q.admit(source, "../module.zip", 100, 0, "") }
                }
                File(dir,"queue-v2.dat").appendText("corrupt")
                reject { DurableDownloadQueue(dir).close() }
            }
            group("exactResume") { dir ->
                val r = row(); val t = ResumableModuleTransfer(dir,r); val half = data.size / 2
                val error = runCatching { receive(t, data.copyOf(half)).close() }.exceptionOrNull()!!
                check(t.retainAfter(error)); val fresh = ResumableModuleTransfer(dir,r)
                check(fresh.headers(url) == mapOf("Range" to "bytes=$half-", "If-Range" to "\"v1\""))
                check(fresh.headers("https://other.test/module.zip").isEmpty())
                receive(fresh, data.copyOfRange(half,data.size), 206, "bytes $half-${data.size-1}/${data.size}", (data.size-half).toLong()).use {
                    check(it.identity.digest.hex == digest); check(it.file.readBytes().contentEquals(data))
                }
            }
            group("restartAndRefusal") { dir ->
                val half = data.size / 2
                fun partial(t: ResumableModuleTransfer) { check(t.retainAfter(runCatching { receive(t,data.copyOf(half)).close() }.exceptionOrNull()!!)) }
                val t = ResumableModuleTransfer(dir,row()); partial(t)
                check(runCatching { receive(t,data.copyOfRange(half,data.size),206,"bytes $half-${data.size-1}/${data.size}",(data.size-half).toLong(),"\"v2\"") }.exceptionOrNull() is RestartModuleTransfer)
                check(t.headers(url).isEmpty()); partial(t)
                check(runCatching { receive(t,byteArrayOf(),416) }.exceptionOrNull() is RestartModuleTransfer)
                partial(t); receive(t,data).use { check(it.identity.digest.hex == digest) }
                val weak = ResumableModuleTransfer(dir,row())
                val e = runCatching { receive(weak,data.copyOf(half),etag="W/\"v1\"").close() }.exceptionOrNull()!!
                check(!weak.retainAfter(e)); check(weak.headers(url).isEmpty())
                reject { receive(weak,data,encoding="gzip").close() }
                val wrong = ResumableModuleTransfer(dir,row().copy(expectedDigest = source))
                val mismatch = runCatching { receive(wrong,data).close() }.exceptionOrNull()!!; check(!wrong.retainAfter(mismatch))
                val control = TransferControl(); check(control.cancel()); reject { receive(t,data,control=control).close() }
            }
            group("activityRecovery") { _ ->
                val operationId = requireNotNull(OperationId.parse(id))
                val queued = requireNotNull(OperationRecord.create(operationId, OperationKind.DOWNLOAD, OperationOrigin.USER, 1))
                fun running(phase: OperationPhase) = requireNotNull(queued.reduce(requireNotNull(OperationEvent.of(operationId,
                    OperationStatus.QUEUED, OperationStatus.RUNNING, phase, 2))))
                check(ActivityRecoveryPolicy.recover(running(OperationPhase.TRANSFERRING), 3).status == OperationStatus.INTERRUPTED)
                check(ActivityRecoveryPolicy.recover(running(OperationPhase.READING_BACK), 3).status == OperationStatus.RECONCILIATION_REQUIRED)
                val retry = TransferRetryPolicy(maxAttempts=3)
                check(retry.delayMillis(1, TransferFailure.HTTP_TRANSIENT, null) != null)
                check(retry.delayMillis(3, TransferFailure.HTTP_TRANSIENT, null) == null)
            }
            group("artifactMaterialization") { dir ->
                val outer = zip("nested/a.zip" to data, "nested/b.zip" to data)
                ModuleZipTransfer.stage(dir,ByteArrayInputStream(outer),outer.size.toLong(),TransferControl(),{}).use { stage ->
                    val e = runCatching { GitHubRootArchive.materialize(stage,dir,TransferControl(),null).close() }.exceptionOrNull()
                    check(e is ArchiveChoiceRequired && e.choices == listOf("zip:nested/a.zip","zip:nested/b.zip"))
                    reject { GitHubRootArchive.materialize(stage,dir,TransferControl(),"zip:../escape.zip").close() }
                    GitHubRootArchive.materialize(stage,dir,TransferControl(),"zip:nested/b.zip").use { check(it.identity.digest.hex == digest) }
                }
                val wrapped = zip("wrapper/module.prop" to "id=wrapped\n".encodeToByteArray())
                ModuleZipTransfer.stage(dir,ByteArrayInputStream(wrapped),wrapped.size.toLong(),TransferControl(),{}).use { stage ->
                    GitHubRootArchive.materialize(stage,dir,TransferControl(),null).use { GitHubRootArchive.requireModuleRoot(it.file) }
                }
            }
        } finally { root.deleteRecursively() }
    }
}
