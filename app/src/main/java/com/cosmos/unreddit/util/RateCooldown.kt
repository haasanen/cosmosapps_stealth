package com.cosmos.unreddit.util

import java.util.concurrent.atomic.AtomicLong

/**
 * Lane-wide rate cooldown (owner device log 2026-12-10, build 222: a
 * hot-refresh fan-out of ~120 requests in ~15 s tripped reddit's snooserv
 * limiter, and EVERYTHING for the next several minutes answered
 * 429/bodyLen=0 — every comment section the owner opened sat behind that
 * penalty and took one to two minutes).
 *
 * One 429 means the whole lane is penalized, not just that URL: callers that
 * keep asking inside the penalty window burn their whole retry ladder while
 * the server is already telling them "later". So any reddit caller waits the
 * window out and lets the single first request after it through.
 *
 * Window length: honor `Retry-After` when the server sends it; otherwise a
 * base window that doubles on each consecutive rate-limit answer (capped),
 * any 2xx resetting the doubling. The deadline is monotonic — a late, short
 * window must never shorten an earlier long one. JVM-safe for unit tests.
 */
object RateCooldown {

    internal const val MAX_WINDOW_MS = 300_000L

    /** Tests shrink this; production keeps the default. */
    @Volatile
    internal var baseWindowMs = 30_000L

    private val deadlineMs = AtomicLong(0L)
    private val lastWaitLogMs = AtomicLong(0L)
    private var consecutiveWindowMs = 0L
    private val lock = Any()

    /**
     * A 429 just arrived. Returns the window length (ms) now in effect.
     * [retryAfterSeconds] wins when the server sends it (clamped), otherwise
     * the doubling ladder decides.
     *
     * Echo rule (owner device log 2026-12-16): a 429 that arrives while the
     * lane is ALREADY closed is an echo of the penalty the server declared —
     * typically in-flight answers to requests issued before the first 429
     * came back (a feed refresh fans out ~a dozen calls). Counting echoes as
     * fresh penalties let ONE burst ratchet the ladder 30s->60s->120s->240s->
     * 300s and push the monotonic deadline again at every echo, so comment
     * opens that dutifully waited the window fired into a still-closed lane
     * and crawled for minutes. Only a 429 arriving while the lane is OPEN
     * says something new; echoes return the current remaining window and
     * change nothing.
     */
    fun noteRateLimited(retryAfterSeconds: Long?, nowMs: Long): Long = synchronized(lock) {
        if (nowMs < deadlineMs.get()) {
            return (deadlineMs.get() - nowMs).coerceAtLeast(0L)
        }
        val requested = if (retryAfterSeconds != null && retryAfterSeconds > 0) {
            // A small Retry-After is still the server's own answer — clamp
            // only the ceiling so nobody waits five minutes on a word.
            (retryAfterSeconds * 1000L).coerceAtMost(MAX_WINDOW_MS)
        } else {
            consecutiveWindowMs = (consecutiveWindowMs * 2)
                .coerceIn(baseWindowMs, MAX_WINDOW_MS)
            consecutiveWindowMs
        }
        val next = nowMs + requested
        if (next > deadlineMs.get()) deadlineMs.set(next)
        requested
    }

    /** A 2xx: the lane is healthy again — the ladder restarts at base. */
    fun noteSuccess() = synchronized(lock) { consecutiveWindowMs = 0L }

    /** Milliseconds until the lane may fire again (0 when open). */
    fun remainingMs(nowMs: Long): Long = (deadlineMs.get() - nowMs).coerceAtLeast(0L)

    /** Log at most one cooldown wait per 5 s — 120 queued fan-out callers
     * waiting on one window is ONE log line, not 120. */
    fun shouldLogWait(nowMs: Long): Boolean {
        while (true) {
            val last = lastWaitLogMs.get()
            if (nowMs - last < 5_000L) return false
            if (lastWaitLogMs.compareAndSet(last, nowMs)) return true
        }
    }

    internal fun resetForTest() = synchronized(lock) {
        deadlineMs.set(0L)
        consecutiveWindowMs = 0L
        lastWaitLogMs.set(0L)
    }
}
