package com.cosmos.unreddit.util

/**
 * HTTP answers split into two kinds (owner rule 2026-12-09: "I get that 500
 * errors might clear, but 400 errors won't"):
 *
 * - transient — connection failure (status 0), 429 (the server literally
 *   says "try again later"), 5xx: asking again with backoff can honestly
 *   produce a different answer;
 * - definitive — every other 4xx (403, 404, 410…): the answer will not
 *   change by asking again in the same session, and each blind repeat is
 *   burst traffic that invites the network-security hard block measured in
 *   the owner's device logs (2026-12-08: 19 self-inflicted 403s in 3.5s).
 *
 * Body-level signals (a Cloudflare challenge page riding on HTTP 200) stay a
 * caller decision — that rotation is separately measured and may clear.
 */
object RetryPolicy {

    /** [status] 0 means the call never got an HTTP response (exception). */
    fun worthRetrying(status: Int): Boolean = when {
        status == 0 -> true
        status == 429 -> true
        status in 500..599 -> true
        else -> false
    }
}
