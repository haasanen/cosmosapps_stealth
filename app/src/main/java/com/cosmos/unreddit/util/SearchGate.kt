package com.cosmos.unreddit.util

/**
 * The in-app search gate (2.5.115).
 *
 * Reddit's search pages are guarded by a "prove your humanity" challenge
 * (segment fingerprint + PoW + a Google reCAPTCHA v2 checkbox) that only a
 * real browser engine can ride. The user agreed to SEE that challenge
 * ("It is OK to expose the challenge screen to the user"), so the app shows
 * it inside a throwaway WebView, and after the user taps the checkbox the
 * earned reddit.com cookies are replayed by the native HTTP stack — results
 * then render natively. The grant was measured (live-captured 2026-12-08)
 * to live only ONE TO TWO MINUTES, so the app treats it as a short-lived
 * window and re-arms the challenge after it lapses.
 *
 * The gate cookies were minted for the WebView's exact user-agent pairing,
 * so native requests inside the window must send the SAME user-agent string
 * the WebView used — [adopt] stores it, [uaFor] decides per URL.
 *
 * Pure JVM state (no Android imports) so the window logic is unit-testable.
 */
object SearchGate {

    /**
     * Measured pass-to-lapse window: 60-120 s on two live passes. 90 s is
     * the midpoint; being wrong costs one extra (cheap) challenge, using the
     * lapsed grant costs one failed fetch.
     */
    const val VALID_WINDOW_MS = 90_000L

    @Volatile
    private var userAgent: String? = null

    @Volatile
    private var acquiredAt: Long = 0

    /** Record a freshly earned pass, together with the WebView UA that minted it. */
    fun adopt(ua: String, nowMs: Long) {
        userAgent = ua
        acquiredAt = nowMs
    }

    fun clear() {
        userAgent = null
        acquiredAt = 0
    }

    fun isValid(nowMs: Long): Boolean =
        userAgent != null && nowMs - acquiredAt in 0 until VALID_WINDOW_MS

    /**
     * Native requests carry the WebView's UA ONLY on search pages while the
     * gate window is open — the grant is UA-paired (measured: passing the
     * same cookies with a different UA still answers the challenge page),
     * and every non-search lane keeps its own long-standing UA so a search
     * can never perturb the working feed/comment flows.
     */
    fun uaFor(url: String, nowMs: Long): String? =
        userAgent?.takeIf { isValid(nowMs) && url.contains("/search/") }

    /**
     * Turn a system WebView's UA into a real-browser-shaped one: the WebView
     * marker ("Version/4.0 " before the Chrome token) is the fingerprinting
     * tell that got WebView traffic 403-ed outright, and the reCAPTCHA gate
     * the user must be able to ride is itself served only to browsers.
     * Pure + tested.
     */
    fun browserUserAgent(webViewUserAgent: String): String =
        webViewUserAgent
            .replace("; wv)", ")")
            .replace("Version/4.0 ", "")
            .trim()
}
