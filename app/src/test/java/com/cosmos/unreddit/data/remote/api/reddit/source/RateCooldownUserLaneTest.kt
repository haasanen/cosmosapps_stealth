package com.cosmos.unreddit.data.remote.api.reddit.source

import com.cosmos.unreddit.di.NetworkModule
import com.cosmos.unreddit.util.RateCooldown
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Owner rule 2026-12-16: "If you're adding cooldowns, only do it for background
 * jobs. If the user is navigating right now, then there should be no cooldowns
 * at all." A comment-open tap must fire its request immediately even while the
 * background lane sits in a 429 penalty; background callers skip outright
 * while the lane cools (2.5.125: a 429 means stop, not "wait then fire
 * anyway" — zero requests while penalised). Anti-spam stays where it belongs:
 * bounded retries with
 * backoff per tap (fetchPage ladder) and bounded fan-out concurrency — never
 * an unbounded burst through the penalty.
 */
class RateCooldownUserLaneTest {

    private val seen = mutableListOf<String>()

    @Before
    fun setUp() {
        RateCooldown.resetForTest()
        RateCooldown.baseWindowMs = 3_000L
        seen.clear()
    }

    @After
    fun tearDown() {
        // The lane is REAL-CLOCK global state (this class calls noteRateLimited
        // with System.currentTimeMillis()); leaving it closed made a later test
        // class in the same JVM fork skip its whole fan-out under 2.5.125 skip
        // semantics (RedditOfficialFanOutConcurrencyTest saw all subs 'failed').
        RateCooldown.resetForTest()
    }

    private fun buildSource(): RedditOfficialSource {
        val stub = Interceptor { chain ->
            val req = chain.request()
            seen += req.url.toString()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .header("Content-Type", "text/html")
                .body("plain usable body".toResponseBody(null))
                .build()
        }
        val client = OkHttpClient.Builder()
            .callTimeout(60, TimeUnit.SECONDS)
            .addInterceptor(stub)
            .build()
        return RedditOfficialSource(client, NetworkModule.provideRedditMoshi(), Dispatchers.Default)
    }

    @Test
    fun `user navigation fires through a closed lane without waiting`() = runBlocking {
        RateCooldown.noteRateLimited(null, System.currentTimeMillis()) // lane closed for 3 s
        assertTrue("lane must start closed", RateCooldown.remainingMs(System.currentTimeMillis()) > 2_000L)
        val source = buildSource()
        val t0 = System.currentTimeMillis()
        val body = source.fetchPartial("https://www.reddit.com/r/lane/comments/x/y/", laneWait = false)
        val elapsed = System.currentTimeMillis() - t0
        assertEquals("the tap request must be the one and only request", 1, seen.size)
        assertTrue("user navigation must not wait the lane (waited ${elapsed}ms)", elapsed < 2_000L)
        assertEquals("plain usable body", body)
    }

    @Test
    fun `background callers skip outright while the lane cools, costing zero requests`() = runBlocking {
        RateCooldown.noteRateLimited(null, System.currentTimeMillis())
        val source = buildSource()
        val body = source.fetchPartial("https://www.reddit.com/r/lane/comments/x/y/", laneWait = true)
        // 2.5.125 (owner rule 12-19: minimum requests — 429 means stop, not
        // "wait then fire anyway"): a cooling lane must not spend ANY request.
        assertEquals("skipped background fetch must send nothing", 0, seen.size)
        assertEquals("skip degrades gracefully as null", null, body)
    }

    private fun buildSourceAnswering429Once(): RedditOfficialSource {
        val stub = Interceptor { chain ->
            val req = chain.request()
            seen += req.url.toString()
            val builder = Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .header("Content-Type", "text/html")
            if (seen.size == 1) {
                builder.code(429).message("Too Many Requests").body("".toResponseBody(null)).build()
            } else {
                builder.code(200).message("OK")
                    .body("plain usable body".toResponseBody(null)).build()
            }
        }
        val client = OkHttpClient.Builder()
            .callTimeout(60, TimeUnit.SECONDS)
            .addInterceptor(stub)
            .build()
        return RedditOfficialSource(client, NetworkModule.provideRedditMoshi(), Dispatchers.Default)
    }

    @Test
    fun `a transient answer ends a user partial fetch after ONE ask`() = runBlocking {
        val source = buildSourceAnswering429Once()
        val body = source.fetchPartial("https://www.reddit.com/r/lane/comments/x/y/", laneWait = false)
        assertEquals("transient answer must not earn a POST leg or retry on a user action", 1, seen.size)
        assertEquals(null, body)
    }

    @Test
    fun `background partial fetch keeps its GET-then-POST fallback`() = runBlocking {
        RateCooldown.baseWindowMs = 300L
        val source = buildSourceAnswering429Once()
        val body = source.fetchPartial("https://www.reddit.com/r/lane/comments/x/y/", laneWait = true)
        assertEquals("background keeps the two-leg fallback", 2, seen.size)
        assertEquals("plain usable body", body)
    }

    @Test
    fun `a 429 echoing back inside a closed lane neither doubles nor extends it`() {
        val win = RateCooldown.noteRateLimited(null, 0L)
        assertEquals(3_000L, win)
        // five in-flight burst answers arrive while the lane is closed
        for (t in longArrayOf(100L, 500L, 900L, 1_400L, 1_900L)) {
            val echoed = RateCooldown.noteRateLimited(null, t)
            assertTrue("echo returns remaining, never a new window", echoed <= 3_000L)
        }
        assertEquals("deadline unchanged by echoes", 1L, RateCooldown.remainingMs(2_999L))
        // the NEXT genuine penalty (lane open at 3000) doubles exactly once: 3000 -> 6000
        assertEquals(6_000L, RateCooldown.noteRateLimited(null, 3_000L))
    }
}
