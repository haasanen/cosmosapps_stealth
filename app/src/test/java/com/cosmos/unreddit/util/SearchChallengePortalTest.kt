package com.cosmos.unreddit.util

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Device log 2026-12-08 23:07:39 measured ONE search firing THREE challenge
 * sessions (posts+communities+users data sources blocked concurrently). The
 * portal must run the handler once and share the verdict with everyone else.
 */
class SearchChallengePortalTest {

    @Test
    fun `concurrent solvers share one challenge`() = runBlocking {
        val calls = AtomicInteger(0)
        val handler = SearchChallengePortal.Handler {
            calls.incrementAndGet()
            delay(100) // the dialog is open for a while
            true
        }
        SearchChallengePortal.install(handler)
        try {
            val results = (1..3).map { async { SearchChallengePortal.solve("lucia") } }
            val verdicts = results.map { it.await() }
            assertTrue("all three must learn the pass", verdicts.all { it })
            assertEquals("one dialog for three tabs", 1, calls.get())
        } finally {
            SearchChallengePortal.clearIfCurrent(handler)
        }
    }

    @Test
    fun `failed solve is shared too`() = runBlocking {
        val calls = AtomicInteger(0)
        val handler = SearchChallengePortal.Handler {
            calls.incrementAndGet()
            delay(50)
            false // user dismissed
        }
        SearchChallengePortal.install(handler)
        try {
            val a = async { SearchChallengePortal.solve("lucia") }
            delay(10) // b joins while a's dialog is still open
            val b = async { SearchChallengePortal.solve("lucia") }
            assertFalse(a.await())
            assertFalse(b.await())
            assertEquals(1, calls.get())
        } finally {
            SearchChallengePortal.clearIfCurrent(handler)
        }
    }

    @Test
    fun `cancelled owner releases waiters with false`() = runBlocking {
        val handler = SearchChallengePortal.Handler {
            delay(60_000) // would hang forever if the cancel didn't release
            true
        }
        SearchChallengePortal.install(handler)
        try {
            val owner = launch { SearchChallengePortal.solve("lucia") }
            delay(20) // cooperative yield so the owner actually starts
            val waiter = async { SearchChallengePortal.solve("lucia") }
            delay(20)
            owner.cancel()
            assertFalse("waiter must not hang on a cancelled owner", waiter.await())
        } finally {
            SearchChallengePortal.clearIfCurrent(handler)
        }
    }

    @Test
    fun `no handler means no challenge`() = runBlocking {
        // nothing installed
        assertFalse(SearchChallengePortal.solve("lucia"))
    }
}
