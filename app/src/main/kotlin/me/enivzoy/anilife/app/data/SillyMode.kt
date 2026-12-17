package me.enivzoy.anilife.app.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.enivzoy.anilife.mpv.Mpv
import me.enivzoy.anilife.mpv.Event
import me.enivzoy.anilife.mpv.EndReason
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.coroutines.coroutineContext
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

object SillyMode {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private class Session {
        var job: Job? = null
        var process: Process? = null
        var player: Mpv? = null
    }
    private var session: Session? = null
    private var videoPlaying = false
    private var audioAllowed = true
    private var resumeJob: Job? = null

    fun start() = synchronized(lock) {
        if (session != null) return@synchronized
        val current = Session()
        session = current
        current.job = scope.launch {
            try {
                play(current)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                logger.warn(failure) { "silly mode: no soundtrack today. the disco dances on." }
            } finally {
                synchronized(lock) { if (session === current) session = null }
            }
        }
    }

    fun stop() = synchronized(lock) {
        resumeJob?.cancel()
        resumeJob = null
        val current = session ?: return@synchronized
        session = null
        runCatching { current.player?.pause() }
        current.job?.cancel()
        current.process?.descendants()?.use { children -> children.forEach { it.destroyForcibly() } }
        current.process?.destroyForcibly()
    }

    fun pause() = synchronized(lock) {
        videoPlaying = true
        audioAllowed = false
        resumeJob?.cancel()
        resumeJob = null
        if (session?.player != null) logger.info { "silly audio paused for video" }
        runCatching { session?.player?.setPaused(true) }
    }

    fun resume() = synchronized(lock) {
        videoPlaying = false
        audioAllowed = true
        resumeJob?.cancel()
        resumeJob = null
        if (session?.player != null) logger.info { "silly audio resumed" }
        runCatching { session?.player?.play() }
    }

    fun paused(paused: Boolean) = synchronized(lock) {
        if (!videoPlaying) return@synchronized
        resumeJob?.cancel()
        resumeJob = null
        if (!paused) {
            audioAllowed = false
            runCatching { session?.player?.setPaused(true) }
            return@synchronized
        }
        val current = session
        resumeJob = scope.launch {
            delay(5_000)
            synchronized(lock) {
                if (videoPlaying && session === current) {
                    audioAllowed = true
                    logger.info { "silly audio back after pause" }
                    runCatching { current?.player?.play() }
                }
            }
        }
    }

    private suspend fun play(current: Session) {
        val appData = System.getenv("LOCALAPPDATA")?.takeIf(String::isNotBlank)?.let(::File)
            ?: System.getenv("APPDATA")?.takeIf(String::isNotBlank)?.let(::File)
            ?: File(System.getProperty("user.home"))
        val root = File(appData, "AniLife")
        val available = discoTracks.toMutableList()
        while (available.isNotEmpty()) {
            coroutineContext.ensureActive()
            val track = pickDiscoTrack(available)
            val file = discoTrackFile(root, track)
            try {
                if (!file.isFile || file.length() == 0L) {
                    val ytDlp = YtDlp.executable()
                    coroutineContext.ensureActive()
                    downloadTrack(current, ytDlp, file, track)
                }
                coroutineContext.ensureActive()
                val mpv = Mpv(initialOptions = discoPlayerOptions(track))
                try {
                    val ended = CompletableDeferred<Event.EndFile>()
                    mpv.startEvents { event ->
                        if (event is Event.EndFile) ended.complete(event)
                    }
                    synchronized(lock) {
                        if (session !== current) throw CancellationException("Disco mode stopped")
                        current.player = mpv
                        mpv.loadfile(file.absolutePath)
                        if (audioAllowed) mpv.play()
                    }
                    logger.info { "silly audio playing track=${track.videoId} start=${track.startSeconds}s choices=${available.size}" }
                    val event = ended.await()
                    check(event.reason == EndReason.EOF) { event.error ?: "Soundtrack stopped: ${event.reason}" }
                } finally {
                    synchronized(lock) { if (current.player === mpv) current.player = null }
                    withContext(NonCancellable + Dispatchers.IO) { runCatching { mpv.shutdown() } }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                available.remove(track)
                logger.warn(failure) { "silly audio unavailable track=${track.videoId}; trying remaining tracks" }
            }
        }
        logger.warn { "silly mode: none of the soundtracks could play. the disco dances on." }
    }

    private suspend fun downloadTrack(current: Session, ytDlp: File, target: File, track: DiscoTrack) {
        target.parentFile.mkdirs()
        val temporary = Files.createTempDirectory(target.parentFile.toPath(), "download-").toFile()
        try {
            val file = File(temporary, target.name)
            val directory = System.getProperty("AniLife.ffmpeg.dir")?.takeIf(String::isNotBlank)?.let(::File)
                ?: resolveBundledDirectory(Dependency.FFMPEG)?.toFile()
                ?: File(dependencyDirectory(), "ffmpeg")
            val ffmpeg = File(directory, if (System.getProperty("os.name").startsWith("Windows", true)) "ffmpeg.exe" else "ffmpeg")
            val command = discoDownloadCommand(ytDlp, ffmpeg.takeIf(File::isFile), file, track)
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            val output = StringBuilder()
            try {
                synchronized(lock) {
                    if (session !== current) throw CancellationException("Disco mode stopped")
                    current.process = process
                }
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        output.append(line.takeLast(2_000)).append('\n')
                        if (output.length > 8_000) output.delete(0, output.length - 4_000)
                    }
                }
                val code = process.waitFor()
                coroutineContext.ensureActive()
                check(code == 0 && file.isFile && file.length() > 0L) { "YouTube audio download failed (exit $code): ${output.takeLast(500)}" }
                Files.move(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (process.isAlive) {
                        process.destroyForcibly()
                        process.waitFor()
                    }
                }
                synchronized(lock) { if (current.process === process) current.process = null }
            }
        } finally {
            temporary.deleteRecursively()
        }
    }

    internal suspend fun recapYtDlp(): File = YtDlp.executable()
}
