package com.dergoogler.mmrl.github

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** Atomic private catalog; refresh can replace only the configuration generation it read. */
internal class GitHubSourceStore(private val root: File) {
    private val path = File(root, "sources-v1.dat")
    init { require(root.isDirectory || root.mkdirs()); require(root.canonicalFile == root.absoluteFile) }
    fun read(): List<GitHubSourceCache> = synchronized(lock) {
        if (!Files.exists(path.toPath(), LinkOption.NOFOLLOW_LINKS)) return@synchronized emptyList()
        require(Files.isRegularFile(path.toPath(), LinkOption.NOFOLLOW_LINKS) && path.length() in 1..MAX_BYTES)
        DataInputStream(Files.newInputStream(path.toPath(), LinkOption.NOFOLLOW_LINKS).buffered()).use { input ->
            require(input.readInt() == MAGIC)
            fun strings(limit: Int): List<String> = List(input.readInt().also { require(it in 0..limit) }) { input.readUTF() }
            List(input.readInt().also { require(it in 0..MAX_SOURCES) }) {
                val source = GitHubSourceSettings(input.readUTF(), input.readLong(), input.readLong(), input.readBoolean(),
                    strings(16), strings(16), strings(16), List(input.readInt().also { require(it in 0..32) }) { input.readLong() }.toSet(), strings(32).toSet())
                val fetchedAt = input.readLong()
                val records = List(input.readInt().also { require(it in 0..500) }) {
                    GitHubCandidateRecord(input.readUTF(), input.readUTF(), input.readLong(), input.readUTF(), input.readLong(),
                        input.readLong(), input.readUTF(), input.readBoolean(), input.readLong(), input.readLong(), input.readLong(),
                        input.readInt(), input.readUTF(), input.readUTF(), input.readLong())
                }
                require(records.all { it.candidate(source, fetchedAt) != null })
                GitHubSourceCache(source, fetchedAt, records)
            }.also { rows -> require(input.read() == -1 && rows.map { it.settings.repositoryId }.distinct().size == rows.size) }
        }
    }
    private fun write(rows: List<GitHubSourceCache>) {
        require(rows.size <= MAX_SOURCES && rows.map { it.settings.repositoryId }.distinct().size == rows.size)
        val temp = File.createTempFile(".sources-", ".pending", root)
        try {
            FileOutputStream(temp).use { raw ->
                val out = DataOutputStream(raw.buffered()); out.writeInt(MAGIC); out.writeInt(rows.size)
                fun strings(items: Collection<String>) { out.writeInt(items.size); items.forEach(out::writeUTF) }
                for (row in rows) {
                    val s = row.settings
                    out.writeUTF(s.slug); out.writeLong(s.repositoryId); out.writeLong(s.generation); out.writeBoolean(s.prereleases)
                    strings(s.include); strings(s.exclude); strings(s.prefer); out.writeInt(s.workflows.size)
                    s.workflows.sorted().forEach(out::writeLong); strings(s.branches.sorted())
                    out.writeLong(row.fetchedAt); out.writeInt(row.records.size)
                    for (r in row.records) {
                        out.writeUTF(r.kind); out.writeUTF(r.name); out.writeLong(r.size); out.writeUTF(r.digest); out.writeLong(r.publishedAt)
                        out.writeLong(r.releaseId); out.writeUTF(r.tag); out.writeBoolean(r.prerelease); out.writeLong(r.assetId)
                        out.writeLong(r.workflowId); out.writeLong(r.runId); out.writeInt(r.attempt); out.writeUTF(r.commit); out.writeUTF(r.branch); out.writeLong(r.expiresAt)
                    }
                }
                out.flush(); raw.fd.sync()
            }
            require(temp.length() <= MAX_BYTES)
            if (Files.exists(path.toPath(), LinkOption.NOFOLLOW_LINKS)) require(Files.isRegularFile(path.toPath(), LinkOption.NOFOLLOW_LINKS))
            Files.move(temp.toPath(), path.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            FileChannel.open(root.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } finally { temp.delete() }
    }
    fun save(config: GitHubSourceSettings): List<GitHubSourceCache> = synchronized(lock) {
        val old = read(); val prior = old.singleOrNull { it.settings.repositoryId == config.repositoryId }
        require(old.none { it.settings.slug.equals(config.slug, true) && it.settings.repositoryId != config.repositoryId }) { "Repository identity changed; remove the previous source explicitly" }
        val generation = generateSequence { java.security.SecureRandom().nextLong() and Long.MAX_VALUE }
            .first { it > 0 && it != prior?.settings?.generation }
        val rows = old.filterNot { it.settings.repositoryId == config.repositoryId } + GitHubSourceCache(config.copy(generation = generation), 0, emptyList())
        write(rows); rows
    }
    fun refresh(cache: GitHubSourceCache): List<GitHubSourceCache> = synchronized(lock) {
        val old = read(); require(old.any { it.settings == cache.settings }) { "Source changed during refresh" }
        require(cache.records.all { it.candidate(cache.settings, cache.fetchedAt) != null })
        val rows = old.map { if (it.settings == cache.settings) cache else it }; write(rows); rows
    }
    fun remove(id: Long): List<GitHubSourceCache> = synchronized(lock) {
        val rows = read().filterNot { it.settings.repositoryId == id }; write(rows); rows
    }
    companion object {
        private val lock = Any(); private const val MAGIC = 0x4d334231
        private const val MAX_SOURCES = 32; private const val MAX_BYTES = 8L * 1024 * 1024
    }
}
