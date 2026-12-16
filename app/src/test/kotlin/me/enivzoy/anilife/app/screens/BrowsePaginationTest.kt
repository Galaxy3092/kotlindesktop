package me.enivzoy.anilife.app.screens

import me.enivzoy.anilife.core.model.AnimeCard
import me.enivzoy.anilife.core.model.SearchPage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrowsePaginationTest {
    private fun card(id: Long) = AnimeCard(id = id, title = "Anime $id")

    @Test
    fun appendingPagesDeduplicatesAndTracksHasNext() {
        val page1 = SearchPage(results = listOf(card(1), card(2)), hasNext = true)
        val page2 = SearchPage(results = listOf(card(2), card(3)), hasNext = false)

        val merged = appendSearchPage(page1, page2)

        assertEquals(listOf(1L, 2L, 3L), merged.results.map { it.id })
        assertFalse(merged.hasNext)

        val page2More = SearchPage(results = listOf(card(4)), hasNext = true)
        assertTrue(appendSearchPage(page1, page2More).hasNext)
    }
}
