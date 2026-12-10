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
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Device log 2026-12-10 09:36 (build 222): every comment/svc partial that hit
 * a transient GET answer died with "method POST must have a request body" —
 * okhttp rejects bodiless POSTs, so the POST fallback leg had crashed 0 ms
 * after its first attempt since the SSR source landed. These pins keep the
 * fallback LEG alive (empty body), give a transient answer its one measured
 * pause, and keep definitive answers a single question.
 */
class PartialPostFallbackTest {

    private val methods = mutableListOf<String>()
    private val postBodies = mutableListOf<Long>()

    private fun buildSource(): RedditOfficialSource {
        RateCooldown.resetForTest()  // lane gate is a singleton — isolate suites
        val stub = Interceptor { chain ->
            val req = chain.request()
            methods += req.method
            if (req.method == "POST") {
                val sink = Buffer()
                req.body?.writeTo(sink)
                postBodies += sink.size
            }
            val builder = Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .header("Content-Type", "text/html; charset=utf-8")
            when {
                req.url.encodedPath.contains("/partial503/") ->
                    if (req.method == "GET") {
                        builder.code(503).message("Slow down")
                            .body("hold on".toResponseBody(null)).build()
                    } else {
                        builder.code(200).message("OK")
                            .body("posted-partial-ok".toResponseBody(null)).build()
                    }
                req.url.encodedPath.contains("/partial404/") ->
                    builder.code(404).message("Not Found")
                        .body("gone".toResponseBody(null)).build()
                else -> builder.code(200).message("stub")
                    .body("stub".toResponseBody(null)).build()
            }
        }
        val client = OkHttpClient.Builder()
            .callTimeout(60, TimeUnit.SECONDS)
            .addInterceptor(stub)
            .build()
        return RedditOfficialSource(client, NetworkModule.provideRedditMoshi(), Dispatchers.Default)
    }

    @Test
    fun `POST fallback carries an empty body and delivers when GET was transient`() =
        runBlocking {
            val body = buildSource().fetchPartial(
                "https://www.reddit.com/partial503/comment/fake/123")
            assertEquals("posted-partial-ok", body)
            assertEquals("GET then POST", listOf("GET", "POST"), methods)
            assertEquals("the POST must carry a (empty) body — bodiless POSTs are an okhttp crash",
                1, postBodies.size)
            assertEquals("and the payload must be empty like a browser's", 0L, postBodies.first())
        }

    @Test
    fun `transient answer gets one backoff pause before the fallback leg`() = runBlocking {
        val t0 = System.currentTimeMillis()
        buildSource().fetchPartial("https://www.reddit.com/partial503/comment/fake/123")
        val waited = System.currentTimeMillis() - t0
        assertTrue("a 503 GET must not spend the POST leg immediately (waited ${waited}ms)",
            waited >= 1_000L)
    }

    @Test
    fun `definitive 404 on a partial is asked once by one method`() = runBlocking {
        val body = buildSource().fetchPartial("https://www.reddit.com/partial404/comment/fake/123")
        assertNull(body)
        assertEquals("no POST fallback for an answer that cannot change",
            listOf("GET"), methods)
    }

    @Test
    fun `newRequest gives GET no body and POST an empty one`() {
        val source = buildSource()
        assertNull(source.newRequest("https://www.reddit.com/x", "GET", true).body)
        val post = source.newRequest("https://www.reddit.com/x", "POST", true)
        assertNotNull("POST without a body throws at build() — this line WAS the crash", post.body)
        val sink = Buffer()
        post.body!!.writeTo(sink)
        assertEquals(0L, sink.size)
    }
}
