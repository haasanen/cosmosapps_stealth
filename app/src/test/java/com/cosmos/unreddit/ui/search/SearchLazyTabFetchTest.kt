package com.cosmos.unreddit.ui.search

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 2.5.125 "search costs three requests": SearchFragment pre-creates all three
 * ViewPager pages (offscreenPageLimit = 2), so every pre-created tab collected
 * its paging flow — and fired its GET — the moment the search screen opened
 * (device log 12-19 18:58:50.108/.110/.112: q=gtavi hit /search/, /?type=community
 * and /?type=user within 4 ms). reddit.com's search makes ONE request; the
 * Communities and Users pages are fetched only when clicked. The ViewModel now
 * gates the subreddit/user flows on first tab-open (SearchFragment
 * markTabVisited); this test models that gate exactly as written.
 */
class SearchLazyTabFetchTest {

    private fun gatedTab(
        data: MutableStateFlow<String>,
        visited: MutableStateFlow<Set<Int>>,
        tab: Int,
        onFetch: () -> Unit
    ) = combine(data, visited) { query, seen -> query to (tab in seen) }
        .distinctUntilChanged() // mirrors the ViewModel: opening another tab
        // re-emits an EQUAL pair and must not restart this tab's load
        .flatMapLatest { (_, opened) ->
            if (opened) {
                onFetch()
                flowOf(Unit)
            } else {
                emptyFlow()
            }
        }

    @Test
    fun `unopened tabs fetch nothing and a first open fetches exactly once`() = runBlocking {
        val data = MutableStateFlow("gtavi")
        val visited = MutableStateFlow(setOf(SearchViewModel.TAB_POST))
        var postFetches = 0
        var subFetches = 0
        var userFetches = 0

        val jobs = listOf(
            launch { gatedTab(data, visited, SearchViewModel.TAB_POST) { postFetches++ }.collect {} },
            launch { gatedTab(data, visited, SearchViewModel.TAB_SUBREDDIT) { subFetches++ }.collect {} },
            launch { gatedTab(data, visited, SearchViewModel.TAB_USER) { userFetches++ }.collect {} }
        )
        delay(20)

        // A search with only the default (posts) tab opened: ONE fetch, like the site.
        assertEquals("posts tab (default page) must load", 1, postFetches)
        assertEquals("unopened communities tab must not fetch", 0, subFetches)
        assertEquals("unopened users tab must not fetch", 0, userFetches)

        // First open of the communities tab starts exactly one initial load.
        visited.value = visited.value + SearchViewModel.TAB_SUBREDDIT
        delay(20)
        assertEquals("first open must load exactly once", 1, subFetches)

        // A new search refetches every tab the user HAS opened (the site's
        // loaded tabs refresh too), and never the ones they haven't.
        data.value = "linux"
        delay(20)
        assertEquals(2, postFetches)
        assertEquals(2, subFetches)
        assertEquals(0, userFetches)

        jobs.forEach { it.cancel() }
    }
}
