package com.dergoogler.mmrl.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class CallResultTest {
    @Test
    fun successAndRedactedFailure() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("catalog"))
            server.enqueue(MockResponse().setResponseCode(403).setBody("password is secret"))
            val client = OkHttpClient()
            val request = Request.Builder().url(server.url("/catalog?token=secret")).build()
            val value = client.newCall(request).awaitResult { body, _ -> body.string() }
            assertEquals("catalog", value.getOrThrow())
            val error = client.newCall(request).awaitResult { body, _ -> body.string() }.exceptionOrNull()
            assertTrue(error is NetworkHttpException)
            assertTrue(error?.message.orEmpty().contains("403"))
            assertTrue(!error?.message.orEmpty().contains("secret"))
        }
    }

    @Test
    fun cancellationCancelsUnderlyingTransport() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val client = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
            val call = client.newCall(Request.Builder().url(server.url("/slow")).build())
            val work = async(kotlinx.coroutines.Dispatchers.IO) {
                call.awaitResult { body, _ -> body.string() }
            }
            assertTrue(server.takeRequest(3, TimeUnit.SECONDS) != null)
            work.cancel()
            val failure = runCatching { withTimeout(2_000) { work.await() } }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertTrue(call.isCanceled())
        }
    }
}
