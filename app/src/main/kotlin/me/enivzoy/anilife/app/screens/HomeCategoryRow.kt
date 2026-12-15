package me.enivzoy.anilife.app.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.enivzoy.anilife.app.data.AniListRepository
import me.enivzoy.anilife.app.data.HomeSection
import me.enivzoy.anilife.app.ui.AnimePosterCard
import me.enivzoy.anilife.app.ui.HOME_PAGE_LIMIT
import me.enivzoy.anilife.app.ui.HOME_PAGE_SIZE
import me.enivzoy.anilife.app.ui.HomeCarousel
import me.enivzoy.anilife.core.model.AnimeCard
import me.enivzoy.anilife.core.model.HomeCategory

@Composable
internal fun HomeCategoryRow(
	title: String,
	initial: List<AnimeCard>,
	category: HomeCategory,
	repository: AniListRepository,
	infinite: Boolean,
	upscaledIds: Set<Long>,
	onOpen: (Long) -> Unit,
	section: HomeSection,
	drag: HomeDragState,
	onVisible: (AnimeCard) -> Unit = {},
	seedId: Long? = null,
) {
	var cards by remember(category, repository, initial, seedId) { mutableStateOf(initial) }
	var nextPage by remember(category, repository, initial, seedId) { mutableIntStateOf(1) }
	var hasMore by remember(category, repository, initial, seedId) { mutableStateOf(true) }
	var loading by remember(category, repository, initial, seedId) { mutableStateOf(false) }
	var failure by remember(category, repository, initial, seedId) { mutableStateOf<String?>(null) }
	var desiredCount by remember(category, repository, initial, seedId) { mutableIntStateOf(HOME_PAGE_SIZE) }
	var page by remember(category, repository, initial, seedId) { mutableIntStateOf(1) }
	val cutoff = remember(category, repository, initial, seedId) { (System.currentTimeMillis() / 1000 - 900).let { it - it % 900 } }
	val listState = rememberLazyListState()
	val scope = rememberCoroutineScope()

	LaunchedEffect(category, repository, initial, seedId, desiredCount, failure) {
		if (failure != null || !hasMore || (nextPage > 1 && cards.size >= desiredCount)) return@LaunchedEffect
		loading = true
		try {
			var requests = 0
			var emptyGains = 0
			while (hasMore && (nextPage == 1 || cards.size < desiredCount) && requests < 10) {
				val result = repository.homeCategory(category, nextPage, cutoff, seedId)
				val previousSize = if (nextPage == 1) 0 else cards.size
				val merged = mergeHomeCards(if (nextPage == 1) emptyList() else cards, result.cards)
				cards = merged
				if (nextPage > 1 && merged.size <= previousSize) {
					emptyGains++
				} else {
					emptyGains = 0
				}
				nextPage++
				hasMore = result.hasMore
				requests++
				if (emptyGains >= 2) {
					hasMore = false
					break
				}
			}
			if (hasMore && cards.size < desiredCount) failure = "More results are available. Retry to continue loading."
		} catch (cancelled: CancellationException) {
			throw cancelled
		} catch (error: Exception) {
			failure = "Couldn't load more titles: ${error.message ?: "unknown error"}"
		} finally {
			loading = false
		}
	}
	LaunchedEffect(infinite, listState, cards.size, hasMore, failure, loading) {
		if (!infinite || !hasMore || failure != null || loading || nextPage == 1) return@LaunchedEffect
		snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
			.distinctUntilChanged()
			.collect { last ->
				if (last >= 0 && last >= cards.size - 5) desiredCount = maxOf(desiredCount, cards.size + HOME_PAGE_SIZE)
			}
	}
	val availablePages = if (hasMore) HOME_PAGE_LIMIT else homePageCount(cards.size)
	LaunchedEffect(availablePages, infinite) {
		if (!infinite && page > availablePages) {
			page = availablePages
			listState.scrollToItem(0)
		}
	}
	LaunchedEffect(infinite) { listState.scrollToItem(0) }
	val displayPage = if (infinite) 1 else page.coerceAtMost(availablePages)
	val visible = if (infinite) cards else homePage(cards, displayPage)
	Column {
		HomeCarousel(title, visible, { it.id }, listState, infinite, displayPage, availablePages, onPage = { target ->
			page = target
			desiredCount = maxOf(desiredCount, target * HOME_PAGE_SIZE)
			scope.launch { listState.scrollToItem(0) }
		}, onItemVisible = { index -> visible.getOrNull(index)?.let(onVisible) },
			handleModifier = homeHandleModifier(drag, section), rowModifier = homeRowModifier(drag, section),
			dragSource = drag.source == section, onPreview = { drag.setPreview(section, it) },
		) { anime ->
			AnimePosterCard(anime = anime, onClick = { onOpen(anime.id) }, upscaled = anime.id in upscaledIds)
		}
		if (loading) Text("Loading more titles…", modifier = Modifier.padding(start = 32.dp, top = 4.dp))
		failure?.let { message ->
			TextButton(onClick = { failure = null }, modifier = Modifier.padding(start = 24.dp)) { Text("$message Retry") }
		}
	}
}

@Composable
internal fun <T> LocalHomeRow(
	title: String,
	items: List<T>,
	itemKey: (T) -> Any,
	infinite: Boolean,
	section: HomeSection,
	drag: HomeDragState,
	content: @Composable (T) -> Unit,
) {
	var page by remember(section, items.size) { mutableIntStateOf(1) }
	val state = rememberLazyListState()
	val scope = rememberCoroutineScope()
	val count = homePageCount(items.size)
	LaunchedEffect(infinite) { state.scrollToItem(0) }
	val visible = if (infinite) items else homePage(items, page)
	HomeCarousel(title, visible, itemKey, state, infinite, page, count, onPage = {
		page = it
		scope.launch { state.scrollToItem(0) }
	}, handleModifier = homeHandleModifier(drag, section), rowModifier = homeRowModifier(drag, section),
		dragSource = drag.source == section, onPreview = { drag.setPreview(section, it) }, itemContent = content)
}
