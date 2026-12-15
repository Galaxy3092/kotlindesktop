package me.enivzoy.anilife.app.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material3.Slider
import me.enivzoy.anilife.app.data.ContinueStoreInstance
import me.enivzoy.anilife.app.data.HolidaySchedule
import me.enivzoy.anilife.app.data.AnimeEpisode
import me.enivzoy.anilife.app.data.AnimeVideoSource
import me.enivzoy.anilife.app.data.isLikelyPlayableStream
import me.enivzoy.anilife.app.data.AnimeSubtitleSource
import me.enivzoy.anilife.app.data.AppSettings
import me.enivzoy.anilife.app.data.DiscordPlaybackInfo
import me.enivzoy.anilife.app.data.Presence
import me.enivzoy.anilife.app.data.PlayerAction
import me.enivzoy.anilife.app.data.ScreenshotSaver
import me.enivzoy.anilife.app.data.AniListSync
import me.enivzoy.anilife.app.data.MyAnimeListSync
import me.enivzoy.anilife.app.player.MpvPlaybackEngine
import me.enivzoy.anilife.app.player.PlayerAudioChoice
import me.enivzoy.anilife.app.player.WakeLock
import me.enivzoy.anilife.app.player.buildAudioChoices
import me.enivzoy.anilife.app.ui.appTween
import me.enivzoy.anilife.core.model.AnimeCard
import me.enivzoy.anilife.core.model.AnimeDetail
import me.enivzoy.anilife.core.model.SkipTimes
import me.enivzoy.anilife.core.model.Window
import me.enivzoy.anilife.core.net.AniSkipClient
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.awt.Point
import java.awt.Toolkit
import java.awt.image.BufferedImage

private val HiddenPlayerCursor: PointerIcon by lazy {
    runCatching {
        val image = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
        PointerIcon(Toolkit.getDefaultToolkit().createCustomCursor(image, Point(0, 0), "hidden-player-cursor"))
    }.getOrDefault(PointerIcon.Default)
}

