package com.cosmos.unreddit.data.remote.api.reddit.source

import com.cosmos.unreddit.data.model.Sort
import com.cosmos.unreddit.data.remote.api.reddit.model.PostChild
import com.cosmos.unreddit.di.NetworkModule
import com.cosmos.unreddit.util.SearchChallengePortal
import com.cosmos.unreddit.util.SearchGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The in-app search challenge flow at the SOURCE level (2.5.115): when
 * reddit answers a search with its gate, the fetch must WAIT for the live
 * search screen's challenge session (one solve), then retry exactly once —
 * and when the session cannot help, fail with a message that says so rather
 * than the old generic page error. The browser-handoff era is gone: nothing
 * here (or in the fragments) may hand anything to an external app.
 *
 * (The challenge WebView itself is device behaviour — proven by the device
 * build; everything around it is pinned here.)
 */
class SearchChallengeGateTest {

    private val requests = mutableListOf<String>()
    private val uas = mutableListOf<String?>()

    /** answer mode: how many leading /search/ requests get the gate block */
    private var blockedPrefix = 0
    private var challengeAnswer = false

    private fun loadFixture(name: String): String {
        val stream = javaClass.classLoader.getResourceAsStream("reddit_ssr/$name")
            ?: throw IllegalStateException("missing test resource: reddit_ssr/$name")
        return stream.bufferedReader().use { it.readText() }
    }

    private fun buildSource(): RedditOfficialSource {
        val stub = Interceptor { chain ->
            val req = chain.request()
            requests += req.url.toString()
            uas += req.header("User-Agent")
            val isSearch = req.url.encodedPath.contains("/search/")
            val gate = isSearch && requests.count { it.contains("/search/") } <= blockedPrefix
            val body = if (gate) {
                "<html><head><title>blocked</title></head><body>You've been " +
                    "blocked by network security. What is this page?" +
                    "</body></html>"
            } else {
                loadFixture("fv3_search0.html")
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("stub")
                .header("Content-Type", "text/html; charset=utf-8")
                .body(body.toResponseBody("text/html".toMediaTypeOrNull()))
                .build()
        }
        val client = OkHttpClient.Builder()
            .callTimeout(60, TimeUnit.SECONDS)
            .addInterceptor(stub)
            .build()
        return RedditOfficialSource(client, NetworkModule.provideRedditMoshi(), Dispatchers.Default)
    }

    @Before
    fun setUp() {
        requests.clear()
        blockedPrefix = 0
        challengeAnswer = false
        SearchGate.clear()
    }

    @After
    fun tearDown() {
        // Neutral handler for cross-test hygiene (the portal is process-global).
        SearchChallengePortal.install { _ -> challengeAnswer }
        SearchGate.clear()
    }

    @Test
    fun `gate waits for the challenge session then retries once and renders`() = runBlocking {
        challengeAnswer = true
        // 2.5.121: a blocked search is ONE probe (the js-challenge retry loop
        // is off for search — measured dead and burst-forming), then the
        // challenge, then one retried fetch.
        blockedPrefix = 1
        val source = buildSource()
        // A live search screen is represented by a handler that "solves".
        var solves = 0
        SearchChallengePortal.install { q ->
            solves += 1
            assertEquals("piracy", q)
            true
        }
        val listing = source.searchPost("piracy", Sort.RELEVANCE, null, null)
        val posts = listing.data.children.filterIsInstance<PostChild>()
        assertTrue("the fixture carries search cards", posts.isNotEmpty())
        assertEquals("exactly one challenge round", 1, solves)
        assertEquals("one blocked probe + one retried fetch", 2, requests.size)
    }

    @Test
    fun `dismissed challenge surfaces the gate error, not a silent empty`() = runBlocking {
        challengeAnswer = false
        blockedPrefix = 99
        val source = buildSource()
        var solves = 0
        SearchChallengePortal.install { _ -> solves += 1; false }
        val err = runCatching { source.searchPost("piracy", Sort.RELEVANCE, null, null) }
            .exceptionOrNull()
        val ioe = err as? IOException ?: throw AssertionError("expected IOException, got $err")
        assertTrue(
            "message must name the challenge, got: ${ioe.message}",
            ioe.message?.contains("prove you're human") == true
        )
        assertEquals("the user is asked exactly once", 1, solves)
        assertEquals("no retry after a declined challenge", 1, requests.size)
    }

    @Test
    fun `healthy search never pays the challenge path`() = runBlocking {
        blockedPrefix = 0
        val source = buildSource()
        var solves = 0
        SearchChallengePortal.install { _ -> solves += 1; true }
        val listing = source.searchPost("piracy", Sort.RELEVANCE, null, null)
        assertTrue(listing.data.children.isNotEmpty())
        assertEquals("no gate, no challenge", 0, solves)
        assertEquals(1, requests.size)
    }

    @Test
    fun `gate ua is attached only to search requests inside the window`() = runBlocking {
        SearchGate.clear()
        blockedPrefix = 0
        val source = buildSource()
        // outside any window: the long-standing desktop UA
        source.searchPost("piracy", Sort.RELEVANCE, null, null)
        assertTrue(uas.last()!!.contains("Windows NT"))
        // inside a window: the challenge WebView's UA rides the search call
        SearchGate.adopt("ChallengeWebViewUA/9.9", System.currentTimeMillis())
        source.searchPost("piracy", Sort.RELEVANCE, null, null)
        assertEquals("ChallengeWebViewUA/9.9", uas.last())
        // and non-search lanes are untouched either way:
        assertNull(SearchGate.uaFor("https://www.reddit.com/r/x/hot/", System.currentTimeMillis()))
        SearchGate.clear()
    }
}
