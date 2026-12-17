package me.enivzoy.anilife.app.data

import me.enivzoy.anilife.core.model.AnimeCard
import me.enivzoy.anilife.core.model.NextAiring
import me.enivzoy.anilife.core.diagnostics.ResourceTracker
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Locale
import java.util.Properties

private val logger = KotlinLogging.logger {}

data class LocalEpisode(
    val anime: AnimeCard,
    val episode: Double,
    val audio: String,
    val path: Path,
    val bytes: Long,
    val episodeTitle: String? = null,
    /** When this physical file was last registered, used to choose between legacy duplicates. */
    val updatedAt: Long = 0L,
)

data class DetectedFolder(
    val name: String,
    val matches: List<AnimeCard>,
    val confidence: Double,
    val episodes: List<LocalEpisode>,
)

data class AutoDetectResult(val folders: List<DetectedFolder>, val skipped: List<String>)

data class PortableImportResult(
    val anime: List<AnimeCard>,
    val episodes: List<LocalEpisode>,
    val missingFiles: List<String>,
)

internal class LocalDownloadsStore(private val file: File = downloadsFile()) {
    private val lock = Any()
    private val loadedEntries = readEntries()
    private val mutableEntries = MutableStateFlow(reconcile(loadedEntries))
    val entries = mutableEntries.asStateFlow()

    init {
        val reconciled = mutableEntries.value
        if (reconciled.size != loadedEntries.size) {
            logger.info {
                "Reconciled local download index: removed ${loadedEntries.size - reconciled.size} duplicate " +
                    "path record(s), kept ${reconciled.size}."
            }
            runCatching { writeEntries(reconciled) }
                .onFailure { failure ->
                    logger.warn(failure) { "Could not persist the reconciled local download index." }
                }
        }
    }

    fun addAll(episodes: List<LocalEpisode>) = synchronized(lock) {
        if (episodes.isEmpty()) return@synchronized
        val updated = mutableEntries.value.associateBy(::entryKey).toMutableMap()
        episodes.forEach { updated[entryKey(it)] = it }
        writeIfChanged(updated.values.sortedWith(compareBy({ it.anime.title.lowercase() }, { it.episode })))
    }

    fun addMissing(episodes: List<LocalEpisode>) = synchronized(lock) {
        val updated = mutableEntries.value.associateBy(::entryKey).toMutableMap()
        episodes.forEach { entry -> updated.putIfAbsent(entryKey(entry), entry) }
        writeIfChanged(updated.values.sortedWith(compareBy({ it.anime.title.lowercase() }, { it.episode })))
    }

    private fun writeIfChanged(updated: List<LocalEpisode>) {
        if (updated != mutableEntries.value) {
            writeEntries(updated)
            mutableEntries.value = updated
        }
    }

    fun setTitleLanguage(language: String) = synchronized(lock) {
        val updated = mutableEntries.value
            .map { entry -> entry.copy(anime = entry.anime.withTitlePreference(language)) }
            .sortedWith(compareBy({ it.anime.title.lowercase() }, { it.episode }))
        if (updated != mutableEntries.value) {
            writeEntries(updated)
            mutableEntries.value = updated
        }
    }

    fun setPreferEnglishTitles(preferEnglish: Boolean) = setTitleLanguage(if (preferEnglish) "english" else "romaji")

    fun remove(episode: LocalEpisode) = synchronized(lock) {
        val key = entryKey(episode)
        val updated = mutableEntries.value.filterNot { entryKey(it) == key }
        if (updated.size != mutableEntries.value.size) {
            writeEntries(updated)
            mutableEntries.value = updated
        }
    }

    /**
     * Legacy stores keyed records by anime/episode/audio, so the same physical file could be
     * registered twice (for example after downloading the same episode as sub and dub). A file
     * can only have one current state; keep the record that best matches the file on disk, then
     * the most recently registered record, without touching the file itself.
     */
    private fun reconcile(entries: List<LocalEpisode>): List<LocalEpisode> {
        val byPath = linkedMapOf<String, LocalEpisode>()
        entries.forEach { entry ->
            val key = entryKey(entry)
            val current = byPath[key]
            if (current == null || isMoreAuthoritative(entry, current)) byPath[key] = entry
        }
        return byPath.values.sortedWith(compareBy({ it.anime.title.lowercase() }, { it.episode }))
    }

    private fun isMoreAuthoritative(candidate: LocalEpisode, current: LocalEpisode): Boolean {
        val actualBytes = runCatching {
            if (Files.isRegularFile(candidate.path)) Files.size(candidate.path) else null
        }.getOrNull()
        if (actualBytes != null) {
            val candidateMatchesFile = candidate.bytes == actualBytes
            val currentMatchesFile = current.bytes == actualBytes
            if (candidateMatchesFile != currentMatchesFile) return candidateMatchesFile
        }
        if (candidate.updatedAt != current.updatedAt) return candidate.updatedAt > current.updatedAt
        if (candidate.episodeTitle.isNullOrBlank() != current.episodeTitle.isNullOrBlank()) {
            return !candidate.episodeTitle.isNullOrBlank()
        }
        if (candidate.bytes != current.bytes) return candidate.bytes > current.bytes
        // Deterministic tie-break for legacy rows with no timestamp: the later row wins.
        return true
    }