private suspend fun awaitFile(file: java.nio.file.Path): Boolean {
    repeat(60) {
        if (runCatching { java.nio.file.Files.size(file) > 0L }.getOrDefault(false)) return true
        delay(50)
    }
    return false
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun PlayerScreen(
    title: String,
    showTitle: String = title,
    url: String? = null,
    headers: Map<String, String> = emptyMap(),
    audioUrl: String? = null,
    episode: Double? = null,
    episodeTitle: String? = null,
    durationMinutes: Int? = null,
    episodes: List<Double> = emptyList(),
    episodeTitles: Map<Double, String> = emptyMap(),
    episodeThumbnails: Map<Double, String> = emptyMap(),
    alternatives: List<AnimeVideoSource> = emptyList(),
    audioResolving: Boolean = false,
    audioError: String? = null,
    audioTrack: String = "Sub",
    searchSession: Long = 0L,
    providerStatus: String? = null,
    playbackNotice: String? = null,
    canFindMore: Boolean = false,
    onFindMore: suspend ((Int, Int) -> Unit) -> Triple<List<AnimeVideoSource>, Int, Int> = { Triple(emptyList(), 0, 0) },
    onMoreSources: (List<AnimeVideoSource>, Set<String>?) -> Boolean = { _, _ -> false },
    detail: AnimeDetail? = null,
    settings: AppSettings = AppSettings(),
    continueStore: me.enivzoy.anilife.app.data.ContinueStore = ContinueStoreInstance,
    privatePlayback: Boolean = false,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit = {},
    isFullscreen: Boolean = true,
    isPipMode: Boolean = false,
    onTogglePip: () -> Unit = {},
    onClosePip: () -> Unit = {},
    onToggleFullscreen: () -> Unit = {},
    onSourceSelect: (AnimeVideoSource) -> Unit = {},
    onEpisodeChange: (Double) -> Unit = {},
    onResolutionChange: (String, Double) -> Unit = { _, _ -> },
    onSmartDownload: (Double) -> Unit = {},
    onSmartDelete: (Double) -> Unit = {},
    onSmartVisit: ((Double, Int) -> List<Double>)? = null,
    onSmartClear: (() -> Unit)? = null,
    onPresence: (Presence?) -> Unit = {},
    onBack: () -> Unit,
) {
    val privacyLatch = remember { me.enivzoy.anilife.app.data.PlaybackPrivacyGate(privatePlayback) }
    if (privatePlayback) privacyLatch.protect()
    val isPrivatePlayback = privacyLatch.isPrivate
    val scope = rememberCoroutineScope()
    val orderedEpisodes = remember(episodes) { episodes.filter { it.isFinite() }.distinct().sorted() }
    val previous = remember(orderedEpisodes, episode) { previousEpisodeNumber(orderedEpisodes, episode) }
    val next = remember(orderedEpisodes, episode) { nextEpisodeNumber(orderedEpisodes, episode) }
    var isTransitioningEpisode by remember { mutableStateOf(false) }
    val requestEpisodeChange: (Double) -> Unit = { target ->
        if (!isTransitioningEpisode && target != episode) {
            isTransitioningEpisode = true
            onEpisodeChange(target)
        }
    }
    LaunchedEffect(episode, url, audioError) {
        if (isTransitioningEpisode && (url != null || audioError != null)) isTransitioningEpisode = false
    }
    LaunchedEffect(isTransitioningEpisode) {
        if (isTransitioningEpisode) {
            delay(12_000)
            isTransitioningEpisode = false
        }
    }
    val fallbackDurationSeconds = remember(durationMinutes) {
        ((durationMinutes ?: 24).coerceAtLeast(1) * 60).toDouble()
    }
    val playableAlternatives = remember(alternatives) { alternatives.filter(::isLikelyPlayableStream) }
    val selectedSource = remember(playableAlternatives, url, audioTrack) {
        playableAlternatives.firstOrNull { it.url == url && it.audio.equals(audioTrack, true) }
            ?: playableAlternatives.firstOrNull { it.url == url }
    }

    val aniskip = remember { AniSkipClient() }
    var skipTimes by remember(title, episode) { mutableStateOf<SkipTimes?>(null) }
    LaunchedEffect(detail?.malId, episode) {
        val malId = detail?.malId ?: return@LaunchedEffect
        val ep = episode?.toInt() ?: return@LaunchedEffect
        if (ep <= 0) return@LaunchedEffect
        val length = ((durationMinutes ?: 24).coerceAtLeast(1) * 60).toDouble()
        skipTimes = runCatching { aniskip.skipTimes(malId, ep, length) }.getOrNull()
    }

    val resumePosition = remember(detail?.id, episode, settings.resumePlayback, continueStore, isPrivatePlayback) {
        val animeId = detail?.id ?: return@remember 0.0
        val ep = episode ?: return@remember 0.0
        if (isPrivatePlayback || !settings.resumePlayback) return@remember 0.0
        continueStore.positionFor(animeId, ep) ?: 0.0
    }
    val playbackInfo = remember(
        detail?.id, showTitle, title, episode, episodeTitle, detail?.episodes, detail?.cover,
    ) {
        DiscordPlaybackInfo(
            animeId = detail?.id ?: 0L,
            title = showTitle.ifBlank { title },
            episode = episode?.takeIf { it > 0.0 } ?: 1.0,
            episodeTitle = episodeTitle,
            total = detail?.episodes?.takeIf { it > 0 },
            cover = detail?.cover,
        )
    }
    // Keep the callback stable so the engine (created once per stream) never captures a stale one.
    val presenceReporter = rememberUpdatedState(onPresence)
    val reportPresence = remember { { p: Presence? -> privacyLatch.whenAllowed { presenceReporter.value(p) } } }
    val currentAlternatives = rememberUpdatedState(alternatives)
    val currentUrl = rememberUpdatedState(url)
    val currentOnSourceSelect = rememberUpdatedState(onSourceSelect)
    var failedSourceUrls by remember(searchSession, detail?.id, episode) { mutableStateOf<Set<String>>(emptySet()) }
    val searchKey = listOf(searchSession, detail?.id, episode, audioTrack.lowercase(), canFindMore)
    var searchJob by remember(searchKey) { mutableStateOf<Job?>(null) }
    var searchGeneration by remember(searchKey) { mutableStateOf(0) }
    var searchStatus by remember(searchKey) { mutableStateOf<String?>(null) }
    var remaining by remember(searchKey) { mutableStateOf<Int?>(null) }
    var pendingFailure by remember(searchKey) { mutableStateOf<Set<String>?>(null) }
    val latestFindMore = rememberUpdatedState(onFindMore)
    val latestMoreSources = rememberUpdatedState(onMoreSources)
    DisposableEffect(searchKey) {
        onDispose { searchGeneration++; searchJob?.cancel(); searchJob = null }
    }
    fun cancelSearch() {
        searchGeneration++
        searchJob?.cancel()
        searchJob = null
        pendingFailure = null
        searchStatus = "Server search cancelled."
    }
    fun findMore(failed: Set<String>? = null) {
        if (!canFindMore || (failed != null && remaining == 0)) return
        if (searchJob?.isActive == true) {
            if (failed != null) pendingFailure = failed
            return
        }
        pendingFailure = failed
        val generation = ++searchGeneration
        searchStatus = "Searching for more servers..."
        searchJob = scope.launch {
            try {
                val automatic = failed != null
                var failedProviders = 0
                val (left, switched) = searchServerBatches(
                    automatic = automatic,
                    lookup = {
                        val (found, remainingProviders, failures) = latestFindMore.value { attempt, total ->
                            scope.launch {
                                if (generation == searchGeneration) searchStatus = "Searching batch ($attempt of $total)..."
                            }
                        }
                        failedProviders += failures
                        found to remainingProviders
                    },
                    apply = { found, remainingProviders ->
                        if (generation != searchGeneration) throw kotlinx.coroutines.CancellationException("Search superseded")
                        remaining = remainingProviders
                        searchStatus = "Searching servers: $remainingProviders providers remaining..."
                        latestMoreSources.value(found, pendingFailure)
                    },
                )
                if (generation != searchGeneration) return@launch
                remaining = left
                val status = serverSearchFinishedStatus(switched, pendingFailure != null, left)
                searchStatus = if (failedProviders > 0) "$status $failedProviders providers could not be checked." else status
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (generation == searchGeneration) searchStatus = "Couldn't search servers: ${failure.message ?: "unknown error"}"
            } finally {
                if (generation == searchGeneration) {
                    searchGeneration++
                    pendingFailure = null
                    searchJob = null
                }
            }
        }
    }

    val chooseSource: (AnimeVideoSource) -> Unit = { source ->
        if (searchJob?.isActive == true) cancelSearch()
        failedSourceUrls = failedSourceUrls - source.url
        currentOnSourceSelect.value(source)
    }

    val selectNextSource: (String, String) -> Unit = { failedUrl, reason ->
        scope.launch {
            if (!failedUrl.startsWith("http", true) || failedUrl != currentUrl.value || failedUrl in failedSourceUrls) return@launch
            failedSourceUrls = failedSourceUrls + failedUrl
            val failed = currentAlternatives.value.firstOrNull { it.url == failedUrl }
            if (failed != null) {
                me.enivzoy.anilife.app.data.ServerLog.warn(
                    "Playback failed ${me.enivzoy.anilife.app.data.ServerLog.label(failed)} $reason",
                )
                detail?.let { anime ->
                    me.enivzoy.anilife.app.data.SeriesProviderPerformanceStoreInstance.recordFailure(
                        seriesId = anime.id.toString(),
                        providerId = failed.provider,
                        isNsfw = me.enivzoy.anilife.app.data.adultProviderLookup(anime.isAdult, anime.genres),
                        resolutionMs = 15_000L,
                    )
                }
            }
            val next = me.enivzoy.anilife.app.data.nextPlayableSource(
                currentAlternatives.value.filter { failed == null || it.audio.equals(failed.audio, true) },
                failedUrl,
                failedSourceUrls,
            )
            if (next != null) {
                if (searchJob?.isActive == true) cancelSearch()
                currentOnSourceSelect.value(next)
            } else {
                me.enivzoy.anilife.app.data.ServerLog.warn("No playable fallback source after failure")
                findMore(failedSourceUrls)
            }
        }
    }

    val currentSourceFailure = rememberUpdatedState(selectNextSource)

    val prankVideo = remember(title, episode, url, detail) {
        url?.takeIf { detail != null && episode != null && it.isNotBlank() }?.let { HolidaySchedule.episodePrankFile() }
    }
    var prankActive by remember(title, episode, url, detail) { mutableStateOf(prankVideo != null) }
    val actualUrl = url?.takeIf(String::isNotBlank)
    val playbackUrl = if (prankActive) prankVideo?.toURI()?.toString() else actualUrl
    val hasStream = playbackUrl != null
    val engine = remember(detail?.id, episode, settings.expMpvBuffering, settings.playbackBufferSize, hasStream, audioUrl, prankActive) {
        playbackUrl?.let { stream ->
            MpvPlaybackEngine(
                url = stream,
                headers = if (prankActive) emptyMap() else headers,
                externalAudioUrl = if (prankActive) null else audioUrl,
                fallbackDurationSeconds = fallbackDurationSeconds,
                serverSubtitles = if (prankActive) emptyList() else selectedSource?.subtitles.orEmpty(),
                startPositionSeconds = if (prankActive) 0.0 else resumePosition,
                subtitlesByDefault = if (prankActive) false else settings.subtitlesByDefault,
                subtitleLanguage = settings.subtitleLanguage,
                subtitleAppearance = settings.subtitleAppearance,
                playbackBufferSize = settings.playbackBufferSize,
                gpuAcceleration = settings.gpuAcceleration,
                experimentalBuffering = settings.expMpvBuffering,
                preferredAudioLanguage = if (prankActive) null else selectedSource?.playbackAudioLanguage,
                preferredAudioIsDub = if (prankActive) false else (selectedSource?.audio ?: audioTrack).equals("Dub", true),
                presenceInfo = playbackInfo,
                onPresence = reportPresence,
                onSourceFailure = if (prankActive) { _, _ -> } else { failedUrl, reason -> currentSourceFailure.value(failedUrl, reason) },
            )
        }
    }
    LaunchedEffect(engine, playbackUrl, headers) {
        val player = engine ?: return@LaunchedEffect
        val targetUrl = playbackUrl ?: return@LaunchedEffect
        if (targetUrl == player.currentUrl) return@LaunchedEffect
        player.switchSource(
            url = targetUrl,
            headers = if (prankActive) emptyMap() else headers,
            subtitles = if (prankActive) emptyList() else selectedSource?.subtitles.orEmpty(),
            audioLanguage = if (prankActive) null else selectedSource?.playbackAudioLanguage,
            audioIsDub = if (prankActive) false else (selectedSource?.audio ?: audioTrack).equals("Dub", true),
            label = if (prankActive) null else selectedSource?.let { source ->
                listOf(source.provider, source.server).filter(String::isNotBlank).joinToString(" · ")
            },
        )
    }
    val audioChoices = remember(engine?.audioTracks, playableAlternatives, url, engine?.currentLoadedUrl) {
        buildAudioChoices(engine?.audioTracks.orEmpty(), playableAlternatives, engine?.currentLoadedUrl ?: url)
    }
    LaunchedEffect(engine, settings.subtitleAppearance) {
        engine?.applySubtitleAppearance(settings.subtitleAppearance)
    }
    LaunchedEffect(engine, settings.subtitlesByDefault, settings.subtitleLanguage, prankActive) {
        if (!prankActive) engine?.applyDefaultSubtitles()
    }
    LaunchedEffect(engine) {
        if (engine != null) {
            // Let the window paint once before libmpv starts decoding; the player chrome should
            // never wait on native player initialisation.
            withFrameNanos { }
            engine.start()
        }
    }
    LaunchedEffect(engine, prankActive) {
        if (!prankActive) return@LaunchedEffect
        HolidaySchedule.setPrankActive(true)
        val started = System.nanoTime()
        try {
            while (true) {
                delay(200)
                val player = engine ?: break
                if (player.hasEnded || player.error != null) break
                if (player.isLoading && player.videoFrame == null &&
                    (System.nanoTime() - started) / 1_000_000L > 20_000L) break
            }
        } finally {
            prankActive = false
            HolidaySchedule.setPrankActive(false)
        }
    }
    DisposableEffect(prankActive) {
        HolidaySchedule.setPrankActive(prankActive)
        onDispose { if (prankActive) HolidaySchedule.setPrankActive(false) }
    }
    LaunchedEffect(prankActive) {
        if (prankActive) onClosePip()
    }
    LaunchedEffect(engine, playbackInfo) {
        engine?.setPresenceInfo(playbackInfo)
    }
    DisposableEffect(engine) {
        onDispose { engine?.close() }
    }

    // Until a real stream is available (provider still resolving, or a preview route), keep the
    // chrome honest by advancing the timeline as if a local file were playing. The transport
    // buttons drive the same state that mpv's time-pos/pause properties feed when it is live.
    var simulatedPlaying by remember(title, episode) { mutableStateOf(true) }
    var simulatedPosition by remember(title, episode) { mutableStateOf(0.0) }
    LaunchedEffect(engine, simulatedPlaying, title, episode, fallbackDurationSeconds) {
        if (engine != null) return@LaunchedEffect
        while (simulatedPlaying) {
            delay(1_000L)
            simulatedPosition = (simulatedPosition + 1.0).coerceAtMost(fallbackDurationSeconds)
            if (simulatedPosition >= fallbackDurationSeconds) simulatedPlaying = false
        }
    }

    val positionSeconds = engine?.positionSeconds ?: simulatedPosition
    val durationSeconds = engine?.durationSeconds?.takeIf { it > 0.0 } ?: fallbackDurationSeconds
    val isPlaying = engine?.isPlaying ?: simulatedPlaying
    LaunchedEffect(isPlaying) {
        if (isPlaying) WakeLock.acquire() else WakeLock.release()
    }
    DisposableEffect(Unit) {
        onDispose { WakeLock.release() }
    }

    // The simulated timeline (no stream yet) still drives presence; a real engine reports itself.
    LaunchedEffect(engine, playbackInfo, simulatedPlaying, simulatedPosition, fallbackDurationSeconds) {
        if (engine != null) return@LaunchedEffect
        reportPresence(
            Presence(
                animeId = playbackInfo.animeId,
                title = playbackInfo.title,
                episode = playbackInfo.episode,
                episodeTitle = playbackInfo.episodeTitle,
                total = playbackInfo.total,
                cover = playbackInfo.cover,
                position = simulatedPosition,
                duration = fallbackDurationSeconds,
                paused = !simulatedPlaying,
            ),
        )
    }
    val simulatedWasActive = rememberUpdatedState(engine == null)
    DisposableEffect(simulatedWasActive) {
        onDispose { if (simulatedWasActive.value) reportPresence(null) }
    }
    var accumulatedSeekSeconds by remember { mutableStateOf(0.0) }
    var seekJob by remember { mutableStateOf<Job?>(null) }
    fun requestSeek(delta: Double) {
        if (isTransitioningEpisode || !delta.isFinite() || delta == 0.0) return
        accumulatedSeekSeconds += delta
        seekJob?.cancel()
        seekJob = scope.launch {
            delay(150)
            if (isTransitioningEpisode) return@launch
            val amount = accumulatedSeekSeconds
            accumulatedSeekSeconds = 0.0
            val player = engine
            if (player != null) player.seekRelative(amount)
            else simulatedPosition = (simulatedPosition + amount).coerceIn(0.0, fallbackDurationSeconds)
        }
    }
    LaunchedEffect(engine, episode) {
        seekJob?.cancel()
        seekJob = null
        accumulatedSeekSeconds = 0.0
    }
    DisposableEffect(Unit) {
        onDispose { seekJob?.cancel() }
    }

    val animeCard = remember(detail, title, showTitle) {
        detail?.let { d ->
            AnimeCard(
                id = d.id,
                title = d.title.ifBlank { showTitle.ifBlank { title } },
                titleRomaji = d.titleRomaji,
                titleEnglish = d.titleEnglish,
                titleNative = d.titleNative,
                malId = d.malId,
                cover = d.cover,
                color = d.color,
                banner = d.banner,
                format = d.format,
                status = d.status,
                episodes = d.episodes,
                score = d.score,
                year = d.year,
                season = d.season,
                genres = d.genres,
                nextAiring = d.nextAiring,
                isAdult = d.isAdult,
            )
        }
    }
    val currentPos = rememberUpdatedState(positionSeconds)
    val currentDur = rememberUpdatedState(durationSeconds)
    val currentEp = rememberUpdatedState(episode)
    LaunchedEffect(animeCard, continueStore, isPrivatePlayback, prankActive) {
        if (animeCard == null || isPrivatePlayback || prankActive) return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(10_000L)
            if (privacyLatch.isPrivate) return@LaunchedEffect
            val ep = currentEp.value ?: continue
            privacyLatch.whenAllowed { continueStore.upsert(animeCard, ep, currentPos.value, currentDur.value) }
        }
    }
    androidx.compose.runtime.DisposableEffect(animeCard, continueStore, prankActive) {
        onDispose {
            if (prankActive || privacyLatch.isPrivate) return@onDispose
            val a = animeCard ?: return@onDispose
            val ep = currentEp.value ?: return@onDispose
            privacyLatch.whenAllowed { continueStore.upsert(a, ep, currentPos.value, currentDur.value) }
        }
    }

    val episodeLine = remember(episode, episodeTitle) {
        episode?.let { number ->
            val label = formatEpisodeNumber(number)
            episodeTitle?.takeIf(String::isNotBlank)?.let { "Episode $label: $it" } ?: "Episode $label"
        }
    }
    var openPanel by remember { mutableStateOf<String?>(null) }
    var controlsVisible by remember(title, episode) { mutableStateOf(true) }
    var pointerActivity by remember(title, episode) { mutableIntStateOf(0) }
    var isCapturingScreenshot by remember { mutableStateOf(false) }
    var screenshotNotice by remember { mutableStateOf<String?>(null) }
    val screenshotScope = rememberCoroutineScope()
    LaunchedEffect(screenshotNotice) {
        if (screenshotNotice == null) return@LaunchedEffect
        delay(4000)
        screenshotNotice = null
    }

    val activeSkip = remember(skipTimes, positionSeconds, durationSeconds) {
        activeSkipWindow(skipTimes, positionSeconds, durationSeconds)
    }
    val activeSkipKey = activeSkip?.let { "${it.kind}-${it.window.start}-${it.window.end}" }
    var handledSkipKeys by remember(title, episode, url) { mutableStateOf(emptySet<String>()) }
    var autoSkipCountdown by remember(title, episode, url) { mutableStateOf<Int?>(null) }
    var skipPopupSince by remember(title, episode, url) { mutableStateOf<Double?>(null) }
    LaunchedEffect(activeSkipKey) {
        if (activeSkipKey != null) skipPopupSince = positionSeconds
    }
    LaunchedEffect(activeSkip, settings.autoSkipIntro, settings.autoSkipOutro, activeSkipKey, prankActive) {
        if (prankActive) return@LaunchedEffect
        val active = activeSkip ?: return@LaunchedEffect
        val autoEnabled = if (active.kind == "outro") settings.autoSkipOutro else settings.autoSkipIntro
        if (!autoEnabled || activeSkipKey in handledSkipKeys) return@LaunchedEffect
        try {
            for (remaining in 3 downTo 1) {
                autoSkipCountdown = remaining
                kotlinx.coroutines.delay(1000)
            }
            autoSkipCountdown = null
            if (activeSkipKey != null) handledSkipKeys = handledSkipKeys + activeSkipKey
            val target = skipTarget(active, durationSeconds)
            if (engine != null) engine.seekTo(target)
            else simulatedPosition = target.coerceIn(0.0, fallbackDurationSeconds)
        } finally {
            autoSkipCountdown = null
        }
    }
    val autoSkipEnabled = activeSkip?.let { window ->
        if (window.kind == "outro") settings.autoSkipOutro else settings.autoSkipIntro
    } ?: false
    val skipOverlayVisible = !prankActive && activeSkip != null && activeSkipKey !in handledSkipKeys &&
        (settings.showSkipButton || autoSkipEnabled) &&
        (controlsVisible || (skipPopupSince != null && positionSeconds - skipPopupSince!! <= 10.0) || autoSkipCountdown != null)
    var playbackSpeed by remember(title, episode) { mutableFloatStateOf(1f) }
    val episodeRows = remember(episodes, episodeTitles, episodeThumbnails) {
        episodes.distinct().sorted().map { AnimeEpisode(it, episodeTitles[it], episodeThumbnails[it]) }
    }

    LaunchedEffect(engine, engine?.hasEnded, settings.autoplayNextEpisode, prankActive) {
        if (prankActive) return@LaunchedEffect
        if (engine?.hasEnded == true && settings.autoplayNextEpisode) next?.let(requestEpisodeChange)
    }

    val smartDownloader by rememberUpdatedState(onSmartDownload)
    val smartDeleter by rememberUpdatedState(onSmartDelete)
    var smartTriggered by remember(title, episode, url) { mutableStateOf(false) }
    LaunchedEffect(engine, settings.expSmartDownloads, episode, next, prankActive) {
        if (prankActive || !settings.expSmartDownloads) return@LaunchedEffect
        val nextEpisode = next ?: return@LaunchedEffect
        while (!smartTriggered) {
            delay(1_000L)
            val player = engine ?: return@LaunchedEffect
            if (player.hasEnded) return@LaunchedEffect
            val duration = player.durationSeconds
            if (smartDownloadDue(player.positionSeconds, duration)) {
                smartTriggered = true
                smartDownloader(nextEpisode)
            }
        }
    }
    val smartVisitor by rememberUpdatedState(onSmartVisit)
    val smartClearer by rememberUpdatedState(onSmartClear)
    // counting visited episodes, not episode numbers, keeps the rule identical for seasonal splits.
    val smartHistory = remember(detail?.id) { mutableStateListOf<Double>() }
    LaunchedEffect(settings.expSmartDownloads, settings.expSmartDownloadsStartAfter, episode, detail?.id) {
        val current = episode ?: return@LaunchedEffect
        if (!settings.expSmartDownloads) {
            smartHistory.clear()
            smartClearer?.invoke()
            return@LaunchedEffect
        }
        val visitor = smartVisitor
        val dropped = if (visitor != null) {
            visitor(current, settings.expSmartDownloadsStartAfter)
        } else {
            if (smartHistory.lastOrNull() == current) return@LaunchedEffect
            smartHistory += current
            val localDropped = droppableSmartEpisodes(smartHistory, settings.expSmartDownloadsStartAfter)
            if (localDropped.isNotEmpty()) smartHistory.removeAll(localDropped)
            localDropped
        }
        if (dropped.isNotEmpty()) {
            dropped.forEach(smartDeleter)
        }
    }

    // The next episode is offered in the file's last half-minute, with a countdown that plays it
    // unless the viewer stays. Counted in played time, so a pause holds the count.
    var upNextDismissed by remember(title, episode, url) { mutableStateOf(false) }
    val upNextDue = remember(positionSeconds, durationSeconds, skipTimes, next, settings.autoplayNextEpisode, upNextDismissed, prankActive) {
        !prankActive && next != null && settings.autoplayNextEpisode && !upNextDismissed &&
            nextEpisodeDue(positionSeconds, durationSeconds, skipTimes?.outro)
    }
    var upNextCountdown by remember(title, episode, url) { mutableStateOf<Int?>(null) }
    val playingNow = rememberUpdatedState(isPlaying)
    val nextEpisode = rememberUpdatedState(next)
    LaunchedEffect(upNextDue) {
        if (!upNextDue) {
            upNextCountdown = null
            return@LaunchedEffect
        }
        var remaining = NEXT_EPISODE_COUNTDOWN_SECONDS
        while (remaining > 0) {
            upNextCountdown = remaining
            if (!playingNow.value) {
                kotlinx.coroutines.delay(250)
                continue
            }
            kotlinx.coroutines.delay(1000)
            remaining -= 1
        }
        upNextCountdown = null
        nextEpisode.value?.let(requestEpisodeChange)
    }

    LaunchedEffect(engine, engine?.hasEnded, animeCard?.malId, episode, isPrivatePlayback, prankActive) {
        if (prankActive) return@LaunchedEffect
        if (!isPrivatePlayback && engine?.hasEnded == true) {
            val malId = animeCard?.malId ?: return@LaunchedEffect
            val watched = episode?.toInt() ?: return@LaunchedEffect
            privacyLatch.whenAllowedSuspending { runCatching { MyAnimeListSync.syncCompletedEpisode(malId, watched) } }
        }
    }
    // AniList progress is submitted once the configured share of the episode has been watched
    // (settings.aniListSubmitPercent, default 80%); a finished episode always submits as well.
    var aniListSubmitted by remember(animeCard?.id, episode) { mutableStateOf(false) }
    LaunchedEffect(engine, settings.aniListSubmitPercent, animeCard?.id, episode, isPrivatePlayback, prankActive) {
        if (prankActive || isPrivatePlayback) return@LaunchedEffect
        val player = engine ?: return@LaunchedEffect
        val anime = animeCard ?: return@LaunchedEffect
        val watched = episode ?: return@LaunchedEffect
        if (settings.aniListSubmitPercent >= 100) return@LaunchedEffect
        while (!aniListSubmitted) {
            kotlinx.coroutines.delay(1000)
            if (privacyLatch.isPrivate) return@LaunchedEffect
            val duration = player.durationSeconds
            if (duration > 0.0 && player.positionSeconds / duration * 100.0 >= settings.aniListSubmitPercent) {
                aniListSubmitted = true
                privacyLatch.whenAllowedSuspending {
                    AniListSync.syncCompletedEpisode(anime, watched)
                    anime.malId?.let { malId ->
                        runCatching { MyAnimeListSync.syncCompletedEpisode(malId, watched.toInt()) }
                    }
                }
            }
        }
    }
    LaunchedEffect(engine, engine?.hasEnded, animeCard?.id, episode, isPrivatePlayback, prankActive) {
        if (prankActive) return@LaunchedEffect
        if (!isPrivatePlayback && engine?.hasEnded == true && !aniListSubmitted) {
            val anime = animeCard ?: return@LaunchedEffect
            val watched = episode ?: return@LaunchedEffect
            aniListSubmitted = true
            privacyLatch.whenAllowedSuspending { AniListSync.syncCompletedEpisode(anime, watched) }
        }
    }

    LaunchedEffect(engine, settings.volume, engine?.isLoading) {
        if (engine?.isLoading == false) engine.setVolume(settings.volume)
    }
    LaunchedEffect(engine, settings.contentScale, engine?.isLoading) {
        if (engine?.isLoading == false) engine.setContentScale(settings.contentScale)
    }
    LaunchedEffect(engine, playbackSpeed, engine?.isLoading) {
        if (engine?.isLoading == false) engine.setSpeed(playbackSpeed.toDouble())
    }

    LaunchedEffect(pointerActivity, isPlaying) {
        delay(3_000L)
        if (!isPlaying) return@LaunchedEffect
        controlsVisible = false
        openPanel = null
    }

    var pausedLongEnough by remember(title, episode, url) { mutableStateOf(false) }
    LaunchedEffect(isPlaying) {
        pausedLongEnough = false
        if (isPlaying) return@LaunchedEffect
        delay(PAUSE_DETAILS_DELAY_MS)
        pausedLongEnough = true
    }

    val focusRequester = remember { FocusRequester() }
    var playerSurfaceFocused by remember { mutableStateOf(true) }
    var playerHasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(focusRequester) {
        withFrameNanos { }
        focusRequester.requestFocus()
    }
    LaunchedEffect(controlsVisible, isPipMode) {
        if (!isPipMode && !controlsVisible && playerHasFocus && !playerSurfaceFocused) {
            focusRequester.requestFocus()
        }
    }
    val bindingsState = rememberUpdatedState(settings.keyBindings)
    val shortcutState = rememberUpdatedState(
        PlayerShortcuts(
            onTogglePause = {
                if (engine != null) engine.runPlayerAction(PlayerAction.PLAY_PAUSE)
                else {
                    if (simulatedPosition >= fallbackDurationSeconds) simulatedPosition = 0.0
                    simulatedPlaying = !simulatedPlaying
                }
            },
            onSeekRelative = { delta -> requestSeek(delta) },
            onVolumeChange = { delta ->
                onSettingsChange { current -> current.copy(volume = (current.volume + delta).coerceIn(0, 100)) }
            },
            onToggleMute = {
                if (engine != null) engine.runPlayerAction(PlayerAction.MUTE)
            },
            onToggleFullscreen = onToggleFullscreen,
            onTogglePip = onTogglePip,
            onSpeedChange = { delta ->
                playbackSpeed = (playbackSpeed + delta).coerceIn(0.25f, 3f)
            },
            onSubtitleDelay = { delta ->
                val action = if (delta > 0) PlayerAction.SUBTITLE_DELAY_LATER else PlayerAction.SUBTITLE_DELAY_EARLIER
                if (engine != null) engine.runPlayerAction(action)
            },
            onFrameStep = { direction ->
                if (engine != null) {
                    engine.runPlayerAction(
                        if (direction > 0) PlayerAction.FRAME_STEP_FORWARD else PlayerAction.FRAME_STEP_BACKWARD,
                    )
                } else {
                    simulatedPlaying = false
                    simulatedPosition = (simulatedPosition + direction / 24.0).coerceIn(0.0, fallbackDurationSeconds)
                }
            },
            onScreenshot = {
                if (engine == null) {
                    screenshotNotice = "Screenshots need a playing video."
                } else if (!isCapturingScreenshot) {
                    isCapturingScreenshot = true
                    screenshotScope.launch {
                        val raw = runCatching { ScreenshotSaver.temporaryFile() }.getOrNull()
                        if (raw != null) runCatching { java.nio.file.Files.deleteIfExists(raw) }
                        val wasVisible = controlsVisible
                        controlsVisible = false
                        delay(100)
                        val captured = raw != null && withContext(Dispatchers.IO) {
                            engine.screenshotTo(raw) && awaitFile(raw)
                        }
                        isCapturingScreenshot = false
                        controlsVisible = wasVisible
                        var saved: java.nio.file.Path? = null
                        if (raw != null) {
                            if (captured) saved = runCatching { ScreenshotSaver.finish(raw, settings.screenshotResolution) }.getOrNull()
                            if (saved == null) runCatching { java.nio.file.Files.deleteIfExists(raw) }
                        }
                        screenshotNotice = when {
                            saved != null -> "Screenshot saved to ${saved.parent}"
                            captured -> "Could not save the screenshot."
                            else -> "Could not capture the frame."
                        }
                    }
                }
            },
        )
    )

    val videoSurface: @Composable (Modifier) -> Unit = { surfaceModifier ->
        engine?.videoFrame?.let { frame ->
            Image(
                bitmap = frame,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = surfaceModifier,
            )
        }
    }

    if (isPipMode && !prankActive) {
        PipPlayerWindow(
            videoSurface = videoSurface,
            isPlaying = isPlaying,
            onTogglePause = { shortcutState.value.onTogglePause() },
            onSeek = { shortcutState.value.onSeekRelative(it) },
            onClose = onClosePip,
            onPreviewKeyEvent = { event, controlFocused ->
                handlePlayerShortcut(event, shortcutState.value, bindingsState.value, controlFocused)
            },
        )
    }

    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .pointerHoverIcon(if (controlsVisible && !prankActive) PointerIcon.Default else HiddenPlayerCursor)
            .onPreviewKeyEvent { event ->
                if (prankActive) {
                    true
                } else if (handlePlayerShortcut(event, shortcutState.value, bindingsState.value, !playerSurfaceFocused)) {
                    controlsVisible = true
                    pointerActivity += 1
                    true
                } else {
                    false
                }
            }
            .focusRequester(focusRequester)
            .onFocusChanged {
                playerSurfaceFocused = it.isFocused
                playerHasFocus = it.hasFocus
            }
            .focusable()
            // The mouse moving anywhere over the picture brings the chrome back. Desktop reports
            // movement as a Move event, which the pointer block below would otherwise miss.
            .onPointerEvent(PointerEventType.Move) {
                if (!prankActive) {
                    controlsVisible = true
                    pointerActivity += 1
                }
            }
            .pointerInput(title, episode, prankActive) {
            if (prankActive) return@pointerInput
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val pressed = event.changes.any { change ->
                        change.pressed != change.previousPressed
                    }
                    if (pressed) {
                        controlsVisible = true
                        pointerActivity += 1
                    }
                }
            }
        },
    ) {
        if (!isPipMode) videoSurface(Modifier.fillMaxSize().clickable { focusRequester.requestFocus() })
        var localPlaybackNotice by remember(playbackNotice) { mutableStateOf(playbackNotice) }
        LaunchedEffect(playbackNotice) {
            if (playbackNotice != null) {
                delay(6_000L)
                localPlaybackNotice = null
            }
        }
        val notice = screenshotNotice
            ?: engine?.switchError
            ?: engine?.error
            ?: providerStatus
            ?: localPlaybackNotice
            ?: engine?.takeIf { it.isLoading && it.videoFrame == null }?.let { "Buffering…" }
        if (notice != null && !prankActive) {
            Text(
                notice,
                Modifier.align(Alignment.BottomCenter)
                    .padding(bottom = 260.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.Black.copy(alpha = 0.62f))
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                color = Color.White.copy(alpha = 0.82f),
                fontSize = 12.sp,
                lineHeight = 14.sp,
                fontWeight = FontWeight.Medium,
            )
        }

        if (!prankActive && settings.pauseDetails && !isPlaying && pausedLongEnough) {
            PlayerPauseDetails(
                title = showTitle,
                episodeTitle = episodeTitle,
                provider = selectedSource?.provider,
                description = detail?.description?.takeIf { it.isNotBlank() },
                modifier = Modifier.fillMaxSize(),
            )
        }

        val shownSkip = if (skipOverlayVisible) activeSkip else null
        if (shownSkip != null) {
            val skip = shownSkip
            Box(Modifier.align(Alignment.BottomEnd).padding(end = 36.dp, bottom = 148.dp)) {
                PlayerSkipAction(
                    label = if (autoSkipCountdown != null) "${skip.label} ($autoSkipCountdown)" else skip.label,
                    onClick = {
                        if (activeSkipKey != null) handledSkipKeys = handledSkipKeys + activeSkipKey
                        autoSkipCountdown = null
                        val target = skipTarget(skip, durationSeconds)
                        if (engine != null) engine.seekTo(target)
                        else simulatedPosition = target.coerceIn(0.0, fallbackDurationSeconds)
                    },
                )
            }
        }

        if (upNextDue && !prankActive) {
            val nextNumber = next
            Box(Modifier.align(Alignment.BottomEnd).padding(end = 36.dp, bottom = 148.dp)) {
                PlayerUpNextCard(
                    label = nextNumber?.let { "Episode ${formatEpisodeNumber(it)}" } ?: "Next episode",
                    countdown = upNextCountdown,
                    onPlay = { nextNumber?.let(requestEpisodeChange) },
                    onStay = { upNextDismissed = true },
                )
            }
        }

        AnimatedVisibility(
            visible = controlsVisible && !isCapturingScreenshot && !prankActive,
            modifier = Modifier.fillMaxSize(),
            enter = fadeIn(appTween(180)),
            exit = fadeOut(appTween(260)),
        ) {
        PlayerControlsScaffold(
            title = showTitle,
            subtitle = episodeLine,
            positionSeconds = positionSeconds,
            durationSeconds = durationSeconds,
            isPlaying = isPlaying,
            canControl = engine?.error == null,
            canPrevious = previous != null && !isTransitioningEpisode,
            canNext = next != null && !isTransitioningEpisode,
            onBack = onBack,
            onPrevious = { previous?.let(requestEpisodeChange) },
            onRewind = { requestSeek(-10.0) },
            onPlayPause = {
                if (engine != null) {
                    engine.togglePause()
                } else {
                    if (simulatedPosition >= fallbackDurationSeconds) simulatedPosition = 0.0
                    simulatedPlaying = !simulatedPlaying
                }
            },
            onForward = { requestSeek(10.0) },
            onNext = { next?.let(requestEpisodeChange) },
            onSeek = { seconds ->
                if (engine != null) engine.seekTo(seconds)
                else simulatedPosition = seconds.coerceIn(0.0, fallbackDurationSeconds)
            },
            bottomLeftActions = {
                Icon(Icons.AutoMirrored.Rounded.VolumeUp, contentDescription = "Volume", tint = Color.White.copy(alpha = 0.78f), modifier = Modifier.padding(start = 4.dp).size(17.dp))
                Slider(
                    value = settings.volume.toFloat(),
                    onValueChange = { value -> onSettingsChange { it.copy(volume = value.toInt()) } },
                    valueRange = 0f..100f,
                    modifier = Modifier.width(112.dp),
                )
            },
            bottomActions = { showLabels ->
                if (settings.showSkipButton && skipTimes == null) PlayerActionPill(
                    label = "Skip ${settings.skipButtonSeconds}s",
                    icon = Icons.Rounded.FastForward,
                    onClick = { requestSeek(settings.skipButtonSeconds.toDouble()) },
                    showLabel = showLabels,
                )
                if (playableAlternatives.isNotEmpty()) PlayerActionPill(
                    label = selectedSource?.provider ?: "Sources",
                    icon = Icons.Rounded.Dns,
                    onClick = { openPanel = "sources" },
                    showLabel = true,
                )
                if (episodeRows.isNotEmpty()) PlayerActionPill(
                    label = "Episodes",
                    icon = Icons.Rounded.VideoLibrary,
                    onClick = { openPanel = "episodes" },
                    showLabel = true,
                )
                val currentAudio = audioChoices.firstOrNull(PlayerAudioChoice::selected)
                if (audioChoices.size > 1 || audioResolving) PlayerActionPill(
                    label = currentAudio?.label?.let { "Audio · $it" } ?: "Audio",
                    icon = Icons.Rounded.GraphicEq,
                    onClick = { openPanel = "audio" },
                    showLabel = true,
                )
                PlayerActionPill("Subtitles", Icons.Rounded.Subtitles, { openPanel = "subtitles" }, showLabel = true)
                PlayerActionPill("Settings", Icons.Rounded.Settings, { openPanel = "settings" }, showLabel = true)
                PlayerActionPill(
                    if (isFullscreen) "Exit fullscreen" else "Fullscreen",
                    if (isFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                    onToggleFullscreen,
                    showLabel = true,
                )
            },
        )
        PlayerPanelLayer(
            panel = openPanel,
            onDismiss = { openPanel = null },
            sources = playableAlternatives,
            selectedSourceUrl = url,
            canFindMore = canFindMore,
            searchingServers = searchJob?.isActive == true,
            serverSearchStatus = searchStatus,
            onFindMore = { findMore() },
            onCancelFindMore = { cancelSearch() },
            subtitles = engine?.subtitleTracks.orEmpty(),
            subtitleSources = selectedSource?.subtitles.orEmpty(),
            audioChoices = audioChoices,
            audioResolving = audioResolving,
            audioError = audioError ?: engine?.switchError,
            episodes = episodeRows,
            currentEpisode = episode,
            posterUrl = detail?.cover,
            volume = settings.volume.toFloat(),
            onVolumeChange = { value -> onSettingsChange { it.copy(volume = value.toInt()) } },
            speed = playbackSpeed,
            onSpeedChange = { playbackSpeed = it },
            screenSize = settings.contentScale,
            onScreenSizeChange = { value -> onSettingsChange { it.copy(contentScale = value) } },
            resolution = settings.preferredResolution,
            onResolutionChange = { value ->
                onSettingsChange { it.copy(preferredResolution = value) }
                if (searchJob?.isActive == true) cancelSearch()
                onResolutionChange(value, positionSeconds)
            },
            autoplayNext = settings.autoplayNextEpisode,
            onAutoplayNextChange = { value -> onSettingsChange { it.copy(autoplayNextEpisode = value) } },
            onAudioChoice = { choice ->
                val trackId = choice.embeddedTrackId
                val source = choice.source
                if (trackId != null) {
                    if (searchJob?.isActive == true) cancelSearch()
                    engine?.selectAudioTrack(trackId)
                    openPanel = null
                } else if (source != null) {
                    openPanel = null
                    if (engine?.currentLoadedUrl == source.url) {
                        if (searchJob?.isActive == true) cancelSearch()
                        engine.selectAudioForSource(source.playbackAudioLanguage, source.audio.equals("Dub", true))
                        chooseSource(source)
                    } else {
                        chooseSource(source)
                    }
                }
            },
            onSourceSelect = { source -> openPanel = null; chooseSource(source) },
            onEpisodeSelect = { selectedEpisode -> openPanel = null; requestEpisodeChange(selectedEpisode) },
            onSubtitleSelect = { track, source ->
                if (source != null) engine?.addSubtitle(source) else engine?.selectSubtitleTrack(track)
                openPanel = null
            },
        )
        }
    }
}

