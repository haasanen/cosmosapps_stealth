package com.cosmos.unreddit.ui.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2.5.128 "search-as-you-type": the pure burst policy. The website fires no
 * typeahead of its own while logged out (measured 12-20), so every keystroke
 * that costs a request must be justified; this policy is what decides it.
 */
class SuggestionPolicyTest {

    @Test
    fun `single letters never fetch`() {
        assertFalse(shouldSuggestFor("l", ""))
        assertFalse(shouldSuggestFor("a", "unrelated"))
    }

    @Test
    fun `two characters or more fetch when they differ from the submitted query`() {
        assertTrue(shouldSuggestFor("li", ""))
        assertTrue(shouldSuggestFor("lin", "linux kernel"))
    }

    @Test
    fun `a query already on screen is not re-fetched`() {
        // The result tabs show exactly this query — a burst would duplicate
        // the request the submit already made.
        assertFalse(shouldSuggestFor("lin", "lin"))
        assertFalse(shouldSuggestFor("  lin  ", "lin"))
    }

    @Test
    fun `blank text never fetches`() {
        assertFalse(shouldSuggestFor("", ""))
        assertFalse(shouldSuggestFor("   ", "old"))
    }

    @Test
    fun `dropdown order is communities first then posts`() {
        val s = Suggestions(
            subreddits = listOf("linux", "lincoln"),
            posts = listOf(PostSuggestion("1yphk22", "boardgames", "Title here"))
        )
        val items = s.items()
        assertEquals(3, items.size)
        assertTrue(items[0] is SuggestionItem.Community)
        assertTrue(items[1] is SuggestionItem.Community)
        assertTrue(items[2] is SuggestionItem.Post)
        assertFalse(s.isEmpty)
        assertTrue(Suggestions.EMPTY.isEmpty)
        assertTrue(Suggestions(emptyList(), emptyList()).isEmpty)
    }
}
