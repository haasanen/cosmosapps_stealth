package com.cosmos.unreddit.data.remote.api.reddit.source

import com.cosmos.unreddit.data.model.Sort
import com.cosmos.unreddit.data.model.TimeSorting
import com.cosmos.unreddit.data.remote.api.reddit.model.AboutChild
import com.cosmos.unreddit.data.remote.api.reddit.model.AboutUserChild
import com.cosmos.unreddit.data.remote.api.reddit.model.CommentChild
import com.cosmos.unreddit.data.model.MediaType
import com.cosmos.unreddit.data.model.PostType
import com.cosmos.unreddit.data.remote.api.reddit.model.PostData
import com.cosmos.unreddit.data.remote.api.reddit.model.PostChild
import com.cosmos.unreddit.di.NetworkModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Fixture-based regression tests for the "Reddit (official)" SSR source.
 *
 * These drive the REAL [RedditOfficialSource] — the same OkHttpClient + Moshi pipeline the app
 * uses — against real captured reddit.com server-rendered HTML (fixtures in
 * `src/test/resources/reddit_ssr/`, full pages, not trimmed). The network is stubbed at the
 * OkHttp interceptor level, so the tests run fully offline on the JVM.
 *
 * Beyond pure parsing, they also exercise the live-fetch mechanics that the committed parser-only
 * suite could not see: the JS-challenge resubmit (absolute URL, doubled 16-hex solution, token)
 * and the "load more" continuation partial fetch + merge. If reddit.com changes the contract —
 * a challenge parameter, a card attribute, the continuation selector — a test goes red here
 * (and in CI) before a broken build reaches a device.
 */
class RedditOfficialSourceTest {

    private lateinit var source: RedditOfficialSource

    /** Records the request URLs the source asked for, in order. */
    private val requestedUrls = mutableListOf<String>()

    /** Counts the JS-challenge resubmit requests (GET with a js_challenge=1 param). */
    private val resubmits = mutableListOf<okhttp3.HttpUrl>()

    private fun loadFixture(name: String): String {
        val stream = javaClass.classLoader.getResourceAsStream("reddit_ssr/$name")
            ?: throw IllegalStateException("missing test resource: reddit_ssr/$name")
        return stream.bufferedReader().use { it.readText() }
    }

    private fun loadFixtureBytes(name: String): String = loadFixture(name)

    /**
     * Maps a request URL to the fixture that should answer it, in priority order.
     * The rules follow the URL contract the source builds (see RedditOfficialSource):
     *  - challenge resubmits: `js_challenge=1` in the query
     *  - lazy partials: `/svc/...` (continuations, comment bodies)
     *  - post detail: `/r/{sub}/comments/{id}/`
     *  - user posts: `/user/{u}/submitted/`
     *  - user comments: `/user/{u}/comments/`
     *  - user home (karma): `/user/{u}/`
     *  - search: `/search/` (global) or `/r/{sub}/search/` (in-sub)
     *  - subreddit about: `/r/{sub}/`
     *  - subreddit feed: `/r/{sub}/{sort}/`
     */
    private fun fixtureFor(url: okhttp3.HttpUrl): String {
        requestedUrls += url.toString()
        val path = url.encodedPath
        if (url.queryParameter("js_challenge") == "1") {
            resubmits += url
            return "ra_android_p1.html"
        }
        if (path.startsWith("/svc/")) {
            return when {
                path.contains("community-more-posts") -> "cont_android_p1.html"
                path.contains("profile_posts-more-posts") -> "sub_user_cont.html"
                // search continuation (2.5.117): /svc/shreddit/search/ and
                // /svc/shreddit/r/<sub>/search/ carry the opaque next-page cursor
                path.contains("/search/") -> "svc_search_p2.html"
                path.contains("comment/") -> "" // comment bodies degrade to ""
                else -> ""
            }
        }
        return when {
            // user profile comments: /user/{u}/comments/  (must precede the /comments/ detail rule)
            path.contains("/user/") && path.contains("/comments/") -> "pin_user_c.html"
            // post detail: /r/{sub}/comments/{id}/
            path.contains("/comments/") -> "vp_detail.html"
            path.contains("/submitted/") -> "sub_user_p1.html"
            path.contains("/user/") -> "pin_user_p.html"
            path.contains("/search/") -> when {
                url.queryParameter("q") == "flagshow" -> "search_flagson.html"
                url.queryParameter("type") == "user" -> "search_user.html"
                url.queryParameter("type") == "community" -> "search_community.html"
                path.startsWith("/r/") -> "insub_search1.html"
                else -> "fv3_search0.html"
            }
            Regex("^/r/[a-zA-Z0-9_]+/$").containsMatchIn(path) -> when {
                path == "/r/Piracy/" -> "piracy_about.html"
                else -> "vp_about.html"
            }
            path.contains("/r/Android/hot/") -> "ra_android_p1.html"
            else -> "ra_android_p1.html"
        }
    }

    private fun okResponse(req: okhttp3.Request, body: String): Response = Response.Builder()
        .request(req)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .header("Content-Type", "text/html; charset=utf-8")
        .body(body.toResponseBody("text/html".toMediaTypeOrNull()))
        .build()

    @Before
    fun buildSource() {
        requestedUrls.clear()
        resubmits.clear()
        val stub = Interceptor { chain ->
            val req = chain.request()
            okResponse(req, loadFixture(fixtureFor(req.url)))
        }
        val client = OkHttpClient.Builder()
            .callTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(stub)
            .build()
        val moshi = NetworkModule.provideRedditMoshi()
        source = RedditOfficialSource(client, moshi, Dispatchers.Default)
    }

    //region Subreddit feed

    @Test
    fun `subreddit feed merges SSR cards with the load-more continuation`() = runBlocking {
        val listing = source.getSubreddit("Android", Sort.HOT, null, null)
        val children = listing.data.children.filterIsInstance<PostChild>()
        // 3 cards server-rendered in ra_android_p1 + 24 in the continuation partial.
        assertEquals(27, children.size)
        val first = children.first().data
        assertEquals("t3_1w2mtlr", first.name)
        assertEquals("Android", first.subreddit)
        assertEquals("FragmentedChicken", first.author)
        assertEquals(215, first.score)
        // Pagination cursor = last (merged) post fullname, i.e. the continuation's last card.
        assertEquals("t3_1w14j1r", listing.data.after)
        // No duplicates after the merge.
        assertEquals(children.size, children.map { it.data.name }.toSet().size)
        // The continuation partial was actually fetched from the page's signed src.
        assertTrue(
            "expected a /svc/shreddit/community-more-posts request",
            requestedUrls.any { it.startsWith("https://www.reddit.com/svc/shreddit/community-more-posts/") }
        )
    }