/** The episode before [current], or null at the start of the list. */
internal fun previousEpisodeNumber(episodes: List<Double>, current: Double?): Double? {
    if (current == null || !current.isFinite()) return null
    return episodes.asSequence()
        .filter { it.isFinite() && it < current }
        .maxOrNull()
}

/** The episode after [current], or null at the end of the list. */
internal fun nextEpisodeNumber(episodes: List<Double>, current: Double?): Double? {
    if (current == null || !current.isFinite()) return null
    return episodes.asSequence()
        .filter { it.isFinite() && it > current }
        .minOrNull()
}

// zero keeps everything; otherwise everything older than the newest [keep] visits is returned.
internal fun droppableSmartEpisodes(visited: List<Double>, keep: Int): List<Double> =
    if (keep <= 0 || visited.size <= keep) emptyList() else visited.dropLast(keep)

internal fun smartDownloadDue(position: Double, duration: Double): Boolean =
    duration > 0.0 && position.isFinite() && position / duration >= 0.5

internal fun formatEpisodeNumber(number: Double): String =
    if (number % 1.0 == 0.0) number.toLong().toString() else number.toString()

internal fun estimateEpisodeEndTime(now: LocalTime, durationMinutes: Int): String? =
    durationMinutes.takeIf { it > 0 }
        ?.let { now.plusMinutes(it.toLong()).format(DateTimeFormatter.ofPattern("H:mm")) }

