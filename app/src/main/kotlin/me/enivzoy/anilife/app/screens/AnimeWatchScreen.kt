package me.enivzoy.anilife.app.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.enivzoy.anilife.app.data.AnimeEpisode
import me.enivzoy.anilife.app.data.AnimeVideoProviders
import me.enivzoy.anilife.app.data.AnimeVideoSource
import me.enivzoy.anilife.app.data.AniListRepository
import me.enivzoy.anilife.app.data.ContinueStoreInstance
import me.enivzoy.anilife.app.data.LocalEpisode
import me.enivzoy.anilife.app.data.LocalPlayback
import me.enivzoy.anilife.app.data.isUpscaled
import me.enivzoy.anilife.app.ui.AniLifeColors
import me.enivzoy.anilife.app.ui.PageScrollbar
import me.enivzoy.anilife.app.ui.RemoteImage
import me.enivzoy.anilife.core.model.AnimeCard
import me.enivzoy.anilife.core.model.AnimeDetail
import me.enivzoy.anilife.core.diagnostics.ActionBreadcrumbs
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.awt.Desktop
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

private val logger = KotlinLogging.logger {}

internal fun caveSearchUri(title: String): URI {
    require(title.isNotBlank()) { "A title is required to search." }
    val query = URLEncoder.encode("${title.trim()} adult anime watch online", StandardCharsets.UTF_8)
    return URI.create("https://www.google.com/search?q=$query")
}

@Composable
private fun CaveSearchFallback(title: String) {
    var failure by remember(title) { mutableStateOf<String?>(null) }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Search Google for this title and ‘adult anime watch online’. Your browser and search provider will receive the query.", color = AniLifeColors.MutedForeground, fontSize = 12.sp)
        OutlinedButton(onClick = {
            try {
                check(Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) { "Browser opening is not available on this system." }
                Desktop.getDesktop().browse(caveSearchUri(title))
                failure = null
            } catch (error: Exception) {
                failure = error.message ?: "Couldn't open your browser."
            }
        }) { Text("Search in browser") }
        failure?.let { Text(it, color = AniLifeColors.Destructive, fontSize = 12.sp) }
    }
}

