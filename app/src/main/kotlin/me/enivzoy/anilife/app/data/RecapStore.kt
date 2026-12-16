package me.enivzoy.anilife.app.data

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

private val recapLogger = KotlinLogging.logger {}

internal data class RecapSummary(val count: Int, val bytes: Long) {
    fun sizeLabel(): String = when {
        bytes >= 1024L * 1024L * 1024L -> "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
        bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
        else -> "${bytes / 1024L} KB"
    }

    fun label(): String = if (count == 0) "No generated recaps."
    else "$count recap${if (count == 1) "" else "s"} · ${sizeLabel()}"
}

internal data class RecapClearResult(val count: Int, val bytes: Long, val failed: Int = 0)

/**
 * Tracks recap files AniLife generated under the user's download folder. The index is kept
 * outside the download folder so changing the configured folder never hides old recaps.
 */
internal class RecapStore(
    private val file: File = indexFile(),
    private val legacyDirectory: Path = dependencyDirectory().toPath().parent.resolve("recap").toAbsolutePath().normalize(),
) {
    private val lock = Any()
    private val paths = linkedSetOf<Path>()

    init {
        load()
    }

    fun register(path: Path): Path {
        val normalized = path.toAbsolutePath().normalize()
        require(isRecapFile(normalized)) { "The generated recap file could not be indexed." }
        synchronized(lock) {
            paths.add(normalized)
            try {
                write()
            } catch (failure: java.io.IOException) {
                throw java.io.IOException("Recap saved at $normalized, but its index could not be updated.", failure)
            }
        }
        return normalized
    }

    fun list(): List<Path> = synchronized(lock) {
        pruneMissing()
        paths.toList()
    }

    fun summary(): RecapSummary = synchronized(lock) {
        pruneMissing()
        RecapSummary(paths.size, paths.sumOf { runCatching { Files.size(it) }.getOrDefault(0L) })
    }

    fun delete(path: Path): Boolean = synchronized(lock) {
        val normalized = path.toAbsolutePath().normalize()
        val known = paths.firstOrNull { localDownloadPathKey(it) == localDownloadPathKey(normalized) }
        if (known == null) return@synchronized false
        val deleted = Files.deleteIfExists(known)
        paths.remove(known)
        if (deleted) removeEmptyParents(known)
        write()
        deleted
    }

    fun clear(): RecapClearResult = synchronized(lock) {
        var count = 0
        var bytes = 0L
        var failed = 0
        val iterator = paths.iterator()
        while (iterator.hasNext()) {
            val path = iterator.next()
            if (!isRecapFile(path)) { iterator.remove(); continue }
            try {
                val size = Files.size(path)
                if (Files.deleteIfExists(path)) {
                    count++
                    bytes += size
                    removeEmptyParents(path)
                }
                iterator.remove()
            } catch (failure: java.io.IOException) {
                failed++
                recapLogger.warn(failure) { "Could not delete a generated recap." }
            } catch (failure: SecurityException) {
                failed++
                recapLogger.warn(failure) { "Could not delete a generated recap." }
            }
        }
        write()
        RecapClearResult(count, bytes, failed)
    }

    private fun load() {
        if (!Files.isRegularFile(file.toPath())) return
        file.readLines(Charsets.UTF_8).forEach { line ->
            if (line.isNotBlank()) paths.add(Path.of(line.trim()).toAbsolutePath().normalize())
        }
    }

    private fun pruneMissing() {
        if (paths.removeIf { !isRecapFile(it) }) write()
    }

    private fun write() {
        val target = file.absoluteFile
        val parent = requireNotNull(target.parentFile) { "Recap index has no parent directory." }
        Files.createDirectories(parent.toPath())
        val temporary = File(parent, "${target.name}.${UUID.randomUUID()}.tmp")
        try {
            temporary.writeText(paths.joinToString("\n"), Charsets.UTF_8)
            try {
                Files.move(
                    temporary.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary.toPath())
        }
    }

    private fun removeEmptyParents(path: Path) {
        if (path.parent == legacyDirectory) return
        var parent = path.parent
        repeat(2) {
            val current = parent ?: return
            val empty = runCatching { Files.list(current).use { !it.findAny().isPresent } }.getOrDefault(false)
            if (!empty) return
            runCatching { Files.deleteIfExists(current) }
            parent = current.parent
        }
    }

    private fun isRecapFile(path: Path): Boolean =
        Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
            (path.fileName?.toString()?.endsWith(".mp4", ignoreCase = true) == true &&
                path.parent?.fileName?.toString() == "Recaps" || isLegacyRecap(path))

    private fun isLegacyRecap(path: Path): Boolean = path.parent == legacyDirectory &&
        Regex("recap-[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\.mp4")
            .matches(path.fileName.toString())

    fun discoverLegacyRecaps() {
        if (!Files.isDirectory(legacyDirectory)) return
        synchronized(lock) {
            var changed = false
            Files.list(legacyDirectory).use { entries ->
                entries.filter(::isRecapFile).forEach { path ->
                    if (paths.add(path.toAbsolutePath().normalize())) changed = true
                }
            }
            if (changed) write()
        }
    }

    companion object {
        private fun indexFile(): File = File(portableUserDataDirectory(), "recaps.properties")
    }
}

internal val RecapStoreInstance: RecapStore by lazy {
    RecapStore().also { store -> store.discoverLegacyRecaps() }
}
