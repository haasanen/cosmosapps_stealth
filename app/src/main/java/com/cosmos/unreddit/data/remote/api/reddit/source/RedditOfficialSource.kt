package com.cosmos.unreddit.data.remote.api.reddit.source

import com.cosmos.unreddit.ui.postlist.FeedDebug
import android.net.Uri
import android.text.Html
import com.cosmos.unreddit.data.model.Sort
import com.cosmos.unreddit.data.model.TimeSorting
import com.cosmos.unreddit.data.remote.api.reddit.model.AboutChild
import com.cosmos.unreddit.data.remote.api.reddit.model.AboutData
import com.cosmos.unreddit.data.remote.api.reddit.model.AboutUserChild
import com.cosmos.unreddit.data.remote.api.reddit.model.AboutUserData
import com.cosmos.unreddit.data.remote.api.reddit.model.Child
import com.cosmos.unreddit.data.remote.api.reddit.model.CommentChild
import com.cosmos.unreddit.data.remote.api.reddit.model.CommentData
import com.cosmos.unreddit.data.remote.api.reddit.model.Data
import com.cosmos.unreddit.data.remote.api.reddit.model.JsonMore
import com.cosmos.unreddit.data.remote.api.reddit.model.Listing
import com.cosmos.unreddit.data.remote.api.reddit.model.ListingData
import com.cosmos.unreddit.data.remote.api.reddit.model.MoreChildren
import com.cosmos.unreddit.data.remote.api.reddit.model.PostChild
import com.cosmos.unreddit.data.remote.api.reddit.model.PostData
import com.cosmos.unreddit.di.DispatchersModule.IoDispatcher
import com.cosmos.unreddit.di.NetworkModule.RedditMoshi
import com.cosmos.unreddit.di.NetworkModule.RedditScrapOkHttp
import com.cosmos.unreddit.util.DecorativeTitles
import com.cosmos.unreddit.util.RateCooldown
import com.cosmos.unreddit.util.RequestPacer
import com.cosmos.unreddit.util.RetryPolicy
import com.cosmos.unreddit.util.SearchChallengePortal
import com.cosmos.unreddit.util.SearchGate
import com.cosmos.unreddit.util.extension.interlace
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.Moshi
import java.io.IOException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.LinkedHashSet
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * "Reddit (official)" backend. Reads the **server-rendered** HTML that reddit.com itself
 * ships to a browser and parses it with jsoup. It is fully independent of the Arctic Shift
 * archive and of the RSS/embed channels: every screen is served by reddit.com's own pages.
 *
 * Contract notes (verified against live reddit.com captures, 2026-08-29/31):
 *  - A brand-new session's first request is answered with a small **JS challenge** page
 *    (~8 KB, zero content cards) whose inline script computes `solution = <16-hex literal>
 *    doubled` (`await (async e => e + e)(lit)`) and resubmits the form. This source
 *    reproduces that over plain HTTP: it extracts the literal and the form token from the
 *    page and GETs `https://www.reddit.com{form action}?<original query>&js_challenge=1&
 *    jsc_token=…&jsc_orig_r=&solution=<lit><lit>`. Solving issues the session cookies
 *    (`token_v2`, `loid`, `csrf_token`, `session_tracker`) which the [RedditCookieJar]
 *    persists for every follow-up request in the same client — verified live 2026-09-03:
 *    one solve, then 300 KB+ feeds for other subreddits with no further challenges.
 *    The hidden token field has been renamed between challenge formats: the 2026-09-03
 *    live page declares `name="jsc_token"`, earlier ones `name="token"` — the parser
 *    accepts both and the resubmit submits the token under the declared name.
 *  - Feeds render only the first few `shreddit-post` cards in the initial HTML; the rest of
 *    the page load from an embedded continuation partial (`faceplate-partial` with
 *    `slot="load-after"` pointing at `/svc/shreddit/community-more-posts/…` or
 *    `/svc/shreddit/feeds/popular-feed`). The URL is HTML-escaped in the markup (`&amp;`) —
 *    jsoup decodes it — and is bound to the solved session, so it is fetched immediately
 *    with the same cookie-carrying client and its cards are merged in: a feed returns a
 *    full page (~27 cards) instead of the 3 that are server-rendered.
 *  - Home: the `/popular/` URL no longer exists on the live site (404 in a browser); the
 *    home feed is `https://www.reddit.com/r/popular/hot/`.
 *  - User posts: `/user/{u}/submitted/?count=25` (+ optional `sort=`, `after=`). The old
 *    `/user/{u}/{sort}/` URL is dead.
 *  - Post detail: `https://www.reddit.com/r/{sub}/comments/{id}/{slug}/` renders the OP
 *    (`shreddit-post view-context="CommentsPage"`) plus the top-level `shreddit-comment`
 *    cards in depth order. Comment bodies are lazy: each card carries a `reload-url`
 *    (`/svc/shreddit/comment/{t1_id}?…`) that returns the card with its markdown body, so
 *    the bodies are fetched in bounded parallel.
 *  - Search (global and in-subreddit) mixes two block markups: legacy
 *    `data-testid="search-post-with-content-preview"` and the newer `data-testid=
 *    "search-post-unit"`. Both carry a `search-telemetry-tracker` whose
 *    `data-faceplate-tracking-context` JSON holds the post id, title, author and subreddit.
 *    User search returns `search-author` blocks (profile links); community search returns
 *    `search-community` blocks.
 *  - A Cloudflare challenge page (small body + "Just a moment") is retried, then surfaced
 *    as an error. There is deliberately NO silent fallback to another source.
 */
