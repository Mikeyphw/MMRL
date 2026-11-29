package com.dergoogler.mmrl.review

import com.dergoogler.mmrl.download.*
import com.dergoogler.mmrl.database.activity.ActivityRecoveryPolicy
import io.github.mikeyphw.mmrl.shared.*
import java.io.*
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object InstallReviewBatchCases {
    private fun reject(action: () -> Unit) { check(runCatching(action).isFailure) }
    private fun zip(vararg entries: Pair<String, String>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { out -> entries.forEach { (name, data) -> out.putNextEntry(ZipEntry(name)); out.write(data.encodeToByteArray()); out.closeEntry() } }
    }.toByteArray()
    private const val META = "id=example\nname=Example\nversion=1.0\nversionCode=1\nauthor=Test\n"
    private fun activity() = "activity:${UUID.randomUUID()}"
    private fun uid() = UUID.randomUUID().toString()
    private fun source(name: String) = "https://example.test/$name.zip"
    private fun selection(name: String) = BatchSelection(name, "$name.zip", DurableDownloadQueue.identity(source(name)), 100)
    private fun receipt(row: BatchItem, state: DownloadState) = DownloadEntry(row.transferId, row.selection.source, row.selection.filename, 1, state,
        activity = activity(), target = DurableDownloadQueue.identity("target"), bytes = 100, digest = DurableDownloadQueue.identity("zip"))
    private fun central(data: ByteArray): Int = (0..data.size-4).first { data[it]==0x50.toByte() && data[it+1]==0x4b.toByte() && data[it+2]==1.toByte() && data[it+3]==2.toByte() }
    @JvmStatic fun main(args: Array<String>) {
        val root = Files.createTempDirectory("mmrl-review-batch-").toFile().canonicalFile
        fun group(name: String, body: (File) -> Unit) { val dir = File(root,name).apply { mkdir() }; body(dir); println("M4_M5_PASS=$name") }
        val data = zip("module.prop" to META, "customize.sh" to "curl https://example.test\nsetenforce 0\nrm -r /data/adb/test\nreboot\neval echo\n", "zygisk/arm64.so" to "native", "sepolicy.rule" to "allow", "system.prop" to "test=true", "system/etc/example" to "test", "service.sh" to "echo test", "oversize.sh" to "x".repeat(128*1024+1))
        try {
            group("reviewAndApproval") { dir ->
                ModuleInstallReview.stage(dir, data.inputStream(), Sha256Digest.calculate(data).hex, "example").use { r ->
                    check(r.metadata.id == "example" && r.metadata.versionCode == 1)
                    check(r.requiredAcknowledgements.containsAll(setOf("ROOT_EXECUTION", "REBOOT_AND_ROLLBACK", "NETWORK", "SECURITY_SETTINGS", "DESTRUCTIVE_COMMAND", "SENSITIVE_PATH", "DYNAMIC_CODE", "REBOOT_COMMAND", "INSTALL_SCRIPTS", "NATIVE_CODE", "SELINUX", "PROPERTIES", "SYSTEM_OVERLAY", "BOOT_SCRIPTS", "UNINSPECTED_SCRIPT")))
                    check(r.scripts.any { it.path == "customize.sh" && it.preview.contains("curl") })
                    reject { r.approve(emptySet()) }; reject { r.approve(r.requiredAcknowledgements + "unrecognized") }
                    reject { r.consume(ModuleInstallReview.Approval.issue(r,r.identity)) }
                    val token = r.approve(r.requiredAcknowledgements)
                    check(r.consume(token).readBytes().contentEquals(data)); reject { r.consume(token) }
                }
                check(dir.listFiles()!!.none { it.isDirectory })
            }
            group("expiryTamperAndOwnership") { dir ->
                var now = 0L
                ModuleInstallReview.stage(dir, data.inputStream(), clock={now}).use { r ->
                    reject { ModuleInstallReview.stage(dir,data.inputStream()).close() }
                    val token = r.approve(r.requiredAcknowledgements); now = 600001
                    reject { r.consume(token) }
                }
                ModuleInstallReview.stage(dir,data.inputStream()).use { r ->
                    val token = r.approve(r.requiredAcknowledgements)
                    check(r.file.setWritable(true)); r.file.appendText("changed")
                    reject { r.consume(token) }
                }
                reject { ModuleInstallReview.stage(dir,data.inputStream(),expectedModule="wrong").close() }
                reject { ModuleInstallReview.stage(dir,data.inputStream(),expectedDigest="0".repeat(64)).close() }
                val control = TransferControl(); check(control.cancel()); reject { ModuleInstallReview.stage(dir,data.inputStream(),control=control).close() }
                check(dir.listFiles()!!.none { it.isDirectory })
            }
            group("unsafeArchiveStructures") { dir ->
                fun invalid(bytes: ByteArray) = reject { ModuleInstallReview.stage(dir,bytes.inputStream()).close() }
                invalid(zip("module.prop" to META, "../escape" to "bad"))
                invalid(zip("module.prop" to META, "a" to "file", "a/b" to "child"))
                invalid(zip("module.prop" to META.replace("id=example", "id=../example")))
                invalid(zip("module.prop" to META + "id=other\n"))
                invalid(zip("module.prop" to META.replace("versionCode=1", "versionCode=bad")))
                invalid(zip("module.prop" to META, "a\u202eb" to "format"))
                val plain = zip("module.prop" to META, "service.sh" to "echo test")
                for (mode in listOf(0xa1ff,0x89ed,0x21ff)) {
                    val altered = plain.copyOf(); val offset=central(altered)+40
                    altered[offset]=(mode and 255).toByte(); altered[offset+1]=(mode ushr 8).toByte(); invalid(altered)
                }
                val encrypted=plain.copyOf(); encrypted[central(encrypted)+8]=(encrypted[central(encrypted)+8].toInt() or 1).toByte(); invalid(encrypted)
                val mismatch = plain.copyOf(); mismatch[30] = 'X'.code.toByte(); invalid(mismatch)
                check(dir.listFiles()!!.none { it.isDirectory })
            }
            group("mixedBatchAndRetry") { dir ->
                DurableInstallBatch(dir).use { store ->
                    val batch=store.create(activity(),listOf(selection("example"),selection("other"),selection("third")))
                    check(store.findSelection(batch.items.map { it.selection })?.id==batch.id)
                    reject { store.create(activity(),batch.items.map { it.selection }) }
                    reject { store.create(activity(),listOf(selection("example"),selection("different"))) }
                    val a=batch.items[0]; val b=batch.items[1]; val c=batch.items[2]
                    reject { store.request(batch.id,a.id,source("wrong")) }
                    val one=store.request(batch.id,a.id,source("example")); store.admitted(batch.id,a.id,one.attemptId,uid())
                    val two=store.request(batch.id,b.id,source("other")); store.admitted(batch.id,b.id,two.attemptId,uid())
                    reject { store.request(batch.id,c.id,source("third")) }
                    val ar=receipt(store.item(batch.id,a.id),DownloadState.SUCCEEDED); val br=receipt(store.item(batch.id,b.id),DownloadState.FAILED)
                    store.syncTransfers(listOf(ar,br)); check(store.item(batch.id,a.id).state==BatchItemState.DOWNLOADED); check(store.item(batch.id,b.id).state==BatchItemState.DOWNLOAD_FAILED)
                    val retry=store.request(batch.id,b.id,source("other")); reject { store.admitted(batch.id,b.id,two.attemptId,uid()) }
                    store.admissionFailed(batch.id,b.id,two.attemptId); check(store.item(batch.id,b.id).state==BatchItemState.REQUESTING)
                    store.admissionFailed(batch.id,b.id,retry.attemptId); store.cancel(batch.id,c.id)
                    store.beginReview(batch.id,a.id); reject { store.beginInstall(batch.id,a.id,activity(),"0".repeat(64),"example") }
                    val install=activity(); store.beginInstall(batch.id,a.id,install,ar.digest,"example"); store.endInstall(batch.id,a.id,true)
                    reject { store.remove(batch.id) }; reject { store.acknowledgeInstall(batch.id,a.id,activity()) }
                    store.acknowledgeInstall(batch.id,a.id,install); check(store.batch(batch.id).canClose)
                    reject { store.request(batch.id,a.id,source("example")) }; store.remove(batch.id); check(store.snapshot().isEmpty())
                }
            }
            group("processDeathAndUncertainPublication") { dir ->
                lateinit var batch: InstallBatch; lateinit var a: BatchItem; lateinit var b: BatchItem; lateinit var c: BatchItem
                DurableInstallBatch(dir).use { store ->
                    batch=store.create(activity(),listOf(selection("example"),selection("other"),selection("third")))
                    a=batch.items[0]; b=batch.items[1]; c=batch.items[2]
                    val one=store.request(batch.id,a.id,source("example")); store.admitted(batch.id,a.id,one.attemptId,uid())
                    val ar=receipt(store.item(batch.id,a.id),DownloadState.SUCCEEDED); store.syncTransfers(listOf(ar)); store.beginReview(batch.id,a.id); store.beginInstall(batch.id,a.id,activity(),ar.digest,"example")
                    store.request(batch.id,b.id,source("other")); val three=store.request(batch.id,c.id,source("third")); store.admitted(batch.id,c.id,three.attemptId,uid())
                    reject { DurableInstallBatch(dir).close() }
                }
                DurableInstallBatch(dir).use { store ->
                    check(store.item(batch.id,a.id).state==BatchItemState.INSTALL_UNKNOWN)
                    check(store.item(batch.id,b.id).state==BatchItemState.INTERRUPTED)
                    store.syncTransfers(emptyList()); check(store.item(batch.id,c.id).state==BatchItemState.PUBLICATION_UNKNOWN)
                    reject { store.request(batch.id,c.id,source("third")) }; reject { store.beginReview(batch.id,a.id) }
                    val cr=receipt(store.item(batch.id,c.id),DownloadState.SUCCEEDED); store.syncTransfers(listOf(cr.copy(source="0".repeat(64)))); check(store.item(batch.id,c.id).state==BatchItemState.PUBLICATION_UNKNOWN)
                    store.syncTransfers(listOf(cr)); check(store.item(batch.id,c.id).state==BatchItemState.DOWNLOADED)
                    store.beginReview(batch.id,c.id)
                }
                DurableInstallBatch(dir).use { store -> check(store.item(batch.id,c.id).state==BatchItemState.DOWNLOADED) }
                File(dir,"batch-v1.dat").appendText("corrupt"); reject { DurableInstallBatch(dir).close() }
            }
            group("activityAndBounds") { dir ->
                val id=checkNotNull(OperationId.parse(activity())); val rec=checkNotNull(OperationRecord.create(id,OperationKind.INSTALL,OperationOrigin.USER,1))
                fun running(phase: OperationPhase)=checkNotNull(rec.reduce(checkNotNull(OperationEvent.of(id,OperationStatus.QUEUED,OperationStatus.RUNNING,phase,2))))
                check(ActivityRecoveryPolicy.recover(running(OperationPhase.INSPECTING),3).status==OperationStatus.INTERRUPTED)
                check(ActivityRecoveryPolicy.recover(running(OperationPhase.APPLYING),3).status==OperationStatus.RECONCILIATION_REQUIRED)
                DurableInstallBatch(dir).use { store ->
                    reject { store.create(activity(),emptyList()) }; reject { store.create(activity(),listOf(selection("a"),selection("a"))) }
                    repeat(DurableInstallBatch.MAX_BATCHES) { store.create(activity(),listOf(selection("m$it"))) }
                    reject { store.create(activity(),listOf(selection("overflow"))) }
                }
            }
        } finally { root.deleteRecursively() }
    }
}
