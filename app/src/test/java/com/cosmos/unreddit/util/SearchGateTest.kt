package com.cosmos.unreddit.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The search-gate window (2.5.115): the live capture showed the challenge
 * grant lives only 60-120 s and is PAIRED with the WebView user-agent that
 * earned it — these pin the window boundary, the UA pairing (search URLs
 * only, so a search can never perturb the working feed/comment lanes), and
 * the WebView-marker strip the gate itself depends on.
 */
class SearchGateTest {

    @Test
    fun `empty gate answers nothing`() {
        SearchGate.clear()
        assertFalse(SearchGate.isValid(1_000L))
        assertNull(SearchGate.uaFor("https://www.reddit.com/search/?q=x", 1_000L))
    }

    @Test
    fun `adopted gate covers the measured window then lapses`() {
        SearchGate.clear()
        SearchGate.adopt("WebViewUA/1.0", 1_000L)
        assertTrue(SearchGate.isValid(1_000L))
        assertTrue(SearchGate.isValid(1_000L + SearchGate.VALID_WINDOW_MS - 1))
        assertFalse(SearchGate.isValid(1_000L + SearchGate.VALID_WINDOW_MS))
        assertFalse(SearchGate.isValid(999L)) // clock must never run the gate backwards
    }

    @Test
    fun `gate ua applies to search urls only`() {
        SearchGate.clear()
        SearchGate.adopt("WebViewUA/1.0", 5_000L)
        assertEquals(
            "WebViewUA/1.0",
            SearchGate.uaFor("https://www.reddit.com/r/cool_mavs/search/?q=x", 5_500L)
        )
        assertEquals(
            "WebViewUA/1.0",
            SearchGate.uaFor("https://www.reddit.com/search/?q=x&type=community", 5_500L)
        )
        // feed/comment/about lanes keep their own UA no matter what search did:
        assertNull(SearchGate.uaFor("https://www.reddit.com/r/piracy/hot/", 5_500L))
        assertNull(SearchGate.uaFor("https://www.reddit.com/comments/abc/_/x/_/", 5_500L))
        // and the window lapse revokes it everywhere:
        assertNull(SearchGate.uaFor("https://www.reddit.com/search/?q=x", 5_000L + SearchGate.VALID_WINDOW_MS))
    }

    @Test
    fun `webview markers are stripped so the challenge is served at all`() {
        val stripped = SearchGate.browserUserAgent(
            "Mozilla/5.0 (Linux; Android 16; Pixel 10a) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Version/4.0 Chrome/151.0.0.0 Mobile Safari/537.36"
        )
        assertFalse(stripped.contains("Version/4.0"))
        assertFalse(stripped.contains("wv"))
        assertTrue(stripped.contains("Chrome/151.0.0.0 Mobile Safari/537.36"))
        // legacy '; wv)' form (older WebViews) too:
        val legacy = SearchGate.browserUserAgent(
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko; wv) " +
                "Version/4.0 Chrome/89.0.0.0 Mobile Safari/537.36"
        )
        assertFalse(legacy.contains("wv"))
        assertTrue(legacy.startsWith("Mozilla/5.0"))
    }
}
