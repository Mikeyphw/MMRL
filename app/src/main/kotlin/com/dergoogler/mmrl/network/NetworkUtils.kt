package com.dergoogler.mmrl.network

import com.dergoogler.mmrl.BuildConfig
import com.squareup.moshi.Moshi
import com.squareup.moshi.adapter
import kotlinx.coroutines.CancellationException
import okhttp3.Cache
import okhttp3.ConnectionSpec
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.io.File
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit

object NetworkUtils {
    private var useDoh: Boolean = false
    private var cacheDirOrNull: File? = null
    private var cache: Cache? = null
    @Volatile private var sharedClient: OkHttpClient? = null

    @Synchronized
    fun setCacheDir(dir: File) {
        if (cacheDirOrNull == dir) return
        // The application has one cache directory for its process lifetime.
        check(cacheDirOrNull == null) { "Network cache directory cannot change after initialization" }
        cacheDirOrNull = dir
        cache = Cache(File(dir, "okhttp"), 10 * 1024 * 1024)
        sharedClient = null
    }

    @Synchronized
    fun setEnableDoh(doh: Boolean) {
        if (useDoh != doh) {
            useDoh = doh
            sharedClient = null
        }
    }

    fun isHTML(text: String) =
        "<html\\s*>|<head\\s*>|<body\\s*>|<!doctype\\s*html\\s*>"
            .toRegex()
            .containsMatchIn(text)

    fun isUrl(url: String) = url.toHttpUrlOrNull() != null

    fun isBlobUrl(url: String) =
        "https://github.com/[^/]+/[^/]+/blob/.+"
            .toRegex()
            .matches(url)

    @Synchronized
    fun createOkHttpClient(): OkHttpClient {
        sharedClient?.let { return it }
        val builder = OkHttpClient.Builder().cache(cache)
            .callTimeout(90, TimeUnit.SECONDS)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followSslRedirects(false)

        if (!BuildConfig.DEBUG) builder.connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))

        builder.dns(DnsResolver(builder.build(), useDoh))

        builder.addInterceptor { chain ->
            val request = chain.request().newBuilder()
            request.header("User-Agent", "MMRL/${BuildConfig.VERSION_CODE}")
            request.header("Accept-Language", Locale.getDefault().toLanguageTag())
            chain.proceed(request.build())
        }

        return builder.build().also { sharedClient = it }
    }

    fun createRetrofit(): Retrofit.Builder {
        val client = createOkHttpClient()

        return Retrofit
            .Builder()
            .addConverterFactory(MoshiConverterFactory.create())
            .client(client)
    }

    private fun githubRequest(url: String, token: String?, accept: String): Request {
        val builder = Request.Builder().url(url)
        val uri = java.net.URI(url)
        if (NetworkPolicy.isHttpsUrl(url) && uri.host.equals("api.github.com", true) &&
            (uri.port == -1 || uri.port == 443)) {
            builder.header("Accept", accept)
            builder.header("X-GitHub-Api-Version", "2022-11-28")
            token?.trim()?.takeIf(String::isNotBlank)?.let {
                builder.header("Authorization", "Bearer $it")
                builder.cacheControl(okhttp3.CacheControl.Builder().noCache().noStore().build())
            }
        }
        return builder.build()
    }

    suspend fun <T> request(
        url: String,
        githubToken: String? = null,
        get: (ResponseBody, Headers) -> T,
    ): Result<T> = try {
        require(NetworkPolicy.isHttpsUrl(url)) { "Network request requires an HTTPS URL without credentials" }
        val request = githubRequest(url, githubToken, "application/vnd.github+json")
        createOkHttpClient().newCall(request).awaitResult(get)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

    suspend fun requestString(url: String) =
        request(
            url = url,
            get = { body, _ ->
                NetworkPolicy.readUtf8Bounded(body, NetworkPolicy.MAX_REPOSITORY_JSON_BYTES, "network response")
            },
        )

    @OptIn(ExperimentalStdlibApi::class)
    suspend inline fun <reified T> requestJson(url: String): Result<T> {
        val result =
            request(url) { body, _ ->
                val adapter =
                    Moshi
                        .Builder()
                        .build()
                        .adapter<T>()

                adapter.fromJson(NetworkPolicy.readUtf8Bounded(body, NetworkPolicy.MAX_REPOSITORY_JSON_BYTES, "network response"))
            }

        if (result.isSuccess) {
            val json = result.getOrThrow()
            if (json != null) return Result.success(json)
        }

        return Result.failure(result.exceptionOrNull() ?: IllegalArgumentException("Empty JSON response"))
    }

    suspend fun downloader(
        url: String,
        output: OutputStream,
        onProgress: (Float) -> Unit,
        githubToken: String? = null,
    ) = output.use { sink ->
        if (!NetworkPolicy.isHttpsUrl(url)) return@use Result.failure(IllegalArgumentException("Download requires an HTTPS URL"))
        val call = createOkHttpClient().newCall(githubRequest(url, githubToken, "application/octet-stream"))
        call.timeout().timeout(30, TimeUnit.MINUTES)
        call.awaitResult { body, headers ->
            val buffer = ByteArray(8192)
            val all = body.contentLength()
            require(NetworkPolicy.declaredDownloadLengthAllowed(all)) { "Download exceeds the maximum supported size" }
            var finished = 0L
            body.byteStream().use { stream ->
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    finished = NetworkPolicy.addReceivedBytes(finished, read)
                    sink.write(buffer, 0, read)
                    onProgress(if (all > 0) (finished.toDouble() / all).toFloat() else -1f)
                }
            }
            require(all < 0L || finished == all) { "Incomplete download" }
            sink.flush()
            headers
        }
    }
}