@Singleton
class RedditOfficialSource @Inject constructor(
    @RedditScrapOkHttp private val okHttpClient: OkHttpClient,
    @RedditMoshi moshi: Moshi,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) : BaseRedditSource {

    private val postAdapter: JsonAdapter<PostData> = moshi.adapter(PostData::class.java)
    private val commentAdapter: JsonAdapter<CommentData> = moshi.adapter(CommentData::class.java)

    //region Subreddit

    override suspend fun getSubreddit(
        subreddit: String,
        sort: Sort,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing = withContext(ioDispatcher) {
        if (subreddit.contains("+")) {
            // A multiredd home feed. A JOINED multiredd URL is unusable for logged-out
            // clients (live-verified 2026-09-01: reddit.com answers 301 -> the front
            // page for both 3-sub and 73-sub joins), so the feed is assembled per
            // subreddit: one SSR request per sub (bounded concurrency), merged and
            // interlaced — the same data the website shows, with real scores and
            // comment counts. Cursor list (one `after` per sub, aligned to the sub
            // order) is threaded back for pagination.
            getSubredditFanOut(subreddit, sort, timeSorting, after)
        } else {
            var url = subredditFeedUrl(subreddit, sort, timeSorting, after)
            var body = fetchPage(url, laneWait = false)
            var doc = Jsoup.parse(body)
            // Wrong-case subreddit name → reddit's blank shell page (200, ~360 KB, no
            // header, zero cards, no redirect). Resolve the canonical name via the
            // case-insensitive RSS channel and re-fetch; a feed that is STILL a shell
            // afterwards means the subreddit does not exist.
            if (isShellPage(doc)) {
                canonicalSubredditName(subreddit)?.let { canonical ->
                    url = subredditFeedUrl(canonical, sort, timeSorting, after)
                    body = fetchPage(url, laneWait = false)
                    doc = Jsoup.parse(body)
                }
            }
            if (isShellPage(doc)) {
                throw IOException(
                    "Reddit.com has no subreddit r/$subreddit " +
                        "(page returned no content). Subreddit names are case-sensitive " +
                        "— check the spelling."
                )
            }
            val children = loadFeedContinuation(doc, parsePostCards(doc), laneWait = false)
            requireFeedHasPosts(url, body, children)
            Listing(
                KIND_LISTING,
                ListingData(null, children.size, children, nextPostCursor(children), null)
            )
        }
    }

    /**
     * A multiredd home feed, assembled one subreddit at a time. A JOINED
     * multiredd URL is unusable for logged-out clients (reddit.com answers 301 ->
     * the front page for both 3-sub and 73-sub joins, live-verified 2026-09-01),
     * so each subreddit's own SSR feed is fetched (bounded concurrency, the same
     * page the website shows a logged-in user) and the results are merged and
     * interlaced — giving real scores, comment counts and previews.
     *
     * Pagination: one `after` cursor per subreddit, aligned to the subreddit
     * order, joined with [FANOUT_CURSOR_SEP] into the single opaque cursor string
     * the paging layer hands back. A subreddit that fails (challenge, 404, empty)
     * is skipped rather than blanking the whole feed; only a total failure throws.
     */
    private suspend fun getSubredditFanOut(
        multiredd: String,
        sort: Sort,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing {
        val subs = multiredd.split("+").map { it.trim() }.filter { it.isNotEmpty() }
        val cursors = subs.indices.map { i ->
            after?.split(FANOUT_CURSOR_SEP)?.getOrNull(i)?.takeIf { it.isNotBlank() }
        }
        val confirmedBlock = java.util.concurrent.atomic.AtomicBoolean(false)
        val semaphore = Semaphore(FANOUT_CONCURRENCY)
        val random = java.util.Random()
        val perSub = coroutineScope {
            subs.mapIndexed { i, sub ->
                async {
                    // Stagger starts (owner rule 2026-12-16: background syncs are
                    // spread out, never spammy) — same idiom as the home fan-out.
                    delay(random.nextInt(FANOUT_JITTER_MS.toInt()).toLong())
                    semaphore.withPermit {
                        try {
                            // This path is the subreddit view / single fetch: a failed sub
                            // simply yields no posts this fetch (there is no per-sub cache
                            // to preserve here), so a null (transient failure) coerces to
                            // an empty list. The home-feed progressive path is where a
                            // failure is distinguished from a genuinely empty subreddit.
                            fetchSubPostsLenient(sub, sort, timeSorting, cursors[i]) ?: emptyList()
                        } catch (e: CfBlockException) {
                            com.cosmos.unreddit.ui.postlist.FeedDebug.log("ssr multi-fetch: sub=$sub CF-blocked; treating as empty")
                            // CF is blocking this whole connection; treat the sub as empty
                            // — the merged-empty check below reports the block as an error.
                            confirmedBlock.set(true)
                            emptyList()
                        }
                    }
                }
            }.awaitAll()
        }
        val merged = mergeFanOut(perSub, sort)
        if (merged.isEmpty()) {
            if (confirmedBlock.get()) {
                // At least one feed answered with a CONFIRMED CF block page and nothing
                // else got through: report the block as an actionable error. There is
                // deliberately no silent switch to another endpoint or source — Atom and
                // Arctic Shift are independent, explicitly selectable sources in Settings.
                throw FeedBlockedException()
            }
            // No confirmed block page (transient errors or genuinely empty subreddits):
            // return an empty listing; the UI shows its usual "no posts" state.
            val nextCursors = perSub.map { nextPostCursor(it) }
            val encoded = nextCursors.joinToString(FANOUT_CURSOR_SEP) { it ?: "" }
            return Listing(KIND_LISTING, ListingData(null, 0, emptyList(), encoded, null))
        }
        val nextCursors = perSub.map { nextPostCursor(it) }
        val encoded = nextCursors.joinToString(FANOUT_CURSOR_SEP) { it ?: "" }
        return Listing(KIND_LISTING, ListingData(null, merged.size, merged, encoded, null))
    }

    /**
     * Fetch one subreddit's feed page (SSR + continuation partial) for the fan-out
     * path. Lenient: a single dead subreddit returns an empty list instead of
     * throwing, so one challenge/404 does not blank the whole home feed.
     */
    private suspend fun fetchSubPostsLenient(
        subreddit: String,
        sort: Sort,
        timeSorting: TimeSorting?,
        after: String?
    ): List<PostChild>? = try {
        var url = subredditFeedUrl(subreddit, sort, timeSorting, after)
        var body = fetchPage(url)
        var doc = Jsoup.parse(body)
        var posts = loadFeedContinuation(doc, parsePostCards(doc))
        // A real feed page — even a genuinely EMPTY subreddit — is a full SSR document
        // (tens of KB of chrome around the cards). A SMALL page with zero post cards is
        // a block/interstitial variant that matches no challenge marker: the 2026-09-03
        // device log showed 73 x ~8.4 KB pages, all with 0 posts, all answered 200 —
        // treated as "empty" subs, the feed silently went blank. Report it as a
        // confirmed block so the fan-out aborts early and the caller can surface the
        // actionable FeedBlockedException. (Large zero-card pages stay "empty feed":
        // they may be a real layout change, and the backstop abort still bounds them.)
        if (posts.isEmpty() && body.length < EMPTY_FEED_PAGE_MIN_CHARS) {
            throw CfBlockException()
        }
        // Large 0-card page with NO community header: reddit's SSR is case-sensitive
        // about subreddit names and a wrong-case name returns a 200 "shell" page
        // (chrome, no shreddit-subreddit-header, no cards) — live-verified
        // 2026-09-21 for /r/gingerbreadhouses vs /r/GingerbreadHouses. Learn the
        // canonical name from the sub's RSS feed (open, case-insensitive) and
        // retry once. A real layout change keeps the header, so it skips this
        // branch; and if the retry comes back card-less too, we KEEP the
        // pre-existing confirmed-empty semantics (no throw): the sub is treated
        // the same as any other large 0-card page, its cache is dropped only as
        // an empty sub, and the backstop abort still bounds a site-wide change.
        if (posts.isEmpty() && body.length >= EMPTY_FEED_PAGE_MIN_CHARS && isShellPage(doc)) {
            canonicalSubredditName(subreddit)?.let { canonical ->
                if (canonical != subreddit) {
                    val retryUrl = subredditFeedUrl(canonical, sort, timeSorting, after)
                    val retryBody = fetchPage(retryUrl)
                    val retryDoc = Jsoup.parse(retryBody)
                    val retryPosts = loadFeedContinuation(retryDoc, parsePostCards(retryDoc))
                    if (retryPosts.isNotEmpty()) {
                        url = retryUrl
                        body = retryBody
                        doc = retryDoc
                        posts = retryPosts
                    }
                }
            }
        }
        posts
    } catch (e: CancellationException) {
        throw e
    } catch (e: CfBlockException) {
        // A confirmed CF block page: let the fan-out worker see it so it can abort
        // the remaining subs (retrying the same host is pointless while blocked).
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        com.cosmos.unreddit.ui.postlist.FeedDebug.logException("ssr sub fetch failed (transient, returning null)", e)
        // A transient failure (timeout, 5xx, unexpected parse error). Return null —
        // NOT emptyList() — so the fan-out worker can tell "this sub failed to fetch"
        // apart from "this sub is genuinely empty". Failed subs must keep their cached
        // posts (ISSUE A: old posts are only dropped once that sub's new posts are
        // confirmed); a truly empty subreddit is a confirmed empty result.
        null
    }

    /**
     * Merge the per-subreddit feeds into one list, de-duplicated by fullname.
     * NEW sorts by date, TOP by score; every other sort interlaces the lists so
     * the feed reads as a balanced mix rather than sub-blocks (matches the
     * SmartPostListDataSource merge semantics).
     */
    private fun mergeFanOut(perSub: List<List<PostChild>>, sort: Sort): List<PostChild> {
        val seen = HashSet<String>()
        val deduped = perSub.map { list -> list.filter { seen.add(it.data.name) } }
            .filter { it.isNotEmpty() }
        if (deduped.isEmpty()) return emptyList()
        return when (sort) {
            Sort.NEW -> deduped.flatten().sortedByDescending { it.data.created }
            Sort.TOP -> deduped.flatten().sortedByDescending { it.data.score }
            else -> deduped.interlace()
        }
    }

    //region Progressive fan-out (home feed)

    /**
     * A snapshot of fan-out progress for the UI's progress header: how many
     * subreddits are done of the total, which are in flight right now, and which
     * one just finished.
     */
    data class FanOutProgress(
        val total: Int,
        val done: Int,
        val noData: Int,
        val inFlight: List<String>,
        val lastFinished: String?
    )

    /**
     * One emission of the progressive fan-out.
     *
     * [FanOutPage.perSub] holds the finished subreddits' posts, aligned to the
     * ORIGINAL subreddit order (not completion order), so the collector can re-merge
     * on every emission — with cache, with its own priority rules — without the
     * content reshuffling between updates. When streaming (home-feed page 1) an
     * emission happens after every subreddit finishes; otherwise exactly one final
     * emission is produced.
     */
    data class FanOutPage(
        val perSub: List<List<PostChild>>,
        val cursors: Map<String, String?>,
        val progress: FanOutProgress,
        val isFinal: Boolean,
        /**
         * Subreddits whose fetch FAILED this cycle (a transient error, or a subreddit
         * skipped because the cycle was aborted on a confirmed CF block). These are
         * NOT confirmed-empty: the caller must keep their cached posts (ISSUE A — old
         * posts are only dropped once a sub's new result, including a confirmed-empty
         * result, has been fetched). [perSub] for a failed sub is an empty list, so
         * failed subs are identifiable by this set, not by an empty perSub entry.
         */
        val failedSubs: Set<String> = emptySet()
    )

    /**
     * A multiredd feed, one subreddit at a time — the streaming sibling of
     * [getSubredditFanOut], used by the home feed.
     *
     * Subreddits are fetched in a SHUFFLED order per call so the same subs are
     * never the first the user sees (a user who does not wait for the full load
     * would otherwise never see the late ones). Concurrency is
     * [FANOUT_CONCURRENCY] and every sub gets a random pre-delay: reddit.com's
     * Cloudflare layer blocks repeated identical request patterns, so the
     * timing varies between requests and between runs.
     *
     * [after] has the same shape as in [getSubredditFanOut]: one `after` cursor
     * per subreddit, aligned to the subreddit order of [multiredd], joined with
     * [FANOUT_CURSOR_SEP].
     *
     * A subreddit that fails (challenge, 404, empty) is skipped rather than
     * blanking the feed; its [FanOutPage.cursors] entry is null so deeper pages
     * simply stop for that sub.
     *
     * After the final snapshot, a whole cycle that produced no posts while at
     * least one worker saw a confirmed Cloudflare block page throws
     * [FeedBlockedException] so the caller can report an actionable error. A
     * quiet-but-reachable feed (transient 404s, genuinely empty subs) still ends
     * with a final empty snapshot, as before.
     */
    fun getSubredditFanOutProgressive(
        multiredd: String,
        sort: Sort,
        timeSorting: TimeSorting?,
        after: String?,
        stream: Boolean
    ): Flow<FanOutPage> = channelFlow {
        val subs = multiredd.split("+").map { it.trim() }.filter { it.isNotEmpty() }
        val afterParts = after?.split(FANOUT_CURSOR_SEP)
        val cursors = subs.zip(
            (0 until subs.size).map { afterParts?.getOrNull(it)?.takeIf { c -> c.isNotBlank() } }
        ).toMap()

        val results = ConcurrentHashMap<String, List<PostChild>>()
        // Null-tolerant: a sub with no next page has a null cursor. (ConcurrentHashMap
        // rejects null values — the 2026-09-02 test caught the resulting NPE.)
        val cursorsOut = Collections.synchronizedMap(LinkedHashMap<String, String?>())
        val doneCount = AtomicInteger()
        val noDataCount = AtomicInteger()
        val inFlight = Collections.synchronizedSet(LinkedHashSet<String>())
        val lastFinished = AtomicReference<String?>(null)
        val semaphore = Semaphore(FANOUT_CONCURRENCY)
        val random = Random()
        // Subreddits whose fetch FAILED (transient error) or which were skipped because
        // the cycle was aborted on a confirmed CF block. Tracked separately from a
        // confirmed-empty result: a failed sub's old cache must be kept (ISSUE A), so
        // the caller needs to know which subs did NOT produce a confirmed result.
        val failedSubs = Collections.synchronizedSet(LinkedHashSet<String>())
        // Total-block early-abort: CF serving a block page to the whole IP means
        // every sub will parse to 0 posts, so the remaining fetches can only add
        // latency before the block is reported as an error. A few empty subs are
        // normal (quiet subreddits); FANOUT_ABORT_CONSECUTIVE empty results in one
        // fan-out is a network-level block. No retry is attempted here — retrying
        // against a CF block is the hammering pattern the stagger/jitter is meant
        // to avoid.
        // AtomicBoolean: set by one worker's thread, read by the other workers' threads.
        val aborting = java.util.concurrent.atomic.AtomicBoolean(false)
        // Set when at least one worker saw a CONFIRMED CF block page (distinct from
        // "parses as an empty feed"): only then is a zero-post result reported as
        // a hard block instead of a genuinely empty feed.
        val confirmedBlock = java.util.concurrent.atomic.AtomicBoolean(false)

        // Emission order is the ORIGINAL subreddit order, not completion order,
        // so the interleave is stable across emissions (no reshuffling of the same
        // content between updates). The collector re-merges perSub on each emission.
        // channelFlow (not flow): several fan-out workers finish concurrently and
        // each sends a snapshot; `flow`'s collect{}-based emit is not thread-safe
        // and throws "Emission from another coroutine is detected" (see the
        // device crash of 2026-09-02). channel.send() serializes the sends.
        suspend fun sendSnapshot(final: Boolean) {
            val finished = subs.mapNotNull { results[it] }
            // Copy both shared collections under their locks: Collections.synchronizedSet/Map
            // lock individual operations, NOT iteration. Several fan-out workers send
            // snapshots concurrently (up to the full burst after the early-abort trips),
            // while other workers add/remove inFlight and write cursorsOut — an
            // unsynchronized iterator throws ConcurrentModificationException (device log
            // 2026-09-03: "fan-out FAILED: ConcurrentModificationException: null").
            val inFlightNow = synchronized(inFlight) { ArrayList(inFlight).take(3) }
            val cursorsNow = synchronized(cursorsOut) { HashMap(cursorsOut) }
            val failedNow = synchronized(failedSubs) { HashSet(failedSubs) }
            channel.send(
                FanOutPage(
                    perSub = finished,
                    cursors = cursorsNow,
                    progress = FanOutProgress(
                        total = subs.size,
                        done = doneCount.get(),
                        noData = noDataCount.get(),
                        inFlight = inFlightNow,
                        lastFinished = lastFinished.get()
                    ),
                    isFinal = final,
                    failedSubs = failedNow
                )
            )
        }

        coroutineScope {
            subs.shuffled().map { sub ->
                async {
                    semaphore.withPermit {
                        if (aborting.get()) {
                            // Total-block already detected: record this sub as empty
                            // (keeps done-count and cursors complete) and skip the
                            // fetch — its posts are guaranteed to be the same 0. It was
                            // never fetched, so it is a FAILED sub (its cache is kept).
                            results[sub] = emptyList()
                            cursorsOut[sub] = null
                            failedSubs.add(sub)
                        } else {
                            inFlight.add(sub)
                            try {
                                // Stagger starts: a burst of 73 identical requests at once
                                // is exactly the pattern CF looks for.
                                delay(random.nextInt(FANOUT_JITTER_MS.toInt()).toLong())
                                val posts = fetchSubPostsLenient(sub, sort, timeSorting, cursors[sub])
                                if (posts == null) {
                                    // Transient fetch failure (timeout, 5xx, unparseable).
                                    // This is NOT a confirmed-empty result: the sub's new
                                    // posts were never fetched, so mark it FAILED — the
                                    // caller keeps its cached posts (ISSUE A). Do NOT
                                    // count it toward the empty-backstop abort.
                                    results[sub] = emptyList()
                                    cursorsOut[sub] = null
                                    failedSubs.add(sub)
                                } else {
                                    // Confirmed result (possibly genuinely empty).
                                    results[sub] = posts
                                    // nextPostCursor is null when the sub has no next page;
                                    // ConcurrentHashMap rejects null values — use the null-tolerant map.
                                    cursorsOut[sub] = nextPostCursor(posts)
                                    if (posts.isEmpty()) {
                                        noDataCount.incrementAndGet()
                                        // Backstop abort: a confirmed CF block page raises
                                        // [CfBlockException] below and aborts immediately; this
                                        // also covers the case where the page parses as a "real"
                                        // feed with zero posts but is effectively blocked. Only
                                        // once NO sub has produced any post yet — an empty sub
                                        // alongside a filled one is just a quiet subreddit.
                                        if (noDataCount.get() >= FANOUT_ABORT_CONSECUTIVE &&
                                            results.values.all { it.isEmpty() }
                                        ) aborting.set(true)
                                    }
                                }
                            } catch (e: CfBlockException) {
                                com.cosmos.unreddit.ui.postlist.FeedDebug.log("ssr fan-out: sub=$sub CF-blocked; aborting cycle")
                                // Definitive network-level block: stop all remaining subs
                                // and flag the cycle as hard-blocked so it is reported as
                                // an error instead of an empty feed. The blocked sub is a
                                // FAILED sub (its cache is kept).
                                confirmedBlock.set(true)
                                aborting.set(true)
                                results[sub] = emptyList()
                                cursorsOut[sub] = null
                                failedSubs.add(sub)
                            } finally {
                                inFlight.remove(sub)
                                doneCount.incrementAndGet()
                                lastFinished.set(sub)
                            }
                        }
                        if (stream) sendSnapshot(false)
                    }
                }
            }.awaitAll()
        }
        sendSnapshot(true)
        // A confirmed CF block page (and nothing else got through): the whole cycle
        // produced no data. Report it as an actionable error — there is deliberately
        // no silent switch to another endpoint or source (Atom and Arctic Shift are
        // independent, explicitly selectable sources in Settings).
        if (confirmedBlock.get() && results.values.all { it.isEmpty() }) {
            throw FeedBlockedException()
        }
    }

    //endregion


    override suspend fun getSubredditInfo(subreddit: String): Child = withContext(ioDispatcher) {
        var name = subreddit
        var doc = Jsoup.parse(fetchPage("https://www.reddit.com/r/$name/", laneWait = false))
        // Same wrong-case shell page as the feed (see isShellPage): resolve the
        // canonical name and re-fetch. Before this fix the shell page parsed to a
        // header-less AboutData (blank subscriber count) and downstream threw a
        // message-less exception → the generic "Something went wrong" banner.
        if (isShellPage(doc)) {
            canonicalSubredditName(subreddit)?.let {
                name = it
                doc = Jsoup.parse(fetchPage("https://www.reddit.com/r/$name/", laneWait = false))
            }
            if (isShellPage(doc)) {
                throw IOException(
                    "Reddit.com has no subreddit r/$subreddit. Subreddit names are " +
                        "case-sensitive — check the spelling."
                )
            }
        }
        AboutChild(buildAboutData(name, doc))
    }

    /**
     * Multiredd feed via reddit's official Atom endpoint. The multiredd SSR HTML is
     * login-gated for anonymous clients (a full page with zero post elements), but the
     * Atom feed for the same multiredd is served openly. Verified live (2026-08-31):
     * `https://www.reddit.com/r/{multi}/hot/.rss?over18=1` returns 25 entries for
     * 8-sub and 30-sub lists, and `after=<t3_id>` paginates with no overlap.
     *
     * Entries carry title, link, id (t3_...), author name, category (subreddit),
     * published, and an HTML `<content>` block from which the external link and the
     * thumbnail are extracted. Score and comment counts are not part of the Atom feed;
     * they default to 0 (the Arctic source shows the same limitation on its multiredd
     * feeds).
     */
    suspend fun getSubredditViaAtom(
        multiredd: String,
        sort: Sort,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing {        val url = getSubredditViaAtomUrl(multiredd, sort, after)
        var lastError = "no response from server"
        var body: String? = null
        var definitive = false
        for (attempt in 0 until SSR_RETRIES) {
            val req = newRequest(url, "GET", forPartial = false)
                .newBuilder()
                .header("Accept", "application/atom+xml, application/xml;q=0.9, */*;q=0.8")
                .build()
            val resp = runCatching { okHttpClient.newCall(req).execute() }
                .onFailure { FeedDebug.logException("svc request FAILED url=${req.url}", it) }
                .getOrNull()
            if (resp != null) {
                resp.use {
                    if (it.isSuccessful) {
                        val b = it.body?.string()
                        if (!b.isNullOrBlank()) { body = b } else { lastError = "empty response body" }
                    } else {
                        lastError = "HTTP ${it.code}"
                        if (!RetryPolicy.worthRetrying(it.code)) {
                            // 2.5.122 (owner rule): 4xx answers other than 429
                            // do not clear by asking again.
                            FeedDebug.log("Atom HTTP ${it.code} definitive — retrying cannot help url=$url")
                            definitive = true
                        }
                    }
                }
            } else {
                lastError = "connection failed"
            }
            if (body != null || definitive) break
            if (attempt < SSR_RETRIES - 1) delay(SSR_RETRY_BASE_MS * (1L shl attempt))
        }
        val xml = body ?: throw IOException("Reddit.com multiredd feed $url failed ($lastError)")
        val doc = Jsoup.parse(xml)
        val entries = doc.select("entry").mapNotNull { atomPostFromEntry(it) }
        if (entries.isEmpty()) {
            val entryCount = doc.select("entry").size
            throw IOException(
                "reddit.com returned no posts for $url (feed ${xml.length} chars, " +
                    "entries=$entryCount; the multiredd feed may have changed — please report this)"
            )
        }
        return Listing(
            KIND_LISTING,
            ListingData(null, entries.size, entries, nextPostCursor(entries), null)
        )
    }

    /** Maps one Atom `<entry>` to a [PostChild] using the shared [parsePost] pipeline. */
    private fun atomPostFromEntry(entry: Element): PostChild? {
        val name = entry.selectFirst("id")?.ownText()?.trim()
            ?.takeIf { it.startsWith("t3_") } ?: return null
        val title = entry.selectFirst("title")?.ownText()?.trim() ?: ""
        val link = entry.selectFirst("link")?.attr("href") ?: ""
        val authorName = entry.selectFirst("author name")?.ownText()?.trim()
            ?.removePrefix("/u/") ?: ""
        val sub = entry.selectFirst("category")?.attr("label")
            ?.removePrefix("r/")
            ?.takeIf { it.isNotBlank() } ?: "unknown"
        val published = entry.selectFirst("published")?.ownText()
            ?.takeIf { it.isNotBlank() } ?: entry.selectFirst("updated")?.ownText() ?: ""
        // The HTML content block carries the external link and the preview image.
        // `[link]` is the post's own permalink for self-posts, the external URL
        // otherwise; `[comments]` is always the post permalink.
        val contentHtml = entry.selectFirst("content")?.data() ?: ""
        val linkHref = Regex("""<a href="([^"]+)"">\[link\]</a>""").find(contentHtml)?.groupValues?.get(1)
        val commentsHref = Regex("""<a href="([^"]+)"">\[comments\]</a>""").find(contentHtml)?.groupValues?.get(1)
        val permalink = commentsHref?.ifBlank { link } ?: link
        val externalUrl = linkHref?.takeIf { it.isNotBlank() && it != permalink }
        val isSelf = externalUrl == null
        val url = if (isSelf) permalink else externalUrl

        val map = mutableMapOf<String, Any?>(
            "name" to name,
            "id" to name.removePrefix("t3_"),
            "subreddit" to sub,
            "subreddit_name_prefixed" to "r/$sub",
            "title" to title,
            "author" to authorName,
            "created_utc" to parseAtomTimestamp(published),
            "permalink" to permalink,
            "url" to url,
            "domain" to if (isSelf) "self.$sub"
            else runCatching { Uri.parse(url).host ?: "unknown" }
                .onFailure { FeedDebug.logException("link-author url parse FAILED: $url", it) }
                .getOrDefault("unknown"),
            "is_self" to isSelf,
            "score" to 0,
            "num_comments" to 0,
            "upvote_ratio" to 0.0,
            "link_flair_richtext" to emptyList<Any>()
        )
        // Media posts carry a media:thumbnail element; link images embed a redd.it img tag
        // in the (HTML-escaped) <content> block, which .data() returns undecoded.
        entry.getElementsByTag("media:thumbnail").firstOrNull()?.attr("url")?.takeIf { it.isNotBlank() }?.let {
            map["thumbnail"] = it
        }
        Regex("""src="([^"]+redd\.it[^"]*|[^"]+redditmedia[^"]*)"""").find(contentHtml)?.groupValues?.get(1)?.let {
            map.putIfAbsent("thumbnail", it)
        }
        return runCatching { PostChild(parsePost(ensurePostDefaults(map, sub))) }
            .onFailure { FeedDebug.logException("post parse dropped sub=$sub id=${map["id"]}", it) }
            .getOrNull()
    }

    /** Atom timestamps: `2026-08-31T15:41:07+00:00` -> epoch seconds. */
    private fun parseAtomTimestamp(value: String): Long {
        if (value.isBlank()) return 0L
        return runCatching {
            val cleaned = value
                .replace(Regex("Z$"), "+00:00")
                .replace(Regex("\\.\\d+$"), "")
            java.time.OffsetDateTime.parse(cleaned).toEpochSecond()
        }
            .onFailure { FeedDebug.logException("timestamp parse FAILED value=$value", it) }
            .getOrDefault(0L)
    }

    /**
     * A user's posts via reddit's Atom endpoint — the same `entry` format as the
     * subreddit feed, so the shared [atomPostFromEntry] pipeline applies unchanged.
     * Used by the "Reddit (Atom)" source; same limitation (no scores/comment counts).
     */
    suspend fun getUserPostsViaAtom(
        user: String,
        sort: Sort,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing {
        val url = buildString {
            append("https://www.reddit.com/user/").append(user).append("/submitted/.rss?count=").append(PAGE_SIZE)
            append("&sort=").append(feedSortPath(sort))
            if (sort == Sort.TOP || sort == Sort.CONTROVERSIAL) {
                timeSorting?.type?.let { append("&t=").append(it) }
            }
            if (!after.isNullOrBlank()) append("&after=").append(after)
        }
        val xml = fetchAtomBody(url)
        val doc = Jsoup.parse(xml)
        val entries = doc.select("entry").mapNotNull { atomPostFromEntry(it) }
        if (entries.isEmpty()) {
            val entryCount = doc.select("entry").size
            throw IOException(
                "reddit.com returned no posts for $url (feed ${xml.length} chars, " +
                    "entries=$entryCount)"
            )
        }
        return Listing(KIND_LISTING, ListingData(null, entries.size, entries, nextPostCursor(entries), null))
    }

    /**
     * Shared Atom fetch: `Accept: application/atom+xml` with the same retries as the
     * SSR path, so a challenged or throttled request is handled identically.
     */
    private suspend fun fetchAtomBody(url: String): String {
        var lastError = "no response from server"
        var body: String? = null
        var definitive = false
        for (attempt in 0 until SSR_RETRIES) {
            val req = newRequest(url, "GET", forPartial = false)
                .newBuilder()
                .header("Accept", "application/atom+xml, application/xml;q=0.9, */*;q=0.8")
                .build()
            val resp = runCatching { okHttpClient.newCall(req).execute() }
                .onFailure { FeedDebug.logException("svc request FAILED url=${req.url}", it) }
                .getOrNull()
            if (resp != null) {
                resp.use {
                    if (it.isSuccessful) {
                        val b = it.body?.string()
                        if (!b.isNullOrBlank()) { body = b } else { lastError = "empty response body" }
                    } else {
                        lastError = "HTTP ${it.code}"
                        if (!RetryPolicy.worthRetrying(it.code)) {
                            // 2.5.122 (owner rule): 4xx answers other than 429
                            // do not clear by asking again.
                            FeedDebug.log("Atom HTTP ${it.code} definitive — retrying cannot help url=$url")
                            definitive = true
                        }
                    }
                }
            } else {
                lastError = "connection failed"
            }
            if (body != null || definitive) break
            if (attempt < SSR_RETRIES - 1) delay(SSR_RETRY_BASE_MS * (1L shl attempt))
        }
        return body ?: throw IOException("Reddit.com Atom feed $url failed ($lastError)")
    }

    override suspend fun searchInSubreddit(
        subreddit: String,
        query: String,
        sort: Sort?,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing = withContext(ioDispatcher) {
        if (after != null && isSearchCursor(after)) return@withContext fetchSearchContinuation(after, query)
        val url = buildString {
            append("https://www.reddit.com/r/$subreddit/search/?q=")
            append(encode(query))
            append("&restrict_sr=1&sort=")
            append(searchSort(sort))
            timeSorting?.type?.let { append("&t=").append(it) }
            if (!after.isNullOrBlank()) append("&after=").append(after)
        }
        val doc = fetchSearchPage(url, query)
        val children = parseSearchBlocks(doc)
        Listing(KIND_LISTING, ListingData(null, children.size, children, searchContinuationSrc(doc), null))
    }

    //endregion

    //region Post detail

    override suspend fun getPost(permalink: String, limit: Int?, sort: Sort): List<Listing> =
        withContext(ioDispatcher) {
            val url = if (permalink.startsWith("/")) "https://www.reddit.com$permalink"
            else "https://www.reddit.com/$permalink"
            var body = fetchPage(url, laneWait = false)
            var doc = Jsoup.parse(body)
            // Slugless permalinks (e.g. /r/x/comments/abc123/) are served as a JS-redirect
            // stub pointing at the slugged URL. Follow it once so the detail page loads
            // for the permalinks the Atom feed hands over.
            if (doc.select("shreddit-post").isEmpty()) {
                val redirectTarget = shredditRedirectTarget(doc)
                if (redirectTarget != null) {
                    val redirectUrl = if (redirectTarget.startsWith("/")) "https://www.reddit.com$redirectTarget"
                    else redirectTarget
                    body = fetchPage(redirectUrl, laneWait = false)
                    doc = Jsoup.parse(body)
                }
            }

            val opElement = doc.select("shreddit-post").firstOrNull { it.attr("view-context") == "CommentsPage" }
                ?: doc.select("shreddit-post").firstOrNull()
                ?: throw IOException("Post not found: $permalink")
            val op = postChildFromElement(opElement)
                ?: throw IOException("Post not found: $permalink")

            val postListing = Listing(
                KIND_LISTING,
                ListingData(null, null, listOf(op), null, null)
            )

            val comments = fetchComments(doc, op.data.subreddit, op.data.name, op.data.title, laneWait = false)
            val commentsListing = Listing(
                KIND_LISTING,
                ListingData(null, comments.size, comments, null, null)
            )

            listOf(postListing, commentsListing)
        }

    override suspend fun getMoreChildren(children: String, linkId: String): MoreChildren =
        withContext(ioDispatcher) {
            val ids = children.split(",").map { it.trim() }.filter { it.startsWith("t1_") }
            val base = "https://www.reddit.com"
            val things = ids.mapNotNull { id ->
                runCatching {
                    val body = fetchPartial("$base/svc/shreddit/comment/$id", laneWait = false) ?: return@runCatching null
                    val d = Jsoup.parse(body)
                    val el = d.select("shreddit-comment").firstOrNull() ?: return@runCatching null
                    buildCommentChild(
                        name = el.attr("thingId").ifBlank { id },
                        author = el.attr("author"),
                        depth = el.attr("depth").toIntOrNull() ?: 0,
                        createdAttr = el.attr("created"),
                        scoreAttr = el.attr("score"),
                        permalink = el.attr("permalink"),
                        linkId = linkId,
                        subreddit = null,
                        linkTitle = null,
                        bodyHtml = d.select(".md").firstOrNull()?.html() ?: ""
                    )
                }
                    .onFailure { FeedDebug.logException("comment partial FAILED id=$id", it) }
                    .getOrNull()
            }
            MoreChildren(JsonMore(Data(things)))
        }

    //endregion

    //region User

    override suspend fun getUserInfo(user: String): Child = withContext(ioDispatcher) {
        val doc = Jsoup.parse(fetchPage("https://www.reddit.com/user/$user/", laneWait = false))
        AboutUserChild(buildAboutUserData(user, doc))
    }

    override suspend fun getUserPosts(
        user: String,
        sort: Sort,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing = withContext(ioDispatcher) {
        val url = userPostsUrl(user, sort, after)
        val html = fetchPage(url, laneWait = false)
        val doc = Jsoup.parse(html)
        val cards = parsePostCards(doc)
        val children = loadFeedContinuation(doc, cards, laneWait = false)
        com.cosmos.unreddit.ui.postlist.FeedDebug.log(
            userFeedDiag(url, html, cards.size, children.size > cards.size)
        )
        Listing(KIND_LISTING, ListingData(null, children.size, children, nextPostCursor(children), null))
    }

    override suspend fun getUserComments(
        user: String,
        sort: Sort,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing = withContext(ioDispatcher) {
        val url = buildString {
            append("https://www.reddit.com/user/$user/comments/?count=").append(PAGE_SIZE)
            if (!after.isNullOrBlank()) append("&after=").append(after)
        }
        val html = fetchPage(url, laneWait = false)
        val doc = Jsoup.parse(html)
        val children = parseProfileComments(doc, user)
        com.cosmos.unreddit.ui.postlist.FeedDebug.log(
            userFeedDiag(url, html, children.size, nextCommentCursor(children) != null)
        )
        Listing(
            KIND_LISTING,
            ListingData(null, children.size, children, nextCommentCursor(children), null)
        )
    }

    //endregion

    //region Search

    override suspend fun searchPost(
        query: String,
        sort: Sort?,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing = withContext(ioDispatcher) {
        if (after != null && isSearchCursor(after)) return@withContext fetchSearchContinuation(after, query)
        val url = buildString {
            append("https://www.reddit.com/search/?q=").append(encode(query))
            append("&sort=").append(searchSort(sort))
            // The time filter was silently dropped since the SSR rewrite
            // (owner audit 2026-12-08): the sort dialog's "top this week"
            // still meant all-time. The SSR search page honours t= like the
            // user-feed lane already does.
            timeSorting?.type?.let { append("&t=").append(it) }
        }
        val doc = fetchSearchPage(url, query)
        val children = parseSearchBlocks(doc)
        Listing(KIND_LISTING, ListingData(null, children.size, children, searchContinuationSrc(doc), null))
    }

    /**
     * Search pages (global + in-subreddit, both result templates, fixtures
     * fv3_search0/insub_search1) end with a lazy continuation partial whose
     * src is the next page as an opaque-cursor svc URL:
     *   /svc/shreddit/search/?q=...&type=posts&cursor=eyJ...
     *   /svc/shreddit/r/<sub>/search/?q=...&cursor=eyJ...
     * Fetching it with the SAME solved client (cookie jar + gate UA) returns
     * the next block set — the live svc behaviour can only be proven on the
     * device (the host differential lane has been hard-blocked since the
     * 12-03 probing era), so a failing continuation degrades to "end of
     * list" loudly-logged, never a crash or a lost page 1.
     */
    private fun isSearchCursor(after: String): Boolean =
        after.contains("cursor=") && after.contains("/search/")

    private fun searchContinuationSrc(doc: Document): String? =
        doc.select("faceplate-partial[src]").map { it.attr("src") }
            .firstOrNull { isSearchCursor(it) }
            ?.takeIf { it.isNotBlank() }

    private suspend fun fetchSearchContinuation(after: String, query: String): Listing =
        withContext(ioDispatcher) {
            val url = if (after.startsWith("/")) "https://www.reddit.com$after" else after
            val doc = runCatching { fetchSearchPage(url, query) }
                .onFailure { FeedDebug.logException("search continuation FAILED, paging ends url=$url", it) }
                .getOrNull()
                ?: return@withContext Listing(KIND_LISTING, ListingData(null, 0, emptyList(), null, null))
            val children = parseSearchBlocks(doc)
            Listing(KIND_LISTING, ListingData(null, children.size, children, searchContinuationSrc(doc), null))
        }

    override suspend fun searchUser(
        query: String,
        sort: Sort?,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing = withContext(ioDispatcher) {
        val url = "https://www.reddit.com/search/?q=${encode(query)}&type=user"
        val doc = fetchSearchPage(url, query)
        val children = doc.select("[data-testid=search-author]").mapNotNull { block ->
            val name = trackerField(block, "profile", "name")
                ?: block.selectFirst("a[href^=/user/]")?.attr("href")
                    ?.removePrefix("/user/")?.trimEnd('/')?.take(1)
                ?: return@mapNotNull null
            val icon = block.selectFirst("img")?.attr("src")
            AboutUserChild(
                AboutUserData(
                    subreddit = null,
                    id = null,
                    iconImg = icon,
                    name = name,
                    snoovatarImg = icon
                )
            )
        }.distinctBy { (it as AboutUserChild).data.name }
        Listing(KIND_LISTING, ListingData(null, children.size, children, null, null))
    }

    override suspend fun searchSubreddit(
        query: String,
        sort: Sort?,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing = withContext(ioDispatcher) {
        val url = "https://www.reddit.com/search/?q=${encode(query)}&type=community"
        val doc = fetchSearchPage(url, query)
        val children = doc.select("[data-testid=search-community]").mapNotNull { block ->
            val name = trackerField(block, "subreddit", "name")
                ?: block.selectFirst("a[href^=/r/]")?.attr("href")?.removePrefix("/r/")?.trimEnd('/')
                ?: return@mapNotNull null
            val icon = block.selectFirst("img")?.attr("src")
            AboutChild(
                AboutData(
                    wikiEnabled = null,
                    displayName = name,
                    headerImg = null,
                    title = name,
                    primaryColor = null,
                    activeUserCount = null,
                    iconImg = icon,
                    subscribers = null,
                    quarantine = null,
                    publicDescriptionHtml = "",
                    communityIcon = "",
                    bannerBackgroundImage = "",
                    keyColor = null,
                    bannerBackgroundColor = null,
                    over18 = null,
                    descriptionHtml = "",
                    url = "/r/$name/",
                    created = 0L
                )
            )
        }.distinctBy { (it as AboutChild).data.displayName }
        Listing(KIND_LISTING, ListingData(null, children.size, children, null, null))
    }

    //endregion

    //region HTTP

    /**
     * Thrown when the whole multiredd feed could not be fetched at all — every
     * subreddit returned no posts, usually because reddit.com's Cloudflare layer is
     * serving a block page to this connection. Distinct from a per-sub error: this
     * is a network-level condition the caller must surface as an actionable error
     * (retry, or switch to another source in Settings). It is NOT a silent fallback
     * to another source: Atom and Arctic Shift are independent, selectable sources.
     */
    class FeedBlockedException : IOException(
        "Reddit.com returned no feed posts (the connection is likely being blocked " +
            "by Cloudflare). Try again in a moment, or switch the source to " +
            "'Reddit (Atom RSS)' or 'Arctic Shift' in Settings."
    )

    /**
     * Internal: a confirmed Cloudflare *block* page (not a solvable JS challenge).
     * The multiredd fan-out catches it to stop fetching the remaining subreddits
     * early; it never escapes [getSubreddit].
     */
    private class CfBlockException : IOException(
        "Reddit.com returned no feed posts (the connection is likely being blocked " +
            "by Cloudflare). Try again in a moment, or switch the source to " +
            "'Reddit (Atom RSS)' or 'Arctic Shift' in Settings."
    )

    /**
     * Background fetch refused outright while the lane is rate-limited (2.5.125,
     * owner rule 12-19: minimum number of requests — a 429 means stop, not
     * "wait then fire anyway"). Callers already treat a fetch failure as
     * "keep showing the cached copy", and the message doubles as the honest
     * error row text when it does surface.
     */
    private class RateLimitedException : IOException(
        "Reddit is temporarily rate-limiting this device (too many requests). " +
            "Please try again in a minute."
    )

    /**
     * Fetches a full page, solving the JS challenge when reddit.com answers with one,
     * retrying on failure, then throws if still unusable. Throws [CfBlockException]
     * (distinct from a generic error) when every attempt got a CF *block* page: that
     * is a network-level condition — retrying the same host cannot help, and the
     * multiredd fan-out uses it to abort the remaining requests early so the block
     * is reported (as [FeedBlockedException]) within seconds.
     */
    private suspend fun fetchPage(url: String, laneWait: Boolean = true): String {
        var lastError = "no response from server"
        var lastWasBlock = false
        for (attempt in 0 until SSR_RETRIES) {
            val (status, body) = doGetStatus(url, "GET", forPartial = false, laneWait = laneWait)
            if (body == null) {
                if (RetryPolicy.worthRetrying(status)) {
                    lastError = if (status == 0) "no response from server" else "HTTP $status"
                    if (!laneWait) {
                        // Owner rule 2026-12-16: one user action = one request. A transient
                        // answer (429/5xx/timeout) is reddit's own "not now" — surface it and
                        // let the user's next tap be the retry, instead of firing the ladder's
                        // remaining asks through an answer we already have.
                        FeedDebug.log("fetchPage: user action, one ask only; transient status=$status url=$url")
                        break
                    }
                    FeedDebug.log("fetchPage attempt=$attempt: transient status=$status url=$url")
                    if (attempt < SSR_RETRIES - 1) delay(SSR_RETRY_BASE_MS * (1L shl attempt))
                    continue
                }
                // 2.5.122 (owner): a 4xx answer — 403/404/410 — will not
                // change by asking again in the same session; blind repeats
                // only build the burst that trips network-security blocks.
                lastError = "HTTP $status (definitive client error — retrying cannot help)"
                FeedDebug.log("fetchPage: $lastError url=$url")
                break
            }
            val marker = cfMarker(body)
            if (marker != null) {
                lastError = "Cloudflare challenge page"
                lastWasBlock = true
                FeedDebug.log("fetchPage attempt=$attempt: CF page marker=$marker len=${body.length} url=$url")
                if (attempt < SSR_RETRIES - 1) delay(SSR_RETRY_BASE_MS * (1L shl attempt))
                continue
            }
            val isChallenge = parseJsChallenge(body) != null
            if (isChallenge) {
                // 2.5.114: real browsers always carry reddit.com trust cookies at
                // resubmit time (root GET measured issuing edgebucket); the app used
                // to resubmit with an empty jar. The solved resubmit outcome rotates
                // on this exit — measured 2026-12-01: 189 KB block page at 01:44 UTC
                // vs the real 698 KB page at 02:20 UTC — so this hop is browser-flow
                // parity, paid only when a challenge actually appears.
                warmSessionIfNeeded()
                val solved = solveJsChallenge(body, url)
                if (solved != null) {
                    FeedDebug.log("fetchPage: JS challenge solved len=${solved.length} url=$url")
                    return solved
                }
            } else {
                // Accepting this page as the real thing is an assumption: a
                // suspiciously SMALL page is how the 2026-09-03 block masqueraded
                // as an "empty feed", so any small acceptance must be on record.
                if (body.length < 30_000) {
                    FeedDebug.log("fetchPage: SMALL page accepted as real len=${body.length} url=$url")
                }
                return body // not a challenge: real page
            }
            lastError = "JS challenge could not be solved"
            FeedDebug.log("fetchPage attempt=$attempt: JS challenge unsolvable url=$url")
            if (attempt < SSR_RETRIES - 1) delay(SSR_RETRY_BASE_MS * (1L shl attempt))
        }
        FeedDebug.log("fetchPage GAVE UP: $lastError url=$url")
        if (lastWasBlock) throw CfBlockException()
        throw IOException("Reddit.com did not return a usable page ($lastError). Please try again.")
    }

    /**
     * One shot at a search page — NO js-challenge solve loop and NO retry
     * (2.5.121: the device log measured one search paying 19 requests in 3.5s
     * to a lane measured dead 2026-11/12 — three tabs x three attempts x the
     * PoW resubmit each, plus warm-up — a bot-shaped burst that now answers
     * with a network-security HARD block before the user even gets the
     * checkbox. One request per tab, and a gate answer goes straight to the
     * challenge screen.)
     */
    private suspend fun fetchSearchRaw(url: String): String {
        val body = doGet(url, "GET", forPartial = false, laneWait = false)
            ?: throw IOException("Reddit.com did not return a usable page (no response). Please try again.")
        val marker = cfMarker(body)
        if (marker != null) {
            FeedDebug.log("fetchSearchRaw: CF block marker=$marker len=${body.length} url=$url")
            throw CfBlockException()
        }
        if (parseJsChallenge(body) != null) {
            FeedDebug.log("fetchSearchRaw: reddit gate (JS challenge) — straight to the user challenge url=$url")
            throw IOException("Reddit.com did not return a usable page (JS challenge). Please try again.")
        }
        if (body.length < 30_000) {
            FeedDebug.log("fetchSearchRaw: SMALL page accepted as real len=${body.length} url=$url")
        }
        return body
    }

    /**
     * Fetch+parse a SEARCH page, riding the in-app challenge screen when
     * reddit's gate rejects the attempt (2.5.115 — the owner allowed exposing
     * the challenge: "It is OK to expose the challenge screen to the user").
     * One solve + one retry only; a challenge that cannot be shown (no live
     * search screen) or that fails surfaces as a clear, message-bearing error
     * — logged on the way out, never swallowed.
     */
    private suspend fun fetchSearchPage(
        url: String,
        query: String
    ): org.jsoup.nodes.Document {
        try {
            return Jsoup.parse(fetchSearchRaw(url))
        } catch (blocked: IOException) {
            // 2.5.125: HTTP 429 is a rate limit, not a human gate. Device log
            // 12-19 18:58:50: three search 429s (snooserv, empty body) opened
            // the challenge dialog anyway, and reddit's edge answered the
            // WebView with its "blocked by network security" page — the user
            // (rightly) read it as a hard wall and dismissed mid-backoff
            // (18:58:54.579, 18:59:58.857). Why the browser on the same
            // device passes while this lane 429s is NOT in these logs — not
            // assumed here, and not needed: there is nothing to solve while
            // the lane cools, so say so plainly and let the user retry
            // (owner rule: the user just needs to know if an action failed).
            val laneMs = RateCooldown.remainingMs(System.currentTimeMillis())
            if (laneMs > 0) {
                FeedDebug.log("search rate-limited (not a gate): lane=${laneMs}ms; no challenge url=$url")
                throw IOException(
                    "Reddit is temporarily rate-limiting this device (too many requests). " +
                        "Please try again in a minute.",
                    blocked
                )
            }
            if (SearchChallengePortal.solve(query)) {
                try {
                    return Jsoup.parse(fetchSearchRaw(url))
                } catch (retry: IOException) {
                    retry.addSuppressed(blocked)
                    throw searchBlocked(retry)
                }
            }
            FeedDebug.log(
                "search gate unsolved: no live challenge handler (handler=" +
                    "${SearchChallengePortal.hasHandler()}) url=$url"
            )
            throw searchBlocked(blocked)
        }
    }

    private fun searchBlocked(cause: IOException): IOException = IOException(
        "Reddit answered the search with its \"prove you're human\" challenge, " +
            "which could not be completed this time. Please try again.",
        cause
    )

    // Scope matches the in-memory RedditCookieJar exactly: one root warm-up per
    // process; the trust cookies it earns live for the same lifetime.
    @Volatile
    private var sessionWarmed = false

    /**
     * Fetches reddit.com once so the shared cookie jar carries the trust cookies
     * (edgebucket measured from a bare root GET) that real browsers always carry
     * at resubmit time. Measured 2026-12-01 on the owner exit: the detail-page
     * challenge RESUBMIT rotates between the 189 KB "blocked by network security"
     * page (01:44 UTC, even after a warm hop) and the real 698 KB page (02:20 UTC,
     * cold AND warm jars) — this hop is the browser-flow parity move, not a
     * guaranteed cure. The body is discarded; if the root itself is gated, the
     * solve proceeds unchanged (this can only help).
     */
    private suspend fun warmSessionIfNeeded() {
        if (sessionWarmed) return
        sessionWarmed = true
        val len = runCatching { doGet("https://www.reddit.com/", "GET", forPartial = false)?.length }
            .onFailure { FeedDebug.logException("warm session: root GET failed", it) }
            .getOrNull()
        FeedDebug.log("warm session: root ${if (len == null) "FAILED" else "ok len=$len"}")
    }

    /**
     * If [body] is a JS challenge page, solves it over plain HTTP (doubled-literal solution
     * + form token) and returns the real page; otherwise returns null.
     *
     * The challenge's inline script copies every current URL query param into hidden inputs
     * and submits the form; we do the same. The resubmitted request goes through the same
     * OkHttp client so the session cookies it issues persist in the [RedditCookieJar] for
     * the follow-up requests (feeds, continuations, partials).
     */
    private suspend fun solveJsChallenge(body: String, originalUrl: String): String? {
        // Some networks (mobile carriers in particular) answer the solved resubmit with yet
        // another challenge page carrying a fresh token. The browser rides the same flow; we
        // loop up to [CHALLENGE_MAX_ROUNDS] rounds, re-sending the session cookies each time.
        var current = body
        for (round in 1..CHALLENGE_MAX_ROUNDS) {
            val challenge = parseJsChallenge(current) ?: return null
            FeedDebug.log(
                "challenge round=$round action=${challenge.action} tokenName=${challenge.tokenName}" +
                    " token=${challenge.token.take(8)}…len=${challenge.token.length} literal=${challenge.literal}"
            )
            val solvedUrl = buildChallengeResubmitUrl(challenge, originalUrl)
            val solved = doGet(solvedUrl, "GET", forPartial = false)
            if (solved == null) {
                FeedDebug.log("challenge round=$round: resubmit got no usable response")
                return null
            }
            cfMarker(solved)?.let {
                FeedDebug.log("challenge round=$round: resubmit answered CF HARD BLOCK marker=$it (unsolvable)")
                return null
            }
            val next = parseJsChallenge(solved)
            if (next == null) {
                FeedDebug.log("challenge round=$round: SOLVED len=${solved.length}")
                return solved // real page
            }
            if (next.token == challenge.token) {
                FeedDebug.log("challenge round=$round: same token back — no progress, giving up")
                return null // same token: it will not progress
            }
            FeedDebug.log("challenge round=$round: fresh token issued, looping")
            current = solved // a fresh challenge: solve it again
        }
        FeedDebug.log("challenge: $CHALLENGE_MAX_ROUNDS rounds exhausted url=$originalUrl")
        return null
    }

    /**
     * Extracts the challenge form data from a challenge page, or null when the body is not a
     * challenge (real pages are large and never carry the challenge form/script).
     */
    private fun parseJsChallenge(body: String): ChallengeForm? {
        if (body.length > CHALLENGE_MAX_SIZE) return null // real pages are large
        val doc = Jsoup.parse(body)
        // 2026-09-03 live capture: reddit.com renamed the hidden token field from
        // name="token" to name="jsc_token" (the page still carries the doubled-literal
        // script). The old selector alone made the solver return null, so the ~8.4 KB
        // challenge page was treated as a real empty feed on-device. Accept both names
        // and record WHICH one the form declares — the resubmit must submit the token
        // under that exact field name.
        val tokenInput = doc.selectFirst("form input[name=jsc_token]")
            ?: doc.selectFirst("form input[name=token]") ?: return null
        val form = tokenInput.closest("form") ?: return null
        val tokenName = tokenInput.attr("name")
        val token = tokenInput.attr("value")
        if (token.isNullOrBlank()) return null
        val action = form.attr("action").ifBlank { return null }
        val literal = JS_CHALLENGE_LITERAL.find(body)?.groupValues?.get(1)
            ?: return null
        return ChallengeForm(action = action, tokenName = tokenName, token = token, literal = literal)
    }

    /**
     * Builds the challenge resubmit URL the way the browser's form submit does: the form
     * action plus the original page's own query params (the browser copies them into hidden
     * inputs) and the hidden fields (`js_challenge`, the declared token field —
     * `jsc_token` on the live 2026-09-03 page, `token` on the older format —
     * `jsc_orig_r`, `solution`).
     * The solution is the 16-hex literal doubled — exactly what
     * `await (async e => e + e)(lit)` produces. The form action is relative
     * (e.g. `/r/Android/hot/`) and is resolved against the site root.
     */
    private fun buildChallengeResubmitUrl(challenge: ChallengeForm, originalUrl: String): String {
        val originalQuery = originalUrl.substringAfter('?', missingDelimiterValue = "")
        val solution = challenge.literal + challenge.literal
        val action = if (challenge.action.startsWith("/")) "https://www.reddit.com" + challenge.action
        else challenge.action
        val sep = if (action.contains("?")) "&" else "?"
        val params = buildList {
            if (originalQuery.isNotBlank()) add(originalQuery)
            add("js_challenge=1")
            // The token goes out under the field name the FORM declares: the live
            // (2026-09-03) challenge uses name="jsc_token", the older format used
            // name="token" — the browser's submit copies whatever the form has.
            add(challenge.tokenName + "=" + challenge.token)
            add("jsc_orig_r=")
            add("solution=" + solution)
        }.joinToString("&")
        return action + sep + params
    }

    /**
     * Fetches a lazy partial (comment body / continuation). Tries GET then POST; returns the
     * body or null. A null body means the caller degrades gracefully (e.g. an empty comment
     * body, or a page without its continuation cards) instead of failing the whole request.
     */
    internal suspend fun fetchPartial(url: String, laneWait: Boolean = true): String? {
        var transientAnswer = false
        for (method in listOf("GET", "POST")) {
            if (method == "POST" && transientAnswer) {
                // A 429/5xx says "later": firing the fallback leg 0 ms later
                // (and on 2.5.122 and older, 0 ms into an okhttp crash) never
                // helped. One pause before the last card we hold, same idiom
                // as the transient fetchPage backoff.
                delay(SSR_RETRY_BASE_MS)
            }
            // 2.5.125: the lane-cooldown skip must keep this function's
            // contract ("body or null, caller degrades") — a cooling lane is
            // a graceful miss, not an exception for partial callers.
            val (status, body) = try {
                doGetStatus(url, method, forPartial = true, laneWait = laneWait)
            } catch (_: RateLimitedException) {
                break
            }
            transientAnswer = RetryPolicy.worthRetrying(status)
            if (transientAnswer && !laneWait) {
                // Owner rule 2026-12-16: one user action = one ask; no POST leg through a
                // transient answer. Gate/challenge bodies still take the POST fallback.
                FeedDebug.log("fetchPartial: user action, one ask only; transient status=$status url=$url")
                break
            }
            if (body != null) {
                val marker = cfMarker(body) ?: return body
                FeedDebug.log("fetchPartial $method: CF marker=$marker url=$url")
            } else if (!transientAnswer && status != 403 && status != 405) {
                // 2.5.122: a definitive 404/410 stays missing however often
                // we ask and by whichever method (POST-fallback only ever
                // earned its keep on gated/5xx answers, and 405 literally
                // means "try another method").
                FeedDebug.log("fetchPartial $method: HTTP $status definitive — no POST fallback url=$url")
                break
            }
        }
        FeedDebug.log("fetchPartial GAVE UP url=$url")
        return null
    }

    private suspend fun doGet(url: String, method: String, forPartial: Boolean, laneWait: Boolean = true): String? =
        doGetStatus(url, method, forPartial, laneWait).second

    /**
     * [doGet] plus the HTTP status: 0 means the call never got a response
     * (connection failure/exception). 2.5.122: loops must distinguish
     * transient from definitive answers (owner rule: "500s might clear,
     * 400s won't") instead of blind-retrying 4xx.
     * laneWait=false (owner rule 2026-12-16): user navigation NEVER queues behind the
     * lane cooldown — the tap fires immediately; only background fan-out waits.
     */
    private suspend fun doGetStatus(url: String, method: String, forPartial: Boolean, laneWait: Boolean = true): Pair<Int, String?> {
        // TEMP diagnostics (JVM-safe in FeedDebug; removed once root cause is found).
        val t0 = System.currentTimeMillis()
        // Lane-wide 429 cooldown (owner log 12-10, build 222: one fan-out burst
        // put the ENTIRE reddit lane into a minutes-long snooserv penalty —
        // every comment section then burned its whole 3x3 retry ladder inside
        // the window and loaded a minute or two later anyway). A 429 says
        // "later" for the whole lane; waiting the window and firing ONE request
        // when it opens beats nine doomed requests through it.
        val cooled = RateCooldown.remainingMs(System.currentTimeMillis())
        if (!laneWait && cooled > 0L) {
            FeedDebug.log("user-navigation: firing through lane cooldown ${cooled}ms $method url=$url")
        }
        if (laneWait && cooled > 0L) {
            // 2.5.125 (owner rule 12-19: minimum requests, tens/hundreds of
            // queries in quick succession flag the client): waiting out the
            // window and firing anyway kept the lane pinned — measured on
            // device 18:57:50-18:59:51: 29 requests, every one a 429,
            // including background cycles every ~30s. Background now SKIPS
            // while cooling; the feed keeps its cache and the next open
            // happens after the window opens on its own.
            FeedDebug.log("lane cooldown: background request SKIPPED (cooling ${cooled}ms) $method url=$url")
            throw RateLimitedException()
        }
        // 2.5.127 (owner device log 12-20 21:16): the launch fan-out's ~65
        // req/min tripped the throttle BY ITSELF (first 429 at t+57 s, penalty
        // measured >=112 s — every comment section inside it answered 429).
        // Lane-skipping is only half of "never spammy": background callers
        // also share one steady-rate slot spacer so the sustained background
        // rate cannot exceed 60000/minGap per minute however many coroutines
        // are in flight. User navigation (laneWait=false) never waits here.
        if (laneWait) {
            val paced = RequestPacer.reserveMs(System.currentTimeMillis())
            if (paced > 0L) {
                if (RateCooldown.shouldLogWait(System.currentTimeMillis())) {
                    FeedDebug.log("background pacing: waiting ${paced}ms before $method $url")
                }
                delay(paced)
            }
        }
        val result = try {
            val req = newRequest(url, method, forPartial)
            okHttpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string()
                val finalUrl = resp.request.url.toString()
                if (!resp.isSuccessful) {
                    // Non-2xx used to be a silent null: the status code, the
                    // Location target, the redirect chain and the body's own
                    // identity — the entire WHAT of a server rejection — were
                    // invisible (owner rule 2026-11-27: the logs must show the
                    // problem directly).
                    val sniff = when {
                        body == null -> "empty-body"
                        else -> cfMarker(body) ?: if (parseJsChallenge(body) != null) "js-challenge" else "other"
                    }
                    val retryAfter = resp.header("retry-after")?.trim()?.toLongOrNull()
                    // 2.5.125: a 429 that ANSWERS WITH THE JS-CHALLENGE PAGE is
                    // not the throttle — it is the gate, and the website's own
                    // behaviour is to solve and resubmit immediately. Penalising
                    // the lane there made our skip (SKIP) kill the resubmit (the
                    // 2026-09-03 live-capture challenge tests reproduce exactly
                    // that). Only plain throttle 429s (empty/generic body) close
                    // the lane.
                    val lane = if (resp.code == 429 && sniff != "js-challenge") {
                        RateCooldown.noteRateLimited(retryAfter, System.currentTimeMillis())
                    } else {
                        0L
                    }
                    FeedDebug.log(
                        "HTTP $method status=${resp.code} url=$url final=$finalUrl" +
                            " loc=${resp.header("location") ?: "-"}" +
                            " server=${resp.header("server") ?: "-"}" +
                            " type=${resp.header("content-type") ?: "-"}" +
                            " bodyLen=${body?.length ?: 0} sniff=$sniff" +
                            if (resp.code == 429) {
                                " retry-after=${retryAfter ?: "-"} lane=${lane}ms"
                            } else {
                                ""
                            }
                    )
                    resp.code to null
                } else {
                    RateCooldown.noteSuccess()
                    if (finalUrl != url) {
                        FeedDebug.log("HTTP $method ${resp.code} redirected -> $finalUrl")
                    }
                    resp.code to body
                }
            }
        } catch (e: CancellationException) {
            // Never swallow cancellation: the caller's scope must be able to cancel this
            // request. Swallowing it here made the caller believe the network call had
            // simply returned null and keep working (or retrying) after cancellation.
            throw e
        } catch (e: Exception) {
            com.cosmos.unreddit.ui.postlist.FeedDebug.logException("HTTP FAILED ${System.currentTimeMillis() - t0}ms", e)
            0 to null
        }
        return result
    }

    internal fun newRequest(url: String, method: String, forPartial: Boolean): Request {
        val builder = Request.Builder().url(url)
        // Search pages ride the in-app challenge grant (2.5.115): the pass is
        // paired with the user-agent that earned it, so while the window is
        // open the native search request must speak with that exact voice.
        // Every other lane keeps the long-standing desktop UA — its flows
        // demonstrably work with it, and a search must never perturb them.
        val gateUa = SearchGate.uaFor(url, System.currentTimeMillis())
        builder.addHeader("User-Agent", gateUa ?: USER_AGENT)
        builder.addHeader(
            "Accept",
            "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
        )
        builder.addHeader("Accept-Language", "en-US,en;q=0.9")
        builder.addHeader("Upgrade-Insecure-Requests", "1")
        if (forPartial) {
            builder.addHeader("Sec-Fetch-Dest", "empty")
            builder.addHeader("Sec-Fetch-Mode", "cors")
        } else {
            builder.addHeader("Sec-Fetch-Dest", "document")
            builder.addHeader("Sec-Fetch-Mode", "navigate")
        }
        builder.addHeader("Sec-Fetch-Site", "same-origin")
        builder.addHeader("Sec-Fetch-User", "?1")
        // okhttp refuses a POST without a body ("method POST must have a
        // request body" — device log 12-10 09:36, build 222): the partial
        // POST fallback has crashed 0 ms after every transient GET since the
        // SSR source landed. Browsers POST these partials with no payload, so
        // an EMPTY body is the faithful request, not a workaround.
        builder.method(method, if (method == "POST") EMPTY_BODY else null)
        return builder.build()
    }

    /**
     * Returns WHICH Cloudflare signature the body carries (or null). The marker
     * name goes into the log (2026-11-27, owner rule): "blocked by network
     * security" vs "just a moment" vs "cf-chl" distinguishes a hard network
     * block from a solvable interstitial from a classic JS challenge — the
     * boolean form threw that evidence away.
     */
    private fun cfMarker(body: String): String? {
        val s = body.lowercase()
        // CF's "blocked by network security" page (observed 2026-09-03): a full
        // HTML document ~167KB, far above the classic challenge size, so the
        // length cap below would let it pass as a real page. It parses to zero
        // post cards — exactly the silent blank-feed symptom.
        if (s.contains("blocked by network security")) return "blocked-by-network-security"
        if (body.length > 30_000) return null // real pages are large
        return when {
            s.contains("just a moment") -> "just-a-moment"
            s.contains("cf-chl") -> "cf-chl"
            s.contains("challenge-platform") -> "challenge-platform"
            s.contains("attention required") -> "attention-required"
            else -> null
        }
    }

    private fun isCloudflareChallenge(body: String): Boolean = cfMarker(body) != null

    /**
     * Fetches the embedded "load more" continuation partial for [doc] (the `faceplate-partial`
     * with `slot="load-after"` whose src points at a more-posts feed) and merges its
     * `shreddit-post` cards onto [initial], de-duplicated by fullname.
     *
     * The partial is bound to the solved session and is fetched immediately with the same
     * cookie-carrying client. Returns [initial] unchanged when the page has no
     * continuation or the partial cannot be fetched — a continuation is an enhancement,
     * never a failure.
     */
    private suspend fun loadFeedContinuation(
        doc: Document,
        initial: List<PostChild>,
        laneWait: Boolean = true
    ): List<PostChild> {
        val src = doc.selectFirst(CONTINUATION_SELECTOR)?.attr("src") ?: return initial
        if (src.isBlank()) return initial
        val baseUrl = if (doc.location().isNotBlank()) doc.location() else "https://www.reddit.com"
        val url = if (src.startsWith("/")) baseUrl + src else src
        val body = runCatching { fetchPartial(url, laneWait = laneWait) }.getOrNull() ?: return initial
        val partial = runCatching { Jsoup.parse(body) }
            .onFailure { FeedDebug.logException("continuation partial parse FAILED url=$url", it) }
            .getOrNull() ?: return initial
        val more = partial.select("shreddit-post").mapNotNull { postChildFromElement(it) }
        if (more.isEmpty()) return initial
        val seen = initial.mapTo(HashSet()) { it.data.name }
        val merged = initial.toMutableList()
        more.filter { seen.add(it.data.name) }.forEach(merged::add)
        return merged
    }

    /**
     * A feed that resolves to zero posts is never a valid reddit.com answer — a real feed
     * page always carries at least one server-rendered card. Zero means the page we got was
     * not a feed (an unrecognized challenge/interstitial variant, a soft-block, or a layout
     * change the parser no longer recognizes). Silently rendering an empty list for that was
     * the "black front page" bug: the user saw nothing and there was no error to act on.
     *
     * Throwing instead surfaces a retry banner whose message names exactly what the phone
     * received (size + <title> + recognizable markers), which is what unblocks the next
     * fix. Detail pages and searches can legitimately be empty, so this applies to feeds
     * only.
     */
    private fun requireFeedHasPosts(url: String, body: String, children: List<PostChild>) {
        if (children.isNotEmpty()) return
        val doc = Jsoup.parse(body)
        val title = doc.title().ifBlank { "(no title)" }
        val markers = listOf(
            "challenge" to ("name=\"token\"" in body || "name=\"jsc_token\"" in body),
            "cf-clearance" to ("cf-chl" in body || "challenge-platform" in body),
            "just-a-moment" to ("just a moment" in body.lowercase()),
            "post-cards" to ("shreddit-post" in body),
            "partial" to ("faceplate-partial" in body)
        ).filter { it.second }.joinToString(", ")
        throw IOException(
            "Reddit.com returned no posts for $url " +
                "(page ${body.length} chars, title \"$title\"; markers: ${markers.ifBlank { "none recognized" }}). " +
                "The page layout may have changed — please report this."
        )
    }

    //endregion

    //region URL builders

    private fun getSubredditViaAtomUrl(multiredd: String, sort: Sort, after: String?): String =
        buildString {
            append("https://www.reddit.com/r/").append(multiredd).append('/')
            append(feedSortPath(sort)).append("/.rss?over18=1")
            if (!after.isNullOrBlank()) append("&after=").append(after)
        }

    /**
     * A subreddit page with NO `shreddit-subreddit-header` element is reddit.com's
     * blank "shell" page: full chrome (~360 KB), zero post cards, zero header — a 200
     * with nothing. reddit.com's SSR HTML is CASE-SENSITIVE about the subreddit name
     * (live-verified 2026-09-20: /r/gingerbreadhouses/ → 360 KB shell, 0 posts, 0
     * header; /r/GingerbreadHouses/ → 539 KB real page, 3 posts, 2 headers; same
     * session, over18=1 makes no difference, and there is no 301 redirect to fix the
     * case). A real feed/about page — even an empty subreddit — always carries the
     * header, so its absence is a reliable shell detector.
     */
    private fun isShellPage(doc: Document): Boolean =
        doc.selectFirst("shreddit-subreddit-header") == null

    /**
     * The canonical (correctly-cased) name of [sub]. Primary oracle: the RSS feed,
     * historically served openly and CASE-INSENSITIVELY with
     * `<category term="ExactCase" label="r/ExactCase"/>`. That channel began answering
     * **404 even for correctly-cased subs on 2026-12-08** (live-measured for /r/Piracy
     * from this host and matching the owner's phone log within the same hour — the
     * anonymous RSS lane is closing/rotating, the same drift that killed other lanes).
     * Fallback oracle: the still-working SSR lane — probe deterministic case variants
     * and trust ONLY a page that carries `shreddit-subreddit-header`: wrong-case and
     * nonexistent names both come back as header-less shell pages, so header presence
     * confirms the exact spelling. Returns null when nothing resolves.
     */
    private suspend fun canonicalSubredditName(sub: String): String? {
        val url = "https://www.reddit.com/r/$sub/hot/.rss?over18=1&limit=1"
        val xml = runCatching { fetchAtomBody(url) }
            .onFailure { FeedDebug.logException("atom fetch FAILED url=$url", it) }
            .getOrNull()
        if (xml != null) {
            val feed = Jsoup.parse(xml)
            if (feed.select("entry").isNotEmpty()) {
                feed.selectFirst("category")?.attr("term")
                    ?.takeIf { it.isNotBlank() && it != sub }
                    ?.let { return it }
            }
        }
        for (variant in caseVariants(sub)) {
            val doc = runCatching {
                Jsoup.parse(fetchPage("https://www.reddit.com/r/$variant/", laneWait = false))
            }.onFailure {
                FeedDebug.logException("case-variant probe FAILED r/$variant", it)
            }.getOrNull() ?: continue
            if (!isShellPage(doc)) {
                FeedDebug.log("case-variant resolved r/$sub -> r/$variant")
                return variant
            }
        }
        return null
    }

    /**
     * Deterministic case candidates for [sub], excluding [sub] itself: first-letter
     * upper-case, and — when the name contains underscores — the underscore-preserving
     * and underscore-dropping word-capitalised forms. Chosen so the overwhelmingly
     * common mistypes ("piracy" -> r/Piracy, "wallpaper" -> r/Wallpaper) resolve with
     * one probe; exotic mid-name capitals (r/GingerbreadHouses) may still miss, which
     * is the pre-existing behaviour and covered by the RSS oracle when it answers.
     */
    internal fun caseVariants(sub: String): List<String> {
        val out = LinkedHashSet<String>()
        sub.replaceFirstChar { it.uppercaseChar() }
            .let { if (it != sub) out += it }
        if (sub.contains('_')) {
            sub.split('_').joinToString("_") { s ->
                s.replaceFirstChar { c -> c.uppercaseChar() }
            }.let { if (it != sub) out += it }
            sub.split('_').joinToString("") { s ->
                s.replaceFirstChar { c -> c.uppercaseChar() }
            }.let { if (it != sub) out += it }
        }
        return out.toList()
    }

    private fun subredditFeedUrl(
        subreddit: String,
        sort: Sort,
        timeSorting: TimeSorting?,
        after: String?
    ): String = buildString {
        append("https://www.reddit.com")
        if (subreddit.equals(POPULAR, ignoreCase = true)) {
            // "/popular/" is dead on the live site; the home feed is r/popular.
            append("/r/popular/").append(feedSortPath(sort)).append("/")
        } else {
            append("/r/").append(subreddit).append("/").append(feedSortPath(sort)).append("/")
        }
        append("?count=").append(PAGE_SIZE)
        if (sort == Sort.TOP || sort == Sort.CONTROVERSIAL) {
            timeSorting?.type?.let { append("&t=").append(it) }
        }
        if (!after.isNullOrBlank()) append("&after=").append(after)
    }

    /**
     * `/user/{u}/submitted/?count=25` — the live URL for a user's posts (the old
     * `/user/{u}/{sort}/` is 404). `sort=` accepts hot/new/top/controversial; `after=`
     * advances pagination with the last post's fullname.
     */
    private fun userPostsUrl(user: String, sort: Sort, after: String?): String = buildString {
        append("https://www.reddit.com/user/").append(user).append("/submitted/?count=").append(PAGE_SIZE)
        append("&sort=").append(feedSortPath(sort))
        if (!after.isNullOrBlank()) append("&after=").append(after)
    }

    private fun feedSortPath(sort: Sort): String = when (sort) {
        Sort.HOT, Sort.RELEVANCE, Sort.COMMENTS, Sort.BEST, Sort.QA -> "hot"
        Sort.NEW -> "new"
        Sort.TOP -> "top"
        Sort.RISING -> "rising"
        Sort.CONTROVERSIAL -> "controversial"
        Sort.OLD -> "new"
    }

    private fun searchSort(sort: Sort?): String = when (sort) {
        null, Sort.RELEVANCE -> "relevance"
        Sort.NEW -> "new"
        Sort.HOT -> "hot"
        Sort.TOP -> "top"
        Sort.CONTROVERSIAL -> "controversial"
        else -> "relevance"
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    //endregion

    //region Post parsing

    /**
     * Reddit serves slugless permalinks as a page whose only post signal is a
     * `shreddit-redirect` `ac-call` with `location.replace(&quot;/r/x/comments/id/slug/&quot;)`.
     * Returns that target, or null when the page is not a redirect stub.
     */
    internal fun shredditRedirectTarget(doc: Document): String? {
        val call = doc.select("#shreddit-redirect ac-call").firstOrNull() ?: return null
        val method = call.attr("method")
        val m = Regex("location\\.replace\\(&quot;(.*?)&quot;\\)").find(method)
            ?: Regex("""location\.replace\("([^"]+)"""").find(method)
            ?: return null
        return m.groupValues.get(1).takeIf { it.isNotBlank() }
    }

    /** Selects the real post cards, dropping ads (a different tag) by construction. */
    private fun parsePostCards(doc: Document): List<PostChild> =
        doc.select("shreddit-post").mapNotNull { postChildFromElement(it, doc) }

    // Signed gif-transcode player srcs: cf.preview.redd.it / preview.redd.it /
    // external-preview.redd.it, path = <media-token>.gif|.webp + query. The
    // token equals the stable public i.redd.it origin id (wire-verified
    // 2026-11-20: i.redd.it/49sr7t7d3f2i1.gif = 200 image/gif, 36 frames,
    // while every unsigned preview rendition 403s). Only consulted for
    // players carrying the boolean `gif` marker, so .mp4 transcodes of real
    // videos and poster jpegs never match.
    private val ssrGifOriginPattern =
        Regex("https?://(?:cf\\.|external-)?preview\\.redd\\.it/([A-Za-z0-9]+)\\.(gif|webp)\\?")

    private fun gifCrosspostUrl(player: Element?): String? {
        if (player == null || !player.hasAttr("gif")) return null
        val m = ssrGifOriginPattern.find(player.attr("src")) ?: return null
        return "https://i.redd.it/${m.groupValues[1]}.${m.groupValues[2]}"
    }

    /** Test-only: parse a single SSR post card (thumbnail selection, defaults, mapping). */
    internal fun parsePostCardForTest(el: Element, doc: Document? = null): PostChild? =
        postChildFromElement(el, doc)

    private fun postChildFromElement(el: Element, doc: Document? = null): PostChild? {
        val name = el.attr("id").takeIf { it.startsWith("t3_") } ?: return null
        val sub = el.attr("subreddit-name").ifBlank { "unknown" }
        val permalink = el.attr("permalink")
        val author = el.attr("author")
        val title = el.attr("post-title")
        val created = el.attr("created-timestamp").let {
            if (it.isBlank()) 0L else parseRedditTimestamp(it)
        }
        val score = el.attr("score").toIntOrNull() ?: 0
        val comments = el.attr("comment-count").toIntOrNull() ?: 0
        val ratio = el.attr("upvote-ratio").toDoubleOrNull()
        // External video embeds: the card's `domain` is often a SUBDOMAIN
        // (v3.redgifs.com, www.streamable.com, v2.gfycat.com), so PostData's
        // exact-match host checks ("redgifs.com", "streamable.com", "gfycat.com")
        // miss and the post degrades to a plain LINK (frosted cover, no play
        // badge, not in-app playable). Normalize those to their apex host so the
        // post classifies as its real MediaType (→ PostType.VIDEO). (2026-09-17:
        // NSFW feed dump showed 5 redgifs cards parsed as LINK dom=v3.redgifs.com.)
        val domain = el.attr("domain").ifBlank { "self.$sub" }.let { raw ->
            val clean = raw.removePrefix("www.").removePrefix("v2.").removePrefix("v3.")
            when {
                clean.endsWith("redgifs.com") -> "redgifs.com"
                clean.endsWith("gfycat.com") -> "gfycat.com"
                clean.endsWith("streamable.com") -> "streamable.com"
                else -> raw
            }
        }
        val postType = el.attr("post-type")
        val contentHref = el.attr("content-href")
        val isSelf = postType == "text" || domain.startsWith("self.")
        val absolutePermalink = if (permalink.startsWith("/")) "https://www.reddit.com$permalink" else permalink
        val imgSources = el.select("img").mapNotNull { img ->
            img.attr("src").takeIf { it.isNotBlank() }
                ?: img.attr("data-src").takeIf { it.isNotBlank() }
        }
        // Crosspost cards render the TARGET post's media inside their own card.
        // Their `content-href` is the target post's RELATIVE permalink
        // (e.g. /r/forhonor/comments/1wd2vcb/...) — that is not a media file, so
        // opening it in the media viewer fails (black screen + "Something went
        // wrong") and it is not a shareable link either. Prefer the full-res
        // i.redd.it file the card itself carries (same one the preview uses);
        // otherwise absolutize the href. Live-captured crosspost 2026-09-12
        // (r/linux_gaming xpost of an r/forhonor image post): content-href
        // relative + i.redd.it/hp10y4d1tsoh1.jpeg in-card.
        val player = el.selectFirst("shreddit-player")
        val url = if (isSelf) {
            absolutePermalink
        } else {
            val href = contentHref.ifBlank { absolutePermalink }
            val absoluteHref =
                if (href.startsWith("/")) "https://www.reddit.com$href" else href
            if (postType == "crosspost") {
                // Image crossposts carry the target's full-res i.redd.it file in
                // their own <img> tags (see below). Video crossposts have NO such
                // image — the target's playable rendition lives in the card's
                // <shreddit-player> src (a v.redd.it HLS/MP4 URL), and the
                // content-href is the target post's permalink, not a media file.
                // Using the permalink as the post url makes mediaUrl fall through
                // to it (every media fallback is null), so the media viewer gets an
                // HTML page: "None of the extractors could read the stream" + a
                // still feed preview (2026-10-01 r/3Dprinting xpost 1wu7r0i of the
                // r/pastrymolds video 1wu7jel). Repoint url to the BARE v.redd.it
                // base instead — PostData.mediaUrl then applies the same stable
                // unsigned HLSPlaylist.m3u8 derivation a native v.redd.it card
                // gets (the signed player src is shorter-lived than the derived
                // url, same reason native video cards are left to the derivation).
                // GIF crossposts lose every signal the other branches read:
                // content-href is the target permalink, the card embeds NO
                // i.redd.it media <img> (its only i.redd.it images may be
                // PROFILE-BADGE pngs — live detail capture 2026-11-20 picked
                // the "Top 1% Poster" badge as the post url), and card AND
                // player post-type are "crosspost", not "gif". The surviving
                // marker is the boolean `gif` attr on <shreddit-player>; its
                // signed src path token is the stable i.redd.it origin id
                // (i.redd.it/<token>.gif served 200 image/gif, 36-frame
                // animated; unsigned preview URLs 403 — wire-verified same
                // session, r/animation 1y10mv1 xpost of 1xzndhv). Derive it
                // so the animated-card injection below re-arms exactly as for
                // the native card of the same post.
                gifCrosspostUrl(player)
                    ?: imgSources.firstOrNull { it.startsWith("https://i.redd.it/") }
                    ?: player?.attr("src")
                        ?.takeIf { it.contains("v.redd.it/") }
                        ?.let { src ->
                            val id = src.substringAfter("v.redd.it/")
                                .substringBefore("/")
                                .substringBefore("?")
                            if (id.isEmpty()) null else "https://v.redd.it/$id"
                        }
                    ?: absoluteHref
            } else {
                absoluteHref
            }
        }

        val map = mutableMapOf<String, Any?>(
            "name" to name,
            "id" to name.removePrefix("t3_"),
            "subreddit" to sub,
            "subreddit_name_prefixed" to (el.attr("subreddit-prefixed-name").ifBlank { "r/$sub" }),
            "title" to title,
            "author" to author,
            "created_utc" to created,
            "permalink" to permalink,
            "url" to url,
            "domain" to domain,
            "is_self" to isSelf,
            "score" to score,
            "num_comments" to comments,
            "upvote_ratio" to (ratio ?: 0.0),
            "link_flair_richtext" to emptyList<Any>()
        )
        // Prefer the post's own preview/poster. The card's first redd.it/redditmedia
        // <img> is often the AUTHOR or COMMUNITY avatar (styles.redditmedia.com/
        // .../profileIcon, a.thumbs.redditmedia.com, redditstatic.com/avatars), which
        // would render as a broken/irrelevant thumbnail. So: pick a genuine preview
        // first, and only fall back to any non-avatar redd.it/redditmedia image.
        val thumbnail = imgSources.firstOrNull(::isPreviewImageUrl)
            ?: imgSources.firstOrNull {
                (it.contains("redd.it") || it.contains("redditmedia")) && !isAvatarImageUrl(it)
            }
        thumbnail?.let { map["thumbnail"] = unblurRendition(it, el) }

        // Animated SSR cards (GIF / animated WebP) carry a <shreddit-player> whose
        // `src` is the playable rendition: a signed cf.preview.redd.it / v.redd.it MP4
        // (200 video/mp4, wire-verified 2026-09-04; the signature is bound to the
        // exact query, so the card's own src is the playable one — the same file the
        // web in-feed player streams). The card's `content-href` is the BARE
        // i.redd.it/v.redd.it URL, which a player cannot open (raw GIF bytes /
        // redirect to an HTML page). Without this injection a GIF post resolves its
        // mediaUrl to the raw .gif, so the fullscreen player shows "Something went
        // wrong" while the list renders a still poster.
        // Plain v.redd.it video cards are deliberately NOT touched: they already
        // play through the stable HLS fallback in PostData.mediaUrl (the signed DASH
        // rendition in `src` is shorter-lived than the derived HLS url).
        val playerSrc = player?.attr("src").orEmpty()
        val href = url.substringBefore('?')
        // The web has moved the animated marker from post-type="gif" to a
        // boolean `gif` attr on the player (live 2026-11-20: gif and
        // gif-crosspost players both carry `gif=""`, post-type reflects the
        // post KIND: "gif" native / "crosspost" xpost). Accept both.
        val playerIsGif = player?.hasAttr("gif") == true ||
                player?.attr("post-type") == "gif"
        val isAnimatedCard = playerIsGif ||
                href.endsWith(".gif") || href.endsWith(".webp")
        if (playerSrc.isNotBlank() && isAnimatedCard) {
            map["is_video"] = true
            map["media"] = mapOf(
                "type" to "application/vnd.reddit.media-player",
                "reddit_video" to mapOf(
                    "fallback_url" to playerSrc,
                    "height" to 0,
                    "width" to 0,
                    "duration" to 0,
                    "is_gif" to playerIsGif
                )
            )
            // Animated list preview: the raw .gif / .webp plays through Coil
            // (GifDecoder / WebP decoder); the still poster is the fallback on
            // decode failure.
            map["thumbnail"] = url
        }

        // SSR cards do not embed gallery_data / media_metadata (those only exist in the
        // JSON API). Gallery pages render each page as a media-lightbox-img element
        // (src or data-lazy-src), in order — inject them as the API-shaped objects so
        // the standard gallery pipeline (mediaType, gallery, previewUrl) works.
        if (el.attr("gallery").isNotBlank() || postType == "gallery") {
            val gallery = parseSsrGallery(el, name.removePrefix("t3_"))
            if (gallery.data.isNotEmpty()) {
                map["is_gallery"] = true
                map["gallery_data"] = gallery.data
                map["media_metadata"] = gallery.metadata
            }
        }

        // Video cards whose preview image is CDN-baked ?blur=40 (NSFW / spoiler
        // posts): the card's <img> background is the frosted rendition, but the
        // SAME image has a sharp signed rendition — the <shreddit-player>'s
        // `poster` attr (the feed/detail player's own poster frame). 2026-09-14:
        // your r/outerwilds spoiler-video post — bg
        // external-preview.redd.it/<sig>.jpeg?blur=40 (403 re-fetch, 30KB frosted)
        // vs the player's poster external-preview.redd.it/<slug>-v0-<sig>.jpeg
        // (200, 26KB sharp, same image). Rule: only swap when the player's poster
        // FILE TOKEN SUFFIXES the card image's token (reddit prefixes its own
        // native video posters with "<slug>-v0-"); external-embed cards (redgifs/
        // YouTube) carry a DIFFERENT poster image, so their frosted background is
        // left untouched — no sharp same-image rendition exists for those.
        if (postType == "video") {
            unblurVideoPoster(map, el, doc, name)
        }

        // The post BODY. SSR cards carry it in the `shreddit-post-text-body` slot:
        // a `div.md` with the markdown already rendered to HTML. The detail page
        // holds the full text; feed cards hold the same markup, visually clipped by
        // max-height CSS — the extracted markup is always complete. Without this, a
        // text post shows title + comments but NO body: `selftext_html` stayed null
        // for every official-source post, so PostAdapter.bindText hid the text view
        // (2026-09-08 "Welp it happened." report: the whole body was missing on the
        // detail screen while the browser showed it).
        val selfTextHtml = el.selectFirst("shreddit-post-text-body div.md")?.html()
            ?.takeIf { it.isNotBlank() }
        if (selfTextHtml != null) {
            map["selftext_html"] = selfTextHtml
        }

        // The post NSFW / spoiler flags. The shreddit-post card element carries no
        // such attribute; reddit marks content-blurred cards with a
        // `shreddit-blurred-container` element (inside the card's media block)
        // whose `reason` attribute is "nsfw" or "spoiler" — the same marker the
        // reddit.com frontend itself uses to render the blur. Verified live
        // 2026-09-14: r/nsfw/hot cards carry reason="nsfw" (28/28, incl.
        // redgifs/embedded posts whose telemetry JSON is absent), and a
        // r/acecombat spoiler card carried reason="spoiler". The card telemetry
        // JSON only carries nsfw (never spoiler) and is missing on many cards,
        // so it is a fallback, not the primary source.
        // Without these, ensurePostDefaults forces over_18/spoiler=false on EVERY
        // official-source post, so the "Show NSFW preview" / "Show Spoiler
        // preview" blur settings could never engage for them.
        val blurredReason = el.selectFirst("shreddit-blurred-container")?.attr("reason").orEmpty()
        // NSFW: the container reason, OR the lightbox telemetry JSON
        // {"post":{...,"nsfw":bool,...}} (present on most native image/video
        // cards, absent on embeds — the two sources are checked independently so
        // a post that is both NSFW and a spoiler still keeps the NSFW flag).
        val telemetry = el.selectFirst("shreddit-media-lightbox-listener")?.attr("telemetry").orEmpty()
        val nsfwFromTelemetry = Regex("\"post\"\\s*:\\s*\\{[^}]*?\"nsfw\"\\s*:\\s*(true|false)")
            .find(telemetry)?.groupValues?.getOrNull(1) == "true"
        map["over_18"] = (blurredReason == "nsfw") || nsfwFromTelemetry
        // Spoiler: only the container reason carries it (the telemetry has no
        // spoiler field).
        if (blurredReason == "spoiler") {
            map["spoiler"] = true
        }

        // The post's ORIGINAL CDN-frosted rendition (2.5.78): for flagged cards
        // the first genuine preview image is the signed ?blur=40 file — exactly
        // the blur reddit.com shows. The rewrites above replace it with a sharp
        // rendition (good for the SHOWN state), but when the preview is HIDDEN
        // the app must blur something, and a client-side blur reads weaker than
        // reddit's. So keep the card's own frosted URL and load IT in the hidden
        // state. Only stored when the card actually carries one; non-flagged
        // cards stay null and the app-side blur applies. The URL is signed
        // (short-lived); a stale one 403s and the view falls back to blurring
        // the sharp preview.
        val frostedPreview = imgSources.firstOrNull {
            "blur=" in it && (it.contains("preview.redd.it") || it.contains("external-preview.redd.it"))
        }
        if (frostedPreview != null) {
            map["preview_blur_url"] = frostedPreview
        }
        // 2026-09-17 "nsfw preview blur removal doesn't work": for EXTERNAL video
        // embeds (redgifs/gfycat/streamable) the frosted poster IS the post's only
        // preview — the token is opaque, so no i.redd.it twin exists and the
        // rewrites above left [thumbnail] on the ?blur=40 file. The "Show NSFW
        // preview" toggle can never un-blur that image; the app must swap in a
        // sharp still resolved from the post's own site. Flag it (native
        // image/video cards already have a sharp i.redd.it thumbnail, so only the
        // frost-baked external posters set this).
        if (frostedPreview != null &&
            frostedPreview == thumbnail &&
            domain in setOf("redgifs.com", "gfycat.com", "streamable.com")
        ) {
            map["frost_baked_preview"] = true
        }

        // The post FLAIR tag (e.g. "age verification"): the browser shows it under
        // the title; SSR renders it as a `shreddit-post-flair` element whose visible
        // label is the `.flair-content` div (or an img alt for image flairs).
        val flairLabel = el.selectFirst("shreddit-post-flair")?.let { elFlair ->
            elFlair.selectFirst(".flair-content")?.ownText()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: elFlair.selectFirst("img")?.attr("alt")?.trim()
        }?.takeIf { it.isNotBlank() }
        if (flairLabel != null) {
            map["link_flair_text"] = flairLabel
        }

        return runCatching { PostChild(parsePost(ensurePostDefaults(map, sub))) }
            .onFailure { FeedDebug.logException("post parse dropped sub=$sub id=${map["id"]}", it) }
            .getOrNull()
    }

    /**
     * The SSR gallery pages of a post: every `media-lightbox-img` is one gallery page,
     * in card order (later pages are lazy: `data-lazy-src` instead of `src`).
     * Returns API-shaped objects — `gallery_data.items[]` (ordered media ids) and
     * `media_metadata` as an id → GalleryItem object (the shape the custom
     * MediaMetadataAdapter expects: beginObject, skipName, one GalleryItem per value) —
     * so `PostData.gallery` can join media_id → GalleryItem.
     */
    private data class SsrGallery(val data: Map<String, Any?>, val metadata: Map<String, Any?>)

    private fun parseSsrGallery(el: Element, postId: String): SsrGallery {
        val dataItems = mutableListOf<Map<String, Any?>>()
        val metadataById = LinkedHashMap<String, Any?>()
        var index = 0
        // One img per gallery page. Reddit's carousel also renders a hidden
        // `div.lightboxed-content > zoomable-img > img` copy of every page (the
        // lightbox variant); selecting all media-lightbox-img doubled the gallery
        // (2026-10-08 r/homelab 1x04mcd: 5 pages shown as 10). The visible
        // `non-lightboxed-content` img is the one with the srcset renditions.
        val imgs = el.select("img.media-lightbox-img").toList()
            .filterNot { it.parents().any { p -> p.hasClass("lightboxed-content") } }
            .distinctBy { it.attr("src").ifBlank { it.attr("data-lazy-src") } }
        for (img in imgs) {
            // Gallery pages are served on cf.preview.redd.it — only exclude avatars.
            // The lightbox `src` is the SMALL rendition (width=640, lossy webp);
            // scaled to fullscreen it reads as a soft/blurred image even on
            // non-NSFW posts (2026-09-14 goblin_girl report: the "NSFW blur" the
            // preview setting couldn't remove was this 640px rendition in the
            // detail header AND the fullscreen viewer — the CDN serves the same
            // image sharp at larger renditions). `srcset` carries the larger
            // signed renditions (320w/640w/1080w); use the widest one, falling
            // back to the plain src.
            val srcUrl = (img.attr("src").ifBlank { img.attr("data-src") })
                .ifBlank { img.attr("data-lazy-src") }
            val url = (largestSrcsetUrl(img) ?: srcUrl)
                .takeIf { it.isNotBlank() && !isAvatarImageUrl(it) }
                ?: continue
            // De-blur the rendition (gallery page 1 of a flagged post is the
            // CDN-frosted ?blur=40 320px src — see unblurGalleryRendition).
            val sharpUrl = unblurGalleryRendition(url, el)
            val mediaId = "t3_${postId}_${index}"
            dataItems.add(mapOf("media_id" to mediaId, "caption" to null))
            // media_metadata[mediaId] = GalleryItem { id, m, s{u,x,y} }.
            metadataById[mediaId] = mapOf(
                "id" to mediaId,
                "m" to "image/jpeg",
                "s" to mapOf(
                    "u" to sharpUrl,
                    "x" to (img.attr("width").toIntOrNull() ?: 0),
                    "y" to (img.attr("height").toIntOrNull() ?: 0)
                )
            )
            index++
        }
        return SsrGallery(mapOf("items" to dataItems), metadataById)
    }

    /**
     * A genuine post preview/poster: Reddit serves image-post thumbnails on
     * `*.preview.redd.it` (cf.preview) and video/link-post cards on
     * `external-preview.redd.it`. Avatars (profileIcon), subreddit icons and the
     * `a.thumbs` community badges are never a post preview.
     *
     * `external-preview.redd.it` is matched explicitly — its host does NOT contain
     * the `.preview.redd.it` substring (hyphen, not dot), so relying on that check
     * alone would only catch it via the non-avatar fallback.
     */
    private fun isPreviewImageUrl(url: String): Boolean =
        ".preview.redd.it" in url ||
            "external-preview.redd.it" in url ||
            url.contains("preview-image")

    /**
     * Reddit's SSR bakes a `blur=40` CDN param into the feed-card preview
     * rendition of NSFW/spoiler cards
     * (`preview.redd.it/<id>.<ext>?blur=40&...`). That frosted file is what the
     * app loads as the feed preview, so even with the app-side
     * BlurTransformation removed by the "Show NSFW/Spoiler preview" toggles the
     * preview stays blurred — the blur is IN THE URL, not in the app.
     * Live-verified 2026-09-14 (r/nsfw/hot capture): the same file's sharp
     * original is served anonymously at `i.redd.it/<id>.<ext>` (16/16 cards,
     * 200 OK), while dropping the param from the signed preview URL 403s — so
     * the sharp bytes must come from i.redd.it, not from a param tweak.
     * `external-preview.redd.it` posters (redgifs/YouTube embeds) are NOT
     * rewritten: their filenames are opaque (no i.redd.it twin exists).
     * The rewrite only happens when the card itself also references the
     * i.redd.it original (its own content-href / lightbox link), which proves
     * the file exists there — native video posters (v.redd.it ids) have no
     * i.redd.it still and are left untouched.
     */
    private val blurredRendition = Regex(
        """https?://(?:cf\.)?preview\.redd\.it/([0-9a-z]+\.(?:jpeg|jpg|png|webp))\?[^"'\s]*blur=\d+"""
    )

    private fun unblurRendition(url: String, card: Element): String {
        // Case 1: the CDN-baked blur param on a preview.redd.it rendition.
        val match = blurredRendition.find(url) ?: return url
        val file = match.groupValues[1]
        return if ("i.redd.it/$file" in card.html()) "https://i.redd.it/$file" else url
    }

    /**
     * Same CDN-baked ?blur=40 as [unblurRendition], for GALLERY pages. Reddit
     * renders the FIRST page of a flagged gallery post inline as
     * `preview.redd.it/<id>.<ext>?width=320&…&blur=40&…` with NO srcset (the
     * later pages are sharp srcset images), so [largestSrcsetUrl] falls back to
     * the blurred src and the gallery opens on the frosted image
     * (2026-09-15, t3_1wghg7s r/outerwilds spoiler gallery — the user's
     * "first image is blurred in the gallery" report; same shape as the
     * goblin gallery). The sharp original is again anonymously served at
     * `i.redd.it/<id>.<ext>` (verified 200, 1.09 MB).
     *
     * The existence proof differs from the single-thumbnail case: the card may
     * reference the i.redd.it original OR one of the same image's signed
     * `-v0-<id>` renditions (reddit's own prefix for its native files — in the
     * capture, gallery page 2 IS the sharp rendition of the page-1 image).
     * Either proves the i.redd.it file exists.
     */
    private fun unblurGalleryRendition(url: String, card: Element): String {
        val match = blurredRendition.find(url) ?: return url
        val file = match.groupValues[1]
        val token = file.substringBeforeLast('.')
        val cardHtml = card.html()
        val proven = "i.redd.it/$file" in cardHtml || "-v0-$token" in cardHtml
        return if (proven) "https://i.redd.it/$file" else url
    }

    private val externalPreviewFile = Regex(
        """https?://external-preview\.redd\.it/([A-Za-z0-9_-]+)\.(?:jpeg|jpg|png|webp)\?"""
    )

    /**
     * Video posters with a CDN-baked ?blur=40: swap the card's frosted background
     * image for the sharp rendition of the SAME image the player advertises.
     *
     * Native (v.redd.it) video cards: the <img> background is
     * external-preview.redd.it/<sig>.jpeg?blur=40, while the <shreddit-player>
     * carries poster="external-preview.redd.it/<slug>-v0-<sig>.jpeg" — a sharp,
     * signed rendition of the very same image (reddit prefixes the file token
     * with "<slug>-v0-"). Verified 2026-09-14 on the r/outerwilds post
     * t3_1wfq2yl: bg 403s on re-fetch (signature bound), poster 200 sharp.
     *
     * External-embed cards (redgifs/YouTube/other domains) carry a DIFFERENT
     * poster image, so the token-suffix check fails and the frosted background
     * is left untouched — no sharp same-image rendition exists for those (the
     * ?blur param is bound to their signature; dropping it 403s).
     */
    private fun unblurVideoPoster(
        map: MutableMap<String, Any?>,
        card: Element,
        doc: Document?,
        postId: String
    ) {
        val thumb = map["thumbnail"] as? String ?: return
        val blurParam = Regex("""blur=\d+""").find(thumb) ?: return
        val bgToken = externalPreviewFile.find(thumb)?.groupValues?.get(1) ?: return

        // The player may live in this card or, on detail pages, in a sibling
        // shreddit-post element (reddit renders the post twice: header card
        // + content card). Look up by post-id across the document, falling
        // back to the card's own player.
        val player = card.selectFirst("shreddit-player")
            ?: doc?.select("shreddit-player")?.firstOrNull { it.attr("post-id") == postId }
            ?: return
        val poster = player.attr("poster")
        if (poster.isBlank() || blurParam.value in poster) return
        val posterToken = externalPreviewFile.find(poster)?.groupValues?.get(1) ?: return
        if (!posterToken.endsWith(bgToken)) return
        map["thumbnail"] = poster
    }

    /**
     * The largest rendition in an `<img srcset>`, or null. Reddit's lightbox and
     * card images ship `srcset` with signed renditions (e.g. `... 320w, ... 640w,
     * ... 1080w`); the plain `src` is the smallest. Each rendition has its own
     * signature, so the largest entry is fetched verbatim.
     */
    private fun largestSrcsetUrl(img: Element): String? {
        val srcset = img.attr("srcset")
        if (srcset.isBlank()) return null
        val entries = srcset.split(",").mapNotNull { entry ->
            val parts = entry.trim().split(" ")
            // "https://... 640w" — width descriptor is the 2nd token.
            if (parts.size < 2) return@mapNotNull null
            val width = parts[1].removeSuffix("w").toIntOrNull() ?: return@mapNotNull null
            parts[0].takeIf { it.isNotBlank() && !isAvatarImageUrl(it) }?.let { url -> width to url }
        }
        return entries.maxByOrNull { it.first }?.second
    }

    /**
     * Anything that identifies a user or community rather than the post media.
     */
    private fun isAvatarImageUrl(url: String): Boolean =
        "profileIcon" in url ||
            "styles.redditmedia.com" in url ||
            "redditstatic.com/avatars" in url ||
            "a.thumbs.redditmedia.com" in url ||
            "emoji.redditmedia.com" in url

    //endregion

    //region Comment parsing

    /**
     * Parses the SSR comment cards (already in depth order) and hydrates each body from its
     * lazy `reload-url` partial, in bounded parallel. A failed body fetch leaves that
     * comment's body empty rather than failing the page.
     */
    private suspend fun fetchComments(
        doc: Document,
        subreddit: String,
        postName: String,
        postTitle: String,
        laneWait: Boolean = true
    ): List<Child> = coroutineScope {
        val cards = doc.select("shreddit-comment")
        if (cards.isEmpty()) return@coroutineScope emptyList()
        val base = if (doc.location().isNotBlank()) doc.location() else "https://www.reddit.com"
        val semaphore = Semaphore(BODY_CONCURRENCY)
        cards.map { el ->
            async {
                semaphore.withPermit {
                    // v2.5.55: the comment cards on the solved detail page carry
                    // their full body INLINE (a .md element inside each card).
                    // The old code ignored that and fetched the `reload-url`
                    // partial per comment — each a full ~350 KB HTML page for a
                    // couple of sentences — so 16 comments took 2+ minutes on a
                    // slow connection and the detail screen sat on the loading
                    // state the whole time. Use the inline body; only fall back
                    // to the partial when a card genuinely has none.
                    val inlineBody = el.select(".md").firstOrNull()?.html()
                    val reloadUrl = el.attr("reload-url")
                    val bodyHtml = when {
                        !inlineBody.isNullOrBlank() -> inlineBody
                        reloadUrl.isNotBlank() -> runCatching {
                            fetchPartial("$base$reloadUrl", laneWait = laneWait)?.let { Jsoup.parse(it).select(".md").firstOrNull()?.html() } ?: ""
                        }
                            .onFailure { FeedDebug.logException("comment body reload FAILED url=$base$reloadUrl", it) }
                            .getOrDefault("")
                        else -> ""
                    }
                    buildCommentChild(
                        name = el.attr("thingId").ifBlank { return@withPermit null },
                        author = el.attr("author"),
                        depth = el.attr("depth").toIntOrNull() ?: 0,
                        createdAttr = el.attr("created"),
                        scoreAttr = el.attr("score"),
                        permalink = el.attr("permalink"),
                        linkId = el.attr("postId").ifBlank { postName },
                        subreddit = subreddit,
                        linkTitle = postTitle,
                        bodyHtml = bodyHtml
                    )
                }
            }
        }.awaitAll().filterNotNull()
    }

    private fun buildCommentChild(
        name: String,
        author: String,
        depth: Int,
        createdAttr: String,
        scoreAttr: String,
        permalink: String,
        linkId: String,
        subreddit: String?,
        linkTitle: String?,
        bodyHtml: String
    ): CommentChild {
        val created = if (createdAttr.isBlank()) 0L else parseRedditTimestamp(createdAttr)
        val score = scoreAttr.toIntOrNull() ?: 0
        val map = mutableMapOf<String, Any?>(
            "name" to name,
            "id" to name.removePrefix("t1_"),
            "author" to author,
            "created_utc" to created,
            "score" to score,
            "score_hidden" to scoreAttr.isBlank(),
            "depth" to depth,
            "permalink" to permalink,
            "body_html" to bodyHtml,
            "link_id" to linkId,
            "subreddit_name_prefixed" to (subreddit?.let { "r/$it" } ?: "")
        )
        if (linkTitle != null) map["link_title"] = linkTitle
        return runCatching { CommentChild(parseComment(ensureCommentDefaults(map))) }
            .onFailure { FeedDebug.logException("comment parse FAILED, falling back to defaults", it) }
            .getOrNull()
            ?: CommentChild(
                parseComment(
                    ensureCommentDefaults(
                        mapOf(
                            "name" to "t1_unknown",
                            "id" to "unknown",
                            "author" to author,
                            "created_utc" to 0L,
                            "score" to 0,
                            "body_html" to bodyHtml,
                            "link_id" to linkId
                        )
                    )
                )
            )
    }

    /** Parses the profile comment cards on a user's /comments/ page. */
    private suspend fun parseProfileComments(doc: Document, user: String): List<Child> = coroutineScope {
        val cards = doc.select("shreddit-profile-comment")
        if (cards.isEmpty()) return@coroutineScope emptyList()
        val base = if (doc.location().isNotBlank()) doc.location() else "https://www.reddit.com"
        val semaphore = Semaphore(BODY_CONCURRENCY)
        cards.map { el ->
            async {
                semaphore.withPermit {
                    val name = el.attr("comment-id").ifBlank { return@withPermit null }
                    val href = el.attr("href")
                    val ref = PERMALINK_REF.find(href)
                    val subreddit = ref?.groupValues?.getOrNull(1)
                    val postId = ref?.groupValues?.getOrNull(2)?.let { "t3_$it" }
                    val reloadUrl = el.attr("reload-url")
                    val bodyHtml = if (reloadUrl.isNotBlank()) {
                        runCatching {
                            fetchPartial("$base$reloadUrl", laneWait = false)?.let { Jsoup.parse(it).select(".md").firstOrNull()?.html() } ?: ""
                        }
                            .onFailure { FeedDebug.logException("comment body reload FAILED url=$base$reloadUrl", it) }
                            .getOrDefault("")
                    } else ""
                    buildCommentChild(
                        name = name,
                        author = user,
                        depth = 0,
                        createdAttr = el.selectFirst("faceplate-timeago")?.attr("ts") ?: "",
                        scoreAttr = "",
                        permalink = href,
                        linkId = (postId ?: "").ifBlank { "t3_" },
                        subreddit = subreddit,
                        linkTitle = el.text().take(200).takeIf { it.isNotBlank() },
                        bodyHtml = bodyHtml
                    )
                }
            }
        }.awaitAll().filterNotNull()
    }

    //endregion

    //region Search post parsing

    /**
     * Parses search post results. reddit.com serves the result list as a mix of legacy
     * `search-post-with-content-preview` blocks and newer `search-post-unit` blocks (global
     * and in-subreddit alike); both carry a `search-telemetry-tracker` whose
     * `data-faceplate-tracking-context` JSON holds the post id, title, author and subreddit.
     */
    private fun parseSearchBlocks(doc: Document): List<PostChild> =
        doc.select("[data-testid=search-post-with-content-preview], [data-testid=search-post-unit]")
            .mapNotNull { block ->
                val tracker = block.selectFirst("search-telemetry-tracker")?.attr("data-faceplate-tracking-context")
                    ?: ""
                val id = trackerField(block, "post", "id")
                    ?: REGEX_T3.find(tracker)?.value
                    ?: block.selectFirst("a[href*=/comments/]")?.attr("href")
                        ?.let { REGEX_POST_ID.find(it)?.let { m -> "t3_${m.groupValues[1]}" } }
                if (id == null) return@mapNotNull null
                val title = block.selectFirst("[data-testid=post-title-text]")?.text()?.trim()
                    ?: trackerPostTitle(block)
                    ?: ""
                val link = block.selectFirst("a[href*=/comments/]")?.attr("href") ?: ""
                val sub = trackerField(block, "subreddit", "name")
                    ?: PERMALINK_REF.find(link)?.groupValues?.getOrNull(1)
                    ?: "unknown"
                val author = trackerField(block, "profile", "name")
                    ?: REGEX_AUTHOR.find(tracker)?.groupValues?.getOrNull(1)
                    ?: ""
                // Real metadata from the result template (owner: 2.5.115 cards
                // showed "56y ago / 0 / 0" + no preview — the tracker carries
                // no counters, but the card itself does; live templates of
                // 2026-11/12 render both result variants with the SAME
                // counter row + timeago + thumbnail, fixtures fv3_search0 /
                // insub_search1):
                //   <div data-testid=search-counter-row><span>
                //     <faceplate-number number="1295" /> votes</span><span>·
                //     </span><span><faceplate-number number="117" />
                //     comments</span></div>
                //   <faceplate-timeago ts="2026-08-26T20:51:38.491+0000">
                //   <faceplate-img data-testid=search_post_thumbnail src=...>
                // The dot-separator span carries no number, so the null guard
                // skips it; labels ("votes"/"comments") decide which is which.
                var score = 0
                var comments = 0
                block.select("[data-testid=search-counter-row] span").forEach { cell ->
                    val n = cell.selectFirst("faceplate-number")
                        ?.attr("number")?.toIntOrNull() ?: return@forEach
                    when {
                        cell.text().contains("vote", ignoreCase = true) -> score = n
                        cell.text().contains("comment", ignoreCase = true) -> comments = n
                    }
                }
                val timeIso = block.selectFirst("faceplate-timeago[ts]")?.attr("ts").orEmpty()
                val createdUtc = if (timeIso.isBlank()) 0L else parseRedditTimestamp(timeIso)
                val preview = block.selectFirst("[data-testid=search_post_thumbnail]")?.attr("src")
                val map = mutableMapOf<String, Any?>(
                    "name" to id,
                    "id" to id.removePrefix("t3_"),
                    "subreddit" to sub,
                    "subreddit_name_prefixed" to "r/$sub",
                    "over_18" to trackerBool(block, "nsfw"),
                    "spoiler" to trackerBool(block, "spoiler"),
                    "title" to title,
                    "author" to author,
                    "created_utc" to createdUtc,
                    "permalink" to link,
                    "url" to (REGEX_URL.find(block.html())?.groupValues?.getOrNull(1) ?: link),
                    "domain" to "self.$sub",
                    "is_self" to false,
                    "score" to score,
                    "num_comments" to comments,
                    "upvote_ratio" to 0.0,
                    "link_flair_richtext" to emptyList<Any>()
                )
                preview?.takeIf { it.isNotBlank() }?.let { map["thumbnail"] = it }
                runCatching { PostChild(parsePost(ensurePostDefaults(map, sub))) }
                    .onFailure { FeedDebug.logException("related-post parse dropped sub=$sub id=${map["id"]}", it) }
                    .getOrNull()
            }
            .distinctBy { it.data.name }

    /** True if ANY tracker in the block reports the post-group boolean.
     * Each search block carries 4-5 trackers (click/impression/subscribe/
     * share/action) — only some embed the post group, so every tracker must
     * be consulted, not the first. 2.5.118: the browser marks spoiler/NSFW
     * cards and we must too. */
    private fun trackerBool(block: Element, field: String): Boolean {
        return block.select("search-telemetry-tracker").any { tracker ->
            Regex("\"post\"\\s*:\\s*\\{[^}]*\"$field\"\\s*:\\s*true")
                .containsMatchIn(tracker.attr("data-faceplate-tracking-context"))
        }
    }

    /** Reads `.\"<field>\" : \"<value>\"` (or the object form) out of a tracker block's JSON. */
    private fun trackerField(block: Element, group: String, field: String): String? {
        val tracker = block.selectFirst("search-telemetry-tracker")?.attr("data-faceplate-tracking-context")
            ?: return null
        val obj = Regex("\"$group\"\\s*:\\s*\\{[^}]*?\"$field\"\\s*:\\s*\"([^\"]*)\"")
            .find(tracker)?.groupValues?.get(1)
        if (obj != null) return obj
        return Regex("\"$field\"\\s*:\\s*\"([^\"]*)\"").find(tracker)?.groupValues?.get(1)
    }

    private fun trackerPostTitle(block: Element): String? {
        val tracker = block.selectFirst("search-telemetry-tracker")?.attr("data-faceplate-tracking-context")
            ?: return null
        return Regex("\"title\"\\s*:\\s*\"([^\"]*)\"").find(tracker)?.groupValues?.get(1)
    }

    //endregion

    //region About builders

    private fun buildAboutData(sub: String, doc: Document): AboutData {
        val header = doc.selectFirst("shreddit-subreddit-header")
        val name = header?.attr("name")?.ifBlank { sub } ?: sub
        // reddit's display-name attribute carries the subreddit's display
        // string, which may be faux-small-cap decoration (r/Piracy: LATIN
        // LETTER SMALL CAPITAL codepoints). Android lacks glyphs for some of
        // them (U+026A → tofu box on the owner's screenshot of 2.5.106). The
        // subreddit screen headline binds exactly this field, so fold at the
        // wire boundary; fold is idempotent on ordinary names. See
        // util/DecorativeTitles for the measured table and evidence.
        val displayName = DecorativeTitles.fold(
            header?.attr("display-name")?.ifBlank { name } ?: name
        )
        val description = header?.attr("description")?.ifBlank { "" } ?: ""
        val weeklyActive = header?.attr("weekly-active-users")?.takeIf { it.isNotBlank() }
            ?.replace(Regex("[^0-9]"), "")?.toIntOrNull()
        // The "Created …" line is the faceplate-timeago that sits next to the literal
        // "Created" text; picking the first timeago on the page grabs a tooltip instead.
        val created = doc.select("rpl-tooltip").firstOrNull { it.text().startsWith("Created ") }
            ?.selectFirst("faceplate-timeago")?.attr("ts")
            ?.let {
                runCatching { parseTimestampMillis(it) / 1000 }
                    .onFailure { e -> FeedDebug.logException("about ts parse FAILED ts=$it", e) }
                    .getOrDefault(0L)
            }
            ?: 0L
        val icon = header?.select("img")?.firstOrNull { it.attr("src").contains("redditmedia.com") }?.attr("src")
            ?: header?.attr("icon-img")
        return AboutData(
            wikiEnabled = null,
            displayName = displayName,
            headerImg = header?.attr("header-img"),
            title = name,
            primaryColor = null,
            activeUserCount = weeklyActive,
            iconImg = icon,
            subscribers = parseMembersCount(doc),
            quarantine = null,
            publicDescriptionHtml = description,
            communityIcon = "",
            bannerBackgroundImage = "",
            keyColor = null,
            bannerBackgroundColor = null,
            over18 = null,
            descriptionHtml = description,
            url = "/r/$sub/",
            created = created
        )
    }

    private fun buildAboutUserData(user: String, doc: Document): AboutUserData {
        val karmaEl = doc.selectFirst("[data-testid=karma-number]")
        val totalKarma = karmaEl?.text()?.replace(",", "")?.toIntOrNull() ?: -1
        val tooltip = karmaEl?.parent()?.text() ?: ""
        val postKarma = Regex("(\\d[\\d,]*)\\s*post karma", RegexOption.IGNORE_CASE)
            .find(tooltip)?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull() ?: -1
        val commentKarma = Regex("(\\d[\\d,]*)\\s*comment karma", RegexOption.IGNORE_CASE)
            .find(tooltip)?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull() ?: -1
        val avatar = doc.selectFirst("[data-testid=profile-icon] img")?.attr("src")
            ?: doc.selectFirst("img.snoovatar")?.attr("src")
        return AboutUserData(
            isSuspended = false,
            isEmployee = false,
            subreddit = null,
            id = null,
            iconImg = avatar,
            linkKarma = postKarma,
            totalKarma = totalKarma,
            name = user,
            created = parseAtomTimestamp(
                doc.selectFirst("[data-testid=cake-day]")?.attr("datetime").orEmpty()
            ).takeIf { it > 0L } ?: -1L,
            snoovatarImg = avatar,
            commentKarma = commentKarma
        )
    }

    private fun parseMembersCount(doc: Document): Int? {
        val text = doc.text()
        val m = Regex("(\\d[\\d,]*\\.?\\d*)\\s*([KM])?\\s*(?:members|subscribers)", RegexOption.IGNORE_CASE)
            .find(text) ?: return null
        val num = m.groupValues[1].replace(",", "").toDoubleOrNull() ?: return null
        val mult = when (m.groupValues[2].uppercase()) {
            "K" -> 1_000.0
            "M" -> 1_000_000.0
            else -> 1.0
        }
        return (num * mult).toInt()
    }

    //endregion

    //region Moshi model helpers (Reddit-JSON-shaped maps, same pipeline as before)

    private fun parsePost(map: Map<String, Any?>): PostData =
        postAdapter.fromJson(toJson(map)) ?: throw IOException("Invalid post data")

    private fun parseComment(map: Map<String, Any?>): CommentData =
        commentAdapter.fromJson(toJson(map)) ?: throw IOException("Invalid comment data")

    private fun toJson(value: Any?): String {
        val buffer = Buffer()
        val writer = JsonWriter.of(buffer)
        writer.jsonValue(value)
        writer.flush()
        return buffer.readUtf8()
    }

    /** Pre-fills the non-optional PostData fields a parsed object does not carry. */
    private fun ensurePostDefaults(
        map: Map<String, Any?>,
        subreddit: String?
    ): MutableMap<String, Any?> {
        val result = map.toMutableMap()
        if (subreddit != null) {
            result.putIfAbsent("subreddit_name_prefixed", "r/$subreddit")
            result.putIfAbsent("subreddit", subreddit)
        } else {
            result.putIfAbsent("subreddit", "")
        }
        result.putIfAbsent("title", "")
        result.putIfAbsent("name", "")
        result.putIfAbsent("link_flair_richtext", emptyList<Any>())
        result.putIfAbsent("total_awards_received", 0)
        result.putIfAbsent("is_original_content", false)
        result.putIfAbsent("score", 0)
        result.putIfAbsent("is_self", false)
        result.putIfAbsent("archived", false)
        result.putIfAbsent("over_18", false)
        result.putIfAbsent("all_awardings", emptyList<Any>())
        result.putIfAbsent("spoiler", false)
        result.putIfAbsent("locked", false)
        result.putIfAbsent("author", "")
        result.putIfAbsent("num_comments", 0)
        result.putIfAbsent("permalink", "")
        result.putIfAbsent("stickied", false)
        result.putIfAbsent("domain", "")
        result.putIfAbsent("url", "")
        result.putIfAbsent("created_utc", 0L)
        result.putIfAbsent("is_video", false)
        return result
    }

    /** Pre-fills the non-optional CommentData fields a parsed object does not carry. */
    private fun ensureCommentDefaults(map: Map<String, Any?>): MutableMap<String, Any?> {
        val result = map.toMutableMap()
        result.putIfAbsent("id", "")
        result.putIfAbsent("name", "")
        result.putIfAbsent("total_awards_received", 0)
        result.putIfAbsent("all_awardings", emptyList<Any>())
        result.putIfAbsent("body_html", "")
        result.putIfAbsent("edited", false)
        result.putIfAbsent("is_submitter", false)
        result.putIfAbsent("stickied", false)
        result.putIfAbsent("score_hidden", false)
        result.putIfAbsent("created_utc", 0L)
        result.putIfAbsent("controversiality", 0)
        result.putIfAbsent("score", 0)
        result.putIfAbsent("link_id", "")
        result.putIfAbsent("subreddit_name_prefixed", "")
        if (result["permalink"] == null) {
            val commentId = (result["name"] as? String)?.removePrefix("t1_")
            val sub = (result["subreddit_name_prefixed"] as? String)?.removePrefix("r/")
            val postId = (result["link_id"] as? String)?.removePrefix("t3_")
            result["permalink"] = if (commentId != null && sub != null && postId != null) {
                "/r/$sub/comments/$postId/$commentId"
            } else {
                ""
            }
        }
        return result
    }

    //endregion

    //region Misc

    /** Parses `2026-08-30T08:45:00.921000+0000` (and `…Z` / `…+00:00`) to epoch seconds. */
    private fun parseRedditTimestamp(value: String): Long {
        if (value.isBlank()) return 0L
        return runCatching {
            val cleaned = value
                .replace(Regex("\\.\\d+"), "")
                .replace(Regex("Z$"), "+0000")
                .replace(Regex("([+-])(\\d{2})(\\d{2})$"), "$1$2:$3")
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
            sdf.parse(cleaned)?.time?.div(1000) ?: 0L
        }
            .onFailure { FeedDebug.logException("timestamp parse FAILED value=$value", it) }
            .getOrDefault(0L)
    }

    private fun parseTimestampMillis(value: String): Long = parseRedditTimestamp(value) * 1000

    /** Last post's fullname is the `after` cursor for the next SSR feed page. */
    private fun nextPostCursor(children: List<Child>): String? =
        children.filterIsInstance<PostChild>().lastOrNull()?.data?.name

    /** Last comment's fullname advances `/user/{u}/comments/?after=`. */
    private fun nextCommentCursor(children: List<Child>): String? =
        children.filterIsInstance<CommentChild>().lastOrNull()?.data?.name

    //endregion

    /** The challenge page's form: relative action, the declared token field name, its value, and the 16-hex literal. */
    private data class ChallengeForm(val action: String, val tokenName: String, val token: String, val literal: String)

    companion object {
        private const val KIND_LISTING = "Listing"
        private const val POPULAR = "popular"
        private const val PAGE_SIZE = 25
        private const val SSR_RETRIES = 3

        /**
         * TEMP (2026-10-24): one diagnostic line per user-listing fetch, written to
         * the system log via FeedDebug. Three live hypotheses predict different
         * values on the user's phone: private profile (hidden-msg=true, cards=0),
         * logged-out gate (all markers false-ish, cards=0), markup drift
         * (augmented=true but cards=0). Pure function: assertable without IO.
         */
        internal fun userFeedDiag(
            urlPath: String,
            body: String,
            cardsParsed: Int,
            continued: Boolean
        ): String =
            "user-feed diag ${urlPath.removePrefix("https://www.reddit.com").take(60)}" +
                " len=${body.length}" +
                " shreddit-post=${body.contains("shreddit-post")}" +
                " augmented=${body.contains("shreddit-profile-augmented-item")}" +
                " hidden-msg=${body.contains("keep their posts hidden")}" +
                " cards=$cardsParsed" +
                " cont=$continued"
        private const val SSR_RETRY_BASE_MS = 1_000L

        // okhttp hard-rejects bodiless POSTs; browsers send these partial POSTs
        // with no payload, so an empty body is both faithful and legal.
        private val EMPTY_BODY = ByteArray(0).toRequestBody(null)

        // A cooldown wait never parks a caller longer than this in ONE go;
        // if the lane is still closed after the cap the request fires anyway
        // and a fresh 429 (if any) re-arms the gate.
        private const val LANE_WAIT_CAP_MS = 90_000L

        // Wake-stagger so queued fan-out callers don't all fire on the exact
        // millisecond the window opens (java.util.Random: import is util one).
        private val LANE_JITTER = java.util.Random(0x5ABBDL)
        // Multiredd fan-out: concurrency kept low enough that reddit.com's CF layer
        // does not challenge a burst of per-sub feed requests (73 subs at 4-wide
        // finished in seconds in live tests, 2026-09-01).
        private const val FANOUT_CONCURRENCY = 4
        // Total-block early-abort: this many empty sub results (with no sub having
        // produced any post yet) means CF is serving the whole IP a block page, so
        // the remaining fetches can only return the same 0 posts. 12 is above what
        // genuinely-quiet subreddits produce (a few at most) and below the 73 of a
        // hard block, so the block is reported (FeedBlockedException) within seconds
        // instead of after the full drain (2026-09-03 device log: 73 empty pages
        // over 9s).
        private const val FANOUT_ABORT_CONSECUTIVE = 12
        // Random 0..FANOUT_JITTER_MS pre-delay per subreddit request so the burst
        // does not look like one identical pattern (CF shaping).
        private const val FANOUT_JITTER_MS = 700L
        // A feed page below this size that parses to zero post cards is a
        // block/interstitial variant, not a (possibly empty) subreddit feed: real
        // SSR feed pages are full documents (the same 30 KB heuristic the challenge
        // detection uses — "real pages are large"). See fetchSubPostsLenient.
        private const val EMPTY_FEED_PAGE_MIN_CHARS = 30_000
        // Separator for the per-sub cursor list threaded through the opaque cursor
        // string. Subreddit names never contain ';'; `after` t3_ ids are base36.
        private const val FANOUT_CURSOR_SEP = ";"

        /** Public alias of [FANOUT_CURSOR_SEP] for the feed coordinator. */
        const val FANOUT_CURSOR_SEPARATOR = FANOUT_CURSOR_SEP
        // The JS-challenge solve may need to repeat: a flagged network can answer a solved
        // resubmit with a *new* challenge (fresh token) before finally returning the feed.
        // The browser rides this flow; we allow a few rounds before giving up.
        private const val CHALLENGE_MAX_ROUNDS = 3
        private const val BODY_CONCURRENCY = 6
        // Real reddit.com pages are 300 KB+; a challenge page is ~8 KB.
        private const val CHALLENGE_MAX_SIZE = 64_000
        // `await (async e => e + e)("<16 hex>")` — the literal is doubled as the solution.
        private val JS_CHALLENGE_LITERAL =
            Regex("""\(\s*async\s+e\s*=>\s*e\s*\+\s*e\s*\)\s*\(\s*"([0-9a-fA-F]{16})"\s*\)""")
        // The embedded "load more" partial (its `src` is HTML-escaped; jsoup decodes it).
        private val CONTINUATION_SELECTOR = "faceplate-partial[slot=load-after]"

        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Safari/537.36"

        private val PERMALINK_REF = Regex("/r([^/]+)/comments/([a-z0-9]+)/")
        private val REGEX_T3 = Regex("t3_[a-z0-9]+")
        private val REGEX_POST_ID = Regex("/comments/([a-z0-9]+)/")
        private val REGEX_AUTHOR = Regex("\"author\"\\s*:\\s*\"([^\"]+)\"")
        private val REGEX_URL = Regex("href=\"(https?://[^\"]+)\"")
    }
}
