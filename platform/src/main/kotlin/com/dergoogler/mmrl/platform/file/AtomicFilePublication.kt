package com.dergoogler.mmrl.platform.file

import java.io.File
import java.io.IOException

/** A native no-replace publication. A failed or unsupported filesystem fails closed. */
object AtomicFilePublication {
    init { System.loadLibrary("mmrl-atomic-publication") }

    @JvmStatic private external fun moveNoReplace(directory: ByteArray, source: ByteArray, destination: ByteArray): Int

    fun publish(source: File, destination: File) {
        val parent = requireNotNull(source.parentFile)
        require(parent == destination.parentFile && parent == parent.canonicalFile &&
            source == source.canonicalFile && destination == destination.canonicalFile &&
            source.name != destination.name) { "Unsafe publication paths" }
        val result = moveNoReplace(parent.path.toByteArray(Charsets.UTF_8), source.name.toByteArray(Charsets.UTF_8),
            destination.name.toByteArray(Charsets.UTF_8))
        if (result != 0) throw IOException("Atomic publication refused (errno $result)")
    }
}
