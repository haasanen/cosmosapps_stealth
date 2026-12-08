package com.cosmos.unreddit.util

import kotlinx.coroutines.CompletableDeferred

/**
 * One-shot UI rendezvous for the search challenge (2.5.115).
 *
 * The network layer ([RedditOfficialSource] search calls) discovers the
 * "prove your humanity" block while suspended on IO; the user must then be
 * shown the challenge screen. Rather than leaking that UI need into every
 * repository/data-source type, the source asks [solve] and waits: whichever
 * search screen is alive registers a handler that suspends until the user
 * finishes (or fails) the challenge WebView. No handler (background refresh,
 * screen gone) means "cannot ask the user" → false, and the caller raises a
 * normal error, logged loudly.
 *
 * Only one search screen is ever in the foreground at a time, so a single
 * slot is enough; [clearIfCurrent] uses instance identity so a dying screen
 * never clears a fresher one's handler.
 */
object SearchChallengePortal {

    fun interface Handler {
        /** Shows the challenge screen for [query]; true only when it was passed. */
        suspend fun solve(query: String): Boolean
    }

    @Volatile
    private var handler: Handler? = null

    fun install(h: Handler) {
        handler = h
    }

    fun clearIfCurrent(h: Handler) {
        if (handler === h) handler = null
    }

    /**
     * The grant is GLOBAL, but one search screen fires three concurrent
     * requests (posts + communities + users — measured in the device log
     * 12-08 23:07:39: three "challenge session open" lines from one search).
     * Without sharing, the user faced three stacked dialogs and had to
     * re-solve per tab. So the first caller runs the handler and everyone
     * else awaits the same result; a cancelled first caller resolves the
     * waiters with false (loud, normal error path) instead of hanging them.
     */
    @Volatile
    private var running: CompletableDeferred<Boolean>? = null

    suspend fun solve(query: String): Boolean {
        var owner = false
        val shared = synchronized(this) {
            running ?: CompletableDeferred<Boolean>().also {
                running = it
                owner = true
            }
        }
        if (!owner) return shared.await()

        fun finish(value: Boolean) {
            synchronized(this) { if (running === shared) running = null }
            shared.complete(value)
        }
        // Cancellation of the owner lands in the catch below too
        // (CancellationException is a Throwable) — waiters get false, never
        // a hang, and the rethrow keeps the owner's cancel semantics.
        val ok = try {
            handler?.solve(query) ?: false
        } catch (t: Throwable) {
            finish(false)
            throw t
        }
        finish(ok)
        return ok
    }

    fun hasHandler(): Boolean = handler != null
}
