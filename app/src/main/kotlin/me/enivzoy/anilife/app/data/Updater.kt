package me.enivzoy.anilife.app.data

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.enivzoy.anilife.core.diagnostics.DiagnosticsPaths
import me.enivzoy.anilife.core.diagnostics.ResourceTracker
import me.enivzoy.anilife.core.model.Update
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

private val logger = KotlinLogging.logger("AniLife.updater")

private const val DEFAULT_MANIFEST_URL =
    "https://github.com/anilifecommunity/kotlindesktop/releases/latest/download/latest.json"

private const val FALLBACK_MANIFEST_URL =
    "https://api.github.com/repos/anilifecommunity/kotlindesktop/releases/latest"

private const val PROGRESS_STEP_PERCENT = 25L
private const val PROGRESS_STEP_BYTES = 10L * 1024L * 1024L
private const val DOWNLOAD_BUFFER_BYTES = 1024 * 1024
private const val PROGRESS_INTERVAL_MS = 100L
private const val PARALLEL_SEGMENTS = 8
private const val PARALLEL_MIN_BYTES = 8L * 1024L * 1024L
private const val MIN_SEGMENT_BYTES = 4L * 1024L * 1024L
private const val INSTALL_SUCCESS = 0
private const val INSTALL_RESTART_REQUIRED = 3010
private const val CANDIDATE_RELEASE_PAGE_SIZE = 100
private const val CANDIDATE_MAX_RELEASE_PAGES = 20

open class UpdateException(message: String) : IOException(message)

class UpdateHttpException(val status: Int) : UpdateException("HTTP $status")

class SizeMismatchException(val expected: Long, val actual: Long) :
    UpdateException("size mismatch: expected $expected bytes, actual $actual")

class ChecksumException(val expected: String, val actual: String) :
    UpdateException("sha256 mismatch: expected $expected, actual $actual")

private class RangeUnsupportedException : IOException("server ignored the byte range request")

internal fun redactForLog(value: String): String {
    val home = System.getProperty("user.home")
    val homeRedacted = if (!home.isNullOrBlank() &&
        (value == home || value.startsWith(home + File.separator))
    ) {
        "~" + value.removePrefix(home)
    } else {
        value
    }
    return if (homeRedacted.startsWith("http://", ignoreCase = true) ||
        homeRedacted.startsWith("https://", ignoreCase = true)
    ) {
        homeRedacted.substringBefore('?')
    } else {
        homeRedacted
    }
}

internal data class UpdateProcess(val executable: String, val arguments: List<String>)

internal fun windowsArgument(value: String): String {
    val result = StringBuilder("\"")
    var slashes = 0
    for (char in value) {
        if (char == '\\') {
            slashes++
        } else {
            repeat(if (char == '"') slashes * 2 + 1 else slashes) { result.append('\\') }
            result.append(char)
            slashes = 0
        }
    }
    repeat(slashes * 2) { result.append('\\') }
    return result.append('"').toString()
}

// Windows Installer rejects quoted switches, although paths must remain quoted.
private fun windowsInstallerArgument(value: String): String = when (value) {
    "/i", "/passive", "/norestart", "/L*V", "/quiet" -> value
    else -> windowsArgument(value)
}

internal fun installerProcess(installer: Path, msiLog: Path?): UpdateProcess =
    if (installer.fileName.toString().endsWith(".msi", ignoreCase = true)) {
        UpdateProcess("msiexec.exe", listOf("/i", installer.toString(), "/passive", "/norestart") +
            (msiLog?.let { listOf("/L*V", it.toString()) } ?: emptyList()))
    } else {
        UpdateProcess(installer.toString(), listOf("/quiet", "/norestart"))
    }

internal fun restartProcess(
    appPath: String?,
    installDir: String?,
    processCommand: String?,
    processArguments: List<String>,
): UpdateProcess {
    val launcher = appPath?.takeIf(String::isNotBlank)
        ?: installDir?.takeIf(String::isNotBlank)?.let { dir ->
            val separator = if ('\\' in dir && '/' !in dir) '\\' else File.separatorChar
            "${dir.trimEnd('/', '\\')}$separator" + "AniLife.exe"
        }
    if (launcher != null) return UpdateProcess(launcher, emptyList())
    return UpdateProcess(processCommand ?: throw UpdateException("could not determine the AniLife executable to restart"), processArguments)
}

internal fun updateJobJson(appPid: Long, installer: UpdateProcess, restart: UpdateProcess, marker: Path): String =
    buildJsonObject {
        put("pid", appPid)
        put("installer", installer.executable)
        put("installerArguments", installer.arguments.joinToString(" ", transform = ::windowsInstallerArgument))
        put("restart", restart.executable)
        put("restartArguments", restart.arguments.joinToString(" ", transform = ::windowsArgument))
        put("workingDirectory", System.getProperty("user.dir"))
        put("marker", marker.toString())
    }.toString()

