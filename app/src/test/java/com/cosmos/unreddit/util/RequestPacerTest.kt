package com.cosmos.unreddit.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Slot-spacing rules for the background request pacer (2.5.127). Owner device
 * log 2026-12-20 21:16: the launch fan-out ran ~65 req/min and tripped the
 * snooserv penalty by itself — first 429 at t+57 s, measured penalty >=112 s,
 * every comment section opened inside it answered 429. The pacer's contract:
 * consecutive BACKGROUND requests can never start closer than minGapMs apart,
 * regardless of how many fan-out coroutines reserve at the same instant.
 */
class RequestPacerTest {

    @Before
    fun setUp() = RequestPacer.resetForTest()

    @After
    fun tearDown() = RequestPacer.resetForTest()

    @Test
    fun `first request at an idle lane never waits`() {
        RequestPacer.minGapMs = 3_000L
        assertEquals(0L, RequestPacer.reserveMs(10_000L))
    }

    @Test
    fun `concurrent fan-out callers get spaced slots, not a burst`() {
        RequestPacer.minGapMs = 3_000L
        // Four Semaphore(4) workers reserving at the SAME millisecond: the
        // 12-20 capture showed this shape issuing 4 requests at once.
        val waits = (0 until 4).map { RequestPacer.reserveMs(1_000L) }
        assertEquals(listOf(0L, 3_000L, 6_000L, 9_000L), waits)
    }

    @Test
    fun `a gap older than the schedule starts immediately but keeps spacing`() {
        RequestPacer.minGapMs = 3_000L
        assertEquals(0L, RequestPacer.reserveMs(1_000L))
        // Real latency (2s) passes, then a fast sub reserves: it must still
        // wait out the remainder of the 3s slot window.
        assertEquals(1_000L, RequestPacer.reserveMs(3_000L))
        // Long idle: the schedule is stale, no accumulated debt.
        assertEquals(0L, RequestPacer.reserveMs(60_000L))
    }

    @Test
    fun `sustained fan-out of 71 subs never exceeds the configured rate`() {
        // The 12-20 launch: 71 subs fetched in ~66 s (≈65/min). With the
        // measured production gap the same fan-out must take at least
        // 70*gap seconds, i.e. stay under 60000/gap requests per minute.
        RequestPacer.resetForTest()
        RequestPacer.minGapMs = 3_000L
        val gap = RequestPacer.minGapMs
        var t = 0L
        var lastStart = -gap
        repeat(71) {
            val wait = RequestPacer.reserveMs(t)
            t += wait
            assertEquals("slot spacing", lastStart + gap, t)
            lastStart = t
        }
        assertEquals(70L * gap, t)
    }
}