    private fun readEntries(): List<LocalEpisode> {
        if (!file.isFile) return emptyList()
        val properties = Properties()
        try {
            file.inputStream().use(properties::load)
        } catch (failure: Exception) {
            logger.warn(failure) { "Could not read the local download index; keeping the file for recovery." }
            return emptyList()
        }
        val count = properties.getProperty("count")?.toIntOrNull()?.coerceIn(0, MAX_ENTRIES) ?: return emptyList()
        return (0 until count).mapNotNull { index ->
            // One malformed or migrated row (for example a Windows-illegal path from another OS)
            // must not hide every valid download in the index.
            runCatching {
                val prefix = "entry.$index."
                val id = properties.getProperty(prefix + "animeId")?.toLongOrNull() ?: return@runCatching null
                val title = properties.getProperty(prefix + "title")?.takeIf(String::isNotBlank)
                    ?: return@runCatching null
                val episode = properties.getProperty(prefix + "episode")?.toDoubleOrNull()
                    ?: return@runCatching null
                val path = properties.getProperty(prefix + "path")?.let(Path::of)
                    ?: return@runCatching null
                val bytes = properties.getProperty(prefix + "bytes")?.toLongOrNull() ?: 0L
                val airingEpisode = properties.getProperty(prefix + "airingEpisode")?.toIntOrNull()
                val airingAt = properties.getProperty(prefix + "airingAt")?.toLongOrNull()
                LocalEpisode(
                    anime = AnimeCard(
                        id = id,
                        title = title,
                        titleRomaji = properties.getProperty(prefix + "titleRomaji"),
                        titleEnglish = properties.getProperty(prefix + "titleEnglish"),
                        titleNative = properties.getProperty(prefix + "titleNative"),
                        malId = properties.getProperty(prefix + "malId")?.toLongOrNull(),
                        cover = properties.getProperty(prefix + "cover"),
                        color = properties.getProperty(prefix + "color"),
                        banner = properties.getProperty(prefix + "banner"),
                        format = properties.getProperty(prefix + "format"),
                        status = properties.getProperty(prefix + "status"),
                        episodes = properties.getProperty(prefix + "totalEpisodes")?.toIntOrNull(),
                        score = properties.getProperty(prefix + "score")?.toDoubleOrNull(),
                        year = properties.getProperty(prefix + "year")?.toIntOrNull(),
                        season = properties.getProperty(prefix + "season"),
                        genres = properties.getProperty(prefix + "genres")?.split('|')?.filter(String::isNotBlank).orEmpty(),
                        nextAiring = if (airingEpisode != null && airingAt != null) NextAiring(airingEpisode, airingAt) else null,
                        isAdult = properties.getProperty(prefix + "isAdult")?.toBooleanStrictOrNull() ?: false,
                    ),
                    episode = episode,
                    audio = properties.getProperty(prefix + "audio") ?: "sub",
                    path = path,
                    bytes = bytes,
                    episodeTitle = properties.getProperty(prefix + "episodeTitle")?.takeIf(String::isNotBlank),
                    updatedAt = properties.getProperty(prefix + "updatedAt")?.toLongOrNull() ?: 0L,
                )
            }.getOrNull()
        }
    }

    private fun writeEntries(entries: List<LocalEpisode>) {
        val properties = Properties()
        properties.setProperty("count", entries.size.toString())
        entries.forEachIndexed { index, entry ->
            val prefix = "entry.$index."
            val anime = entry.anime
            fun put(key: String, value: Any?) {
                if (value != null) properties.setProperty(prefix + key, value.toString())
            }
            put("animeId", anime.id)
            put("title", anime.title)
            put("titleRomaji", anime.titleRomaji)
            put("titleEnglish", anime.titleEnglish)
            put("titleNative", anime.titleNative)
            put("malId", anime.malId)
            put("cover", anime.cover)
            put("color", anime.color)
            put("banner", anime.banner)
            put("format", anime.format)
            put("status", anime.status)
            put("totalEpisodes", anime.episodes)
            put("score", anime.score)
            put("year", anime.year)
            put("season", anime.season)
            put("genres", anime.genres.joinToString("|"))
            put("airingEpisode", anime.nextAiring?.episode)
            put("airingAt", anime.nextAiring?.airingAt)
            put("isAdult", anime.isAdult)
            put("episode", entry.episode)
            put("episodeTitle", entry.episodeTitle)
            put("audio", entry.audio)
            put("path", entry.path.toAbsolutePath().normalize())
            put("bytes", entry.bytes)
            if (entry.updatedAt > 0L) put("updatedAt", entry.updatedAt)
        }
        file.parentFile?.let { Files.createDirectories(it.toPath()) }
        val temporary = File(file.parentFile, "${file.name}.tmp")
        temporary.outputStream().use { properties.store(it, "AniLife local episodes") }
        try {
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (error: IOException) {
            temporary.delete()
            throw error
        }
    }

companion object {
    private const val MAX_ENTRIES = 100_000

    fun cave(): LocalDownloadsStore = LocalDownloadsStore(downloadsFile("cave-downloads.properties"))

    fun downloadsFile(name: String = "downloads.properties"): File {
        return File(portableUserDataDirectory(), name)
        }
    }
}

internal fun entryKey(entry: LocalEpisode): String = localDownloadPathKey(entry.path)

/**
 * True when [path] is a file AniLife created under [root]. Imported or auto-detected libraries
 * can point at the user's own folder, so removing an index row must not delete those originals.
 */
internal fun isManagedDownloadPath(path: Path, root: Path): Boolean {
    val pathKey = localDownloadPathKey(path)
    val rootKey = localDownloadPathKey(root).trimEnd('/')
    return pathKey == rootKey || pathKey.startsWith("$rootKey/")
}

/** Stable identity of the physical file; Windows paths are case-insensitive. */
internal fun localDownloadPathKey(path: Path): String {
    val normalized = path.toAbsolutePath().normalize().toString().replace('\\', '/')
    return if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
        normalized.lowercase(Locale.ROOT)
    } else {
        normalized
    }
}