internal val windowsInstallScript = """
    param([Parameter(Mandatory = ${'$'}true)][string]${'$'}JobFile)
    ${'$'}ErrorActionPreference = 'Stop'
    try {
        ${'$'}job = Get-Content -LiteralPath ${'$'}JobFile -Raw -Encoding UTF8 | ConvertFrom-Json
        ${'$'}previous = Get-Process -Id ${'$'}job.pid -ErrorAction SilentlyContinue
        if (${'$'}null -ne ${'$'}previous) { ${'$'}previous.WaitForExit() }
        ${'$'}code = -1
        try {
            ${'$'}install = Start-Process -FilePath ${'$'}job.installer -ArgumentList ${'$'}job.installerArguments -Wait -PassThru
            ${'$'}code = ${'$'}install.ExitCode
        } catch { ${'$'}code = -1 }
        ${'$'}markerFailed = ${'$'}false
        try { [IO.File]::WriteAllText(${'$'}job.marker, [string]${'$'}code) } catch { ${'$'}markerFailed = ${'$'}true }
        if ([string]::IsNullOrEmpty(${'$'}job.restartArguments)) {
            Start-Process -FilePath ${'$'}job.restart -WorkingDirectory ${'$'}job.workingDirectory
        } else {
            Start-Process -FilePath ${'$'}job.restart -WorkingDirectory ${'$'}job.workingDirectory -ArgumentList ${'$'}job.restartArguments
        }
        if ((${'$'}code -ne 0 -and ${'$'}code -ne 3010) -or ${'$'}markerFailed) {
            Add-Type -AssemblyName System.Windows.Forms
            [System.Windows.Forms.MessageBox]::Show('The update did not complete successfully or its result could not be saved. Check the updater logs and try again.', 'AniLife update') | Out-Null
        }
    } catch {
        Add-Type -AssemblyName System.Windows.Forms
        [System.Windows.Forms.MessageBox]::Show('AniLife could not restart after the update. Please open it manually and check the updater logs.', 'AniLife update') | Out-Null
        exit 1
    } finally {
        Remove-Item -LiteralPath ${'$'}JobFile -Force -ErrorAction SilentlyContinue
        Remove-Item -LiteralPath ${'$'}PSCommandPath -Force -ErrorAction SilentlyContinue
    }
""".trimIndent()

private fun rateLimitMessage(reset: String?): String {
    val retryAt = reset?.toLongOrNull()
        ?.let(Instant::ofEpochSecond)
        ?.let { LocalDateTime.ofInstant(it, ZoneId.systemDefault()) }
        ?.format(DateTimeFormatter.ofPattern("HH:mm:ss"))
    return if (retryAt == null) {
        "GitHub rate limit reached. Retry later."
    } else {
        "GitHub rate limit reached. Retry after $retryAt local time."
    }
}

