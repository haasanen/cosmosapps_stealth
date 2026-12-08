package com.cosmos.unreddit.util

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

    /** @return true when the challenge ran and was passed. */
    suspend fun solve(query: String): Boolean = handler?.solve(query) ?: false

    fun hasHandler(): Boolean = handler != null
}
