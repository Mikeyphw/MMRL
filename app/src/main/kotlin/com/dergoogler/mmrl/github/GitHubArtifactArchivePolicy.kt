package com.dergoogler.mmrl.github

import java.io.File
import java.net.URI
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Shared policy for GitHub Actions artifact archives.
 *
 * GitHub's Actions artifact endpoint always looks like a ZIP download, but projects upload
 * different shapes: a direct module ZIP, nested ZIP files, root module files, or one wrapped
 * module directory. The resolver and the final DownloadService must classify the content shape,
 * not just the artifact filename.
 */
internal object GitHubArtifactArchivePolicy {
    internal const val MAX_MATERIALIZED_ENTRIES = 20_000
    internal const val MAX_MATERIALIZED_BYTES = 1_073_741_824L
    fun isActionsArtifactArchive(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", true) || uri.userInfo != null || uri.fragment != null ||
            (uri.port != -1 && uri.port != 443)) return false
        val host = uri.host.orEmpty()
        val parts = uri.path.trim('/').split('/').filter(String::isNotBlank)
        if (host.equals("api.github.com", ignoreCase = true)) {
            return parts.size == 7 &&
                parts[0] == "repos" &&
                parts[3] == "actions" &&
                parts[4] == "artifacts" && parts[5].toLongOrNull()?.let { it > 0 } == true &&
                parts.last().equals("zip", ignoreCase = true)
        }
        return false
    }

    fun moduleRoot(entryNames: List<String>): String? {
        val normalized = normalizedEntryNames(entryNames)
        if (normalized.any { it.equals("module.prop", ignoreCase = true) }) return ""

        return normalized
            .mapNotNull { name ->
                val lower = name.lowercase(Locale.ROOT)
                when {
                    lower.endsWith("/module.prop") -> name.dropLast("/module.prop".length)
                    else -> null
                }
            }.filter(String::isNotBlank)
            .distinct()
            .singleOrNull()?.let { root -> "$root/" }
    }

    fun analyze(
        entryNames: List<String>,
        preferredEntryName: String? = null,
        forcedStrategy: GitHubArtifactStrategy = GitHubArtifactStrategy.AUTO,
    ): GitHubArtifactArchiveAnalysis {
        val normalized = normalizedEntryNames(entryNames)
        val nestedZipNames = normalized.filter { it.endsWith(".zip", ignoreCase = true) }
        val root = moduleRoot(normalized)
        val preferredNestedZip =
            preferredEntryName
                ?.trim()
                ?.takeIf(String::isNotBlank)
                ?.let { preferred -> nestedZipNames.firstOrNull { it == preferred } }
        val selectedNestedZip = preferredNestedZip ?: nestedZipNames.maxByOrNull(::candidateScore)
        val autoStrategy =
            when {
                root == "" -> GitHubArtifactStrategy.EXTRACTED_MODULE_LAYOUT
                selectedNestedZip != null -> GitHubArtifactStrategy.NESTED_ZIP
                root != null -> GitHubArtifactStrategy.SINGLE_FOLDER_MODULE_LAYOUT
                else -> GitHubArtifactStrategy.AUTO
            }
        val strategy = if (forcedStrategy == GitHubArtifactStrategy.AUTO) autoStrategy else forcedStrategy
        val selectedEntry =
            when (strategy) {
                GitHubArtifactStrategy.NESTED_ZIP -> selectedNestedZip
                GitHubArtifactStrategy.DIRECT_MODULE_ZIP -> root?.takeIf { it.isEmpty() }?.let { "module.prop" }
                GitHubArtifactStrategy.EXTRACTED_MODULE_LAYOUT -> root?.takeIf { it.isEmpty() }?.let { "module.prop" }
                GitHubArtifactStrategy.SINGLE_FOLDER_MODULE_LAYOUT -> root?.takeIf { it.isNotEmpty() }
                GitHubArtifactStrategy.AUTO -> null
            }
        val installable =
            when (strategy) {
                GitHubArtifactStrategy.DIRECT_MODULE_ZIP -> root == ""
                GitHubArtifactStrategy.NESTED_ZIP -> selectedNestedZip != null
                GitHubArtifactStrategy.EXTRACTED_MODULE_LAYOUT -> root == ""
                GitHubArtifactStrategy.SINGLE_FOLDER_MODULE_LAYOUT -> root != null && root.isNotEmpty()
                GitHubArtifactStrategy.AUTO -> false
            }
        val reason =
            when {
                installable && strategy == GitHubArtifactStrategy.DIRECT_MODULE_ZIP -> "module.prop at artifact root"
                installable && strategy == GitHubArtifactStrategy.NESTED_ZIP -> "nested module ZIP selected"
                installable && strategy == GitHubArtifactStrategy.EXTRACTED_MODULE_LAYOUT -> "module.prop at artifact root"
                installable && strategy == GitHubArtifactStrategy.SINGLE_FOLDER_MODULE_LAYOUT -> "module.prop inside ${root.orEmpty().trimEnd('/')}"
                forcedStrategy != GitHubArtifactStrategy.AUTO -> "forced strategy did not match artifact contents"
                else -> "no module.prop and no nested module ZIP"
            }
        return GitHubArtifactArchiveAnalysis(
            strategy = strategy,
            installable = installable,
            entryCount = normalized.size,
            nestedZipCount = nestedZipNames.size,
            modulePropLocations = normalized.filter { it.equals("module.prop", true) || it.endsWith("/module.prop", true) },
            moduleRoot = root,
            selectedEntryName = selectedEntry,
            reason = reason,
        )
    }

    fun materializeModuleZip(
        archive: File,
        targetDirectory: File,
        outputNamePrefix: String,
        preferredEntryName: String? = null,
        forcedStrategy: GitHubArtifactStrategy = GitHubArtifactStrategy.AUTO,
        checkActive: () -> Unit = {},
        score: (String) -> Int = ::candidateScore,
    ): GitHubArtifactMaterializedFile {
        ZipFile(archive).use { zip ->
            val all = zip.entries().asSequence().take(MAX_MATERIALIZED_ENTRIES + 1).toList()
            require(all.size <= MAX_MATERIALIZED_ENTRIES) { "GitHub artifact contains too many entries" }
            validatePaths(all)
            val entries = all.filterNot { it.isDirectory }
            require(entries.size <= MAX_MATERIALIZED_ENTRIES) {
                "GitHub artifact contains too many entries to materialize safely"
            }
            val analysis = analyze(
                entryNames = entries.map { it.name },
                preferredEntryName = preferredEntryName,
                forcedStrategy = forcedStrategy,
            )
            require(analysis.installable) {
                "GitHub artifact does not contain an installable module. " +
                    "Strategy=${analysis.strategy.queryValue}; entries=${analysis.entryCount}; " +
                    "nestedZip=${analysis.nestedZipCount}; moduleProps=${analysis.modulePropLocations.joinToString().ifBlank { "none" }}. " +
                    analysis.reason
            }

            return when (analysis.strategy) {
                GitHubArtifactStrategy.DIRECT_MODULE_ZIP,
                GitHubArtifactStrategy.EXTRACTED_MODULE_LAYOUT,
                -> {
                    validateModuleZip(archive, checkActive)
                    GitHubArtifactMaterializedFile(archive, analysis)
                }

                GitHubArtifactStrategy.NESTED_ZIP -> {
                    val candidates = entries.filter { it.name.endsWith(".zip", true) }
                        .sortedWith(compareByDescending<ZipEntry> { it.name == preferredEntryName }
                            .thenByDescending { score(it.name) }.thenBy { it.name })
                    var extractedBytes = 0L
                    for (entry in candidates) {
                        val output = File.createTempFile("module-", ".zip", targetDirectory)
                        try {
                            output.outputStream().buffered().use { sink ->
                                extractedBytes = copyEntryBounded(zip, entry, sink, extractedBytes, checkActive)
                            }
                            validateModuleZip(output, checkActive)
                            return GitHubArtifactMaterializedFile(output, analysis.copy(selectedEntryName = entry.name))
                        } catch (error: java.util.zip.ZipException) {
                            output.delete()
                        } catch (error: IllegalArgumentException) {
                            output.delete()
                            if (error.message?.contains("no root module.prop") != true) throw error
                        } catch (error: Throwable) {
                            output.delete()
                            throw error
                        }
                    }
                    if (forcedStrategy == GitHubArtifactStrategy.AUTO && !analysis.moduleRoot.isNullOrEmpty()) {
                        val output = File.createTempFile("module-", ".zip", targetDirectory)
                        repackageModuleDirectory(zip, entries, analysis.moduleRoot, output, checkActive)
                        try { validateModuleZip(output, checkActive) } catch (error: Throwable) { output.delete(); throw error }
                        GitHubArtifactMaterializedFile(output, analysis.copy(
                            strategy = GitHubArtifactStrategy.SINGLE_FOLDER_MODULE_LAYOUT,
                            selectedEntryName = analysis.moduleRoot,
                        ))
                    } else error("GitHub artifact contains no valid nested module ZIP")
                }

                GitHubArtifactStrategy.SINGLE_FOLDER_MODULE_LAYOUT -> {
                    val root = analysis.moduleRoot.orEmpty()
                    val output = File(targetDirectory, safeFileName("$outputNamePrefix-module.zip"))
                    repackageModuleDirectory(zip, entries, root, output, checkActive)
                    try { validateModuleZip(output, checkActive) } catch (error: Throwable) { output.delete(); throw error }
                    GitHubArtifactMaterializedFile(output, analysis)
                }

                GitHubArtifactStrategy.AUTO -> error("GitHub artifact strategy auto did not resolve an installable module")
            }
        }
    }

    fun downloadFailureMessage(
        url: String,
        code: Int,
        hasToken: Boolean,
        bodySnippet: String?,
    ): String {
        val isArtifact = isActionsArtifactArchive(url)
        val detail = bodySnippet?.trim()?.takeIf(String::isNotBlank)?.take(220)
        val base =
            when {
                isArtifact -> "HTTP $code while downloading GitHub Actions artifact"
                else -> "HTTP $code while downloading GitHub file"
            }
        val guidance =
            when {
                isArtifact && code in setOf(401, 403) && !hasToken ->
                    "Add a GitHub token with Actions read access, then retry."
                isArtifact && code in setOf(401, 403) ->
                    "Check that the saved GitHub token can read Actions artifacts for this repository."
                isArtifact && code == 404 ->
                    "The nightly artifact may have expired or been deleted. Refresh the source and retry."
                isArtifact ->
                    "Refresh the nightly source, check the artifact regex, then retry."
                else ->
                    "Retry the download or check the source URL."
            }
        return buildString {
            append(base)
            append(". ")
            append(guidance)
            if (detail != null) {
                append(" Server said: ")
                append(detail)
            }
        }
    }

    private fun validatePaths(entries: List<ZipEntry>) {
        val names = mutableSetOf<String>()
        for (entry in entries) {
            val name = entry.name.trimEnd('/')
            require(name.isNotBlank() && !name.startsWith('/') && '\\' !in name && ':' !in name &&
                name.none { it.code < 32 } && name.split('/').none { it.isEmpty() || it == "." || it == ".." }) {
                "Unsafe GitHub ZIP entry path"
            }
            require(names.add(name)) { "Duplicate GitHub ZIP entry" }
        }
    }

    /** Check actual streamed expansion, not just declared ZIP sizes, before handing to an installer. */
    internal fun validateModuleZip(file: File, checkActive: () -> Unit = {}) {
        ZipFile(file).use { zip ->
            val entries = zip.entries().asSequence().take(MAX_MATERIALIZED_ENTRIES + 1).toList()
            require(entries.size <= MAX_MATERIALIZED_ENTRIES) { "Module ZIP entry limit exceeded" }
            validatePaths(entries)
            require(entries.any { !it.isDirectory && it.name == "module.prop" }) { "ZIP has no root module.prop" }
            var total = 0L
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            for (entry in entries.filterNot { it.isDirectory }) {
                val crc = java.util.zip.CRC32()
                var size = 0L
                zip.getInputStream(entry).use { input ->
                    while (true) {
                        checkActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        total = nextMaterializedBytes(total, count)
                        size += count
                        crc.update(buffer, 0, count)
                    }
                }
                require(entry.size == size && entry.crc == crc.value) { "ZIP entry integrity mismatch" }
            }
        }
    }

    internal fun moduleProperties(file: File): Map<String, String> = ZipFile(file).use { zip ->
        val entry = zip.getEntry("module.prop") ?: error("Missing module metadata")
        val sink = java.io.ByteArrayOutputStream()
        zip.getInputStream(entry).use { stream ->
            copyBounded(stream, sink, 65536L)
        }
        sink.toByteArray().toString(Charsets.UTF_8).lineSequence().map(String::trim)
            .filter { it.isNotBlank() && !it.startsWith("#") && '=' in it }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
    }

    private fun normalizedEntryNames(entryNames: List<String>): List<String> =
        entryNames
            .asSequence()
            .map { it.trimStart('/') }
            .filter { it.isNotBlank() }
            .filterNot { it.startsWith("__MACOSX/", ignoreCase = true) }
            .toList()

    private fun repackageModuleDirectory(
        zip: ZipFile,
        entries: List<ZipEntry>,
        moduleRoot: String,
        output: File,
        checkActive: () -> Unit,
    ) {
        output.delete()
        output.parentFile?.mkdirs()
        val written = mutableSetOf<String>()
        var copiedBytes = 0L
        try {
            ZipOutputStream(output.outputStream().buffered()).use { target ->
                entries
                    .filter { it.name.trimStart('/').startsWith(moduleRoot) }
                    .forEach { entry ->
                        val relative = entry.name.trimStart('/').removePrefix(moduleRoot).trimStart('/')
                        if (relative.isBlank()) return@forEach
                        require(written.add(relative)) { "Duplicate ZIP entry" }
                        require(written.size <= MAX_MATERIALIZED_ENTRIES) { "GitHub module layout contains too many entries" }
                        val targetEntry = ZipEntry(relative).apply { time = entry.time }
                        target.putNextEntry(targetEntry)
                        copiedBytes = copyEntryBounded(zip, entry, target, copiedBytes, checkActive)
                        target.closeEntry()
                    }
            }
        } catch (error: Throwable) {
            output.delete()
            throw error
        }
        require(output.isFile && output.length() > 0L) { "Repacked GitHub Actions module ZIP is empty" }
    }

    internal fun nextMaterializedBytes(current: Long, emitted: Int, limit: Long = MAX_MATERIALIZED_BYTES): Long {
        require(current >= 0L && emitted >= 0 && limit >= 0L) { "Materialization byte counts must be non-negative" }
        val next = runCatching { Math.addExact(current, emitted.toLong()) }
            .getOrElse { throw IllegalArgumentException("GitHub artifact materialization size overflow", it) }
        require(next <= limit) { "GitHub artifact materialization exceeds safety limit" }
        return next
    }

    private fun copyEntryBounded(
        zip: ZipFile, entry: ZipEntry, output: java.io.OutputStream, initial: Long, checkActive: () -> Unit,
    ): Long {
        val crc = java.util.zip.CRC32()
        val total = zip.getInputStream(entry).use { stream ->
            val checked = java.util.zip.CheckedInputStream(stream, crc)
            copyBounded(checked, output, MAX_MATERIALIZED_BYTES, initial, checkActive)
        }
        require(total - initial == entry.size && crc.value == entry.crc) { "ZIP entry integrity mismatch" }
        return total
    }

    private fun copyBounded(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        limit: Long,
        initial: Long = 0L,
        checkActive: () -> Unit = {},
    ): Long {
        var total = initial
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            checkActive()
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            total = nextMaterializedBytes(total, count, limit)
            output.write(buffer, 0, count)
        }
        return total
    }

    private fun safeFileName(value: String): String =
        value
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .ifBlank { "github-module.zip" }

    private fun candidateScore(name: String): Int {
        val lower = name.lowercase(Locale.ROOT)
        return when {
            lower.contains("release") -> 80
            lower.contains("zygisk") -> 60
            lower.contains("debug") -> -80
            lower.contains("symbols") || lower.contains("mapping") -> -120
            else -> 0
        } + if (lower.endsWith(".zip")) 40 else 0
    }
}