    @Test
    fun `subreddit feed never duplicates a post across the SSR cards and the continuation`() = runBlocking {
        val listing = source.getSubreddit("Android", Sort.HOT, null, null)
        val names = listing.data.children.filterIsInstance<PostChild>().map { it.data.name }
        assertEquals("merged feed must contain no duplicate fullnames", names.size, names.toSet().size)
    }

    //endregion

    //region JS challenge

    @Test
    fun `first request answered with a JS challenge is solved and resubmitted with an absolute url`() = runBlocking {
        // Point the whole flow at the challenge fixture first: the source must solve it over
        // plain HTTP and only then parse the real page.
        requestedUrls.clear()
        resubmits.clear()
        val challengeSource = buildSourceWith(firstBody = "ch_js_challenge.html")
        val listing = challengeSource.getSubreddit("Android", Sort.HOT, null, null)
        val children = listing.data.children.filterIsInstance<PostChild>()
        assertTrue("expected posts after solving the challenge, got ${children.size}", children.isNotEmpty())

        // Exactly one resubmit happened.
        assertEquals(1, resubmits.size)
        val resubmit = resubmits[0]
        // The form action is relative (/r/Android/hot/) — the source must send an ABSOLUTE URL.
        assertEquals("https", resubmit.scheme)
        assertEquals("www.reddit.com", resubmit.host)
        assertEquals("/r/Android/hot/", resubmit.encodedPath)
        // The original page's own query params are preserved (the browser copies them).
        assertEquals("25", resubmit.queryParameter("count"))
        // The solution is the 16-hex literal from the challenge fixture, doubled.
        val solution = resubmit.queryParameter("solution") ?: ""
        assertEquals("76c86b1b8d9d9ddc76c86b1b8d9d9ddc", solution)
        // The form token round-trips.
        assertNotNull(resubmit.queryParameter("token"))
        assertEquals("", resubmit.queryParameter("jsc_orig_r"))
    }

    /** Builds a source whose first response for the feed URL is a named fixture. */
    private fun buildSourceWith(firstBody: String): RedditOfficialSource {
        val stub = Interceptor { chain ->
            val req = chain.request()
            val url = req.url
            val body = when {
                // The challenge resubmit: the solved real page.
                url.queryParameter("js_challenge") == "1" -> {
                    resubmits += url
                    loadFixtureBytes("ra_android_p1.html")
                }
                // The very first request of the flow: the challenge page itself.
                requestedUrls.isEmpty() -> loadFixtureBytes(firstBody)
                else -> loadFixtureBytes(fixtureFor(url))
            }
            okResponse(req, body)
        }
        val client = OkHttpClient.Builder()
            .callTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(stub)
            .build()
        return RedditOfficialSource(client, NetworkModule.provideRedditMoshi(), Dispatchers.Default)
    }

    @Test
    fun `live 2026-09-03 challenge page with jsc_token field is solved and returns posts`() = runBlocking {
        // Regression for the device-wide "refresh failed" / blank feed: reddit.com
        // renamed the challenge's hidden token field from name="token" to
        // name="jsc_token". The parser looked only for the old name, returned null,
        // and the ~8.4 KB challenge page was treated as a real empty feed. This
        // fixture is the ACTUAL page captured live on 2026-09-03 (byte-identical to
        // what the device received: same size, same shape, same doubled-literal
        // script) — if reddit.com renames the field again, this goes red in CI.
        requestedUrls.clear()
        resubmits.clear()
        val challengeSource = buildSourceWith(firstBody = "ch_js_challenge_live.html")
        val listing = challengeSource.getSubreddit("Android", Sort.HOT, null, null)
        val children = listing.data.children.filterIsInstance<PostChild>()
        assertTrue("expected posts after solving the live challenge, got ${children.size}", children.isNotEmpty())

        // Exactly one resubmit happened.
        assertEquals(1, resubmits.size)
        val resubmit = resubmits[0]
        // Absolute URL, resolved from the challenge form's relative action.
        assertEquals("https", resubmit.scheme)
        assertEquals("www.reddit.com", resubmit.host)
        assertEquals("/r/android/new/", resubmit.encodedPath)
        // The solution is the 16-hex literal from the live page, doubled.
        val solution = resubmit.queryParameter("solution") ?: ""
        assertEquals("2dc31c979ec83dbf2dc31c979ec83dbf", solution)
        // The token round-trips under the DECLARED field name (jsc_token, not token).
        assertEquals(
            "7afd7253fec22262ff1c52b1703fe9ecf08f0e9fddfe02909c3e939334c182a7",
            resubmit.queryParameter("jsc_token")
        )
        // The old field name must NOT be sent for the legacy challenge format.
        assertNull("token= is only for the legacy challenge format", resubmit.queryParameter("token"))
        assertEquals("", resubmit.queryParameter("jsc_orig_r"))
    }

    @Test
    fun `challenge warms reddit root once before the resubmit, clean pages never warm`() = runBlocking {
        // 2.5.114: browser-flow parity — real browsers always carry reddit.com
        // trust cookies (root GET measured issuing edgebucket) at resubmit time;
        // the app used to resubmit with an empty jar. The block state on this exit
        // rotates (2026-12-01: 189 KB block page at 01:44 UTC vs the real 698 KB
        // page at 02:20 UTC), so this test pins the ORDER the app must follow:
        // stub -> one warm -> resubmit, fired exactly once, and never at all for
        // pages that were never challenged.
        //
        // Self-contained recorder (the shared buildSourceWith has a deliberate
        // first-body-forever quirk relied on elsewhere, so nothing is shared):
        // records EVERY request in order and captures the caller stack of each
        // root-warm request for a precise failure message.
        requestedUrls.clear()
        resubmits.clear()
        var first = true
        val warmStacks = mutableListOf<String>()
        val stub = Interceptor { chain ->
            val req = chain.request()
            val url = req.url
            val isResubmit = url.queryParameter("js_challenge") == "1"
            when {
                isResubmit -> {
                    resubmits += url
                    requestedUrls += url.toString()
                    okResponse(req, loadFixtureBytes("ra_android_p1.html"))
                }
                first -> {
                    first = false
                    requestedUrls += url.toString()
                    okResponse(req, loadFixtureBytes("ch_js_challenge_live.html"))
                }
                else -> okResponse(req, loadFixtureBytes(fixtureFor(url))) // fixtureFor records
            }.also {
                if (url.toString() == "https://www.reddit.com/") {
                    warmStacks += Exception().stackTrace
                        .filter { it.fileName != null && it.fileName.startsWith("RedditOfficialSource") }
                        .take(6)
                        .joinToString("<-") { e -> "${e.methodName}:${e.lineNumber}" }
                }
            }
        }
        val challengeSource = RedditOfficialSource(
            OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).addInterceptor(stub).build(),
            NetworkModule.provideRedditMoshi(), Dispatchers.Default
        )
        val listing = challengeSource.getSubreddit("Android", Sort.HOT, null, null)
        assertTrue("expected posts after warming + solving",
            listing.data.children.filterIsInstance<PostChild>().isNotEmpty())

