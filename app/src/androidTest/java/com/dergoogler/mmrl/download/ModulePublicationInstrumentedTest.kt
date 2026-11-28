package com.dergoogler.mmrl.download

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dergoogler.mmrl.app.Const
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class ModulePublicationInstrumentedTest {
    @Test fun ownedPendingRowReadbackAndConflict() {
        assumeTrue(Build.VERSION.SDK_INT >= 30)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bytes = ByteArrayOutputStream().also { buffer ->
            ZipOutputStream(buffer).use { zip ->
                zip.putNextEntry(ZipEntry("module.prop"))
                zip.write("id=mmrl_test\nname=MMRL test\n".toByteArray())
                zip.closeEntry()
            }
        }.toByteArray()
        val root = Const.PUBLIC_DOWNLOADS
        val name = "mmrl-instrumented-${UUID.randomUUID()}.zip"
        val target = ModuleZipTransfer.destination(root, root, name)
        val privateDir = File(context.cacheDir, "test-transfer-${UUID.randomUUID()}")
        var owned = false
        try {
            assertFalse(target.exists())
            val control = TransferControl()
            ModuleZipTransfer.stage(privateDir, ByteArrayInputStream(bytes), bytes.size.toLong(), control, {}).use { stage ->
                assertTrue(ModuleDownloadPublisher.publish(context, root, target, stage, control) == target)
                owned = true
            }
            assertArrayEquals(bytes, target.readBytes())
            ModuleZipTransfer.stage(privateDir, ByteArrayInputStream(bytes), bytes.size.toLong(), TransferControl(), {}).use { stage ->
                assertTrue(runCatching { ModuleDownloadPublisher.publish(context, root, target, stage, TransferControl()) }.isFailure)
            }
            assertArrayEquals(bytes, target.readBytes())
        } finally {
            if (owned) {
                val collection = android.provider.MediaStore.Downloads.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
                context.contentResolver.delete(collection, "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME} = ?", arrayOf(name))
            }
            privateDir.deleteRecursively()
        }
    }
}
