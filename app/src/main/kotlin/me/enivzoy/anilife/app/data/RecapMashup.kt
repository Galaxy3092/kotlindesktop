package me.enivzoy.anilife.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Comparator
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.random.Random

internal const val RECAP_SPEED = 3.5
internal const val RECAP_MUSIC_RESOURCE = "/ambience/real-chill-beat.mp3"

internal object RecapMashup {
    private const val TRIM = 90.0
    private const val MOMENT = 10.0

    internal fun preflight() {
        tools()
    }

    private fun tools(): Pair<Path, Path> {
        val runtime = System.getProperty("AniLife.ffmpeg.dir")?.takeIf(String::isNotBlank)?.let(Path::of)
            ?: resolveBundledDirectory(Dependency.FFMPEG)
            ?: dependencyDirectory().toPath().resolve("ffmpeg")
        val extension = if (System.getProperty("os.name").startsWith("Windows", true)) ".exe" else ""
        val ffmpeg = runtime.resolve("ffmpeg$extension")
        val ffprobe = runtime.resolve("ffprobe$extension")
        check(Files.isRegularFile(ffmpeg) && Files.isRegularFile(ffprobe)) { "Managed FFmpeg and ffprobe are not installed in $runtime" }
        return ffmpeg to ffprobe
    }

