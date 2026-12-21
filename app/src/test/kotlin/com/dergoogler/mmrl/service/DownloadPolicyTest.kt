package com.dergoogler.mmrl.service

import java.io.File
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloadPolicyTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun identityAndReceiptDoNotConfuseDifferentSourcesOrBytes() {
        val a = DownloadPolicy.identity("ab", "c", null)
        assertNotEquals(a, DownloadPolicy.identity("a", "bc", null))
        assertNotEquals(a, DownloadPolicy.identity("ab", "c", ""))
        val digest = DownloadPolicy.digest("data".byteInputStream())
        assertEquals(4L, digest.size)
        assertTrue(DownloadPolicy.reusable(a, a, digest, digest))
        assertFalse(DownloadPolicy.reusable(a, "another", digest, digest))
        assertFalse(DownloadPolicy.reusable(a, a, digest, DownloadPolicy.digest("DATA".byteInputStream())))
        assertThrows(IllegalArgumentException::class.java) { DownloadPolicy.digest(byteArrayOf().inputStream()) }
    }

    @Test fun destinationRejectsTraversalAndSymlink() {
        val root = temporary.newFolder("Downloads")
        assertEquals(File(root, "modules/valid.zip"), DownloadPolicy.destination("modules", "valid.zip", root))
        assertThrows(IllegalArgumentException::class.java) { DownloadPolicy.destination("../outside", "valid.zip", root) }
        assertThrows(IllegalArgumentException::class.java) { DownloadPolicy.destination(".", "../valid.zip", root) }
        assertThrows(IllegalArgumentException::class.java) { DownloadPolicy.destination(".", "module.apk", root) }
    }

    @Test fun onlyTransientErrorsRetryWithinBudget() {
        assertTrue(DownloadPolicy.retry(SocketTimeoutException(), 0))
        assertFalse(DownloadPolicy.retry(SocketTimeoutException(), 2))
        assertFalse(DownloadPolicy.retry(IllegalArgumentException("invalid archive"), 0))
    }

    @Test fun queueLimitsActiveTransfersAndCancellationReleasesSlots() = runBlocking {
        withTimeout(5000) {
            val slots = DownloadSlots()
            val release = CompletableDeferred<Unit>()
            val running = AtomicInteger()
            val firstTwo = CompletableDeferred<Unit>()
            suspend fun transfer() = slots.run {
                if (running.incrementAndGet() == 2) firstTwo.complete(Unit)
                try { release.await() } finally { running.decrementAndGet() }
            }
            val first = async { transfer() }
            val second = async { transfer() }
            firstTwo.await()
            val cancelled = async { transfer() }
            yield()
            val fourth = async { transfer() }
            yield()
            assertEquals(2, running.get())
            assertFalse(cancelled.isCompleted)
            assertFalse(fourth.isCompleted)
            cancelled.cancelAndJoin()
            first.cancelAndJoin()
            yield()
            release.complete(Unit)
            second.await()
            fourth.await()
            assertEquals(0, running.get())
        }
    }
}