class Updater(
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build(),
    private val manifestUrl: String = DEFAULT_MANIFEST_URL,
    private val fallbackManifestUrl: String = FALLBACK_MANIFEST_URL,
    private val releasesUrl: String = Updater.RELEASES_URL,
    private val portableInstall: Boolean = isPortableInstall(),
) {
    /**
     * Release-list discovery only applies to the canonical repository. Custom manifest endpoints
     * (self-hosted mirrors or tests) must not silently fall through to GitHub's release list.
     */
    private val releaseListEnabled: Boolean =
        releasesUrl.isNotBlank() &&
            (manifestUrl == DEFAULT_MANIFEST_URL || fallbackManifestUrl == FALLBACK_MANIFEST_URL)

    /** A custom release-list endpoint is allowed even when manifests are overridden (tests/mirrors). */
    private val candidateReleaseListEnabled: Boolean =
        releasesUrl.isNotBlank() && (releaseListEnabled || releasesUrl != RELEASES_URL)

    private val mutableUpdate = MutableStateFlow<Update?>(null)
    val update: StateFlow<Update?> = mutableUpdate.asStateFlow()

    suspend fun check(
        currentVersion: String,
        updateChannel: UpdateChannel = UpdateChannel.RELEASE,
    ): Update? = withContext(Dispatchers.IO) {
        val update = fetchUpdate(currentVersion, updateChannel)
        mutableUpdate.value = update
        update
    }

    fun clear() {
        mutableUpdate.value = null
    }

    suspend fun download(
        update: Update,
        destination: Path,
        onProgress: (Long, Long?) -> Unit = { _, _ -> },
    ): Boolean = withContext(Dispatchers.IO) {
        logger.info { "download start version=${update.version} url=${redactForLog(update.url)}" }
        val uri = httpUri(update.url)
            ?: throw UpdateException("invalid download URL for version ${update.version}")
        if (!isSecureDownloadUrl(update.url)) {
            throw UpdateException("refusing a non-HTTPS update URL for version ${update.version}")
        }
        logger.info { "download expected size=${update.sizeBytes}" }
        val parent = destination.toAbsolutePath().parent
        val temporary = try {
            Files.createDirectories(parent)
            Files.createTempFile(parent, destination.fileName.toString(), ".part")
        } catch (failure: Throwable) {
            logger.error {
                "download temp creation failed ${failure::class.java.simpleName}: ${redactForLog(failure.message.orEmpty())}"
            }
            throw failure
        }
        logger.info { "download temp path=${redactForLog(temporary.toString())}" }

        val started = System.nanoTime()
        val total = update.sizeBytes.takeIf { it > 0L }
        try {
            val copied = fetchToFile(uri, temporary, total, onProgress)
            if (total != null && copied != total) {
                logger.error { "size verification failed expected=$total actual=$copied" }
                throw SizeMismatchException(total, copied)
            }
            if (update.sha256.isBlank()) {
                throw UpdateException("refusing to install version ${update.version} without a sha256 digest")
            }
            val actual = sha256(temporary)
            logger.info { "sha256 expected=${update.sha256} actual=$actual" }
            if (!actual.equals(update.sha256, ignoreCase = true)) {
                logger.error { "sha256 mismatch expected=${update.sha256} actual=$actual" }
                throw ChecksumException(update.sha256, actual)
            }
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING)
            }
            val durationMs = (System.nanoTime() - started) / 1_000_000
            logger.info { "download complete version=${update.version} bytes=$copied durationMs=$durationMs" }
            true
        } finally {
            runCatching { Files.deleteIfExists(temporary) }
        }
    }

    private suspend fun fetchToFile(
        uri: URI,
        target: Path,
        total: Long?,
        onProgress: (Long, Long?) -> Unit,
    ): Long {
        if (total != null && total >= PARALLEL_MIN_BYTES) {
            val attempt = runCatching { fetchSegmented(uri, target, total, onProgress) }
            attempt.getOrNull()?.let { return it }
            val failure = attempt.exceptionOrNull()
            currentCoroutineContext().ensureActive()
            logger.warn {
                "segmented download failed ${failure?.let { it::class.java.simpleName }}; using a single stream"
            }
        }
        return fetchStreamed(uri, target, total, onProgress)
    }

    private fun fetchStreamed(
        uri: URI,
        target: Path,
        total: Long?,
        onProgress: (Long, Long?) -> Unit,
    ): Long {
        val request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(600))
            .header("User-Agent", "AniLife-Updater")
            .header("Accept", "application/octet-stream")
            .header("Accept-Encoding", "identity")
            .GET()
            .build()
        val lease = ResourceTracker.networkOpened(uri.host)
        val response = try {
            http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        } catch (failure: Throwable) {
            lease.close()
            logger.error {
                "download request failed ${failure::class.java.simpleName}: ${redactForLog(failure.message.orEmpty())}"
            }
            throw failure
        }
        val streamBody = lease.track(response.body())
        if (response.statusCode() >= 400) {
            streamBody.close()
            val status = response.statusCode()
            logger.error { "download failed HTTP $status" }
            throw UpdateHttpException(status)
        }
        logger.info { "download response status=${response.statusCode()} host=${response.uri().host}" }
        var copied = 0L
        var lastEmitAt = System.currentTimeMillis()
        var lastStep = Long.MIN_VALUE
        try {
            streamBody.use { input ->
                Files.newOutputStream(target, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { output ->
                    val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmitAt >= PROGRESS_INTERVAL_MS) {
                            lastEmitAt = now
                            onProgress(copied, total)
                        }
                        val step = if (total != null) {
                            copied * 100 / total / PROGRESS_STEP_PERCENT
                        } else {
                            copied / PROGRESS_STEP_BYTES
                        }
                        if (step != lastStep) {
                            lastStep = step
                            if (total != null) {
                                logger.info { "download progress ${copied * 100 / total}% bytes=$copied total=$total" }
                            } else {
                                logger.info { "download progress bytes=$copied" }
                            }
                        }
                    }
                }
            }
            onProgress(copied, total)
            return copied
        } finally {
            streamBody.close()
        }
    }

    private suspend fun fetchSegmented(
        uri: URI,
        target: Path,
        total: Long,
        onProgress: (Long, Long?) -> Unit,
    ): Long = coroutineScope {
        val segments = minOf(PARALLEL_SEGMENTS.toLong(), total / MIN_SEGMENT_BYTES)
            .toInt()
            .coerceAtLeast(2)
        val span = (total + segments - 1) / segments
        val copied = AtomicLong(0)
        val progressLock = Any()
        var lastEmitAt = 0L
        fun emit(force: Boolean) {
            synchronized(progressLock) {
                val now = System.currentTimeMillis()
                if (!force && now - lastEmitAt < PROGRESS_INTERVAL_MS) return
                lastEmitAt = now
                onProgress(copied.get(), total)
            }
        }
        logger.info { "download strategy=segmented segments=$segments total=$total" }
        FileChannel.open(target, StandardOpenOption.WRITE).use { channel ->
            (0 until segments).map { index ->
                async(Dispatchers.IO) {
                    val start = index.toLong() * span
                    if (start >= total) return@async
                    val end = minOf(start + span, total) - 1
                    val expected = end - start + 1
                    val request = HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofSeconds(600))
                        // separate connections so the cdn's per-connection cap is not shared
                        .version(HttpClient.Version.HTTP_1_1)
                        .header("User-Agent", "AniLife-Updater")
                        .header("Accept", "application/octet-stream")
                        .header("Accept-Encoding", "identity")
                        .header("Range", "bytes=$start-$end")
                        .GET()
                        .build()
                    ResourceTracker.networkOpened(uri.host).use { lease ->
                        val response = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
                        lease.track(response.body()).use { input ->
                            if (response.statusCode() != 206) throw RangeUnsupportedException()
                            val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                            var position = start
                            var received = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                val bytes = ByteBuffer.wrap(buffer, 0, read)
                                while (bytes.hasRemaining()) {
                                    val wrote = channel.write(bytes, position)
                                    if (wrote <= 0) throw IOException("positional write stalled at $position")
                                    position += wrote
                                }
                                received += read
                                copied.addAndGet(read.toLong())
                                emit(force = false)
                            }
                            if (received != expected) throw SizeMismatchException(expected, received)
                        }
                    }
                }
            }.awaitAll()
        }
        emit(force = true)
        copied.get()
    }

    private fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun installWindows(installer: Path) {
        val logs = DiagnosticsPaths.logs
        Files.createDirectories(logs)
        Files.createDirectories(updatesDirectory())
        val stagedInstaller = installer.toAbsolutePath()
        if (!Files.isRegularFile(stagedInstaller)) {
            throw UpdateException("downloaded installer is missing: ${redactForLog(stagedInstaller.toString())}")
        }
        val msiLog = logs.resolve("updater-msi.log").takeIf { DiagnosticLogging.active }
        val marker = logs.resolve("updater-result.txt")
        val processInfo = ProcessHandle.current().info()
        val restart = restartProcess(
            System.getProperty("jpackage.app-path"),
            System.getProperty("AniLife.install.dir"),
            processInfo.command().orElse(null),
            processInfo.arguments().orElse(emptyArray()).toList(),
        )
        val appPid = ProcessHandle.current().pid()
        val helper = Files.createTempFile(updatesDirectory(), "run-updater-", ".ps1")
        var job: Path? = null
        try {
            val jobFile = Files.createTempFile(updatesDirectory(), "run-updater-", ".json")
            job = jobFile
            Files.writeString(helper, windowsInstallScript, StandardCharsets.UTF_8)
            Files.writeString(jobFile, updateJobJson(appPid, installerProcess(stagedInstaller, msiLog), restart, marker), StandardCharsets.UTF_8)
            ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden", "-File", helper.toString(), jobFile.toString())
                .directory(updatesDirectory().toFile()).start()
        } catch (failure: Exception) {
            Files.deleteIfExists(helper)
            job?.let { Files.deleteIfExists(it) }
            throw failure
        }
        logger.info {
            "install helper launched path=${redactForLog(helper.toString())} " +
                "app=${redactForLog(restart.executable)} pid=$appPid"
        }
    }

    private suspend fun fetchUpdate(currentVersion: String, updateChannel: UpdateChannel): Update? {
        logger.info { "update check start current=$currentVersion channel=${updateChannel.name}" }
        if (updateChannel == UpdateChannel.CANDIDATE) {
            return fetchCandidateUpdate(currentVersion)
        }
        val failures = mutableListOf<String>()
        val sources = buildList {
            add(manifestUrl)
            if (releaseListEnabled) add(releasesUrl)
            add(fallbackManifestUrl)
        }
        var successfulResponses = 0
        for (url in sources) {
            val safeUrl = redactForLog(url)
            logger.info { "manifest query url=$safeUrl" }
            if (!isSecureDownloadUrl(url)) {
                val detail = "refusing a non-HTTPS manifest endpoint"
                logger.warn { "manifest failure url=$safeUrl $detail" }
                failures += "$safeUrl: $detail"
                continue
            }
            try {
                val uri = URI.create(url)
                val request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(30))
                    .header("User-Agent", "AniLife-Updater")
                    .header("Accept", acceptHeaderFor(uri))
                    .GET()
                    .build()
                val response = ResourceTracker.networkOpened(uri.host).use {
                    http.send(request, HttpResponse.BodyHandlers.ofString())
                }
                val remaining = response.headers().firstValue("X-RateLimit-Remaining").orElse("n/a")
                val reset = response.headers().firstValue("X-RateLimit-Reset").orElse("n/a")
                val status = response.statusCode()
                logger.info {
                    "manifest response url=$safeUrl status=$status " +
                        "ratelimit-remaining=$remaining ratelimit-reset=$reset"
                }
                if (status >= 400) {
                    val detail = if ((status == 403 || status == 429) && remaining == "0") {
                        rateLimitMessage(reset)
                    } else {
                        "HTTP $status"
                    }
                    logger.warn { "manifest failure url=$safeUrl $detail" }
                    failures += "$safeUrl: $detail"
                    continue
                }
                successfulResponses++
                val update = if (url == releasesUrl) {
                    parseReleaseList(response.body(), currentVersion, currentPlatform(), updateChannel, portableInstall)
                } else {
                    parseUpdateManifest(response.body(), currentVersion, currentPlatform(), updateChannel, portable = portableInstall)
                }
                if (update != null) return update
                logger.info { "manifest returned no compatible update url=$safeUrl" }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val detail = "${failure::class.java.simpleName}: ${redactForLog(failure.message.orEmpty())}"
                logger.warn { "manifest failure url=$safeUrl $detail" }
                failures += "$safeUrl: $detail"
            }
        }
        if (successfulResponses == 0) {
            val message = "Update manifest fetch failed: ${failures.joinToString("; ")}"
            logger.error { message }
            throw UpdateException(message)
        }
        logger.info { "update check complete current=$currentVersion no compatible update" }
        return null
    }

    private suspend fun fetchCandidateUpdate(currentVersion: String): Update? {
        if (!candidateReleaseListEnabled) {
            throw UpdateException(
                "Candidate discovery requires the canonical GitHub release list.",
            )
        }
        val pages = fetchCandidateReleasePages()
        logger.info { "candidate release pages fetched=${pages.size}" }
        return parseCandidateReleases(pages, currentVersion, currentPlatform(), portableInstall)
    }

    private suspend fun fetchCandidateReleasePages(): List<String> {
        val pages = mutableListOf<String>()
        var page = 1
        while (page <= CANDIDATE_MAX_RELEASE_PAGES) {
            val url = releasePageUrl(releasesUrl, page)
            val safeUrl = redactForLog(url)
            logger.info { "candidate release page=$page url=$safeUrl" }
            if (!isSecureDownloadUrl(url)) {
                throw UpdateException("refusing a non-HTTPS candidate release endpoint")
            }
            val uri = URI.create(url)
            val request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(30))
                .header("User-Agent", "AniLife-Updater")
                .header("Accept", "application/vnd.github+json")
                .GET()
                .build()
            val response = try {
                ResourceTracker.networkOpened(uri.host).use {
                    http.send(request, HttpResponse.BodyHandlers.ofString())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                throw UpdateException(
                    "Candidate release page $page failed: " +
                        "${failure::class.java.simpleName}: ${redactForLog(failure.message.orEmpty())}",
                )
            }
            val status = response.statusCode()
            val remaining = response.headers().firstValue("X-RateLimit-Remaining").orElse("n/a")
            val reset = response.headers().firstValue("X-RateLimit-Reset").orElse("n/a")
            logger.info {
                "candidate release page=$page status=$status " +
                    "ratelimit-remaining=$remaining ratelimit-reset=$reset"
            }
            if (status == 403 || status == 429) {
                throw UpdateException(
                    if (remaining == "0") rateLimitMessage(reset) else "GitHub releases request failed (HTTP $status).",
                )
            }
            if (status >= 400) {
                throw UpdateException("GitHub releases page $page failed (HTTP $status).")
            }
            val body = response.body()
            pages += body
            val count = runCatching {
                (Json.parseToJsonElement(body) as? JsonArray)?.size ?: 0
            }.getOrDefault(0)
            logger.info { "candidate release page=$page releases=$count" }
            if (count < CANDIDATE_RELEASE_PAGE_SIZE) break
            page++
        }
        if (page > CANDIDATE_MAX_RELEASE_PAGES) {
            logger.warn {
                "candidate release pagination stopped at $CANDIDATE_MAX_RELEASE_PAGES pages; " +
                    "older releases were not inspected"
            }
        }
        return pages
    }

    companion object {
        const val FALLBACK_VERSION = "1.0.0"
        const val UPDATES_DIRECTORY = "updates"
        const val RELEASES_URL =
            "https://api.github.com/repos/anilifecommunity/kotlindesktop/releases?per_page=30"

        fun logFile(): Path = DiagnosticsPaths.logs.resolve("updater.log")

        fun reportPreviousInstall() = reportPreviousInstall(DiagnosticsPaths.logs.resolve("updater-result.txt"))

        internal fun reportPreviousInstall(marker: Path) {
            if (!Files.isRegularFile(marker)) return
            val code = runCatching { Files.readString(marker, StandardCharsets.UTF_8).trim() }
                .getOrNull()
                ?.toIntOrNull()
            if (code == null) {
                logger.warn { "previous installer exit code unreadable path=${redactForLog(marker.toString())}" }
            } else {
                val message = "previous installer exit code $code"
                if (code == INSTALL_SUCCESS || code == INSTALL_RESTART_REQUIRED) {
                    logger.info { message }
                } else {
                    logger.warn { message }
                }
            }
            runCatching { Files.deleteIfExists(marker) }.onFailure { failure ->
                logger.warn {
                    "updater result marker not deleted ${failure::class.java.simpleName}: " +
                        redactForLog(failure.message.orEmpty())
                }
            }
        }

        fun currentVersion(): String {
            val stream = Updater::class.java.classLoader.getResourceAsStream("version/version.properties")
            val value = stream?.bufferedReader()?.readText()?.trim()?.substringAfter('=')?.takeIf(String::isNotBlank)
            return value ?: FALLBACK_VERSION
        }

        fun updatesDirectory(): Path {
            val base = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
                ?.let { Path.of(it) }
                ?: Path.of(System.getProperty("user.home"), ".local", "share")
            return base.resolve("AniLifeUpdater").resolve(UPDATES_DIRECTORY)
        }

        /**
         * Legacy accessor kept for backward compatibility. Do not use for upgrade decisions;
         * [AppVersion] carries the suffix. Bare partial versions ("2.0") are padded to a triple.
         */
        fun parseVersion(version: String): List<Int> =
            parseAppVersion(version)?.let { listOf(it.major, it.minor, it.patch) }
                ?: legacyNumericVersion(version)
                ?: listOf(0)

        fun isNewer(candidate: String, current: String): Boolean {
            val left = parseAppVersion(candidate)
            val right = parseAppVersion(current)
            if (left != null && right != null) return left.isNewerThan(right)
            // Legacy tolerance for short, suffix-less versions such as "2.0" used by old manifests.
            // Anything carrying an unknown/partial suffix stays unparseable and never counts newer.
            val legacyLeft = legacyNumericVersion(candidate) ?: return false
            val legacyRight = legacyNumericVersion(current) ?: return false
            return compareTriples(legacyLeft, legacyRight) > 0
        }
    }
}