enum class GitHubArtifactStrategy(val queryValue: String) {
    AUTO("auto"),
    DIRECT_MODULE_ZIP("directZip"),
    NESTED_ZIP("nestedZip"),
    EXTRACTED_MODULE_LAYOUT("extractedModuleLayout"),
    SINGLE_FOLDER_MODULE_LAYOUT("singleFolderModuleLayout"),
    ;

    companion object {
        fun fromQuery(value: String?): GitHubArtifactStrategy =
            when (value?.trim()?.lowercase(Locale.ROOT)) {
                "directzip", "direct_zip", "direct-module-zip", "directmodulezip" -> DIRECT_MODULE_ZIP
                "nestedzip", "nested_zip", "nested-module-zip", "nestedmodulezip" -> NESTED_ZIP
                "extractedmodulelayout", "extracted_module_layout", "module-root", "module_root", "root" -> EXTRACTED_MODULE_LAYOUT
                "singlefoldermodulelayout", "single_folder_module_layout", "folder", "wrapped" -> SINGLE_FOLDER_MODULE_LAYOUT
                else -> AUTO
            }
    }
}

data class GitHubArtifactArchiveAnalysis(
    val strategy: GitHubArtifactStrategy,
    val installable: Boolean,
    val entryCount: Int,
    val nestedZipCount: Int,
    val modulePropLocations: List<String>,
    val moduleRoot: String?,
    val selectedEntryName: String?,
    val reason: String,
) {
    val summary: String
        get() =
            "strategy=${strategy.queryValue}; installable=$installable; entries=$entryCount; " +
                "nestedZip=$nestedZipCount; moduleRoot=${moduleRoot ?: "none"}; reason=$reason"
}

data class GitHubArtifactMaterializedFile(
    val file: File,
    val analysis: GitHubArtifactArchiveAnalysis,
)
