package com.cosmos.unreddit.util

/**
 * Steady-rate pacing for BACKGROUND reddit requests (owner rule 2026-12-19:
 * "the minimum amount of network requests... tens or hundreds of queries in
 * quick succession will certainly flag the client" + "mimic the website as
 * closely as possible with our behaviour").
 *
 * Measured basis (owner device log 2026-12-20 21:16, build 225): the launch
 * fan-out fetched 71 subs + probes in ~66 s (≈65 req/min) and tripped the
 * snooserv throttle at t+57 s; the penalty then ran for at least 112 s and
 * every comment section opened during it answered 429 — the owner's "unable
 * to load post comments". The 2.5.122 rate cap lives on the RSS path only;
 * the SSR fan-out ran at Semaphore(4) + jitter ≈ 65-75 req/min, right in the
 * documented trip zone (12-16 device rule: background syncs are spread out,
 * never spammy; 222 log: ~120 req/15 s tripped a minutes-long penalty).
 *
 * One shared slot-spacer across ALL background callers (fan-out workers,
 * svc continuations, Atom probes, failed-sub retry rounds): each background
 * call reserves the next slot at least [minGapMs] after the previous one,
 * so the sustained background rate can never exceed 60_000/minGapMs per
 * minute no matter how many coroutines are in flight. User navigation
 * (laneWait=false) NEVER paces — the tap fires immediately (owner rule
 * 12-16). JVM-safe for unit tests; production uses the wall clock.
 */
object RequestPacer {

    /**
     * Minimum spacing between consecutive BACKGROUND request starts.
     * Set from the live measurement below (host = owner exit 161.51.252.x,
     * 2026-12-20): see RequestPacerTest / the 2.5.127 release note.
     */
    @Volatile
    internal var minGapMs = 3_000L

    private var nextSlotMs = 0L
    private val lock = Any()

    /**
     * Reserve the next background slot. Returns the wait (ms) the caller must
     * observe before issuing its request; never negative. Reservations are
     * serialized, so N callers at the same instant get slots
     * now, now+gap, now+2*gap, ... (FIFO, no thundering herd).
     */
    fun reserveMs(nowMs: Long): Long = synchronized(lock) {
        val slot = if (nowMs >= nextSlotMs) nowMs else nextSlotMs
        nextSlotMs = slot + minGapMs
        slot - nowMs
    }

    internal fun resetForTest() = synchronized(lock) {
        nextSlotMs = 0L
    }
}
