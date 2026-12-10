package com.cosmos.unreddit.data.remote.api.reddit.source

import com.cosmos.unreddit.data.model.Sort
import com.cosmos.unreddit.data.remote.api.reddit.model.PostChild
import com.cosmos.unreddit.di.NetworkModule
import com.cosmos.unreddit.util.RateCooldown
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
import java.util.concurrent.TimeUnit

/**
 * Pins the lane gate end-to-end through the source (owner logs 12-10,
 * build 222: 154 x 429 bodyLen=0 in four minutes, every comment tap burning
 * a 3x3 retry ladder inside the penalty window). One 429 must close the
 * lane; the next caller must WAIT and then succeed with ONE request instead
 * of firing nine through the window.
 */
class RateCooldownLaneTest {

    private val seen = mutableListOf<String>()

    @Before
    fun setUp() {
        RateCooldown.resetForTest()
        RateCooldown.baseWindowMs = 150L
    }

    private fun buildSource(arm: Boolean): RedditOfficialSource {
        val stub = Interceptor { chain ->
            val req = chain.request()
            seen += "${req.method} ${req.url.encodedPath}"
            val builder = Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .header("Content-Type", "application/atom+xml; charset=utf-8")
            val penalized = arm && seen.size == 1
            if (penalized) {
                builder.code(429).message("Too Many Requests")
                    .body("".toResponseBody(null)).build()
            } else {
                builder.code(200).message("OK")
                    .body(ATOM_ONE_ENTRY.toResponseBody("application/atom+xml".toMediaTypeOrNull())).build()
            }
        }
        val client = OkHttpClient.Builder()
            .callTimeout(60, TimeUnit.SECONDS)
            .addInterceptor(stub)
            .build()
        return RedditOfficialSource(client, NetworkModule.provideRedditMoshi(), Dispatchers.Default)
    }

    @Test
    fun `a 429 closes the lane and the next caller waits then succeeds`() = runBlocking {
        val source = buildSource(arm = true)
        val t0 = System.currentTimeMillis()
        val first = runCatching {
            source.getSubredditViaAtom("lane", Sort.HOT, null, null)
        }
        // The atom loop will come back around AFTER the wait (transient class)
        // and must land on the 200 — two requests total, not a ladder of them.
        val listing = first.getOrThrow()
        val waited = System.currentTimeMillis() - t0
        assertTrue("the caller must wait the lane window, not hammer through it (waited ${waited}ms)",
            waited >= 150L)
        assertEquals("exactly two asks: the 429 and one post-window success", 2, seen.size)
        val posts = listing.data.children.filterIsInstance<PostChild>()
        assertEquals("t3_atom99", posts.first().data.name)
        assertEquals("the 200 reopened the lane", 0L,
            RateCooldown.remainingMs(System.currentTimeMillis()))
    }

    private companion object {
        const val ATOM_ONE_ENTRY = """<?xml version="1.0" encoding="UTF-8"?>
<feed xmlns="http://www.w3.org/2005/Atom"><title>r/lane</title>
<entry>
  <title>Atom entry one</title>
  <id>t3_atom99</id>
  <link href="https://www.reddit.com/r/lane/comments/atom99/one/"/>
  <updated>2026-12-10T09:36:00+00:00</updated>
  <author><name>laneauthor</name></author>
  <content><![CDATA[<p>lane content</p>]]></content>
</entry>
</feed>"""
    }
}
