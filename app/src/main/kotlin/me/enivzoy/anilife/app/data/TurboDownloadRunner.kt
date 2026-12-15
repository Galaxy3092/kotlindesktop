package me.enivzoy.anilife.app.data

import dev.turbodl.core.DnsMode
import dev.turbodl.core.DownloadRequest
import dev.turbodl.core.ProxyMode
import dev.turbodl.core.TaskProgress
import dev.turbodl.core.TurboClient
import dev.turbodl.core.TurboConfig
import dev.turbodl.core.TurboEvent
import dev.turbodl.plugin.bootstrap.TurboBootstrap
import dev.turbodl.plugin.hls.HlsPlugin
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

private val turboLogger = KotlinLogging.logger("AniLife.downloads.turbo")

internal object TurboDownloadEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _available = MutableStateFlow(true)
    val available: StateFlow<Boolean> = _available.asStateFlow()

    private val bootstrap: TurboBootstrap? by lazy {
        try {
            TurboBootstrap.create(
                config = TurboConfig(
                    maxConnectionsPerTask = 8,
                    maxConcurrentTasks = 5,
                    maxTotalConnections = 48,
                    dynamicSegmentation = true,
                    proxy = ProxyMode.Direct,
                    dns = DnsMode.System,
                    userAgent = "AniLife/1.0",
                    workDir = File(dependencyDirectory(), "download-work"),
                ),
                extraPlugins = listOf(HlsPlugin()),
            )
        } catch (failure: Throwable) {
            if (failure is CancellationException || failure is VirtualMachineError) throw failure
            _available.value = false
            turboLogger.error(failure) { "download engine initialization failed" }
            null
        }
    }

    fun ensureInitialized() {
        bootstrap
    }

    val client: TurboClient
        get() = bootstrap?.client ?: error("Download engine unavailable")

    fun startCollector(block: suspend CoroutineScope.() -> Unit) =
        scope.launch(start = CoroutineStart.UNDISPATCHED, block = block)

    fun connectionsFor(batchSize: Int): Int = if (batchSize >= 24) 12 else 8

    fun noteHlsFallback(jobId: String, reason: String) {
        turboLogger.warn { "hls fell back to the legacy downloader job=$jobId reason=$reason" }
    }
}

internal class TurboDownloadRunner : DownloadRunner {
    override suspend fun run(
        job: DownloadJob,
        url: String,
        headers: Map<String, String>,
        onProgress: (Long, Long?, Float?) -> Unit,
    ): LocalEpisode = withContext(Dispatchers.IO) {
        val cleanUrl = url.trim()
        when {
            DirectMediaDownloader.isDirectMediaUrl(cleanUrl) -> downloadDirect(job, cleanUrl, headers, onProgress)
            HlsSource.looksLikePlaylist(cleanUrl) -> downloadHls(job, cleanUrl, headers, onProgress)
            else -> legacy(job, cleanUrl, headers, onProgress)
        }
    }

    private suspend fun downloadDirect(
        job: DownloadJob,
        url: String,
        headers: Map<String, String>,
        onProgress: (Long, Long?, Float?) -> Unit,
    ): LocalEpisode {
        val root = job.downloadRoot ?: DirectMediaDownloader.defaultDownloadDirectory()
        val destination = DirectMediaDownloader.directDestination(url, job.title, job.episode, job.episodeTitle, root)
        val partial = partialFile(destination)
        val identity = sourceIdentity(url)
        prepareResume(partial, identity)
        val request = DownloadRequest(
            url = url,
            destination = partial,
            headers = headers,
            connectionsOverride = TurboDownloadEngine.connectionsFor(job.batchSize),
            stableKey = stableKey(job, destination.toPath(), identity),
        )
        val file = transfer(request, onProgress)
        try {
            moveReplacing(file, destination)
            Files.deleteIfExists(resumeMarker(partial).toPath())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            throw IllegalStateException(
                failure.message?.takeIf(String::isNotBlank) ?: "The downloaded file could not be moved into place.",
                failure,
            )
        }
        return DirectMediaDownloader.finalizeDownload(
            destination, root, job.title, job.episode, job.audio, job.anime, job.episodeTitle,
        )
    }

