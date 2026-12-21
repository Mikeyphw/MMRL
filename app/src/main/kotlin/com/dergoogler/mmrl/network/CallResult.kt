package com.dergoogler.mmrl.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.IOException

/** A cancelled coroutine cancels the transport, including body streaming. */
internal suspend fun <T> Call.awaitResult(
    get: (ResponseBody, Headers) -> T,
): Result<T> = awaitResponse { response -> runRequest(get = get) { response }.getOrThrow() }

/** Process and close any HTTP response, including intentionally inspected redirects. */
internal suspend fun <T> Call.awaitResponse(
    get: (Response) -> T,
): Result<T> = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) {
                continuation.resumeWith(Result.success(Result.failure(e)))
            }
        }

        override fun onResponse(call: Call, response: Response) {
            if (!continuation.isActive) {
                response.close()
                return
            }
            try {
                val result = try { Result.success(response.use(get)) } catch (cancelled: CancellationException) { throw cancelled } catch (error: Exception) { Result.failure(error) }
                continuation.resumeWith(Result.success(result))
            } catch (cancelled: CancellationException) {
                continuation.cancel(cancelled)
            }
        }
    })
}