    suspend fun render(episodes: List<Path>, destination: Path, onProgress: (String) -> Unit): Path = withContext(Dispatchers.IO) {
        require(episodes.isNotEmpty()) { "Select at least one episode" }
        val (ffmpeg, ffprobe) = tools()
        val target = destination.toAbsolutePath().normalize()
        val outputDir = requireNotNull(target.parent) { "Recap destination has no parent: $target" }
        Files.createDirectories(outputDir)
        val work = Files.createTempDirectory(outputDir, ".mashup-")
        val staged = outputDir.resolve(".${target.fileName}.${UUID.randomUUID()}.part")
        try {
            onProgress("Preparing recap")
            val music = work.resolve("music.mp3")
            val resource = RecapMashup::class.java.getResourceAsStream(RECAP_MUSIC_RESOURCE)
                ?: error("Packaged recap music is missing")
            resource.use { Files.copy(it, music) }
            val parts = mutableListOf<Path>()
            episodes.forEachIndexed { index, episode ->
                currentCoroutineContext().ensureActive()
                require(Files.isRegularFile(episode)) { "Episode not found: $episode" }
                onProgress("Inspecting episode ${index + 1} of ${episodes.size}")
                val metadata = runProcess(
                    listOf(ffprobe.toString(), "-v", "error", "-show_entries", "format=duration:stream=codec_type,duration", "-of", "json", episode.toAbsolutePath().toString()),
                    work.resolve("probe.log"),
                )
                val json = Json.parseToJsonElement(metadata).jsonObject
                val duration = json["format"]?.jsonObject?.get("duration")?.jsonPrimitive?.content?.toDoubleOrNull()
                require(duration != null && duration.isFinite() && duration >= 2 * TRIM + 4 * MOMENT) {
                    "Episode must be at least 220 seconds long: $episode"
                }
                val streams = json["streams"]?.jsonArray ?: error("No streams in episode: $episode")
                val video = streams.firstOrNull { it.jsonObject["codec_type"]?.jsonPrimitive?.content == "video" }
                    ?: throw IllegalArgumentException("No video in episode: $episode")
                val videoDuration = video.jsonObject["duration"]?.jsonPrimitive?.content?.toDoubleOrNull()
                require(videoDuration == null || videoDuration >= 2 * TRIM + 4 * MOMENT) { "Episode video must be at least 220 seconds long: $episode" }
                val hasAudio = streams.any { it.jsonObject["codec_type"]?.jsonPrimitive?.content == "audio" }
                val length = minOf(duration, videoDuration ?: duration) - 2 * TRIM
                val moments = List(4) { Random.nextDouble() * (length - 4 * MOMENT) }.sorted()
                    .mapIndexed { i, position -> position + i * MOMENT }
                val segments = mutableListOf<Triple<Double, Double, Boolean>>()
                var cursor = 0.0
                moments.forEach { start ->
                    if (start - cursor > 0.000001) segments.add(Triple(cursor, start, false))
                    segments.add(Triple(start, start + MOMENT, true))
                    cursor = start + MOMENT
                }
                if (length - cursor > 0.000001) segments.add(Triple(cursor, length, false))
                val filters = mutableListOf<String>()
                // Music is one continuous track per episode: each accelerated segment takes the next
                // slice instead of restarting the track at 0:00.
                var musicOffset = 0.0
                segments.forEachIndexed { i, (start, end, normal) ->
                    val a = number(start); val b = number(end)
                    val divisor = if (normal) "1" else RECAP_SPEED.toString()
                    filters.add("[0:v:0]trim=start=$a:end=$b,setpts=(PTS-STARTPTS)/$divisor[v$i]")
                    if (normal) {
                        val source = if (hasAudio) "0:a:0" else "2:a:0"
                        filters.add("[$source]atrim=start=$a:end=$b,asetpts=PTS-STARTPTS,aresample=48000,aformat=sample_fmts=fltp:channel_layouts=stereo,apad=whole_dur=10,atrim=duration=10[a$i]")
                    } else {
                        val segmentSeconds = (end - start) / RECAP_SPEED
                        val segmentDuration = number(segmentSeconds)
                        val offset = number(musicOffset)
                        musicOffset += segmentSeconds
                        filters.add("[1:a:0]atrim=start=$offset:duration=$segmentDuration,asetpts=PTS-STARTPTS,aresample=48000,aformat=sample_fmts=fltp:channel_layouts=stereo[a$i]")
                    }
                }
                val inputs = segments.indices.joinToString("") { "[v$it][a$it]" }
                filters.add("${inputs}concat=n=${segments.size}:v=1:a=1[vcat][acat]")
                filters.add("[vcat]scale=1280:720:force_original_aspect_ratio=decrease,pad=1280:720:(ow-iw)/2:(oh-ih)/2,setsar=1,fps=24,format=yuv420p[vout]")
                filters.add("[acat]aresample=48000[aout]")
                val part = work.resolve("part-$index.mp4")
                val command = mutableListOf(ffmpeg.toString(), "-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-ss", "90", "-t", number(length), "-i", episode.toAbsolutePath().toString(), "-stream_loop", "-1", "-i", music.toString())
                if (!hasAudio) command.addAll(listOf("-f", "lavfi", "-t", number(length), "-i", "anullsrc=r=48000:cl=stereo"))
                command.addAll(listOf("-filter_complex", filters.joinToString(";"), "-map", "[vout]", "-map", "[aout]", "-c:v", "libx264", "-preset", "veryfast", "-c:a", "aac", "-ar", "48000", "-ac", "2", "-movflags", "+faststart", part.toString()))
                onProgress("Rendering episode ${index + 1} of ${episodes.size}")
                runProcess(command, work.resolve("render.log"))
                parts.add(part)
            }
            currentCoroutineContext().ensureActive()
            onProgress("Joining episodes")
            // Fixed, generated relative names avoid concat-demuxer path quoting and injection issues.
            Files.writeString(work.resolve("parts.txt"), parts.joinToString("\n", postfix = "\n") { "file '${it.fileName}'" })
            val joined = work.resolve("joined.mp4")
            runProcess(listOf(ffmpeg.toString(), "-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-f", "concat", "-safe", "1", "-i", work.resolve("parts.txt").toString(), "-c", "copy", "-movflags", "+faststart", joined.toString()), work.resolve("join.log"))
            currentCoroutineContext().ensureActive()
            Files.move(joined, staged, StandardCopyOption.ATOMIC_MOVE)
            deleteTree(work)
            onProgress("Finalizing recap")
            currentCoroutineContext().ensureActive()
            Files.move(staged, target)
            target
        } finally {
            Files.deleteIfExists(staged)
            deleteTree(work)
        }
    }

    private fun deleteTree(path: Path) {
        if (Files.exists(path)) Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
    }

    private fun number(value: Double): String = String.format(Locale.ROOT, "%.6f", value)

    private suspend fun runProcess(command: List<String>, log: Path): String {
        currentCoroutineContext().ensureActive()
        val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) currentCoroutineContext().ensureActive()
            currentCoroutineContext().ensureActive()
            val output = Files.readString(log)
            // Raw tool output can contain local paths and titles, so it is not surfaced to the UI.
            check(process.exitValue() == 0) { "${Path.of(command.first()).fileName} failed (exit ${process.exitValue()})" }
            return output
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor()
            }
        }
    }
}
