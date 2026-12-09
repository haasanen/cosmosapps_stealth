package com.cosmos.unreddit.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Owner rule 2026-12-09: "I get that 500 errors might clear, but 400 errors
 * won't." The whole fetch layer's retry budget hinges on this split; pin it
 * as pure logic so no loop can drift back to blind retries.
 */
class RetryPolicyTest {

    @Test
    fun `transient answers are worth retrying`() {
        assertTrue("connection failure", RetryPolicy.worthRetrying(0))
        assertTrue("rate limited says try later", RetryPolicy.worthRetrying(429))
        for (code in intArrayOf(500, 502, 503, 504, 520, 522, 599)) {
            assertTrue("HTTP $code", RetryPolicy.worthRetrying(code))
        }
    }

    @Test
    fun `definitive answers are never retried`() {
        for (code in intArrayOf(400, 401, 403, 404, 405, 410, 428, 451)) {
            assertFalse("HTTP $code", RetryPolicy.worthRetrying(code))
        }
    }

    @Test
    fun `2xx is not a retry question at all`() {
        assertFalse(RetryPolicy.worthRetrying(200))
        assertFalse(RetryPolicy.worthRetrying(204))
        assertFalse(RetryPolicy.worthRetrying(301))
    }
}
