package com.dergoogler.mmrl.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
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
): Result<T> {
    val finished = CompletableDeferred<Unit>()
    try {
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            try {
                enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        try {
                            if (continuation.isActive) continuation.resumeWith(Result.success(Result.failure(e)))
                        } finally {
                            finished.complete(Unit)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            if (!continuation.isActive) {
                                response.close()
                                return
                            }
                            val result = try { Result.success(response.use(get)) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (error: Exception) { Result.failure(error) }
                            continuation.resumeWith(Result.success(result))
                        } catch (cancelled: CancellationException) {
                            continuation.cancel(cancelled)
                        } finally {
                            finished.complete(Unit)
                        }
                    }
                })
            } catch (error: Exception) {
                finished.complete(Unit)
                if (continuation.isActive) continuation.resumeWith(Result.success(Result.failure(error)))
            }
        }
    } finally {
        // Do not release a transfer slot or close its output while the callback is still writing.
        withContext(NonCancellable) { finished.await() }
    }
}
