package com.dergoogler.mmrl.service

import com.dergoogler.mmrl.network.NetworkHttpException
import com.dergoogler.mmrl.network.NetworkPolicy
import java.io.File
import java.io.InputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal object DownloadPolicy {
    data class Digest(val sha256: String, val size: Long)

    fun identity(vararg fields: String?): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (field in fields) {
            val bytes = field?.toByteArray(Charsets.UTF_8)
            digest.update((bytes?.size ?: -1).toString().toByteArray(Charsets.US_ASCII))
            digest.update(':'.code.toByte())
            bytes?.let { digest.update(it) }
        }
        return digest.digest().hex()
    }

    fun digest(input: InputStream, checkActive: () -> Unit = {}): Digest {
        val hash = MessageDigest.getInstance("SHA-256")
        val bytes = ByteArray(64 * 1024)
        var size = 0L
        while (true) {
            checkActive()
            val count = input.read(bytes)
            if (count < 0) break
            if (count == 0) continue
            size = NetworkPolicy.addReceivedBytes(size, count)
            hash.update(bytes, 0, count)
        }
        require(size > 0) { "Empty module archive" }
        return Digest(hash.digest().hex(), size)
    }

    fun reusable(requestIdentity: String, receiptIdentity: String, expected: Digest, actual: Digest): Boolean =
        requestIdentity == receiptIdentity && expected.size > 0 && expected == actual

    fun destination(configuredPath: String, filename: String, downloads: File): File {
        val root = downloads.canonicalFile
        val directory = File(configuredPath).let { if (it.isAbsolute) it else File(root, configuredPath) }.canonicalFile
        require(directory.toPath().startsWith(root.toPath())) { "Download directory must be inside Downloads" }
        require(filename.isNotBlank() && filename !in setOf(".", "..") && '/' !in filename && '\\' !in filename &&
            filename.none { it.code < 32 || it.code == 127 }) { "Invalid download filename" }
        // MediaStore must not reinterpret names; callers consume the actual published URI.
        val leaf = filename.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_").let { if (it.startsWith('.')) "_$it" else it }
        require(leaf.isNotBlank() && leaf != "." && leaf != ".." && leaf.endsWith(".zip", true)) { "Invalid module ZIP filename" }
        val result = File(directory, leaf)
        require(result.canonicalFile == result.absoluteFile) { "Download destination must not be a symbolic link" }
        return result
    }

    fun conflictName(filename: String, suffix: String): String =
        filename.substringBeforeLast('.') + "-" + suffix + ".zip"

    fun retry(error: Throwable, attempt: Int): Boolean = attempt < 2 && when (error) {
        is NetworkHttpException -> error.statusCode in 500..599 || error.statusCode in setOf(408, 425, 429)
        is SocketTimeoutException, is ConnectException, is NoRouteToHostException, is UnknownHostException -> true
        else -> false
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}

/** Shared by every module-download worker, including batch, restored and single requests. */
internal class DownloadSlots {
    private val semaphore = Semaphore(2)
    suspend fun <T> run(block: suspend () -> T): T = semaphore.withPermit { block() }
}