    private suspend fun downloadHls(
        job: DownloadJob,
        url: String,
        headers: Map<String, String>,
        onProgress: (Long, Long?, Float?) -> Unit,
    ): LocalEpisode {
        val validated = try {
            HlsSource.validate(url, headers, job.maxHeight)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            TurboDownloadEngine.noteHlsFallback(job.id, failure.message ?: "validation")
            return legacy(job, url, headers, onProgress)
        }
        val playlist = validated.playlist
        if (validated.kind != SourceKind.HlsMedia || playlist == null) {
            TurboDownloadEngine.noteHlsFallback(job.id, "unsupported-${validated.kind}")
            return legacy(job, url, headers, onProgress)
        }
        val root = job.downloadRoot ?: DirectMediaDownloader.defaultDownloadDirectory()
        val destination = DirectMediaDownloader.streamDestination(job.title, job.episode, job.episodeTitle, root)
        val extension = if (playlist.isFragmented) "mp4" else "ts"
        val raw = partialFile(destination, ".part.$extension")
        val identity = sourceIdentity(validated.url)
        prepareResume(raw, identity)
        val request = DownloadRequest(
            url = validated.url,
            destination = raw,
            headers = validated.headers,
            connectionsOverride = TurboDownloadEngine.connectionsFor(job.batchSize),
            stableKey = stableKey(job, destination.toPath(), identity),
        )
        val file = try {
            transfer(request, onProgress).also {
                if (!DirectMediaDownloader.hasPlayableVideo(it)) throw IllegalStateException("The merged playlist is not playable.")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            Files.deleteIfExists(raw.toPath())
            Files.deleteIfExists(resumeMarker(raw).toPath())
            TurboDownloadEngine.noteHlsFallback(job.id, failure.message ?: "transfer")
            return legacy(job, url, headers, onProgress)
        }
        try {
            val remuxed = DirectMediaDownloader.remuxToMatroska(file, destination) &&
                DirectMediaDownloader.hasPlayableVideo(destination)
            val produced = if (remuxed) {
                Files.deleteIfExists(file.toPath())
                destination
            } else {
                Files.deleteIfExists(destination.toPath())
                val rawTarget = File(destination.parentFile, destination.name.removeSuffix(".mkv") + ".$extension")
                moveReplacing(file, rawTarget)
                rawTarget
            }
            Files.deleteIfExists(resumeMarker(raw).toPath())
            return DirectMediaDownloader.finalizeDownload(
                produced, root, job.title, job.episode, job.audio, job.anime, job.episodeTitle,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            TurboDownloadEngine.noteHlsFallback(job.id, failure.message ?: "finalize")
            return legacy(job, url, headers, onProgress)
        }
    }

    private suspend fun transfer(
        request: DownloadRequest,
        onProgress: (Long, Long?, Float?) -> Unit,
    ): File {
        val client = TurboDownloadEngine.client
        val taskId = AtomicLong(-1L)
        val collector = TurboDownloadEngine.startCollector {
            client.events.collect { event ->
                if (event.taskId != taskId.get()) return@collect
                if (event is TurboEvent.Progress) report(event.progress, onProgress)
            }
        }
        try {
            taskId.set(client.submit(request))
            val result = client.await(taskId.get())
            val file = result.getOrElse { failure ->
                if (failure is CancellationException) throw failure
                client.awaitSettled(taskId.get())
                throw failureOf(failure)
            }
            check(file.isFile && file.length() > 0L) { "The video server returned an empty file." }
            return file
        } catch (cancelled: CancellationException) {
            if (taskId.get() > 0L) {
                client.cancel(taskId.get(), deleteOutput = false)
                withContext(NonCancellable) { client.awaitSettled(taskId.get()) }
            }
            throw cancelled
        } finally {
            collector.cancel()
        }
    }

    private fun report(progress: TaskProgress, onProgress: (Long, Long?, Float?) -> Unit) {
        val total = progress.totalBytes.takeIf { it > 0L }
        val fraction = total?.let { downloadProgressFraction(progress.downloadedBytes, it) }
        onProgress(progress.downloadedBytes, total, fraction)
    }

    private fun failureOf(failure: Throwable): Throwable {
        val reason = generateSequence(failure) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
        val status = Regex("""\b([45]\d\d)\b""").find(reason)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (status != null) {
            val kind = HlsSource.sourceFailureFor(status)
            if (kind.retryWithFreshSource) return SourceException(kind, status)
        }
        val message = reason.takeIf(String::isNotBlank)?.take(240)?.let { "The video download failed: $it" }
            ?: "The video download failed."
        return IllegalStateException(message, failure)
    }

    private suspend fun legacy(
        job: DownloadJob,
        url: String,
        headers: Map<String, String>,
        onProgress: (Long, Long?, Float?) -> Unit,
    ): LocalEpisode = DirectMediaDownloader.download(
        url = url,
        animeTitle = job.title,
        episode = job.episode,
        audio = job.audio,
        downloadRoot = job.downloadRoot ?: DirectMediaDownloader.defaultDownloadDirectory(),
        anime = job.anime,
        episodeTitle = job.episodeTitle,
        headers = headers,
        maxHeight = job.maxHeight,
        onProgress = onProgress,
    )

    private fun partialFile(destination: File, suffix: String = ".part"): File =
        File(destination.parentFile, destination.name + suffix)

    private fun resumeMarker(partial: File): File = File(partial.parentFile, partial.name + ".source")

    private fun sourceIdentity(url: String): String = runCatching {
        val uri = URI(url)
        "${uri.scheme?.lowercase(Locale.ROOT)}://${uri.host?.lowercase(Locale.ROOT)}${uri.port.takeIf { it > 0 }?.let { ":$it" }.orEmpty()}${uri.path.orEmpty()}"
    }.getOrElse { url }

    // why: signed tokens rotate between attempts, so only an unchanged host and path may resume
    private fun prepareResume(partial: File, identity: String) {
        val marker = resumeMarker(partial)
        val previous = runCatching { marker.takeIf(File::isFile)?.readText() }.getOrNull()
        if (previous != null && previous != identity && partial.isFile) {
            Files.deleteIfExists(partial.toPath())
        }
        if (previous != identity) {
            marker.parentFile?.let { Files.createDirectories(it.toPath()) }
            marker.writeText(identity)
        }
    }

    private fun moveReplacing(source: File, destination: File) {
        destination.parentFile?.let { Files.createDirectories(it.toPath()) }
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun stableKey(job: DownloadJob, path: Path, identity: String): String {
        val key = localDownloadPathKey(path) + "|" + job.episode + "|" + identity
        return "anilife-" + UUID.nameUUIDFromBytes(key.toByteArray())
    }
}