internal data class PlayerSkipWindow(
    val kind: String,
    val label: String,
    val window: Window,
)

internal fun activeSkipWindow(skip: SkipTimes?, position: Double, duration: Double): PlayerSkipWindow? {
    skip?.recap?.let { window ->
        if (window.isValid && position >= window.start && position < window.end) {
            return PlayerSkipWindow("recap", "Skip Recap", window)
        }
    }
    skip?.intro?.let { window ->
        if (window.isValid && position >= window.start && position < window.end) {
            return PlayerSkipWindow("intro", "Skip Intro", window)
        }
    }
    skip?.outro?.let { window ->
        if (window.isValid && position >= window.start && position < window.end && outroIsCredits(window, duration)) {
            return PlayerSkipWindow("outro", "Skip Outro", window)
        }
    }
    return null
}

internal fun outroIsCredits(window: Window, duration: Double): Boolean =
    duration > 0.0 && window.end >= duration * 0.75

internal fun skipTarget(window: PlayerSkipWindow, duration: Double): Double =
    if (window.kind == "outro" && duration > 0.0) minOf(window.window.end, duration) else window.window.end

/** The stretch of a file in which the next episode is offered. */
internal const val NEXT_EPISODE_TAIL_SECONDS = 30

/** Offered here even over credits that haven't finished. */
internal const val NEXT_EPISODE_FINAL_SECONDS = 5