@Composable
fun AnimeWatchScreen(
    detail: AnimeDetail,
    repository: AniListRepository,
    providers: AnimeVideoProviders,
    initialEpisode: Double? = null,
    initialDub: Boolean = false,
    preferredLanguage: String? = null,
    fallbackLanguage: String? = null,
    serverSelectionEnabled: Boolean = false,
    active: Boolean = true,
    serverPriority: List<me.enivzoy.anilife.app.data.ServerPreference> = emptyList(),
    caveMode: Boolean = false,
    privatePlayback: Boolean = false,
    continueStore: me.enivzoy.anilife.app.data.ContinueStore = ContinueStoreInstance,
    onBack: () -> Unit,
    onPlay: (String, String, Map<String, String>, List<AnimeVideoSource>, Double, String?, List<Double>, Map<Double, String>, Map<Double, String>) -> Unit,
) {
    val anilistId = detail.id
    val title = detail.title
    val currentServerPriority by rememberUpdatedState(serverPriority)
    val aniListEntries by me.enivzoy.anilife.app.data.TrackingAccount.entries.collectAsState()
    val continueEntries by continueStore.entries.collectAsState()
    val watchedEpisodes = if (caveMode) 0 else aniListEntries.firstOrNull {
        it.anime.id == anilistId || (it.malId != null && it.malId == detail.malId)
    }?.progress ?: 0
    val continueProgress = if (privatePlayback) null else continueEntries.firstOrNull { it.anime.id == anilistId }?.progress
    var episodes by remember(anilistId) { mutableStateOf<List<AnimeEpisode>>(emptyList()) }
    var loading by remember(anilistId) { mutableStateOf(true) }
    var error by remember(anilistId) { mutableStateOf<String?>(null) }
    var resolving by remember(anilistId) { mutableStateOf<Double?>(null) }
    var selectedEpisode by remember(anilistId) { mutableStateOf(initialEpisode) }
    var sources by remember(anilistId) { mutableStateOf<List<AnimeVideoSource>>(emptyList()) }
    var resolveAttempt by remember(anilistId) { mutableStateOf(0) }
    var refreshRequested by remember(anilistId) { mutableStateOf<Pair<Double, Boolean>?>(null) }
    var playWhenResolved by remember(anilistId, initialEpisode, serverSelectionEnabled) {
        mutableStateOf(initialEpisode.takeUnless { serverSelectionEnabled })
    }
    var dub by remember(anilistId) { mutableStateOf(initialDub) }
    val storedLocalEntries by repository.localEpisodes.collectAsState()
    val localEntries = if (caveMode) emptyList() else storedLocalEntries
    var onlineOverride by remember(anilistId, selectedEpisode, dub) { mutableStateOf(false) }

    LaunchedEffect(anilistId) {
        loading = true
        error = null
        try {
            val found = providers.episodes(anilistId, detail.episodes, detail.malId)
            val missingTitles = found.filter { it.title.isNullOrBlank() }.map { it.number }
            val withTitles = if (!caveMode && missingTitles.isNotEmpty()) {
                val metadataTitles = repository.episodeTitles(
                    AnimeCard(
                        id = detail.id,
                        title = detail.title,
                        titleRomaji = detail.titleRomaji,
                        titleEnglish = detail.titleEnglish,
                        titleNative = detail.titleNative,
                        malId = detail.malId,
                    ),
                    missingTitles,
                )
                found.map { episode ->
                    episode.copy(title = episode.title?.takeIf(String::isNotBlank) ?: metadataTitles[episode.number])
                }
            } else {
                found
            }
            val localNumbers = LocalPlayback.availableEpisodes(localEntries, anilistId, title)
            episodes = (withTitles + localNumbers.map { AnimeEpisode(it, null) })
                .distinctBy { it.number }
                .sortedBy { it.number }
            if (episodes.isEmpty()) error = "No provider episodes were found for this title."
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            val localNumbers = LocalPlayback.availableEpisodes(localEntries, anilistId, title)
            episodes = localNumbers.map { AnimeEpisode(it, null) }
            error = if (episodes.isEmpty()) failure.message ?: "Couldn't load video providers." else null
        } finally {
            loading = false
        }
    }

    val activeEpisode = selectedEpisode
    val searchKey = listOf(anilistId, activeEpisode, dub, preferredLanguage, fallbackLanguage, onlineOverride, active, resolveAttempt)
    val scope = rememberCoroutineScope()
    var searchJob by remember(searchKey) { mutableStateOf<Job?>(null) }
    var searchGeneration by remember(searchKey) { mutableStateOf(0) }
    var searchStatus by remember(searchKey) { mutableStateOf<String?>(null) }
    DisposableEffect(searchKey) {
        onDispose { searchGeneration++; searchJob?.cancel(); searchJob = null }
    }
    fun cancelSearch() {
        searchGeneration++
        searchJob?.cancel()
        searchJob = null
        searchStatus = "Server search cancelled."
    }
    fun findMore() {
        val episode = activeEpisode ?: return
        if (!active || searchJob?.isActive == true) return
        val generation = ++searchGeneration
        searchStatus = "Searching for more servers..."
        searchJob = scope.launch {
            try {
                var failed = 0
                searchServerBatches(
                    automatic = false,
                    lookup = {
                        var left = 0
                        val found = providers.sources(
                            anilistId = anilistId,
                            malId = detail.malId,
                            titles = listOfNotNull(detail.title, detail.titleRomaji, detail.titleNative) + detail.synonyms,
                            episode = episode,
                            dub = dub,
                            adult = caveMode || me.enivzoy.anilife.app.data.adultProviderLookup(detail.isAdult, detail.genres),
                            language = preferredLanguage,
                            fallbackLanguage = fallbackLanguage,
                            findMore = true,
                            onProgress = { attempt, total ->
                                scope.launch { if (generation == searchGeneration) searchStatus = "Searching batch ($attempt of $total)..." }
                            },
                            onRemaining = { left = it },
                            onProviderFailures = { failed += it },
                        )
                        found to left
                    },
                    apply = { found, left ->
                        if (generation != searchGeneration) throw CancellationException("Search superseded")
                        sources = me.enivzoy.anilife.app.data.prioritizeServers(
                            me.enivzoy.anilife.app.data.mergeVideoSources(sources + found), currentServerPriority,
                        )
                        searchStatus = "Searching servers: $left providers remaining..."
                        if (sources.isNotEmpty()) error = null
                        false
                    },
                )
                if (generation != searchGeneration) return@launch
                searchStatus = if (failed > 0) "Search complete. $failed providers could not be checked." else "Search complete. No more providers to search."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (generation == searchGeneration) searchStatus = "Couldn't search servers: ${failure.message ?: "unknown error"}"
            } finally {
                if (generation == searchGeneration) {
                    searchGeneration++
                    searchJob = null
                }
            }
        }
    }
    val visibleSources = me.enivzoy.anilife.app.data.prioritizeServers(sources, serverPriority)

    fun playSource(episodeValue: Double, source: AnimeVideoSource, availableSources: List<AnimeVideoSource>) {
        val episode = episodes.firstOrNull { it.number == episodeValue }
        val number = episodeNumber(episodeValue)
        me.enivzoy.anilife.app.data.ServerLog.info("Playback selected episode=$episodeValue ${me.enivzoy.anilife.app.data.ServerLog.label(source)}")
        onPlay(
            "$title · Episode $number · ${source.provider} ${source.quality ?: source.format.uppercase()}",
            source.url,
            source.headers,
            availableSources,
            episodeValue,
            episode?.title?.takeIf(String::isNotBlank),
            episodes.map(AnimeEpisode::number),
            episodes.mapNotNull { item -> item.title?.takeIf(String::isNotBlank)?.let { item.number to it } }.toMap(),
            episodes.mapNotNull { item -> item.thumbnail?.takeIf(String::isNotBlank)?.let { item.number to it } }.toMap(),
        )
    }

    fun playLocalEntry(entry: LocalEpisode) {
        val number = episodeNumber(entry.episode)
        val quality = if (entry.isUpscaled()) "4K · On device" else "Downloaded"
        val series = LocalPlayback.seriesEpisodes(localEntries, anilistId, title, detail.episodes)
        val titles = episodes.mapNotNull { item ->
            item.title?.takeIf(String::isNotBlank)?.let { item.number to it }
        }.toMap()
        val thumbnails = episodes.mapNotNull { item ->
            item.thumbnail?.takeIf(String::isNotBlank)?.let { item.number to it }
        }.toMap()
        onPlay(
            "$title · Episode $number · $quality",
            entry.path.toUri().toString(),
            emptyMap(),
            emptyList(),
            entry.episode,
            entry.episodeTitle ?: episodes.firstOrNull { it.number == entry.episode }?.title,
            series,
            titles,
            thumbnails,
        )
    }

    val localEntry = remember(localEntries, anilistId, activeEpisode, dub, onlineOverride) {
        val episode = activeEpisode ?: return@remember null
        if (onlineOverride) return@remember null
        LocalPlayback.find(
            entries = localEntries,
            animeId = anilistId,
            title = title,
            episode = episode,
            audio = if (dub) "dub" else "sub",
        )
    }

    LaunchedEffect(
        anilistId,
        activeEpisode,
        resolveAttempt,
        episodes.isNotEmpty(),
        localEntry,
        preferredLanguage,
        fallbackLanguage,
    ) {
        if (activeEpisode == null || episodes.isEmpty()) return@LaunchedEffect
        val local = localEntry
        if (local != null) {
            refreshRequested = null
            sources = emptyList()
            error = null
            resolving = null
            if (playWhenResolved == activeEpisode) {
                playWhenResolved = null
                playLocalEntry(local)
            }
            return@LaunchedEffect
        }
        val startedAt = System.nanoTime()
        val refresh = refreshRequested == (activeEpisode to dub)
        refreshRequested = null
        resolving = activeEpisode
        try {
            val resolved = providers.sources(
                anilistId = anilistId,
                malId = detail.malId,
                titles = listOfNotNull(detail.title, detail.titleRomaji, detail.titleNative) + detail.synonyms,
                episode = activeEpisode,
                dub = dub,
                refresh = refresh,
                adult = caveMode || me.enivzoy.anilife.app.data.adultProviderLookup(detail.isAdult, detail.genres),
                language = preferredLanguage,
                fallbackLanguage = fallbackLanguage,
            )
            val enabled = me.enivzoy.anilife.app.data.prioritizeServers(resolved, currentServerPriority)
            val matching = enabled.filter { me.enivzoy.anilife.app.data.matchesRequestedAudio(it, dub) }
            sources = enabled
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
            if (enabled.isEmpty() || (matching.isEmpty() && playWhenResolved == activeEpisode)) {
                me.enivzoy.anilife.app.data.ServerLog.warn("No enabled playback server episode=$activeEpisode resolved=${resolved.size}")
                logger.warn { "stream resolution found no enabled servers; episode=$activeEpisode audio=$dub elapsedMs=$elapsedMs" }
                playWhenResolved = null
                error = if (enabled.isEmpty() && resolved.isNotEmpty()) "All available servers are disabled in Settings > Servers." else "No ${if (dub) "dub" else "sub"} streams were returned. Try another episode or audio track."
            } else {
                logger.info { "stream resolved episode=$activeEpisode audio=$dub servers=${resolved.size} elapsedMs=$elapsedMs" }
                error = null
                if (playWhenResolved == activeEpisode) {
                    playWhenResolved = null
                    playSource(activeEpisode, matching.first(), enabled)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            sources = emptyList()
            playWhenResolved = null
            error = failure.message ?: "Couldn't resolve episode streams."
        } finally {
            resolving = null
        }
    }

    Column(
        Modifier.fillMaxSize().background(AniLifeColors.Background).padding(horizontal = 26.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        WatchHero(detail = detail, onBack = onBack, episodeCount = episodes.size)

        if (!serverSelectionEnabled && activeEpisode != null) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                when {
                    loading -> LoadingState("Finding episodes")
                    episodes.isEmpty() -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        EmptyState(error ?: "No episodes are available.")
                        if (caveMode) CaveSearchFallback(title)
                    }
                    resolving == activeEpisode || playWhenResolved == activeEpisode -> LoadingState("Finding the best available stream")
                    else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        EmptyState(error ?: "Couldn't start this episode.")
                        Button(onClick = {
                            playWhenResolved = activeEpisode
                            refreshRequested = activeEpisode to dub
                            sources = emptyList()
                            error = null
                            resolving = activeEpisode
                            resolveAttempt++
                        }) { Text("Try again") }
                        if (caveMode) CaveSearchFallback(title)
                    }
                }
            }
        } else {
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(
                Modifier.weight(if (serverSelectionEnabled) 0.56f else 1f).fillMaxSize().clip(RoundedCornerShape(18.dp))
                    .background(AniLifeColors.Card).border(1.dp, Color.White.copy(alpha = 0.06f), RoundedCornerShape(18.dp))
                    .padding(18.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("EPISODES", color = AniLifeColors.MutedForeground, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
                        Text("Choose where to start", color = AniLifeColors.Foreground, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    }
                    if (episodes.isNotEmpty()) MetaPill("${episodes.size} episodes")
                }
                Spacer(Modifier.height(12.dp))
                when {
                    loading -> LoadingState("Finding episodes")
                    episodes.isEmpty() -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        EmptyState(error ?: "No episodes are available.")
                        if (caveMode) CaveSearchFallback(title)
                    }
                    else -> {
                        val episodeListState = rememberLazyListState()
                        Box(Modifier.weight(1f)) {
                            LazyColumn(Modifier.fillMaxSize(), state = episodeListState, verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                items(episodes, key = { it.number }) { episode ->
                                    val local = LocalPlayback.find(
                                        entries = localEntries,
                                        animeId = anilistId,
                                        title = title,
                                        episode = episode.number,
                                        audio = if (dub) "dub" else "sub",
                                    )
                                    EpisodeRow(
                                        episode = episode,
                                        selected = selectedEpisode == episode.number,
                                        loading = resolving == episode.number,
                                        progress = episodeWatchProgress(episode.number, watchedEpisodes, continueProgress),
                                        downloaded = local,
                                        onSelect = {
                                            selectedEpisode = episode.number
                                            playWhenResolved = episode.number.takeUnless { serverSelectionEnabled }
                                            sources = emptyList()
                                            error = null
                                            resolving = episode.number
                                            resolveAttempt++
                                        },
                                        onPlay = {
                                            if (local != null) {
                                                selectedEpisode = episode.number
                                                playLocalEntry(local)
                                            } else {
                                                selectedEpisode = episode.number
                                                playWhenResolved = episode.number
                                                sources = emptyList()
                                                error = null
                                                resolving = episode.number
                                                resolveAttempt++
                                            }
                                        },
                                    )
                                }
                            }
                            PageScrollbar(episodeListState, Modifier.align(Alignment.CenterEnd))
                        }
                    }
                }
            }

            if (serverSelectionEnabled) Column(
                Modifier.weight(0.44f).fillMaxSize().clip(RoundedCornerShape(18.dp))
                    .background(AniLifeColors.Card).border(1.dp, Color.White.copy(alpha = 0.06f), RoundedCornerShape(18.dp))
                    .padding(18.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("AVAILABLE SERVERS", color = AniLifeColors.MutedForeground, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
                        Text(
                            activeEpisode?.let { "Episode ${episodeNumber(it)}" } ?: "Select an episode",
                            color = AniLifeColors.Foreground,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(11.dp)).background(Color.Black.copy(alpha = 0.28f)).padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    AudioChoice("Sub", selected = !dub, modifier = Modifier.weight(1f)) {
                        if (dub) {
                            dub = false
                            refreshSources(selectedEpisode) { sources = emptyList(); error = null; resolving = selectedEpisode; resolveAttempt++ }
                        }
                    }
                    AudioChoice("Dub", selected = dub, modifier = Modifier.weight(1f)) {
                        if (!dub) {
                            dub = true
                            refreshSources(selectedEpisode) { sources = emptyList(); error = null; resolving = selectedEpisode; resolveAttempt++ }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                if (active && activeEpisode != null && localEntry == null) {
                    OutlinedButton(
                        onClick = { if (searchJob?.isActive == true) cancelSearch() else findMore() },
                        enabled = searchJob?.isActive == true || resolving != activeEpisode,
                    ) { Text(if (searchJob?.isActive == true) "Cancel search" else "Find more servers", fontSize = 12.sp) }
                    searchStatus?.let { Text(it, color = AniLifeColors.MutedForeground, fontSize = 12.sp, modifier = Modifier.padding(vertical = 5.dp)) }
                }
                Text("SERVER", color = AniLifeColors.MutedForeground, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
                Spacer(Modifier.height(7.dp))
                when {
                    activeEpisode == null -> EmptyState("Pick an episode to see available servers.")
                    localEntry != null -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "On your device",
                                Modifier.clip(CircleShape).background(AniLifeColors.Gold).padding(horizontal = 9.dp, vertical = 4.dp),
                                color = AniLifeColors.GoldForeground,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            if (localEntry.isUpscaled()) {
                                Text(
                                    "4K UPSCALED",
                                    color = AniLifeColors.Gold,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                        Text(
                            localEntry.path.fileName?.toString().orEmpty(),
                            color = Color.White.copy(alpha = 0.6f),
                            fontSize = 11.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Button(
                            onClick = { playLocalEntry(localEntry) },
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(17.dp))
                            Text("Play downloaded", modifier = Modifier.padding(start = 4.dp), fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                onlineOverride = true
                                sources = emptyList()
                                error = null
                                resolving = activeEpisode
                                resolveAttempt++
                            },
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text("Use an online provider", fontSize = 12.sp)
                        }
                    }
                    resolving == activeEpisode && sources.isEmpty() -> LoadingState("Checking servers")
                    visibleSources.isEmpty() && searchJob?.isActive == true -> LoadingState(searchStatus ?: "Searching for more servers...")
                    visibleSources.isEmpty() -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        EmptyState(error ?: "No servers are available for this episode.")
                        if (caveMode) CaveSearchFallback(title)
                    }
                    else -> {
                        val grouped = visibleSources.groupBy {
                            val kind = it.audioKind ?: if (it.audio.equals("Dub", true)) "dub" else "original"
                            kind to it.resolvedLanguage
                        }
                        val serverListState = rememberLazyListState()
                        Box(Modifier.weight(1f)) {
                            LazyColumn(Modifier.fillMaxSize(), state = serverListState, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                grouped.forEach { (group, langSources) ->
                                    val (kind, language) = group
                                    val kindLabel = langSources.firstOrNull()?.audioKindLabel ?: kind
                                    item(key = "audio-$kind-$language") {
                                        Text(
                                            "$kindLabel · $language".uppercase(),
                                            color = AniLifeColors.MutedForeground,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 1.5.sp,
                                            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                                        )
                                    }
                                    items(
                                        langSources,
                                        key = { "${it.provider}:${it.audio}:${it.server}:${it.url}:${it.language}:${it.audioKind}" },
                                    ) { source ->
                                        ServerRow(source = source) {
                                            val serverName = source.server.takeIf(String::isNotBlank) ?: source.provider
                                            ActionBreadcrumbs.record("Clicked server: $serverName")
                                            logger.info {
                                            "server selected provider=${source.provider} server=${source.server} " +
                                                "quality=${source.quality} headers=${source.headers.keys.sorted().joinToString(",")}"
                                        }
                                            if (searchJob?.isActive == true) cancelSearch()
                                            playSource(activeEpisode, source, visibleSources)
                                        }
                                    }
                                }
                            }
                            PageScrollbar(serverListState, Modifier.align(Alignment.CenterEnd))
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun WatchHero(detail: AnimeDetail, onBack: () -> Unit, episodeCount: Int) {
    Box(Modifier.fillMaxWidth().height(176.dp).clip(RoundedCornerShape(20.dp)).background(AniLifeColors.Card)) {
        RemoteImage(
            url = detail.banner ?: detail.cover,
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            placeholderColor = AniLifeColors.Card,
            tint = Color.Black.copy(alpha = 0.38f),
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.horizontalGradient(listOf(Color.Black.copy(alpha = 0.68f), Color.Transparent, Color.Black.copy(alpha = 0.18f))),
            ),
        )
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, AniLifeColors.Background.copy(alpha = 0.85f)))))
        OutlinedButton(
            onClick = onBack,
            modifier = Modifier.align(Alignment.TopStart).padding(14.dp),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)),
        ) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back", modifier = Modifier.size(17.dp))
            Text("Back to anime", modifier = Modifier.padding(start = 6.dp), fontSize = 12.sp)
        }
        Column(Modifier.align(Alignment.BottomStart).padding(horizontal = 22.dp, vertical = 18.dp)) {
            Text("WATCH ANIME", color = Color.White.copy(alpha = 0.66f), fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.7.sp)
            Text(detail.title, color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(5.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                detail.format?.let { MetaPill(it.replace('_', ' ')) }
                if (detail.year != null) MetaPill(detail.year.toString())
                if (episodeCount > 0) MetaPill("$episodeCount episodes")
            }
        }
    }
}

@Composable
private fun EpisodeRow(
    episode: AnimeEpisode,
    selected: Boolean,
    loading: Boolean,
    progress: EpisodeWatchProgress?,
    downloaded: LocalEpisode? = null,
    onSelect: () -> Unit,
    onPlay: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape)
            .background(
                when {
                    selected -> AniLifeColors.Primary.copy(alpha = 0.12f)
                    progress?.watched == true -> AniLifeColors.Primary.copy(alpha = 0.07f)
                    else -> Color.White.copy(alpha = 0.035f)
                },
            )
            .border(
                1.dp,
                when {
                    selected -> AniLifeColors.Primary.copy(alpha = 0.7f)
                    progress?.watched == true -> AniLifeColors.Primary.copy(alpha = 0.32f)
                    else -> Color.Transparent
                },
                shape,
            )
            .clickable(onClick = onSelect).padding(horizontal = 13.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(42.dp).clip(RoundedCornerShape(9.dp)).background(if (selected) Color.White else Color.White.copy(alpha = 0.08f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(episodeNumber(episode.number), color = if (selected) AniLifeColors.Background else Color.White.copy(alpha = 0.82f), fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(episode.label, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(episode.title?.takeIf(String::isNotBlank) ?: "Episode ${episodeNumber(episode.number)}", color = Color.White.copy(alpha = 0.52f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            progress?.let { EpisodeProgressBar(it.fraction, Modifier.padding(top = 5.dp)) }
        }
        if (downloaded != null) {
            Text(
                if (downloaded.isUpscaled()) "4K" else "Downloaded",
                Modifier
                    .clip(CircleShape)
                    .background(if (downloaded.isUpscaled()) AniLifeColors.Gold else AniLifeColors.Primary)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                color = if (downloaded.isUpscaled()) AniLifeColors.GoldForeground else AniLifeColors.PrimaryForeground,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.width(6.dp))
        }
        if (selected) {
            Icon(Icons.Rounded.CheckCircle, contentDescription = "Selected", tint = Color.White, modifier = Modifier.size(19.dp))
            Spacer(Modifier.width(6.dp))
        }
        IconButton(onClick = onPlay, enabled = !loading) {
            if (loading) {
                CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
            } else {
                Icon(
                    Icons.Rounded.PlayArrow,
                    contentDescription = "Play episode ${episodeNumber(episode.number)} using the best available server",
                    tint = Color.White,
                )
            }
        }
    }
}

@Composable
private fun ServerRow(source: AnimeVideoSource, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp)).background(Color.White.copy(alpha = 0.045f))
            .border(1.dp, Color.White.copy(alpha = 0.07f), RoundedCornerShape(13.dp)).padding(13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    source.provider,
                    Modifier.weight(1f, fill = false),
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                SourceBadge(
                    source.audioKindLabel.uppercase(),
                    if (source.audioKindLabel.contains("Dub", true)) AniLifeColors.Gold else AniLifeColors.Primary,
                )
                SourceBadge(source.resolvedLanguage, Color.White.copy(alpha = 0.72f))
            }
            Text(
                listOfNotNull(source.server.takeIf(String::isNotBlank), source.quality, source.format.uppercase()).joinToString(" · "),
                color = Color.White.copy(alpha = 0.52f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(10.dp))
        Button(onClick = onClick, shape = RoundedCornerShape(10.dp)) {
            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(17.dp))
            Text("Play", modifier = Modifier.padding(start = 4.dp), fontSize = 12.sp)
        }
    }
}

@Composable
private fun SourceBadge(text: String, color: Color) {
    Text(
        text,
        Modifier.clip(CircleShape).background(color.copy(alpha = 0.14f)).padding(horizontal = 7.dp, vertical = 2.dp),
        color = color,
        fontSize = 9.sp,
        fontWeight = FontWeight.Bold,
        maxLines = 1,
    )
}

@Composable
private fun AudioChoice(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.clip(RoundedCornerShape(8.dp))
            .background(if (selected) Color.White else Color.Transparent)
            .clickable(onClick = onClick).padding(vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (selected) AniLifeColors.Background else Color.White.copy(alpha = 0.7f), fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun MetaPill(text: String) {
    Text(
        text,
        Modifier.clip(CircleShape).background(Color.Black.copy(alpha = 0.35f)).padding(horizontal = 9.dp, vertical = 4.dp),
        color = Color.White.copy(alpha = 0.84f), fontSize = 10.sp, fontWeight = FontWeight.SemiBold,
    )
}

@Composable
private fun LoadingState(label: String) {
    Row(Modifier.fillMaxWidth().padding(20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
        Text(label, color = AniLifeColors.MutedForeground, fontSize = 12.sp, modifier = Modifier.padding(start = 10.dp))
    }
}

@Composable
private fun EmptyState(message: String) {
    Text(message, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 18.dp), color = AniLifeColors.MutedForeground, fontSize = 12.sp)
}

private fun episodeNumber(number: Double): String = if (number % 1.0 == 0.0) number.toLong().toString() else number.toString()

private inline fun refreshSources(episode: Double?, update: () -> Unit) {
    if (episode != null) update()
}