internal fun isPortableInstall(
    installDir: String? = System.getProperty("AniLife.install.dir"),
    appPath: String? = System.getProperty("jpackage.app-path"),
): Boolean {
    val path = installDir?.takeIf(String::isNotBlank)
        ?: appPath?.takeIf(String::isNotBlank)?.let(::parentPath)
    return path?.contains("AniLifePortableApp", ignoreCase = true) == true
}

private fun parentPath(value: String): String {
    val separator = maxOf(value.lastIndexOf('/'), value.lastIndexOf('\\'))
    return if (separator < 0) value else value.substring(0, separator)
}

private fun releasePageUrl(base: String, page: Int): String {
    val uri = URI.create(base)
    val query = uri.rawQuery.orEmpty().split('&')
        .filter { it.isNotBlank() && !it.startsWith("page=") && !it.startsWith("per_page=") }
        .toMutableList()
    query += "per_page=$CANDIDATE_RELEASE_PAGE_SIZE"
    query += "page=$page"
    return URI(uri.scheme, uri.authority, uri.path, query.joinToString("&"), null).toASCIIString()
}

/** Bare `1`, `1.2` or `1.2.3` padded to a triple; null when the string is anything else. */
private val LEGACY_NUMERIC_VERSION = Regex("""^\d+(?:\.\d+){0,2}$""")