internal fun fileUpdatedAt(path: Path): Long =
    runCatching { Files.getLastModifiedTime(path).toMillis() }.getOrDefault(0L)

object LocalDownloadDiscovery {
    private val videoExtensions = setOf(".ts", ".mkv", ".mp4", ".m4v", ".webm", ".avi", ".mov")

    fun scan(root: Path): List<LocalEpisode> {
        if (!Files.isDirectory(root) || CaveDownloadArea.contains(root)) return emptyList()
        val seriesDirectories = Files.list(root).use { paths ->
            paths.filter(Files::isDirectory).filter { !CaveDownloadArea.contains(it) }.sorted().toList()
        }
        return seriesDirectories.flatMap { directory ->
            // One truncated info.json or unreadable folder must not abort discovery for the rest
            // of the library.
            runCatching {
                val infoPath = directory.resolve("Resources").resolve("info.json")
                if (!Files.isRegularFile(infoPath)) return@runCatching emptyList()
                val info = Json.parseToJsonElement(Files.readString(infoPath)).jsonObject
                val id = info["animeId"]?.jsonPrimitive?.content?.toLongOrNull()
                    ?: return@runCatching emptyList()
                val title = info["title"]?.jsonPrimitive?.content?.takeIf(String::isNotBlank)
                    ?: return@runCatching emptyList()
                val anime = AnimeCard(
                    id = id,
                    title = title,
                    cover = info["coverUrl"]?.jsonPrimitive?.content?.takeIf(String::isNotBlank),
                    banner = info["bannerUrl"]?.jsonPrimitive?.content?.takeIf(String::isNotBlank),
                )
                val seriesAudio = info["audio"]?.jsonPrimitive?.content?.takeIf { it == "dub" } ?: "sub"
                val metadataFileName = info["fileName"]?.jsonPrimitive?.content
                val metadataEpisodeTitle = info["episodeTitle"]?.jsonPrimitive?.content?.takeIf(String::isNotBlank)
                Files.list(directory).use { paths ->
                    paths.filter { path ->
                        Files.isRegularFile(path) && !CaveDownloadArea.contains(path) && path.fileName.toString().substringAfterLast('.', "").let { ".$it".lowercase() in videoExtensions }
                    }.sorted().toList().mapNotNull { path ->
                        val name = path.fileName.toString()
                        val episode = MediaAutoDetector.episodeNumber(name) ?: return@mapNotNull null
                        // New downloads tag the filename with their audio language, so a folder
                        // that holds both sub and dub files is discovered correctly even though
                        // Resources/info.json only describes the most recent download.
                        val audio = when {
                            name.contains("[dub]", ignoreCase = true) -> "dub"
                            name.contains("[sub]", ignoreCase = true) -> "sub"
                            else -> seriesAudio
                        }
                        LocalEpisode(
                            anime = anime,
                            episode = episode,
                            audio = audio,
                            path = path.toAbsolutePath().normalize(),
                            bytes = Files.size(path),
                            episodeTitle = metadataEpisodeTitle.takeIf { name == metadataFileName },
                            updatedAt = fileUpdatedAt(path),
                        )
                    }
                }
            }.getOrElse { failure ->
                logger.warn(failure) {
                    "Skipping unreadable download folder ${directory.fileName}: ${failure.message}"
                }
                emptyList()
            }
        }
    }
}

object MediaAutoDetector {
    private val videoExtensions = setOf(".ts", ".mkv", ".mp4", ".m4v", ".webm", ".avi", ".mov")
    private val episodePatterns = listOf(
        Regex("(?:^|[\\s._\\-\\[(])(?:S\\d+)?E(?:p(?:isode)?)?[\\s._]?(\\d{1,4}(?:\\.5)?)(?!\\d)", RegexOption.IGNORE_CASE),
        Regex("-\\s*(\\d{1,4}(?:\\.5)?)(?:\\s|v\\d|\\[|\\(|$)", RegexOption.IGNORE_CASE),
        Regex("(\\d{1,4}(?:\\.5)?)\\s*$"),
    )

    fun episodeNumber(fileName: String): Double? {
        val stem = fileName.substringBeforeLast('.', fileName)
        return episodePatterns.firstNotNullOfOrNull { pattern ->
            pattern.find(stem)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        }
    }

