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
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Owner rule 2026-12-09: "I get that 500 errors might clear, but 400 errors
 * won't." Pins the split on a real loop: the Atom multiredd feed must ask a
 * definitive 404 exactly ONCE and must keep trying a transient 503 until it
 * clears. (The pure classification itself lives in RetryPolicyTest.)
 */
class RetryPolicyFeedTest {

    private val requests = mutableListOf<String>()
    private var flakyHits = 0

    private fun buildSource(): RedditOfficialSource {
        RateCooldown.resetForTest()  // lane gate is a singleton — isolate suites
        val stub = Interceptor { chain ->
            val req = chain.request()
            requests += req.url.toString()
            val builder = Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .header("Content-Type", "application/atom+xml; charset=utf-8")
            when {
                req.url.encodedPath.contains("/r/perm404/") ->
                    builder.code(404).message("Not Found")
                        .body("no such subreddit".toResponseBody(null)).build()
                req.url.encodedPath.contains("/r/flaky503/") -> {
                    flakyHits += 1
                    if (flakyHits < 3) {
                        builder.code(503).message("Slow down")
                            .body("hold on".toResponseBody(null)).build()
                    } else {
                        builder.code(200).message("OK")
                            .body(ATOM_ONE_ENTRY.toResponseBody("application/atom+xml".toMediaTypeOrNull())).build()
                    }
                }
                else -> builder.code(200).message("stub").body("".toResponseBody(null)).build()
            }
        }
        val client = OkHttpClient.Builder()
            .callTimeout(60, TimeUnit.SECONDS)
            .addInterceptor(stub)
            .build()
        return RedditOfficialSource(client, NetworkModule.provideRedditMoshi(), Dispatchers.Default)
    }

    @Test
    fun `definitive 404 is asked once, not retried`() = runBlocking {
        val result = runCatching {
            buildSource().getSubredditViaAtom("perm404", Sort.HOT, null, null)
        }
        val err = result.exceptionOrNull()
        assertTrue("expected IOException, got ${result.getOrNull()}", err is IOException)
        assertEquals("a 404 that will not change must not be hammered", 1, requests.size)
    }

    @Test
    fun `transient 503 is retried until it clears`() = runBlocking {
        val listing = buildSource().getSubredditViaAtom("flaky503", Sort.HOT, null, null)
        assertEquals("the 503 was retried until attempt 3 answered 200", 3, requests.size)
        val posts = listing.data.children.filterIsInstance<PostChild>()
        assertEquals(1, posts.size)
        assertEquals("t3_atom99", posts.first().data.name)
    }

    private companion object {
        val ATOM_ONE_ENTRY = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
             <entry>
              <id>t3_atom99</id>
              <title>Atom retry probe</title>
              <link href="https://www.reddit.com/r/flaky503/comments/atom99/x/"/>
              <author><name>/u/prober</name></author>
              <category label="r/flaky503"/>
              <published>2026-12-09T00:00:00+00:00</published>
              <updated>2026-12-09T00:00:00+00:00</updated>
              <content type="html">&lt;!-- probe --&gt;</content>
             </entry>
            </feed>
        """.trimIndent()
    }
}
