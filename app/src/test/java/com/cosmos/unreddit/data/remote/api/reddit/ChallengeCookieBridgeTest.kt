package com.cosmos.unreddit.data.remote.api.reddit

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The challenge → native-jar cookie bridge (2.5.115).
 *
 * After the in-app challenge passes, the WebView's cookies (HttpOnly
 * included) are replayed into the shared native jar under BOTH reddit hosts,
 * exactly as a browser jar would, so the very next native search request
 * carries the grant. This pins the header-view parser (the API-26 fallback
 * path) and the replay contract; the reflected `getCookies` harvest itself is
 * device behaviour (logged with names + sizes so the device log settles it).
 */
class ChallengeCookieBridgeTest {

    @Test
    fun `cookie header view parses with sane defaults`() {
        val cookies = RedditCookieJar.parseCookieHeader(
            "gate_token=abc123; edge_bucket=xyz; =novalue; ; malformed"
        )
        assertEquals(2, cookies.size)
        val gate = cookies.first { it.name == "gate_token" }
        assertEquals("abc123", gate.value)
        assertTrue("must serve the apex host", gate.matches("https://reddit.com/".toHttpUrl()))
        assertTrue("must serve www", gate.matches("https://www.reddit.com/".toHttpUrl()))
        assertTrue("https-only", gate.secure)
    }

    @Test
    fun `empty and blank inputs yield nothing`() {
        assertTrue(RedditCookieJar.parseCookieHeader("").isEmpty())
        assertTrue(RedditCookieJar.parseCookieHeader("   ;  ;").isEmpty())
    }

    @Test
    fun `replay makes the grant visible to native search requests on both hosts`() {
        val jar = RedditCookieJar()
        val cookies = RedditCookieJar.parseCookieHeader("gate_token=abc123")
        RedditCookieJar.replayInto(jar, cookies)

        val forSearch = jar.loadForRequest("https://www.reddit.com/search/?q=piracy".toHttpUrl())
        assertTrue(
            "native search must carry the gate cookie",
            forSearch.any { it.name == "gate_token" && it.value == "abc123" }
        )
        assertTrue(
            "the over18 consent cookie must ride along as always",
            forSearch.any { it.name == "over18" }
        )
        val forApex = jar.loadForRequest("https://reddit.com/r/piracy/hot/".toHttpUrl())
        assertTrue("apex host replay too", forApex.any { it.name == "gate_token" })
    }

    @Test
    fun `empty captures change nothing`() {
        val jar = RedditCookieJar()
        RedditCookieJar.replayInto(jar, emptyList())
        assertEquals(
            listOf("over18"),
            jar.loadForRequest("https://www.reddit.com/search/?q=x".toHttpUrl()).map { it.name }
        )
    }
}
