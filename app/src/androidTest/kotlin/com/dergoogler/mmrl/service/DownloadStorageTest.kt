package com.dergoogler.mmrl.service

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.dergoogler.mmrl.app.Const
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class DownloadStorageTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun publicationReuseAndDigestValidation() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val id = UUID.randomUUID()
        val identity = DownloadPolicy.identity(id.toString())
        val storage = DownloadStorage(context)
        val source = File(storage.directory(id), "test.zip").apply { writeText("complete bytes") }
        val target = File(Const.PUBLIC_DOWNLOADS, "mmrl-test-$id.zip")
        val uri = storage.publish(id, identity, source, target) {}
        try {
            assertEquals("complete bytes", context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
            assertEquals(uri, storage.reuse(identity, target) {})
            assertNull(storage.reuse(DownloadPolicy.identity("other"), target) {})
            storage.verifyStaged(uri, DownloadPolicy.digest("complete bytes".byteInputStream()))
            assertThrows(IllegalArgumentException::class.java) {
                storage.verifyStaged(uri, DownloadPolicy.digest("wrong bytes".byteInputStream()))
            }
        } finally {
            context.contentResolver.delete(uri, null, null)
            storage.cleanup(id, identity)
        }
        assertNull(storage.reuse(identity, target) {})
    }

    @Test fun crashAfterInsertAndAfterPublication() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        for (point in listOf("pending-inserted", "published")) {
            val id = UUID.randomUUID()
            val identity = DownloadPolicy.identity(id.toString())
            val target = File(Const.PUBLIC_DOWNLOADS, "mmrl-test-$id.zip")
            val storage = DownloadStorage(context) { if (it == point) error("simulated process interruption") }
            val source = File(storage.directory(id), "test.zip").apply { writeText("complete bytes") }
            assertThrows(IllegalStateException::class.java) { storage.publish(id, identity, source, target) {} }
            val restarted = DownloadStorage(context)
            val uri = restarted.recover(id, identity) {}
            if (point == "published") {
                assertNotNull(uri)
                try { assertEquals(uri, restarted.reuse(identity, target) {}) }
                finally { context.contentResolver.delete(uri!!, null, null) }
            } else {
                assertNull(uri)
                assertNull(restarted.reuse(identity, target) {})
            }
            restarted.cleanup(id, identity)
        }
    }
}