/** How long the up-next card counts before it plays the next episode itself. */
internal const val NEXT_EPISODE_COUNTDOWN_SECONDS = 8

/** How long a pause has to hold before the episode's billing shows over the picture. */
internal const val PAUSE_DETAILS_DELAY_MS = 15_000L

/**
 * Whether the next episode should be offered now: only in the file's last half-minute, and while
 * highlighted credits still roll, not until they finish (or five seconds are all that's left), so
 * a preview or post-credits scene after them still plays.
 */
internal fun nextEpisodeDue(position: Double, duration: Double, outro: Window?): Boolean {
    if (duration <= 0.0 || position < 0.0) return false
    val remaining = duration - position
    if (remaining < 0.0 || remaining > NEXT_EPISODE_TAIL_SECONDS) return false
    if (outro == null || !outroIsCredits(outro, duration)) return true
    return !(position < outro.end && remaining > NEXT_EPISODE_FINAL_SECONDS)
}

@Composable
internal fun PlayerSkipAction(label: String, onClick: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(999.dp))
            .background(Color.Black.copy(alpha = 0.62f))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Color.White, fontSize = 13.sp, lineHeight = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/**
 * The episode's billing over a paused picture: the series, the episode and its synopsis, so a
 * viewer coming back to the screen knows what they are looking at.
 */