private fun legacyNumericVersion(version: String): List<Int>? {
    val trimmed = version.trim()
    if (!LEGACY_NUMERIC_VERSION.matches(trimmed)) return null
    val parts = trimmed.split('.').map { it.toIntOrNull() ?: return null }
    return List(3) { parts.getOrElse(it) { 0 } }
}

private fun compareTriples(left: List<Int>, right: List<Int>): Int {
    val size = maxOf(left.size, right.size)
    for (index in 0 until size) {
        val a = left.getOrElse(index) { 0 }
        val b = right.getOrElse(index) { 0 }
        if (a != b) return a.compareTo(b)
    }
    return 0
}

internal fun parseUpdateManifest(
    body: String,
    currentVersion: String,
    platform: String,
    updateChannel: UpdateChannel = UpdateChannel.RELEASE,
    requireNewer: Boolean = true,
    portable: Boolean = false,
): Update? {
    val json = Json { ignoreUnknownKeys = true }
    val root = json.parseToJsonElement(body) as? JsonObject ?: return null
    val tagName = root.string("tag_name")?.trim()?.takeIf { it.isNotEmpty() }
    val declaredVersion = root.string("version")?.trim()?.takeIf { it.isNotEmpty() }
    val candidate = if (declaredVersion != null) {
        parseAppVersion(declaredVersion)
    } else {
        tagName?.let(::parseReleaseTag)
    } ?: return null
    val version = candidate.normalized()
    if (tagName != null && declaredVersion != null) {
        val tagVersion = parseReleaseTag(tagName) ?: return null
        if (tagVersion.normalized() != version) {
            logger.warn { "manifest tag/version mismatch tag=$tagName version=$declaredVersion" }
            return null
        }
    }
    val current = parseAppVersion(currentVersion) ?: ZERO_APP_VERSION
    if (requireNewer && !isUpdateAllowed(current, candidate, updateChannel)) return null
    val declaredChannel = root.string("channel")?.trim()?.lowercase()
    if (declaredChannel != null) {
        val suffixChannel = candidate.channel.name.lowercase()
        if (declaredChannel != suffixChannel && declaredChannel != "pre-release") {
            logger.warn {
                "manifest channel mismatch version=$version declared=$declaredChannel suffix=$suffixChannel"
            }
        }
    }

    val isReleasePayload = tagName != null
    val assets = (root["assets"] as? JsonArray)
        ?.mapNotNull { it as? JsonObject }
        .orEmpty()

    fun assetUrl(asset: JsonObject): String? =
        asset.string("browser_download_url") ?: asset.string("url")

    fun JsonObject.isUsableAsset(): Boolean {
        val name = string("name")
        if (name != null) {
            // An asset filename must name exactly this release version, not just contain it:
            // "anilife-1.1.10.base.msi" must not satisfy version 1.1.1.
            if (!assetNameNamesVersion(name, version)) return false
        } else if (isReleasePayload) {
            return false
        }
        val url = assetUrl(this) ?: return true
        return urlMatchesReleaseTag(url, tagName)
    }

    val platformAsset = assets.firstOrNull {
        val name = it.string("name").orEmpty()
        val portableNamed = name.contains("portable", ignoreCase = true)
        it.string("platform").equals(platform, ignoreCase = true) &&
            (if (portable) portableNamed else !portableNamed || name.isBlank()) &&
            it.isUsableAsset()
    }
    val releaseAsset = if (isReleasePayload) {
        val suffixes = if (portable) {
            listOf(".portable.msi", "#portable.msi", ".portable.exe", "#portable.exe")
        } else {
            listOf(".base.msi", "#base.msi", ".base.exe", "#base.exe")
        }
        suffixes.firstNotNullOfOrNull { suffix ->
            assets.firstOrNull {
                it.string("name").orEmpty().endsWith(suffix, ignoreCase = true) && it.isUsableAsset()
            }
        }
    } else {
        null
    }
    val asset = platformAsset ?: releaseAsset
    // A GitHub release object carries its own `url`, which is the API JSON endpoint, not a
    // download. The selected asset's URL is authoritative; root-level URLs are a fallback for
    // hand-written manifests and must also be real download links.
    val url = asset?.let { assetUrl(it) }?.takeIf(::isDownloadableUrl)
        ?: sequenceOf(root.string("url"), root.string("assetUrl"))
            .filterNotNull()
            .firstOrNull { it.isNotBlank() && isDownloadableUrl(it) }
        ?: return null
    if (!urlMatchesReleaseTag(url, tagName)) return null
    val downloadUrl = normalizeAssetUrl(url) ?: return null
    return Update(
        version = version,
        changelog = root.string("releaseNotes") ?: root.string("changelog") ?: root.string("body") ?: "",
        url = downloadUrl,
        sizeBytes = root.long("sizeBytes") ?: root.long("size") ?: asset?.long("sizeBytes")
            ?: asset?.long("size") ?: 0L,
        sha256 = root.string("sha256") ?: root.string("checksum")
            ?: asset?.string("sha256")
            ?: asset?.string("digest")?.removePrefix("sha256:")
            ?: "",
        publishedAt = root.long("releasedAt")
            ?: root.string("published_at")?.let { runCatching { Instant.parse(it).epochSecond }.getOrNull() }
            ?: 0L,
    )
}