    suspend fun scan(
        root: Path,
        audio: String,
        search: suspend (String) -> List<AnimeCard>,
        onProgress: (String, String) -> Unit = { _, _ -> },
    ): AutoDetectResult {
        val normalizedRoot = root.toAbsolutePath().normalize()
        require(Files.isDirectory(normalizedRoot)) { "Choose a folder containing anime folders." }
        if (CaveDownloadArea.contains(normalizedRoot)) return AutoDetectResult(emptyList(), emptyList())
        val folders = Files.list(normalizedRoot).use { paths ->
            paths.filter(Files::isDirectory).filter { !CaveDownloadArea.contains(it) }.sorted().toList()
        }
        val plans = mutableListOf<DetectedFolder>()
        val skipped = mutableListOf<String>()
        for (folder in folders) {
            val name = folder.fileName.toString()
            val mediaFiles = Files.list(folder).use { paths ->
                paths.filter(Files::isRegularFile)
                    .filter { path -> !CaveDownloadArea.contains(path) && videoExtensions.any { path.fileName.toString().endsWith(it, ignoreCase = true) } }
                    .sorted()
                    .toList()
            }
            val episodes = mediaFiles.mapNotNull { path ->
                val number = episodeNumber(path.fileName.toString())
                if (number == null) {
                    skipped += "$name/${path.fileName}: episode number not found"
                    null
                } else {
                    LocalEpisode(
                        anime = AnimeCard(id = 0, title = name),
                        episode = number,
                        audio = audio,
                        path = path.toAbsolutePath().normalize(),
                        bytes = Files.size(path),
                        updatedAt = fileUpdatedAt(path),
                    )
                }
            }.sortedBy { it.episode }
            val seasonMatch = Regex("S(\\d{1,2})", RegexOption.IGNORE_CASE).find(name)
            val season = seasonMatch?.groupValues?.get(1)?.padStart(2, '0') ?: "01"
            val firstEp = episodes.firstOrNull()?.episode
            val epLabel = if (firstEp == null) "" else {
                val epStr = if (firstEp == firstEp.toInt().toDouble()) firstEp.toInt().toString().padStart(2, '0')
                else firstEp.toString()
                if (episodes.size > 1) "S$season|E$epStr-${episodes.last().episode.toInt().toString().padStart(2,'0')}"
                else "S$season|E$epStr"
            }
            onProgress(name, epLabel)
            if (episodes.isEmpty()) {
                if (mediaFiles.isEmpty()) skipped += "$name: no supported video files"
                continue
            }
            val candidates = search(name.replace(Regex("[_.]+"), " "))
                .distinctBy { it.id }
                .map { it to matchScore(name, it) }
                .sortedByDescending { it.second }
            if (candidates.isEmpty()) {
                skipped += "$name: no AniList matches"
                continue
            }
            val bestScore = candidates.first().second
            plans += DetectedFolder(
                name = name,
                matches = candidates.take(5).map { it.first },
                confidence = bestScore,
                episodes = episodes,
            )
            delay(750)
        }
        return AutoDetectResult(plans, skipped)
    }

    fun matchScore(folder: String, anime: AnimeCard): Double {
        val folderName = normalize(folder)
        val names = (listOfNotNull(anime.title, anime.titleRomaji) + anime.aliases)
            .map(::normalize)
            .filter(String::isNotBlank)
        val folderWords = folderName.split(' ').filter(String::isNotBlank).toSet()
        val best = names.maxOfOrNull { candidate ->
            if (folderName == candidate) 1.0 else {
                val candidateWords = candidate.split(' ').filter(String::isNotBlank).toSet()
                val union = folderWords union candidateWords
                if (union.isEmpty()) 0.0 else (folderWords intersect candidateWords).size.toDouble() / union.size
            }
        } ?: 0.0
        return if (names.any { seasonNumber(it) == seasonNumber(folderName) }) best else best * 0.8
    }

    private fun normalize(value: String): String = value.lowercase()
        .map { if (it.isLetterOrDigit()) it else ' ' }
        .joinToString("")
        .trim()
        .replace(Regex("\\s+"), " ")

    private fun seasonNumber(value: String): Int {
        val normalized = normalize(value)
        val match = Regex("\\bseason (\\d+)\\b|\\b(\\d+)(?:st|nd|rd|th) season\\b|\\bpart (\\d+)\\b").find(normalized)
        return match?.groupValues?.drop(1)?.firstOrNull(String::isNotBlank)?.toIntOrNull() ?: 1
    }
}

object PortableLibraryImporter {
    fun read(jsonFile: Path, mediaRoot: Path): PortableImportResult {
        val root = Json.parseToJsonElement(Files.readString(jsonFile)).jsonObject
        require(root["AniLife_sync"]?.jsonPrimitive?.intOrNull == 1) {
            "This isn't an AniLife portable library JSON file."
        }
        val anime = root["anime"]?.asArray().orEmpty().mapNotNull { value ->
            val objectValue = value as? JsonObject ?: return@mapNotNull null
            val cardElement = objectValue["card"] ?: return@mapNotNull null
            val card = if (cardElement is JsonPrimitive && cardElement.isString) {
                Json.parseToJsonElement(cardElement.content) as? JsonObject
                    ?: error("An anime card in the portable library isn't a JSON object.")
            } else {
                cardElement as? JsonObject ?: error("An anime card in the portable library isn't a JSON object.")
            }
            parseCard(card)
        }.distinctBy { it.id }
        val byId = anime.associateBy { it.id }
        val safeRoot = mediaRoot.toAbsolutePath().normalize().toRealPath()
        val missing = mutableListOf<String>()
        val episodes = root["downloads"]?.asArray().orEmpty().mapNotNull { value ->
            val record = value as? JsonObject ?: return@mapNotNull null
            if (record.string("status") != "done") return@mapNotNull null
            val animeId = record.long("anime_id") ?: return@mapNotNull null
            val relative = record.string("relPath")?.replace('\\', '/') ?: return@mapNotNull null
            val relativePath = Path.of(relative)
            if (relativePath.isAbsolute || relativePath.any { it.toString() == ".." }) {
                missing += "$relative (unsafe relative path skipped)"
                return@mapNotNull null
            }
            val candidate = safeRoot.resolve(relativePath).normalize()
            if (!candidate.startsWith(safeRoot) || !Files.isRegularFile(candidate)) {
                missing += candidate.toString()
                return@mapNotNull null
            }
            val realPath = candidate.toRealPath()
            if (!realPath.startsWith(safeRoot)) {
                missing += "$relative (path escapes the selected media folder)"
                return@mapNotNull null
            }
            val title = record.string("title") ?: byId[animeId]?.title ?: "Anime $animeId"
            val card = byId[animeId] ?: AnimeCard(id = animeId, title = title)
            val episode = record.double("episode") ?: return@mapNotNull null
            val audio = record.string("audio")?.lowercase()?.takeIf { it == "sub" || it == "dub" } ?: "sub"
            LocalEpisode(card, episode, audio, realPath, Files.size(realPath), updatedAt = fileUpdatedAt(realPath))
        }
        return PortableImportResult(anime, episodes, missing)
    }

