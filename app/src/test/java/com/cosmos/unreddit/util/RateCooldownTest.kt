package com.cosmos.unreddit.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Owner complaint 2026-12-10: "each comment section takes a minute or two to
 * load" — measured cause: one 429 for the whole lane, then callers hammering
 * THROUGH the penalty window. The lane gate's bookkeeping is pinned here.
 */
class RateCooldownTest {

    @Before
    fun setUp() {
        RateCooldown.resetForTest()
        RateCooldown.baseWindowMs = 1_000L
    }

    @Test
    fun `first rate-limit answer without Retry-After gets the base window`() {
        val now = 100_000L
        val win = RateCooldown.noteRateLimited(null, now)
        assertEquals(1_000L, win)
        assertEquals(500L, RateCooldown.remainingMs(now + 500))
        assertEquals(1L, RateCooldown.remainingMs(now + 999))
        assertEquals(0L, RateCooldown.remainingMs(now + 1_000))
    }

    @Test
    fun `consecutive rate-limit answers double the window and cap`() {
        RateCooldown.noteRateLimited(null, 0L)
        assertEquals(2_000L, RateCooldown.noteRateLimited(null, 1_000L))
        RateCooldown.noteSuccess()
        // ladder restarts at base after a healthy answer
        val now = 10_000L
        assertEquals(1_000L, RateCooldown.noteRateLimited(null, now))
    }

    @Test
    fun `Retry-After wins when the server sends one and only the ceiling clamps`() {
        assertEquals(2_000L, RateCooldown.noteRateLimited(2, 0L))
        RateCooldown.resetForTest()
        assertEquals(300_000L, RateCooldown.noteRateLimited(3_600, 0L))
    }

    @Test
    fun `a short late window never shortens an earlier long one`() {
        RateCooldown.noteRateLimited(30, 0L)          // lane open at 30 s
        RateCooldown.noteRateLimited(1, 29_000L)      // late 1 s answer at 29 s
        assertEquals(500L, RateCooldown.remainingMs(29_500L)) // still 30 s mark
    }

    @Test
    fun `wait logging is throttled to one line per five seconds`() {
        assertTrue(RateCooldown.shouldLogWait(5_001L))
        assertTrue(!RateCooldown.shouldLogWait(9_999L))
        assertTrue(RateCooldown.shouldLogWait(10_001L))
    }
}