/**
 * Picks the best compatible release from a GitHub release-list JSON array. Each release is parsed
 * with the same rules as a single manifest, then the highest allowed version wins.
 */
internal fun parseReleaseList(
    body: String,
    currentVersion: String,
    platform: String,
    updateChannel: UpdateChannel = UpdateChannel.RELEASE,
    portable: Boolean = false,
): Update? {
    if (updateChannel == UpdateChannel.CANDIDATE) return null
    val json = Json { ignoreUnknownKeys = true }
    val releases = json.parseToJsonElement(body) as? JsonArray ?: return null
    val current = parseAppVersion(currentVersion) ?: ZERO_APP_VERSION
    var bestVersion: AppVersion? = null
    var bestUpdate: Update? = null
    for (element in releases) {
        val release = element as? JsonObject ?: continue
        val candidate = parseReleaseTag(release.string("tag_name")) ?: continue
        if (!isUpdateAllowed(current, candidate, updateChannel)) continue
        val best = bestVersion
        if (best != null && !candidate.isNewerThan(best)) continue
        val update = parseUpdateManifest(
            release.toString(),
            currentVersion,
            platform,
            updateChannel,
            portable = portable,
        ) ?: continue
        bestVersion = candidate
        bestUpdate = update
    }
    return bestUpdate
}