    private fun parseCard(value: JsonObject): AnimeCard? {
        val id = value.long("id") ?: return null
        val title = value.string("title")?.takeIf(String::isNotBlank) ?: return null
        val airing = value["nextAiring"] as? JsonObject
        return AnimeCard(
            id = id,
            title = title,
            titleRomaji = value.string("titleRomaji"),
            titleEnglish = value.string("titleEnglish"),
            malId = value.long("malId"),
            cover = value.string("cover"),
            color = value.string("color"),
            banner = value.string("banner"),
            format = value.string("format"),
            status = value.string("status"),
            episodes = value.int("episodes"),
            score = value.double("score"),
            year = value.int("year"),
            season = value.string("season"),
            genres = value["genres"]?.asArray()?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList(),
            nextAiring = airing?.let { card ->
                val episode = card.int("episode") ?: return@let null
                val airingAt = card.long("airingAt") ?: return@let null
                NextAiring(episode, airingAt)
            },
            isAdult = value.boolean("isAdult") ?: false,
        )
    }

    private fun JsonElement.asArray(): JsonArray? = this as? JsonArray
    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNullSafe()
    private fun JsonObject.int(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull
    private fun JsonObject.long(key: String): Long? = this[key]?.jsonPrimitive?.contentOrNullSafe()?.toLongOrNull()
    private fun JsonObject.double(key: String): Double? = this[key]?.jsonPrimitive?.doubleOrNull
    private fun JsonObject.boolean(key: String): Boolean? = this[key]?.jsonPrimitive?.booleanOrNull
    private fun JsonPrimitive.contentOrNullSafe(): String? = if (this == JsonNull) null else content
}

object DirectMediaDownloader {
    private val videoExtensions = setOf(".ts", ".mkv", ".mp4", ".m4v", ".webm", ".avi", ".mov")
    private val client by lazy {
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(20))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()
    }

    suspend fun download(
        url: String,
        animeTitle: String,
        episode: Double,
        audio: String,
        downloadRoot: Path = defaultDownloadDirectory(),
        anime: AnimeCard? = null,
        episodeTitle: String? = null,
        headers: Map<String, String> = emptyMap(),
        maxHeight: Int = Int.MAX_VALUE,
        onProgress: ((Long, Long?, Float?) -> Unit)? = null,
    ): LocalEpisode =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            require(animeTitle.isNotBlank()) { "Enter the anime title." }
            require(episode > 0.0 && episode.isFinite()) { "Enter a valid episode number." }
            val trimmedUrl = url.trim()
            val uri = URI(trimmedUrl)
            require(uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) {
                "Only HTTP(S) video URLs can be downloaded."
            }
            require(!uri.host.isNullOrBlank()) { "The download URL must include a host name." }
            val extension = mediaExtension(trimmedUrl)
            if (extension.isNotEmpty() && extension !in videoExtensions) {
                require(isStreamUrl(trimmedUrl)) {
                    "The URL must point to a video file (.mp4, .mkv, .webm, .ts) or an HLS/DASH playlist."
                }
            }
            if (extension.isEmpty() || extension !in videoExtensions) {
                return@withContext downloadStream(trimmedUrl, headers, animeTitle, episode, audio, downloadRoot, anime, episodeTitle, maxHeight, onProgress)
            }

