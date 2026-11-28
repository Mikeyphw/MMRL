package com.dergoogler.mmrl.download

import com.dergoogler.mmrl.platform.file.AtomicFilePublication
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object AtomicPublicationCases {
    @JvmStatic fun main(args: Array<String>) {
        val dir = Files.createTempDirectory("mmrl-native-").toFile().canonicalFile
        fun reject(block: () -> Unit) = check(runCatching(block).isFailure)
        try {
            val src = File(dir, "源-📦.part").apply { writeText("first") }
            val dst = File(dir, "模块-📦.zip")
            AtomicFilePublication.publish(src, dst)
            check(!src.exists() && dst.readText() == "first")
            src.writeText("second")
            reject { AtomicFilePublication.publish(src, dst) }
            check(src.readText() == "second" && dst.readText() == "first")
            println("M2_B1_NATIVE_PASS=noReplaceUnicode")
            val a = File(dir, "a.part").apply { writeText("A") }
            val b = File(dir, "b.part").apply { writeText("B") }
            val target = File(dir, "race.zip")
            val gate = CountDownLatch(2)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val results = listOf(a, b).map { source -> pool.submit<Boolean> {
                    gate.countDown(); check(gate.await(5, TimeUnit.SECONDS))
                    runCatching { AtomicFilePublication.publish(source, target) }.isSuccess
                } }.map { it.get(10, TimeUnit.SECONDS) }
                check(results.count { it } == 1)
                check(target.readText() == if (results[0]) "A" else "B")
                check(a.exists() != b.exists())
            } finally { pool.shutdownNow() }
            println("M2_B1_NATIVE_PASS=concurrentNoReplace")
            val symlink = File(dir, "symlink.part")
            Files.createSymbolicLink(symlink.toPath(), dst.toPath())
            reject { AtomicFilePublication.publish(symlink, File(dir, "invalid.zip")) }
            reject { AtomicFilePublication.publish(src, File(dir, "other/missing.zip")) }
            reject { AtomicFilePublication.publish(File(dir, "absent.part"), File(dir, "absent.zip")) }
            check(dst.readText() == "first" && symlink.exists())
            println("M2_B1_NATIVE_PASS=refusal")
        } finally { dir.deleteRecursively() }
    }
}