@Composable
internal fun PlayerPauseDetails(
    title: String,
    episodeTitle: String?,
    provider: String?,
    description: String?,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.background(
            Brush.horizontalGradient(
                0f to Color.Black.copy(alpha = 0.86f),
                0.62f to Color.Black.copy(alpha = 0.55f),
                1f to Color.Transparent,
            )
        ),
        contentAlignment = Alignment.CenterStart,
    ) {
        Column(
            Modifier
                .align(Alignment.CenterStart)
                .padding(start = 56.dp, end = 40.dp)
                .widthIn(max = 520.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                title,
                color = Color.White,
                fontSize = 30.sp,
                lineHeight = 36.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!episodeTitle.isNullOrBlank()) {
                Text(
                    episodeTitle,
                    color = Color.White.copy(alpha = 0.92f),
                    fontSize = 16.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!provider.isNullOrBlank()) {
                Text(
                    provider,
                    color = Color.White.copy(alpha = 0.62f),
                    fontSize = 13.sp,
                    lineHeight = 16.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!description.isNullOrBlank()) {
                Text(
                    description.replace(Regex("<[^>]*>"), "").trim(),
                    color = Color.White.copy(alpha = 0.78f),
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * The next episode, offered in the file's last half-minute with a countdown that plays it unless
 * the viewer stays.
 */
@Composable
internal fun PlayerUpNextCard(
    label: String,
    countdown: Int?,
    onPlay: () -> Unit,
    onStay: () -> Unit,
) {
    Column(
        Modifier
            .width(320.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(Color.Black.copy(alpha = 0.86f))
            .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(18.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Up next", color = Color.White.copy(alpha = 0.62f), fontSize = 12.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium)
        Text(
            label,
            color = Color.White,
            fontSize = 14.sp,
            lineHeight = 17.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.White.copy(alpha = 0.24f))
                    .clickable(onClick = onPlay)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(
                    if (countdown != null) "Play now · ${countdown}s" else "Play now",
                    color = Color.White,
                    fontSize = 13.sp,
                    lineHeight = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Row(
                Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.White.copy(alpha = 0.12f))
                    .border(1.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(10.dp))
                    .clickable(onClick = onStay)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text("Stay", color = Color.White, fontSize = 13.sp, lineHeight = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

internal fun serverSearchFinishedStatus(switched: Boolean, automatic: Boolean, remaining: Int): String = when {
    switched -> "Found another server."
    remaining <= 0 -> "No more providers to search."
    automatic -> "No playable fallback found. Select Find more servers to search $remaining remaining providers."
    else -> "Search complete: $remaining providers remaining."
}