            val destination = directDestination(trimmedUrl, animeTitle, episode, episodeTitle, downloadRoot)
            val directory = destination.parentFile
            Files.createDirectories(File(directory, "Resources").toPath())
            val temporary = File(directory, "${destination.name}.${java.util.UUID.randomUUID()}.part")
            var moved = false
            try {
                val requestBuilder = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofMinutes(30))
                    .header("Accept", "video/*,application/octet-stream;q=0.9,*/*;q=0.1")
                    .GET()
                if (headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                    requestBuilder.header("User-Agent", "AniLife/1.0")
                }
                headers.forEach { (name, value) -> requestBuilder.header(name, value) }
                val request = requestBuilder.build()
                val lease = ResourceTracker.networkOpened(request.uri().host)
                val response = try {
                    client.send(request, HttpResponse.BodyHandlers.ofInputStream())
                } catch (failure: Throwable) {
                    lease.close()
                    throw failure
                }
                val input = lease.track(response.body())
                val status = response.statusCode()
                if (status !in 200..299) {
                    input.close()
                    throw SourceException(
                        HlsSource.sourceFailureFor(status),
                        status,
                        response.headers().firstValue("Content-Type").orElse(null),
                        retryAfterMillis = HlsSource.parseRetryAfterMillis(response.headers().firstValue("Retry-After").orElse(null)),
                    )
                }
                val contentLength = response.headers().firstValue("Content-Length")
                val totalBytes = if (contentLength.isPresent) contentLength.get().toLongOrNull() else null
                val buffer = ByteArray(64 * 1024)
                var downloaded = 0L
                input.use { stream ->
                    temporary.outputStream().use { output ->
                        while (true) {
                            if (!coroutineContext.isActive) throw CancellationException("Download cancelled.")
                            val read = stream.read(buffer)
                            if (read < 0) break
                            if (!coroutineContext.isActive) throw CancellationException("Download cancelled.")
                            output.write(buffer, 0, read)
                            downloaded += read.toLong()
                            val fraction = totalBytes?.takeIf { it > 0L }?.let { downloadProgressFraction(downloaded, it) }
                            onProgress?.invoke(downloaded, totalBytes, fraction)
                        }
                    }
                }
                if (!coroutineContext.isActive) throw CancellationException("Download cancelled.")
                logger.info { "download finished host=${request.uri().host} bytes=$downloaded expected=$totalBytes" }
                require(downloaded > 0L) { "The video server returned an empty file." }
                try {
                    Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                moved = true
                if (!coroutineContext.isActive) throw CancellationException("Download cancelled.")
                finalizeDownload(destination, downloadRoot, animeTitle, episode, audio, anime, episodeTitle)
            } catch (error: Throwable) {
                Files.deleteIfExists(temporary.toPath())
                // A cancelled or failed attempt must not leave a complete file behind that
                // discovery would immediately resurrect.
                if (moved) Files.deleteIfExists(destination.toPath())
                throw error
            }
        }

    internal fun streamArguments(
        url: String,
        headers: Map<String, String>,
        outputPath: String,
        container: String,
    ): List<String> = buildList {
        add("-nostdin")
        add("-y")
        add("-loglevel")
        add("error")
        // hls needs the network protocols whitelisted or ffmpeg exits with -22
        add("-protocol_whitelist")
        add("file,http,https,tcp,tls,crypto")
        // mirrors mpv: a dropped connection must resume instead of failing the whole episode
        add("-reconnect")
        add("1")
        add("-reconnect_streamed")
        add("1")
        add("-reconnect_delay_max")
        add("6")
        val userAgent = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
        val referer = headers.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
        val otherHeaders = headers.filterKeys { key ->
            !key.equals("User-Agent", ignoreCase = true) && !key.equals("Referer", ignoreCase = true)
        }
        // ffmpeg would announce itself as Lavf and some cdns reject that
        add("-user_agent")
        add(userAgent ?: "AniLife/1.0")
        if (referer != null) {
            add("-referer")
            add(referer)
        }
        if (otherHeaders.isNotEmpty()) {
            add("-headers")
            add(otherHeaders.entries.joinToString("\r\n") { "${it.key}: ${it.value}" } + "\r\n")
        }
        add("-i")
        add(url)
        add("-map")
        add("0:v?")
        add("-map")
        add("0:a?")
        add("-c")
        add("copy")
        add("-progress")
        add("pipe:1")
        add("-f")
        add(container)
        add(outputPath)
    }

    internal fun isDirectMediaUrl(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (!uri.scheme.equals("http", true) && !uri.scheme.equals("https", true)) return false
        if (uri.host.isNullOrBlank() || isStreamUrl(url)) return false
        return mediaExtension(url) in videoExtensions
    }

    private fun mediaExtension(url: String): String {
        val remoteName = Path.of(runCatching { URI(url.trim()).path }.getOrNull().orEmpty()).fileName?.toString().orEmpty()
        return remoteName.substringAfterLast('.', "")
            .takeIf { remoteName.contains('.') }
            ?.let { ".${it.lowercase()}" }
            .orEmpty()
    }

    internal fun directDestination(
        url: String,
        animeTitle: String,
        episode: Double,
        episodeTitle: String?,
        downloadRoot: Path,
    ): File {
        val directory = downloadRoot.resolve(safeName(animeTitle)).toFile()
        Files.createDirectories(directory.toPath())
        val episodeLabel = if (episode % 1.0 == 0.0) episode.toInt().toString() else episode.toString()
        val safeEpisodeTitle = episodeTitle?.takeIf(String::isNotBlank)?.let { " - ${safeName(it)}" }.orEmpty()
        return File(directory, "${safeName(animeTitle)} - E$episodeLabel$safeEpisodeTitle.${mediaExtension(url).removePrefix(".")}")
    }

    internal fun streamDestination(
        animeTitle: String,
        episode: Double,
        episodeTitle: String?,
        downloadRoot: Path,
    ): File {
        val directory = downloadRoot.resolve(safeName(animeTitle)).toFile()
        Files.createDirectories(directory.toPath())
        val episodeLabel = if (episode % 1.0 == 0.0) episode.toInt().toString() else episode.toString()
        val safeEpisodeTitle = episodeTitle?.takeIf(String::isNotBlank)?.let { " - ${safeName(it)}" }.orEmpty()
        return File(directory, "${safeName(animeTitle)} - E$episodeLabel$safeEpisodeTitle.mkv")
    }

    internal fun remuxToMatroska(input: File, output: File): Boolean {
        val ffmpeg = findFfmpeg() ?: return false
        val process = ProcessBuilder(
            ffmpeg, "-nostdin", "-y", "-loglevel", "error",
            "-i", input.absolutePath, "-c", "copy", "-f", "matroska", output.absolutePath,
        ).redirectErrorStream(true).start()
        val log = process.inputStream.bufferedReader().use { it.readText() }
        val exit = process.waitFor()
        if (exit != 0) {
            logger.warn { "ffmpeg remux failed exit=$exit: ${log.takeLast(240)}" }
            return false
        }
        return output.isFile && output.length() > 0L
    }

    private suspend fun downloadStream(
        url: String,
        headers: Map<String, String>,
        animeTitle: String,
        episode: Double,
        audio: String,
        downloadRoot: Path,
        anime: AnimeCard?,
        episodeTitle: String?,
        maxHeight: Int,
        onProgress: ((Long, Long?, Float?) -> Unit)?,
    ): LocalEpisode {
        // check the source before ffmpeg touches it, so an expired token is not reported as bad media
        val validated = HlsSource.validate(url, headers, maxHeight)
        val destination = streamDestination(animeTitle, episode, episodeTitle, downloadRoot)
        val temporary = File(destination.parentFile, "${destination.name}.${java.util.UUID.randomUUID()}.part")

        if (validated.kind == SourceKind.HlsMedia) {
            return downloadHls(validated, headers, temporary, destination, downloadRoot, animeTitle, episode, audio, anime, episodeTitle, onProgress)
        }
        val container = "matroska"
        val command = buildList {
            add(findFfmpeg() ?: error("FFmpeg wasn't found. Run setup or add ffmpeg to PATH."))
            addAll(streamArguments(validated.url, validated.headers, temporary.absolutePath, container))
        }
        // the url is tokenized; never write the query string to the log
        logger.info { "ffmpeg stream: ${redactUrl(validated.url)} kind=${validated.kind} (${validated.detail})" }
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        var moved = false
        try {
            var lastSize = -1L
            var drops = 0
            val diagnostics = mutableListOf<String>()
            process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    if (!coroutineContext.isActive) throw CancellationException("Download cancelled.")
                    val line = reader.readLine() ?: break
                    if (line.startsWith("total_size=")) {
                        val size = line.substringAfter('=').trim().toLongOrNull()
                        if (size != null && size >= 0L && size != lastSize) {
                            if (lastSize > 0L && size < lastSize) {
                                drops++
                                logger.warn { "stream byte size dropped from $lastSize to $size" }
                            }
                            lastSize = size
                            onProgress?.invoke(size, null, null)
                        }
                    } else if (!line.startsWith("progress=") && line.isNotBlank()) {
                        diagnostics.add(line)
                        if (line.contains("connection", ignoreCase = true) || line.contains("timed out", ignoreCase = true)) {
                            drops++
                            logger.warn { "ffmpeg stream drop: $line" }
                        }
                    }
                }
            }
            val exit = process.waitFor()
            if (!coroutineContext.isActive) throw CancellationException("Download cancelled.")
            logger.info { "ffmpeg stream finished host=${URI(validated.url).host} reportedBytes=$lastSize drops=$drops exit=$exit" }
            require(exit == 0) {
                "The provider stopped sending video data (ffmpeg exit $exit). ${diagnostics.takeLast(3).joinToString(" ").take(240)}"
            }
            val bytes = if (Files.isRegularFile(temporary.toPath())) Files.size(temporary.toPath()) else 0L
            logger.info { "stream download bytes=$bytes" }
            require(bytes > 0L) {
                "The stream download produced an empty file."
            }
            if (!coroutineContext.isActive) throw CancellationException("Download cancelled.")
            try {
                Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            moved = true
            if (!coroutineContext.isActive) throw CancellationException("Download cancelled.")
            return finalizeDownload(destination, downloadRoot, animeTitle, episode, audio, anime, episodeTitle)
        } catch (error: Throwable) {
            Files.deleteIfExists(temporary.toPath())
            if (moved) Files.deleteIfExists(destination.toPath())
            throw error
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    // ffmpeg skips a failed hls segment and reports invalid data; fetching segments here keeps the episode whole
    private suspend fun downloadHls(
        source: ValidatedSource,
        headers: Map<String, String>,
        temporary: File,
        destination: File,
        downloadRoot: Path,
        animeTitle: String,
        episode: Double,
        audio: String,
        anime: AnimeCard?,
        episodeTitle: String?,
        onProgress: ((Long, Long?, Float?) -> Unit)?,
    ): LocalEpisode {
        val playlist = source.playlist ?: throw SourceException(SourceFailure.EmptyPlaylist)
        val raw = File(
            destination.parentFile,
            "${destination.name}.${java.util.UUID.randomUUID()}.part." + if (playlist.isFragmented) "mp4" else "ts",
        )
        var produced: File? = null
        try {
            logger.info { "hls download: ${redactUrl(source.url)} segments=${playlist.segments.size} fragmented=${playlist.isFragmented}" }
            val bytes = HlsSource.downloadMediaPlaylist(playlist, source.headers, raw.toPath()) { written, fraction ->
                onProgress?.invoke(written, null, fraction)
            }
            if (!coroutineContext.isActive) throw CancellationException("Download cancelled.")
            require(bytes > 0L) { "The provider sent a playlist without any segments." }
            val ffmpeg = findFfmpeg()
            if (ffmpeg == null) {
                // no remux available: a raw ts/fmp4 is still playable, so keep it rather than fail
                val target = File(destination.parentFile, destination.name.removeSuffix(".mkv") + raw.extension)
                try {
                    Files.move(raw.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(raw.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                produced = target
                if (!coroutineContext.isActive) throw CancellationException("Download cancelled.")
                return finalizeDownload(target, downloadRoot, animeTitle, episode, audio, anime, episodeTitle)
            }
            val remux = ProcessBuilder(
                ffmpeg, "-nostdin", "-y", "-loglevel", "error",
                "-i", raw.absolutePath, "-c", "copy", "-f", "matroska", temporary.absolutePath,
            ).redirectErrorStream(true).start()
            val log = remux.inputStream.bufferedReader().use { it.readText() }
            val exit = remux.waitFor()
            if (!coroutineContext.isActive) throw CancellationException("Download cancelled.")
            if (exit != 0) {
                val rawTarget = File(destination.parentFile, destination.name.removeSuffix(".mkv") + raw.extension)
                logger.warn {
                    "ffmpeg remux failed exit=$exit; preserving downloaded media as ${rawTarget.name}: ${log.takeLast(240)}"
                }
                try {
                    Files.move(raw.toPath(), rawTarget.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(raw.toPath(), rawTarget.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                produced = rawTarget
                if (!coroutineContext.isActive) throw CancellationException("Download cancelled.")
                return finalizeDownload(rawTarget, downloadRoot, animeTitle, episode, audio, anime, episodeTitle)
            }
            require(temporary.isFile && temporary.length() > 0L) { "The stream download produced an empty file." }
            try {
                Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            produced = destination
            if (!coroutineContext.isActive) throw CancellationException("Download cancelled.")
            return finalizeDownload(destination, downloadRoot, animeTitle, episode, audio, anime, episodeTitle)
        } catch (error: Throwable) {
            produced?.let { Files.deleteIfExists(it.toPath()) }
            throw error
        } finally {
            Files.deleteIfExists(raw.toPath())
            File(temporary.absolutePath).delete()
            File("${temporary.absolutePath}.part").delete()
        }
    }

    internal fun isStreamUrl(url: String): Boolean =
        listOf(".m3u8", ".mpd").any { url.contains(it, ignoreCase = true) }

    private fun findFfmpeg(): String? = findTool(if (isWindows()) "ffmpeg.exe" else "ffmpeg")

    private fun findFfprobe(): String? = findTool(if (isWindows()) "ffprobe.exe" else "ffprobe")

    private fun isWindows(): Boolean =
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    private fun findTool(executable: String): String? {
        val windows = isWindows()
        val managedDirectory = System.getProperty("AniLife.ffmpeg.dir")?.takeIf(String::isNotBlank)
            ?: resolveBundledDirectory(Dependency.FFMPEG)?.toString()
            ?: dependencyDirectory().resolve("ffmpeg").toString()
        val directories = if (windows) {
            listOf(managedDirectory)
        } else {
            listOf(managedDirectory) + System.getenv("PATH")?.split(File.pathSeparator).orEmpty()
        }
        return directories.asSequence()
            .map { File(it, executable) }
            .firstOrNull { it.isFile && it.canExecute() }
            ?.absolutePath
    }

    internal fun hasPlayableVideo(file: File): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        val ffprobe = findFfprobe() ?: return true
        val process = ProcessBuilder(
            ffprobe, "-v", "error", "-select_streams", "v:0",
            "-show_entries", "stream=codec_type", "-of", "csv=p=0", file.absolutePath,
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val finished = process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        return finished && process.exitValue() == 0 && output.contains("video")
    }

    internal fun finalizeDownload(
        destination: File,
        downloadRoot: Path,
        animeTitle: String,
        episode: Double,
        audio: String,
        anime: AnimeCard?,
        episodeTitle: String?,
    ): LocalEpisode {
        val stableId = anime?.id ?: (java.util.UUID.nameUUIDFromBytes(animeTitle.trim().lowercase().toByteArray()).mostSignificantBits and Long.MAX_VALUE)
            .coerceAtLeast(1L)
        val resourcesDir = File(destination.parentFile, "Resources")
        Files.createDirectories(resourcesDir.toPath())
        val infoJson = buildString {
            append("{\n")
            append("  \"animeId\": $stableId,\n")
            append("  \"title\": ${JsonPrimitive(animeTitle.trim())},\n")
            append("  \"episode\": $episode,\n")
            append("  \"episodeTitle\": ${JsonPrimitive(episodeTitle ?: "")},\n")
            append("  \"audio\": ${JsonPrimitive(if (audio == "dub") "dub" else "sub")},\n")
            append("  \"fileName\": ${JsonPrimitive(destination.name)},\n")
            append("  \"bytes\": ${Files.size(destination.toPath())},\n")
            append("  \"coverUrl\": ${JsonPrimitive(anime?.cover ?: "")},\n")
            append("  \"bannerUrl\": ${JsonPrimitive(anime?.banner ?: "")}\n")
            append("}\n")
        }
        File(resourcesDir, "info.json").writeText(infoJson)
        updateSavedLib(downloadRoot, anime ?: AnimeCard(id = stableId, title = animeTitle.trim()), episode)
        return LocalEpisode(
            anime = anime ?: AnimeCard(id = stableId, title = animeTitle.trim()),
            episode = episode,
            audio = if (audio == "dub") "dub" else "sub",
            path = destination.toPath(),
            bytes = Files.size(destination.toPath()),
            episodeTitle = episodeTitle?.takeIf(String::isNotBlank),
            updatedAt = System.currentTimeMillis(),
        )
    }

    private fun updateSavedLib(root: Path, anime: AnimeCard, episode: Double) {
        val libFile = root.resolve("saved.lib").toFile()
        try {
            // Read existing entries
            val existingEntries = if (libFile.exists()) {
                val text = libFile.readText().trim()
                if (text.startsWith("[") && text.endsWith("]")) {
                    text.removePrefix("[").removeSuffix("]").split("},{")
                        .map { it.trim().removePrefix("{").removeSuffix("}") }
                        .filter { it.isNotBlank() }
                        .map { "{\n  $it\n}" }
                } else {
                    emptyList()
                }
            } else {
                emptyList()
            }
            // Build entry for this anime
            val entry = """{"id":${anime.id},"title":"${anime.title.replace("\"", "\\\\\"")}","cover":"${anime.cover ?: ""}","banner":"${anime.banner ?: ""}","episodes":$episode}"""
            // Merge: update existing entry or add new
            val merged = existingEntries.filterNot { it.contains("\"id\":${anime.id}") } + entry
            libFile.writeText("[\n  ${merged.joinToString(",\n  ")}\n]")
        } catch (_: Throwable) {
            // Best effort
        }
    }

    private fun safeName(value: String): String = value
        .replace(Regex("[<>:\"/\\\\|?*\\p{Cntrl}]"), "_")
        .trim()
        .trimEnd('.', ' ')
        .take(100)
        .ifBlank { "Anime" }

fun defaultDownloadDirectory(): Path =
    Path.of(System.getProperty("user.home"), "Videos", "AniLife")

fun ensureDownloadDirectory(directory: Path = defaultDownloadDirectory()): Path =
    Files.createDirectories(directory)
}