        val reqs = requestedUrls.joinToString(" | ")
        val stacks = warmStacks.joinToString(" === ")
        assertEquals("root must be warmed exactly once; requested=$reqs warmStacks=$stacks",
            1, requestedUrls.count { it == "https://www.reddit.com/" })
        val rootIdx = requestedUrls.indexOf("https://www.reddit.com/")
        val resubmitIdx = requestedUrls.indexOfFirst { it.contains("js_challenge=1") }
        assertTrue("warm must follow the stub and precede the resubmit (root=$rootIdx resubmit=$resubmitIdx)",
            rootIdx > 0 && rootIdx < resubmitIdx)

        // A clean first page must not pay for the warm-up at all.
        requestedUrls.clear()
        resubmits.clear()
        var firstClean = true
        val stubClean = Interceptor { chain ->
            val req = chain.request()
            val url = req.url
            if (firstClean) {
                firstClean = false
                requestedUrls += url.toString()
                okResponse(req, loadFixtureBytes("ra_android_p1.html"))
            } else {
                okResponse(req, loadFixtureBytes(fixtureFor(url))) // fixtureFor records
            }
        }
        val cleanSource = RedditOfficialSource(
            OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).addInterceptor(stubClean).build(),
            NetworkModule.provideRedditMoshi(), Dispatchers.Default
        )
        cleanSource.getSubreddit("Android", Sort.HOT, null, null)
        assertEquals("no warm request on an unchallenged page; requested=${requestedUrls.joinToString(" | ")}",
            0, requestedUrls.count { it == "https://www.reddit.com/" })
    }

    //endregion

    //region Post detail

    @Test
    fun `post detail parses OP and comment cards in depth order`() = runBlocking {
        val result = source.getPost("/r/linux/comments/1w2gg8x/how_linux_distro_provide_higher_cpu_benchmark/", null, Sort.HOT)
        assertEquals(2, result.size)
        val (postListing, commentsListing) = result
        val op = postListing.data.children.first() as PostChild
        assertEquals("t3_1w2gg8x", op.data.name)
        assertEquals("linux", op.data.subreddit)
        assertEquals("How linux distro provide higher CPU benchmark scores than windows?", op.data.title)

        val comments = commentsListing.data.children.filterIsInstance<CommentChild>()
        // Detail page SSR carries 25 shreddit-comment cards.
        assertEquals(25, comments.size)
        val first = comments.first().data
        assertEquals("t1_p6s8oxo", first.name)
        assertEquals("d0pe-asaurus", first.author)
        assertEquals(0, first.depth)
        assertEquals("t3_1w2gg8x", first.linkId)
        assertTrue(first.permalink.contains("/r/linux/comments/1w2gg8x/"))
    }

    //endregion

    //region Subreddit about

    @Test
    fun `subreddit about parses community header`() = runBlocking {
        val child = source.getSubredditInfo("linux") as AboutChild
        val about = child.data
        assertEquals("linux", about.title)
        assertTrue(about.displayName.startsWith("Linux, GNU/Linux"))
        assertEquals(315639, about.activeUserCount)
        assertTrue(about.publicDescriptionHtml?.contains("Welcome to /r/Linux!") == true)
    }

    @Test
    fun `subreddit about folds decorative faux-small-cap display-name`() = runBlocking {
        // Owner screenshot of 2.5.106: r/Piracy header renders "SA?L ... H?GH"
        // because reddit's display-name attribute carries faux-small-cap
        // codepoints Android has no glyph for (U+026A). The screen headline
        // binds exactly this field (layout_subreddit_content.xml:49), so the
        // source must hand it folded. Fixture carries the wire codepoints
        // measured 2026-11-25 (U+A731 1D00 026A 029F ... full list in
        // DecorativeTitlesTest).
        val child = source.getSubredditInfo("Piracy") as AboutChild
        val about = child.data
        assertEquals("Piracy", about.title)
        assertEquals("Piracy: SAIL THE HIGH SEAS", about.displayName)
        assertEquals(350_000, about.subscribers)
    }

    //endregion

    //region User

    @Test
    fun `user info parses karma`() = runBlocking {
        val child = source.getUserInfo("Coldplayfan1999") as AboutUserChild
        assertEquals("Coldplayfan1999", child.data.name)
        assertEquals(9674, child.data.totalKarma)
        // Cake day must come from <time datetime=... data-testid="cake-day">; before this
        // it was hardcoded to -1L and rendered as 01/01/1970 on every profile.
        assertEquals(1785801600L, child.data.created)
    }

    @Test
    fun `user posts use the submitted url and merge the continuation`() = runBlocking {
        val listing = source.getUserPosts("Coldplayfan1999", Sort.HOT, null, null)
        // The source must target the live URL: /user/{u}/submitted/?count=25&sort=hot
        assertTrue(
            "expected /user/Coldplayfan1999/submitted/ request, got: $requestedUrls",
            requestedUrls.any {
                it.startsWith("https://www.reddit.com/user/Coldplayfan1999/submitted/") &&
                    it.contains("count=25") && it.contains("sort=hot")
            }
        )
        // And it must NOT use the dead /user/{u}/{sort}/ URL.
        assertFalse(requestedUrls.any { it.contains("/user/Coldplayfan1999/hot/") })

        val children = listing.data.children.filterIsInstance<PostChild>()
        // 3 SSR (sub_user_p1) + 25 continuation (sub_user_cont).
        assertEquals(28, children.size)
        val first = children.first().data
        assertEquals("t3_1w2qlbj", first.name)
        assertEquals("Coldplayfan1999", first.author)
        // Cursor = last merged card.
        assertEquals("t3_1vp6pwl", listing.data.after)
    }

    @Test
    fun `user comments parses profile comment cards`() = runBlocking {
        val listing = source.getUserComments("Coldplayfan1999", Sort.HOT, null, null)
        val children = listing.data.children.filterIsInstance<CommentChild>()
        assertTrue("expected profile comments, got ${children.size}", children.isNotEmpty())
        // First profile-comment card in the fixture.
        assertEquals("t1_p6tt7o6", children.first().data.name)
        // Bodies come from lazy /svc/ partials (stubbed empty) -> degrade to "", never throw.
        assertFalse(children.isEmpty())
    }

    //endregion

    //region Search

    @Test
    fun `global search parses both legacy and unit result blocks`() = runBlocking {
        val listing = source.searchPost("digital film", null, null, null)
        val children = listing.data.children.filterIsInstance<PostChild>()
        // Fixture fv3_search0 carries 6 legacy blocks + 1 unit block, all distinct posts.
        assertEquals(7, children.size)
        assertEquals("t3_1vz9f7d", children.first().data.name)
        // The unit block's post is present too (it only has the new markup).
        assertTrue(children.any { it.data.name == "t3_1w1wr5t" })
    }

    @Test
    fun `search cards carry real counters age and preview`() = runBlocking {
        val listing = source.searchPost("digital film", null, null, null)
        val post = listing.data.children.filterIsInstance<PostChild>()
            .first { it.data.name == "t3_1vz9f7d" }
        // Fixture block for "My Unlimited Digital Film Camera" (live 2026-11-25):
        // counter row 1295 votes / 117 comments, timeago 2026-08-26T20:51:38+0000,
        // preview.redd.it thumbnail. 2.5.115 rendered these as "56y ago / 0 / 0"
        // with a placeholder because the search parser hard-coded the defaults
        // (owner screenshot 2026-12-08).
        assertEquals(1295, post.data.score)
        assertEquals(117, post.data.commentsNumber)
        assertEquals(1787777498L, post.data.created)
        assertTrue(
            "preview thumbnail missing: ${post.data.thumbnail}",
            post.data.thumbnail?.contains("chpeeygd8slh1") == true
        )
    }

    @Test
    fun `search cards carry the nsfw and spoiler flags from the tracker`() = runBlocking {
        // The browser marks spoiler/NSFW cards (owner's browser screenshot
        // 2026-12-08 evening); the search template carries neither as markup,
        // only the per-post booleans in the telemetry tracker JSON.
        val listing = source.searchPost("flagshow", null, null, null)
        // Fixture: every tracker of the FIRST post's block has its post group
        // flipped to nsfw+spoiler; all other posts' trackers stay false, so a
        // leak across blocks would light the second post up too.
        val post = listing.data.children.filterIsInstance<PostChild>()
            .first { it.data.name == "t3_1vz9f7d" }
        assertTrue("over_18 not carried", post.data.isOver18)
        assertTrue("spoiler not carried", post.data.isSpoiler)
        val other = listing.data.children.filterIsInstance<PostChild>()
            .first { it.data.name == "t3_xggym9" }
        assertFalse("flags leaked across blocks", other.data.isOver18 || other.data.isSpoiler)
    }

    @Test
    fun `search exposes the svc continuation cursor and pages with it`() = runBlocking {
        val first = source.searchPost("digital film", null, null, null)
        val after = first.data.after
        assertNotNull("expected a svc continuation cursor", after)
        assertTrue("cursor url was: $after",
            after!!.startsWith("/svc/shreddit/search/") && after.contains("cursor="))
        // Paging back with that cursor must hit the svc URL, not rebuild /search/:
        val second = source.searchPost("digital film", null, null, after)
        assertTrue("second page empty", second.data.children.isNotEmpty())
        assertTrue("svc url never requested: ${requestedUrls.last()}",
            requestedUrls.last().contains("/svc/shreddit/search/") && requestedUrls.last().contains("cursor="))
        // The fragment carries its own next cursor (chained paging works page-forward).
        assertNotNull("second page lost its cursor", second.data.after)
    }

    @Test
    fun `in-subreddit search exposes its svc cursor`() = runBlocking {
        val listing = source.searchInSubreddit("Android", "bigme", null, null, null)
        val after = listing.data.after
        assertNotNull("expected the /svc/shreddit/r/<sub>/search cursor", after)
        assertTrue("cursor url was: $after", after!!.contains("/search/") && after.contains("cursor="))
    }

    @Test
    fun `time filter rides the search url`() = runBlocking {
        source.searchPost("piracy", null, TimeSorting.WEEK, null)
        val url = requestedUrls.last()
        assertTrue("t= missing from $url", url.contains("t=week"))
    }

    @Test
    fun `in-subreddit search parses the unit markup`() = runBlocking {
        val listing = source.searchInSubreddit("Android", "bigme", null, null, null)
        val children = listing.data.children.filterIsInstance<PostChild>()
        assertTrue("expected in-sub search results, got ${children.size}", children.isNotEmpty())
        assertEquals("t3_1w2gg8x", children.first().data.name)
        assertEquals("linux", children.first().data.subreddit)
    }

    @Test
    fun `user search parses profile blocks`() = runBlocking {
        val listing = source.searchUser("coldplayfan", null, null, null)
        val children = listing.data.children
        assertEquals(4, children.size)
        val first = children.first() as AboutUserChild
        assertEquals("coldplayfan", first.data.name)
    }

    @Test
    fun `community search parses subreddit blocks`() = runBlocking {
        val listing = source.searchSubreddit("linux", null, null, null)
        val children = listing.data.children
        assertEquals(5, children.size)
        val first = children.first() as AboutChild
        assertEquals("linux", first.data.displayName)
        assertEquals("/r/linux/", first.data.url)
    }

    //endregion

    //region Invariants

    @Test
    fun `post ids are always real t3 fullnames`() = runBlocking {
        val children = source.getSubreddit("Android", Sort.HOT, null, null).data.children
            .filterIsInstance<PostChild>()
        assertTrue(children.isNotEmpty())
        assertTrue(children.all { it.data.name.startsWith("t3_") })
    }

    //endregion

    //region Thumbnails (8a regression)

    @Test
    fun `media cards pick the post preview, never the author or community avatar`() = runBlocking {
        // Real captured reddit.com feed (r/gaming). Every media card in it carries the
        // AUTHOR or COMMUNITY avatar as its FIRST <img> — the old "first redd.it image"
        // heuristic therefore rendered avatars as the post thumbnail (user-reported in
        // build 0c432fb: placeholder instead of the real preview).
        val doc = org.jsoup.Jsoup.parse(loadFixture("rg_gaming_p1.html"))
        val mediaCards = doc.select("shreddit-post").toList().filter {
            it.attr("id").startsWith("t3_") && it.attr("post-type") in setOf("image", "video", "link")
        }
        assertTrue("expected media cards in the fixture, got ${mediaCards.size}", mediaCards.size >= 2)

        val parsed = mediaCards.mapNotNull { el ->
            // Drive the REAL private selection path via the public parse pipeline.
            runCatching { source.parsePostCardForTest(el) }.getOrNull()
        }
        assertTrue("expected parseable media cards, got ${parsed.size}", parsed.size >= 2)

        for (post in parsed) {
            val thumb = post.data.thumbnail
            assertNotNull("card ${post.data.name} got no thumbnail", thumb)
            val t = thumb!!
            // The real post preview, on a host that is never an avatar host.
            assertTrue(
                "card ${post.data.name} picked an avatar as its preview: $t",
                t.contains(".preview.redd.it") || t.contains("external-preview.redd.it")
            )
            assertFalse("card ${post.data.name} picked a profileIcon: $t", t.contains("profileIcon"))
            assertFalse("card ${post.data.name} picked a default avatar: $t", t.contains("/avatars/"))
            assertFalse("card ${post.data.name} picked a community badge: $t", t.contains("a.thumbs"))

            // The field that actually maps to PostEntity.preview and renders in the app.
            // Only assert it for LINK cards: their previewUrl resolves ENTIRELY from
            // `thumbnail` (content-href is a non-image web URL), which is precisely the
            // 8a placeholder case. Before the @Json round-trip fix, thumbnail was null,
            // so previewUrl was null and the app showed a placeholder. (Image cards
            // resolve previewUrl through the url/mimeType path, which needs the Android
            // framework and is not exercised by plain JVM tests.)
            if (post.data.postType == PostType.LINK) {
                val preview = post.data.previewUrl
                assertNotNull(
                    "link card ${post.data.name} got no previewUrl -> placeholder in app",
                    preview
                )
                val p = preview!!
                assertFalse("link card ${post.data.name} previewUrl is an avatar: $p", p.contains("profileIcon"))
                assertFalse("link card ${post.data.name} previewUrl is a default avatar: $p", p.contains("/avatars/"))
                assertFalse("link card ${post.data.name} previewUrl is a community badge: $p", p.contains("a.thumbs"))
            }
        }
    }

    @Test
    fun `gallery cards parse every lightbox page in order`() = runBlocking {
        // Real captured gallery post page (t3_1w5dwo8, the "garbage detail" report).
        // SSR cards carry no gallery_data / media_metadata — the pages are the
        // media-lightbox-img elements (first pages: src, later pages: data-lazy-src).
        val doc = org.jsoup.Jsoup.parse(loadFixture("post_gallery.html"))
        val galleryCard = doc.select("shreddit-post")
            .first { it.attr("view-context") == "CommentsPage" }
        assertEquals("t3_1w5dwo8", galleryCard.attr("id"))
        assertEquals("gallery", galleryCard.attr("post-type"))

        val post = source.parsePostCardForTest(galleryCard)
        assertNotNull("gallery card did not parse (post-type=${galleryCard.attr("post-type")} gallery-attr='${galleryCard.attr("gallery")}')", post)
        val data = post!!.data

        assertTrue("mediaType=${data.mediaType} (expected REDDIT_GALLERY); domain=${data.domain}", data.mediaType.name == "REDDIT_GALLERY")
        assertEquals("gallery size=${data.gallery.size} urls=${data.gallery.map { it.url.take(60) }}", 8, data.gallery.size)
        // In card order: the first pages use src, later pages data-lazy-src.
        // Each page uses the WIDEST srcset rendition (not the 640w `src`), which
        // is the soft rendition that read as a blurred image in the fullscreen
        // viewer on non-NSFW posts (2026-09-14 goblin_girl report).
        assertEquals(
            "first gallery page url wrong",
            "https://cf.preview.redd.it/homemade-my-take-on-shepherds-pie-v0-z1vz54t2n4nh1.jpg?width=1080&crop=smart&auto=webp&s=e0834524367c8080e45164abd692e22ba2fbd348",
            data.gallery[0].url
        )
        assertTrue("gallery url out of order: ${data.gallery.map { it.url }}",
            data.gallery.map { it.url }.all { it.contains("shepherds-pie") })
        // previewUrl is NOT asserted here: for a gallery with no `preview` field it
        // resolves through gallery.firstOrNull().mimeType, which needs the Android-only
        // MimeTypeMap (unmocked in JVM tests) — same reason image cards skip the
        // previewUrl assertion above. The preview source IS pinned by the exact first
        // page URL assertion (a cf.preview.redd.it image, not an avatar/badge).
    }

    @Test
    fun `gallery pages are not duplicated by the hidden lightboxed-content copy`() = runBlocking {
        // Regression for the 2026-10-08 report (r/homelab 1x04mcd, 5-image gallery
        // shown as 10): reddit's carousel markup now renders EACH page twice — the
        // visible `non-lightboxed-content` img and a hidden
        // `div.lightboxed-content > zoomable-img > img` copy (the lightbox variant).
        // The parser selected every media-lightbox-img, so the strip doubled.
        val doc = org.jsoup.Jsoup.parse(loadFixture("gallery_dup_pages.html"))
        val galleryCard = doc.select("shreddit-post")
            .first { it.attr("view-context") == "CommentsPage" }
        assertEquals("t3_1x04mcd", galleryCard.attr("id"))
        assertEquals("gallery", galleryCard.attr("post-type"))

        val post = source.parsePostCardForTest(galleryCard)
        assertNotNull("gallery card did not parse", post)
        val data = post!!.data

        assertEquals("gallery size=${data.gallery.size} urls=${data.gallery.map { it.url.take(70) }}", 5, data.gallery.size)
        // One entry per distinct media file, in card order.
        val urls = data.gallery.map { it.url }
        assertEquals("duplicate gallery urls: $urls", urls.distinct().size, urls.size)
        assertTrue("gallery pages lost order: $urls",
            urls.mapNotNull { Regex("improvements-v0-([a-z0-9]+)\\.").find(it)?.groupValues?.get(1) }
                == listOf("ej7nqfrc73uh1", "pbamtgrc73uh1", "tha3fgrc73uh1", "sz5x7grc73uh1", "ysou7grc73uh1"))
    }

    @Test
    fun `image cards carry the nsfw flag from the lightbox telemetry`() = runBlocking {
        // Regression for the 2026-09-14 report (blur setting "doesn't work"): the
        // official SSR source never parsed the NSFW flag — ensurePostDefaults forced
        // over_18=false on EVERY post, so the "Show NSFW preview" blur could never
        // engage for official-source posts. The flag lives in the card's
        // shreddit-media-lightbox-listener `telemetry` JSON ({"post":{...,"nsfw":bool}}).
        val cardHtml =
            "<shreddit-post id=\"t3_test1\" subreddit-name=\"testsub\" subreddit-prefixed-name=\"r/testsub\" " +
                "permalink=\"/r/testsub/comments/test1/x/\" post-title=\"nsfw test\" author=\"a\" " +
                "post-type=\"image\" content-href=\"https://i.redd.it/abc123.jpg\" domain=\"i.redd.it\" " +
                "created-timestamp=\"2026-09-14T10:00:00+00:00\" score=\"10\" comment-count=\"1\" upvote-ratio=\"1.0\">" +
                // Telemetry exactly as captured in the live popular feed: the JSON quotes are
                // HTML-escaped (&quot;) inside the attribute, Jsoup decodes them on attr().
                "<shreddit-media-lightbox-listener telemetry=\"{&quot;post&quot;:{&quot;id&quot;:&quot;t3_test1&quot;,&quot;nsfw&quot;:true,&quot;url&quot;:&quot;https://i.redd.it/abc123.jpg&quot;,&quot;type&quot;:&quot;image&quot;}}\"/>" +
                "<img src=\"https://cf.preview.redd.it/abc123.jpg?width=640&crop=smart&auto=webp&s=zzz\">" +
                "</shreddit-post>"
        val card = org.jsoup.Jsoup.parse(cardHtml).select("shreddit-post")[0]

        val post = source.parsePostCardForTest(card)
        assertNotNull("nsfw card did not parse", post)
        assertTrue("nsfw=true card must set isOver18 (was hardwired false)", post!!.data.isOver18)
        assertFalse("a flagged card must not be a spoiler", post.data.isSpoiler)
    }

    @Test
    fun `non-nsfw cards parse with isOver18 false`() = runBlocking {
        // The real popular-feed fixture: every card telemetry carries "nsfw":false.
        // The parser must read that (not fail and fall back to the default) and keep
        // the flag false.
        val doc = org.jsoup.Jsoup.parse(loadFixture("pf_popular_p1.html"))
        val withTelemetry = doc.select("shreddit-post").toList().filter {
            it.selectFirst("shreddit-media-lightbox-listener") != null
        }
        assertTrue("expected feed cards with lightbox telemetry in the fixture", withTelemetry.isNotEmpty())
        for (card in withTelemetry) {
            val post = source.parsePostCardForTest(card)
            assertNotNull("card ${card.attr("id")} did not parse", post)
            assertFalse("fixture card ${card.attr("id")} is not nsfw, got isOver18=true",
                post!!.data.isOver18)
        }
    }

    @Test
    fun `crosspost image cards resolve the target image, not the relative permalink`() = runBlocking {
        // Regression for the 2026-09-12 report (r/linux_gaming crosspost of an
        // r/forhonor image post, t3_1wd2y5a): pressing the preview image opened a
        // black media viewer ("Something went wrong") and "Share Link" shared the
        // relative target permalink "/r/forhonor/comments/1wd2vcb/...". Crosspost
        // cards carry the target's RELATIVE permalink in content-href and the
        // target's full-res i.redd.it file in their own <img> tags (domain
        // i.redd.it) — the old parser used the bare href as the post url, so the
        // mediaUrl was a permalink the media viewer could never decode.
        val doc = org.jsoup.Jsoup.parse(loadFixture("crosspost_image_card.html"))
        val card = doc.select("shreddit-post")
            .first { it.attr("view-context") == "CommentsPage" }
        assertEquals("t3_1wd2y5a", card.attr("id"))
        assertEquals("crosspost", card.attr("post-type"))
        assertEquals("/r/forhonor/comments/1wd2vcb/thanks_ubisoft/", card.attr("content-href"))

        val post = source.parsePostCardForTest(card)
        assertNotNull("crosspost card did not parse", post)
        val data = post!!.data

        // url must be the target image file (full-res i.redd.it), not the relative
        // permalink — this is what the media viewer and share intent consume.
        assertEquals("crosspost url must be the in-card image file",
            "https://i.redd.it/hp10y4d1tsoh1.jpeg", data.url)
        // typed as an image, so the header renders the preview (unchanged) and
        // onImageClick feeds a decodable file to the media viewer.
        assertEquals("mediaType=${data.mediaType} domain=${data.domain}", MediaType.IMAGE, data.mediaType)
        assertEquals("mediaUrl should be the decodable image file",
            "https://i.redd.it/hp10y4d1tsoh1.jpeg", data.mediaUrl)
        // the post's OWN permalink is untouched (header, history, cache keys).
        assertEquals("/r/linux_gaming/comments/1wd2y5a/thanks_ubisoft/", data.permalink)
        // Share Link now yields an absolute, shareable image URL.
        assertTrue("url must be absolute for sharing", data.url.startsWith("https://"))
    }

    @Test
    fun `crosspost video cards resolve the bare video base, not the target permalink`() = runBlocking {
        // Regression for the 2026-10-01 report (r/3Dprinting crosspost 1wu7r0i of
        // the r/pastrymolds video 1wu7jel): the feed preview showed a still poster
        // and tapping it opened the media viewer with "Something went wrong -
        // Retry". Logcat showed the player receiving the TARGET post's permalink
        // (https://www.reddit.com/r/pastrymolds/comments/1wu7jel/...) as the video
        // url: ExoPlayer's extractors cannot parse an HTML page
        // ("None of the available extractors could read the stream"). The crosspost
        // parser's image fallback (in-card i.redd.it) never matches a video target,
        // so the url stayed the content-href permalink and mediaUrl fell through to
        // it. The card DOES carry the playable rendition — its in-card
        // <shreddit-player> src is a v.redd.it HLS URL; the parser must repoint the
        // post url to the bare v.redd.it base so the stable HLSPlaylist.m3u8
        // derivation (PostData.mediaUrl) does the work, like a native video card.
        val doc = org.jsoup.Jsoup.parse(loadFixture("crosspost_video_card.html"))
        val card = doc.select("shreddit-post").first { it.attr("id") == "t3_1wu7r0i" }
        assertEquals("t3_1wu7r0i", card.attr("id"))
        assertEquals("crosspost", card.attr("post-type"))
        assertEquals("v.redd.it", card.attr("domain"))
        assertEquals(
            "/r/pastrymolds/comments/1wu7jel/from_3d_print_to_cake_making_my_rose_skull_mold/",
            card.attr("content-href")
        )
        assertTrue(
            "fixture card must carry the in-card player",
            card.selectFirst("shreddit-player")?.attr("src")?.contains("v.redd.it/6m9szknruzlh1") == true
        )

        val post = source.parsePostCardForTest(card)
        assertNotNull("crosspost video card did not parse", post)
        val data = post!!.data

        // url must be the BARE v.redd.it base (unsigned, stable), NOT the target
        // permalink and NOT the signed, expiry-limited player src.
        assertEquals(
            "crosspost video url must be the bare v.redd.it base",
            "https://v.redd.it/6m9szknruzlh1", data.url
        )
        // typed as REDDIT_VIDEO (domain v.redd.it), so the feed cell is eligible
        // for in-cell preview playback and the tap opens the in-app player.
        assertEquals(
            "mediaType=${data.mediaType} domain=${data.domain}",
            MediaType.REDDIT_VIDEO, data.mediaType
        )
        // mediaUrl must be the stable unsigned HLS playlist (the same derivation a
        // native v.redd.it card gets) — never the target permalink.
        assertEquals(
            "mediaUrl must be the derived HLS url, got: ${data.mediaUrl}",
            "https://v.redd.it/6m9szknruzlh1/HLSPlaylist.m3u8?f=hd",
            data.mediaUrl
        )
        assertFalse(
            "mediaUrl must never be the target permalink",
            data.mediaUrl.contains("www.reddit.com")
        )
        // the post's OWN permalink is untouched (header, history, cache keys).
        assertEquals(
            "/r/3Dprinting/comments/1wu7r0i/from_3d_print_to_cake_making_my_rose_skull_mold/",
            data.permalink
        )
    }

    @Test
    fun `text post cards carry the body html and the flair label`() = runBlocking {
        // Regression for the 2026-09-08 report ("Welp it happened.", r/privacy): a
        // text post rendered title + comments but NO body on the detail screen, and
        // no flair tag — while the browser showed both. The official SSR parser read
        // the card attributes (title, score, ...) but never extracted the body
        // (shreddit-post-text-body > div.md) or the flair (shreddit-post-flair), so
        // selftext_html and link_flair_text were null for every official-source post.
        val doc = org.jsoup.Jsoup.parse(loadFixture("vp_detail.html"))
        val op = doc.select("shreddit-post")
            .first { it.attr("view-context") == "CommentsPage" && it.attr("id") == "t3_1w2gg8x" }
        assertEquals("t3_1w2gg8x", op.attr("id"))
        // This post is an IMAGE post that ALSO carries a text body — the body must be
        // extracted regardless of post type (the 2026-09-08 report was a text post, but
        // the bug was type-independent: selftext_html was never read at all).
        assertTrue("expected a text-body on the card",
            op.selectFirst("shreddit-post-text-body div.md") != null)

        val post = source.parsePostCardForTest(op)
        assertNotNull("post card did not parse", post)
        val data = post!!.data

        // The BODY: full markdown-rendered html, not just the first line.
        assertNotNull("selftext_html missing -> app hides the post body", data.selfTextHtml)
        val body = data.selfTextHtml!!
        assertTrue("body lost the opening sentence: $body",
            body.contains("Why is that linux seems to always provide better performance"))
        assertTrue("body truncated after the first paragraph: $body",
            body.contains("provide smoother experience"))
        // It must be HTML (the browser-rendered markdown), not stripped plain text.
        assertTrue("selftext_html is not html: $body", body.contains("<p"))

        // The FLAIR label: the visible tag under the title ("Discussion").
        assertEquals("Discussion", data.flair)
    }

    @Test
    fun `post json round-trip survives the cache layer`() = runBlocking {
        // Regression for the 2026-09-03 "no posts loaded" bug: the cache persists
        // posts via PostData.toJson and reads them back with fromJson. The custom
        // MediaMetadataAdapter.toJson used to write NOTHING for a non-null value,
        // so the serialized JSON was invalid and every cache row came back null
        // (1123 rows written, 0 parseable, all with blank postJson).
        val moshi = NetworkModule.provideRedditMoshi()
        val adapter = moshi.adapter(PostData::class.java)

        val doc = org.jsoup.Jsoup.parse(loadFixture("post_gallery.html"))
        val galleryCard = doc.select("shreddit-post")
            .first { it.attr("view-context") == "CommentsPage" }
        val data = source.parsePostCardForTest(galleryCard)?.data
        assertNotNull("gallery card did not parse", data)
        val d = data!!
        assertNotNull("gallery post must carry mediaMetadata (the field that broke toJson)", d.mediaMetadata)

        val json = adapter.toJson(d)
        assertTrue("serialized PostData must not be blank (cache row would be emptyJson)", json.isNotBlank())

        val back = adapter.fromJson(json)
        assertNotNull("PostData must deserialize back from its own JSON (cache load)", back)
        val r = back!!
        assertEquals("round-trip lost the post id", d.name, r.name)
        assertEquals("round-trip lost the subreddit", d.subreddit, r.subreddit)
        assertNotNull("round-trip lost mediaMetadata", r.mediaMetadata)
        assertEquals("round-trip lost gallery pages", 8, r.mediaMetadata!!.items.size)
    }

    //endregion

    //region Video/GIF player injection (2026-09-04: "Something went wrong" on .gif)

    @Test
    fun `gif card gets the playable mp4 as its media url, not the raw gif`() = runBlocking {
        // Real captured hot feed (r/DataHoarder, t3_1w6t82l): the card's content-href
        // is the BARE i.redd.it .gif URL — raw GIF bytes a player cannot open — while
        // the shreddit-player src is a signed cf.preview.redd.it MP4 rendition
        // (verified 200 video/mp4 on the wire). Without the injection the post
        // resolved mediaUrl to the raw .gif: fullscreen showed "Something went
        // wrong" and the list rendered a still poster.
        val doc = org.jsoup.Jsoup.parse(loadFixture("media_gif_p1.html"))
        val gifCard = doc.select("shreddit-post").first { it.attr("post-type") == "gif" }
        assertEquals("t3_1w6t82l", gifCard.attr("id"))

        val data = source.parsePostCardForTest(gifCard)?.data
        assertNotNull("gif card did not parse", data)
        val d = data!!

        assertEquals("mediaType should be REDDIT_GIF, got ${d.mediaType}", "REDDIT_GIF", d.mediaType.name)
        assertEquals("postType should be VIDEO", "VIDEO", d.postType.name)
        assertTrue(
            "mediaUrl must be the player MP4, got: ${d.mediaUrl}",
            d.mediaUrl.startsWith("https://cf.preview.redd.it/") && d.mediaUrl.contains("format=mp4")
        )
        // The MP4 rendition's PATH still ends in .gif (cf.preview re-encodes it);
        // what matters is it is NOT the bare i.redd.it .gif bytes a player cannot open.
        assertFalse(
            "mediaUrl must not be the raw .gif: ${d.mediaUrl}",
            d.mediaUrl == "https://i.redd.it/pi3ddoktcfnh1.gif"
        )
        // Animated list preview: the parser repoints the card's still poster to the
        // raw .gif, which Coil animates via GifDecoder. Assert the parser-set
        // thumbnail directly — PostData.previewUrl funnels into it as its last
        // fallback for SSR cards, but computing previewUrl touches Android's
        // MimeTypeMap, which is unmocked in JVM unit tests (suite convention:
        // never assert previewUrl here).
        assertEquals("preview must be the raw .gif, not the still poster", "https://i.redd.it/pi3ddoktcfnh1.gif", d.thumbnail)
        // Round-trip through the cache layer must keep the playable media.
        val adapter = NetworkModule.provideRedditMoshi().adapter(PostData::class.java)
        val back = adapter.fromJson(adapter.toJson(d))
        assertNotNull("round-trip failed", back)
        assertEquals("round-trip lost media", d.mediaUrl, back!!.mediaUrl)
        assertEquals("round-trip lost gif type", d.mediaType, back.mediaType)
    }

    @Test
    fun `video card keeps the hls playlist as its media url`() = runBlocking {
        val doc = org.jsoup.Jsoup.parse(loadFixture("media_gif_p1.html"))
        val videoCard = doc.select("shreddit-post").first { it.attr("post-type") == "video" }

        val data = source.parsePostCardForTest(videoCard)?.data
        assertNotNull("video card did not parse", data)
        val d = data!!
        assertEquals("mediaType should be REDDIT_VIDEO, got ${d.mediaType}", "REDDIT_VIDEO", d.mediaType.name)
        // Unchanged behavior: a plain v.redd.it video post resolves to the stable
        // HLS playlist derived from its bare URL (PostData.mediaUrl fallback), NOT
        // the card's signed src (which is the same playlist for these cards).
        assertEquals(
            "mediaUrl must be the derived HLS url, got: ${d.mediaUrl}",
            "https://v.redd.it/0ugge256z3nh1/HLSPlaylist.m3u8?f=hd",
            d.mediaUrl
        )
    }

    //endregion

    // TEMP diagnostics (2026-10-24, empty user listings): one line per user-listing
    // fetch into the system log (FeedDbg). Three live hypotheses (private profile / logged-out
    // gate / markup drift) predict different values here; only the user's phone can
    // tell them apart. Pure function so it is assertable without the file channel.
    @Test
    fun `user feed diag line distinguishes hidden gate and drift`() {
        val cards = RedditOfficialSource.userFeedDiag(
            "/user/x/submitted/",
            "<body><shreddit-post id=1></shreddit-post><shreddit-post id=2></shreddit-post></body>",
            cardsParsed = 2,
            continued = true
        )
        assertTrue(cards.contains("shreddit-post=true"))
        assertTrue(cards.contains("augmented=false"))
        assertTrue(cards.contains("hidden-msg=false"))
        assertTrue(cards.contains("cards=2"))
        assertTrue(cards.contains("cont=true"))

        val hidden = RedditOfficialSource.userFeedDiag(
            "/user/x/submitted/",
            "<body><h1>Welcome!</h1><p>u/x likes to keep their posts hidden, but check out their stats to learn more about them.</p></body>",
            cardsParsed = 0,
            continued = false
        )
        assertTrue(hidden.contains("hidden-msg=true"))
        assertTrue(hidden.contains("shreddit-post=false"))
        assertTrue(hidden.contains("cards=0"))
        assertTrue(hidden.contains("cont=false"))

        val drifted = RedditOfficialSource.userFeedDiag(
            "/user/x/comments/",
            "<body><shreddit-profile-augmented-item id=1></shreddit-profile-augmented-item></body>",
            cardsParsed = 0,
            continued = false
        )
        assertTrue(drifted.contains("augmented=true"))
        assertTrue(drifted.contains("shreddit-post=false"))
        assertTrue(drifted.contains("hidden-msg=false"))
    }

    // FeedDebug.log runs on the JVM (unit tests): both channels must degrade to
    // no-ops, so the diag logging can never break a listing fetch.
    @Test
    fun `empty hidden-profile listing returns cleanly and logs`() = runBlocking {
        // pin_user_hidden.html: the real header from pin_user_p.html, every card
        // stripped, and Reddit's own hidden-listing sentence in place of the cards.
        requestedUrls.clear()
        val src = buildSourceWith("pin_user_hidden.html")
        val listing = src.getUserPosts("Coldplayfan1999", Sort.HOT, null, null)
        assertEquals(
            "first child was: " + listing.data.children.firstOrNull()?.let {
                (it as? com.cosmos.unreddit.data.remote.api.reddit.model.PostChild)?.data?.permalink
                    ?: it.javaClass.simpleName
            },
            0, listing.data.children.size
        )
        val comments = src.getUserComments("Coldplayfan1999", Sort.HOT, null, null)
        assertEquals(0, comments.data.children.size)
    }
}
