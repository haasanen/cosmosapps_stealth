package com.cosmos.unreddit.data.remote.api.reddit.source

import com.cosmos.unreddit.data.model.Sort
import com.cosmos.unreddit.data.remote.api.reddit.model.AboutChild
import com.cosmos.unreddit.data.remote.api.reddit.model.PostChild
import com.cosmos.unreddit.di.NetworkModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 2026-12-08: reddit closed the anonymous RSS lane — the canonical-name oracle started
 * answering **404 even for the correctly-cased feed** (measured live for /r/Piracy from
 * this host, matching the owner's phone log in the same hour; his r/piracy search hit
 * the dead oracle exactly this way). Fix under test: when the RSS oracle yields nothing,
 * the source probes deterministic case variants through the still-working SSR lane and
 * trusts ONLY a page carrying `shreddit-subreddit-header` (wrong-case and nonexistent
 * names both return a header-less shell).
 *
 * Fixtures:
 *  - gbh_shell.html         360 KB header-less chrome shell (generic; reused here —
 *                           the shell carries no subreddit name)
 *  - piracy_canonical.html  the real /r/Piracy page, derived from the byte-exact
 *                           gbh_canonical.html by renaming every GingerbreadHouses
 *                           occurrence to Piracy (same card/structure counts).
 */
class DeadRssCaseFallbackTest {

    private lateinit var source: RedditOfficialSource
    private val requestedUrls = mutableListOf<String>()

    private fun loadFixture(name: String): String {
        val stream = javaClass.classLoader.getResourceAsStream("reddit_ssr/$name")
            ?: throw IllegalStateException("missing test resource: reddit_ssr/$name")
        return stream.bufferedReader().use { it.readText() }
    }

    private fun response(req: okhttp3.Request, code: Int, body: String): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Not Found")
            .header("Content-Type", "text/html; charset=utf-8")
            .body(body.toResponseBody("text/html".toMediaTypeOrNull()))
            .build()

    private fun buildSource(): RedditOfficialSource {
        val stub = Interceptor { chain ->
            val req = chain.request()
            requestedUrls += req.url.toString()
            val path = req.url.encodedPath
            when {
                // The dead anonymous RSS lane: 404 for ANY feed path.
                path.contains(".rss") -> response(req, 404, "not found")
                // Correctly-cased community (feed page or about page) → the real page.
                path.contains("/r/Piracy/hot/") -> response(req, 200, loadFixture("piracy_canonical.html"))
                path == "/r/Piracy/" -> response(req, 200, loadFixture("piracy_canonical.html"))
                // Everything else (wrong-case feed/about, svc continuations) → shell.
                else -> response(req, 200, loadFixture("gbh_shell.html"))
            }
        }
        val client = OkHttpClient.Builder()
            .callTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(stub)
            .build()
        return RedditOfficialSource(client, NetworkModule.provideRedditMoshi(), Dispatchers.Default)
    }

    @Before
    fun setUp() {
        requestedUrls.clear()
        source = buildSource()
    }

    @Test
    fun `dead rss lane recovers wrong-case sub via SSR case-variant probe`() = runBlocking {
        val listing = source.getSubreddit("piracy", Sort.HOT, null, null)
        val posts = listing.data.children.filterIsInstance<PostChild>()
        assertEquals("shell page must be retried with the probed canonical case", 3, posts.size)
        assertTrue(posts.first().data.subreddit.contains("Piracy"))
        assertTrue("the dead RSS lane must still be probed first", requestedUrls.any { it.contains(".rss") })
        assertTrue(
            "expected the 'Piracy' variant probe",
            requestedUrls.any { it == "https://www.reddit.com/r/Piracy/" }
        )
        assertTrue(
            "expected a feed re-fetch against /r/Piracy/hot/",
            requestedUrls.any { it.contains("/r/Piracy/hot/") }
        )
        assertEquals(posts.size, posts.map { it.data.name }.toSet().size)
    }

    @Test
    fun `dead rss lane recovers wrong-case about page via SSR probe`() = runBlocking {
        val child = source.getSubredditInfo("piracy")
        val about = child as? AboutChild
            ?: throw AssertionError("expected AboutChild, got $child")
        assertEquals("about must come from the probed canonical page", "Piracy", about.data.title)
        assertTrue(
            "expected the 'Piracy' variant probe",
            requestedUrls.any { it == "https://www.reddit.com/r/Piracy/" }
        )
    }

    @Test
    fun `nonexistent sub still errors with the case-sensitive hint`() = runBlocking {
        val err = runCatching { source.getSubreddit("lucia", Sort.HOT, null, null) }.exceptionOrNull()
        val ioe = err as? IOException ?: throw AssertionError("expected IOException, got $err")
        val sb = StringBuilder()
        var t: Throwable? = ioe
        while (t != null) {
            sb.append(t.message).append(' ')
            t = t.cause
        }
        val msg = sb.toString()
        assertTrue("message must name the sub and the case hint, got: $msg",
            msg.contains("lucia") && msg.contains("check the spelling"))
        // The probe must not spin: exactly the two case candidates tried, nothing more.
        assertTrue(requestedUrls.filter { it.contains("/r/Lucia/") }.size <= 1)
    }

    @Test
    fun `case variants are deterministic and minimal`() {
        assertEquals(listOf("Lucia"), source.caseVariants("lucia"))
        assertEquals(listOf("Cool_mavs", "Cool_Mavs", "CoolMavs"), source.caseVariants("cool_mavs"))
        assertEquals(emptyList<String>(), source.caseVariants("Piracy"))
        assertEquals(emptyList<String>(), source.caseVariants("ALLCAPS"))
    }
}