/**
 * Candidate discovery: find the release whose tag exactly identifies the installed build, then
 * select the newest release published strictly after that release, regardless of channel suffix.
 * Publication chronology is authoritative; semantic version ordering is deliberately not used.
 */
internal fun parseCandidateReleases(
    pages: List<String>,
    currentVersion: String,
    platform: String,
    portable: Boolean = false,
): Update? {
    val json = Json { ignoreUnknownKeys = true }
    val releases = pages.flatMap { page ->
        runCatching { json.parseToJsonElement(page) as? JsonArray }.getOrNull()
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()
    }
    val current = parseReleaseTag(currentVersion)
        ?: throw UpdateException("Candidate discovery cannot parse installed version '$currentVersion'.")

    val records = releases.mapIndexedNotNull { index, release ->
        val tag = release.string("tag_name")?.trim()?.takeIf { it.isNotEmpty() }
        if (tag == null) {
            logger.warn { "candidate skipped release without a tag" }
            return@mapIndexedNotNull null
        }
        val version = parseReleaseTag(tag)
        if (version == null) {
            logger.warn { "candidate skipped unsupported tag=$tag" }
            return@mapIndexedNotNull null
        }
        CandidateRelease(
            tag = tag,
            version = version,
            publishedAt = release.publishedAtEpochSeconds() ?: 0L,
            json = release,
            order = index,
        )
    }

    val exactKey = current.normalized()
    val exactMatches = records.filter { it.version.normalized() == exactKey }
    val aliasMatches = records.filter { sameReleaseIdentity(current, it.version) }
    val baseline = exactMatches.firstOrNull { it.json.boolean("draft") != true && it.publishedAt > 0L }
        ?: exactMatches.firstOrNull()
        ?: aliasMatches.firstOrNull { it.json.boolean("draft") != true && it.publishedAt > 0L }
        ?: aliasMatches.firstOrNull()
        ?: throw UpdateException(
            "Candidate discovery could not find the GitHub release for installed version " +
                "$currentVersion. Use another channel or install a released build.",
        )
    if (baseline.json.boolean("draft") == true) {
        throw UpdateException(
            "Candidate discovery found installed release ${baseline.tag} only as a draft; " +
                "a published baseline is required.",
        )
    }
    if (baseline.publishedAt <= 0L) {
        throw UpdateException(
            "Candidate discovery could not read the publication date for installed release ${baseline.tag}.",
        )
    }
    logger.info {
        "candidate baseline tag=${baseline.tag} publishedAt=${baseline.publishedAt} " +
            "iso=${isoInstant(baseline.publishedAt)}"
    }

    val eligible = records.filter { release ->
        when {
            release.json.boolean("draft") == true -> {
                logger.info { "candidate skipped draft tag=${release.tag}" }
                false
            }
            release.publishedAt <= 0L -> {
                logger.info { "candidate skipped unpublished tag=${release.tag}" }
                false
            }
            release.publishedAt <= baseline.publishedAt -> {
                logger.info {
                    "candidate skipped tag=${release.tag} reason=not-after-baseline " +
                        "publishedAt=${release.publishedAt} iso=${isoInstant(release.publishedAt)}"
                }
                false
            }
            // A backport published later must not be offered as an upgrade: jpackage blocks the
            // downgrade and the install fails, and older code must not run on newer profile data.
            !release.version.isNewerThan(current) -> {
                logger.info {
                    "candidate skipped tag=${release.tag} reason=not-newer-version " +
                        "current=${current.normalized()}"
                }
                false
            }
            else -> true
        }
    }.sortedWith(compareBy<CandidateRelease> { it.publishedAt }.thenBy { it.order })

    logger.info { "candidate releases total=${records.size} afterBaseline=${eligible.size}" }
    eligible.forEach { release ->
        logger.info {
            "candidate eligible tag=${release.tag} publishedAt=${release.publishedAt} " +
                "iso=${isoInstant(release.publishedAt)}"
        }
    }
    if (eligible.isEmpty()) {
        logger.info { "candidate no releases published after ${baseline.tag}" }
        return null
    }

    for (release in eligible.sortedWith(
        compareByDescending<CandidateRelease> { it.publishedAt }.thenBy { it.order },
    )) {
        val update = parseUpdateManifest(
            body = release.json.toString(),
            currentVersion = currentVersion,
            platform = platform,
            updateChannel = UpdateChannel.CANDIDATE,
            requireNewer = false,
            portable = portable,
        )
        if (update != null) {
            logger.info {
                "candidate selected tag=${release.tag} version=${update.version} " +
                    "url=${redactForLog(update.url)} size=${update.sizeBytes}"
            }
            return update
        }
        logger.warn {
            "candidate skipped tag=${release.tag}: no compatible " +
                (if (portable) "portable" else "standard") + " installer asset"
        }
    }
    logger.info { "candidate no release after ${baseline.tag} has a compatible installer" }
    return null
}

internal data class CandidateRelease(
    val tag: String,
    val version: AppVersion,
    val publishedAt: Long,
    val json: JsonObject,
    val order: Int,
)

private fun sameReleaseIdentity(current: AppVersion, candidate: AppVersion): Boolean {
    if (current.normalized() == candidate.normalized()) return true
    val currentAlias = current.suffix == null || current.suffix == ReleaseSuffix.RELEASE
    val candidateAlias = candidate.suffix == null || candidate.suffix == ReleaseSuffix.RELEASE
    return currentAlias && candidateAlias &&
        current.major == candidate.major &&
        current.minor == candidate.minor &&
        current.patch == candidate.patch
}

private fun JsonObject.publishedAtEpochSeconds(): Long? =
    string("published_at")?.let { runCatching { Instant.parse(it).epochSecond }.getOrNull() }

private fun isoInstant(epochSeconds: Long): String =
    runCatching { Instant.ofEpochSecond(epochSeconds).toString() }.getOrDefault("unknown")

/**
 * True for an http(s) URL that serves file bytes. GitHub's REST release/asset endpoints return
 * JSON metadata, so they are never valid download targets for the updater.
 */
private fun isDownloadableUrl(value: String): Boolean {
    val uri = httpUri(value) ?: return false
    if (!isSecureDownloadUrl(value)) return false
    if (uri.host.equals("api.github.com", ignoreCase = true)) {
        val path = uri.path.orEmpty().trimEnd('/')
        if (GITHUB_RELEASE_API_PATH.matches(path)) return false
    }
    return true
}

/**
 * Release artifacts must travel over HTTPS. Plain HTTP is tolerated only for loopback hosts so
 * local test servers and explicit development builds keep working.
 */
private fun isSecureDownloadUrl(value: String): Boolean {
    val uri = httpUri(value) ?: return false
    val scheme = uri.scheme.orEmpty().lowercase()
    if (scheme == "https") return true
    if (scheme != "http") return false
    val host = uri.host.orEmpty()
    return host.equals("localhost", ignoreCase = true) ||
        host == "127.0.0.1" ||
        host == "::1" ||
        host == "[::1]"
}

/** `/repos/<owner>/<repo>/releases`, `.../latest`, `.../<id>` and `.../assets/<id>`. */
private val GITHUB_RELEASE_API_PATH =
    Regex("""^/repos/[^/]+/[^/]+/releases(?:/(?:latest|\d+|assets/\d+))?$""")

/**
 * True when [name] carries the exact version token, e.g. `anilife-1.1.1-HOTFIX.base.msi` for
 * `1.1.1-HOTFIX` or `anilife-1.0.3#base.exe` for `1.0.3`. A longer version that merely starts with
 * the candidate (`1.1.10` vs `1.1.1`) does not match.
 */
private fun assetNameNamesVersion(name: String, version: String): Boolean {
    val stem = "anilife-$version"
    val index = name.indexOf(stem, ignoreCase = true)
    if (index < 0) return false
    val end = index + stem.length
    return end == name.length || !name[end].isLetterOrDigit()
}

/**
 * Rejects an asset URL whose `.../releases/download/<segment>/...` segment disagrees with the
 * release tag. Applies only to github.com URLs on payloads that carry a tag.
 */
private fun urlMatchesReleaseTag(url: String, tag: String?): Boolean {
    if (tag == null) return true
    val uri = httpUri(url) ?: return false
    if (!uri.host.equals("github.com", ignoreCase = true)) return true
    val marker = "/releases/download/"
    val path = uri.path.orEmpty()
    val index = path.indexOf(marker)
    if (index < 0) return true
    val segment = path.substring(index + marker.length).substringBefore('/')
    return segment.isNotEmpty() && segment == tag
}

private fun currentPlatform(): String = when {
    System.getProperty("os.name").orEmpty().contains("windows", ignoreCase = true) -> "windows"
    System.getProperty("os.name").orEmpty().contains("mac", ignoreCase = true) -> "macos"
    else -> "linux"
}

private fun acceptHeaderFor(uri: URI): String =
    if (uri.host.equals("api.github.com", ignoreCase = true)) {
        "application/vnd.github+json"
    } else {
        "application/json"
    }

private fun httpUri(url: String): URI? = runCatching { URI.create(url) }
    .getOrNull()
    ?.takeIf { uri ->
        uri.isAbsolute &&
            (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true)) &&
            !uri.host.isNullOrBlank()
    }

private fun normalizeAssetUrl(url: String): String? {
    val uri = httpUri(url) ?: return null
    if (!uri.host.equals("github.com", ignoreCase = true) ||
        !uri.path.contains("/releases/download/") ||
        !uri.path.contains("/dist/") ||
        uri.rawFragment.isNullOrBlank()
    ) {
        return uri.toASCIIString()
    }

    val path = "${uri.path.substringBeforeLast("/dist/")}/${uri.path.substringAfterLast('/')}.${uri.rawFragment}"
    return runCatching { URI(uri.scheme, uri.authority, path, uri.query, null).toASCIIString() }.getOrNull()
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
private fun JsonObject.boolean(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()
