package com.cosmos.unreddit.data.remote.api.reddit

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl

/**
 * Real cookie store for the "Reddit (official)" SSR client.
 *
 * The previous implementation was a no-op stub: it always returned a single hard-coded
 * `over18=1` cookie and discarded every cookie the server sent (`saveFromResponse` was
 * `// ignore`). That silently broke the entire official-source flow, because reddit.com
 * answers a brand-new session's first request with a ~8 KB JS-challenge page, and only
 * *after* that challenge is solved does it issue the session cookies that make every
 * follow-up request return real HTML instead of another challenge page:
 *
 *   - `token_v2`      (the solved-challenge session token)
 *   - `loid`          (login/identification id)
 *   - `csrf_token`    (anti-CSRF token)
 *   - `session_tracker`
 *
 * If those cookies are thrown away between requests, the app re-solves the challenge on
 * every single call (and the signed "load more" continuation partials are bound to the
 * solved session, so they 401/403 once the session cookie is lost) — which is why the
 * on-device build showed an empty black home feed.
 *
 * This jar now persists server cookies in memory, keyed by host, for the lifetime of the
 * process, and re-sends the `over18=1` consent cookie on every request (reddit.com would
 * otherwise answer an age-verification interstitial). Memory-only is deliberate: it needs
 * no disk I/O, no security-exempted storage, and a re-solve on cold start is cheap.
 */
class RedditCookieJar : CookieJar {

    // Host (including port) -> mutable list of cookies that host set for us.
    private val byHost = HashMap<String, MutableList<Cookie>>()
    private val lock = Any()

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val hostCookies = synchronized(lock) {
            byHost[url.host]?.toList() ?: emptyList()
        }
        // Always also present the age-consent cookie so the content gate never blocks.
        return if (hostCookies.any { it.name == OVER_18_NAME }) {
            hostCookies
        } else {
            hostCookies + OVER_18
        }
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        synchronized(lock) {
            val list = byHost.getOrPut(url.host) { mutableListOf() }
            val names = cookies.map { it.name }.toSet()
            // Drop the host's stored cookies that this response replaces (same name),
            // then append the fresh values. Keeps the jar current without unbounded growth.
            list.removeAll { it.name in names }
            list.addAll(cookies)
        }
    }

    companion object {
        private const val OVER_18_NAME = "over18"
        private val OVER_18 = Cookie.Builder()
            .name(OVER_18_NAME)
            .value("1")
            .domain("reddit.com")
            .path("/")
            .secure()
            .build()

        /**
         * Build cookies from a CookieManager request-header view
         * (`name=value; name2=value2`) — the pre-API-27 fallback path. The
         * attributeless header view loses HttpOnly/expiry, so the reflected
         * `WebView.getCookies` path is preferred; this keeps the same replay
         * contract (both reddit hosts, apex domain, secure). Pure + tested.
         */
        fun parseCookieHeader(header: String): List<Cookie> =
            header.split(";")
                .map { it.trim() }
                .filter { it.contains("=") }
                .mapNotNull { pair ->
                    val name = pair.substringBefore('=').trim()
                    val value = pair.substringAfter('=').trim()
                    if (name.isEmpty()) return@mapNotNull null
                    runCatching {
                        Cookie.Builder()
                            .name(name)
                            .value(value)
                            .domain("reddit.com")
                            .path("/")
                            .secure()
                            .build()
                    }.getOrNull()
                }

        /**
         * Seed [cookies] into this jar for BOTH reddit hosts: the WebView
         * grants were observed under `www.reddit.com` (host-only) and
         * `.reddit.com` (domain-wide), and this jar stores cookies keyed by
         * the host that SET them, so replaying against both keys covers
         * whichever the native request then addresses.
         */
        fun replayInto(jar: CookieJar, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            jar.saveFromResponse(HttpUrl.Builder().scheme("https").host("www.reddit.com").build(), cookies)
            jar.saveFromResponse(HttpUrl.Builder().scheme("https").host("reddit.com").build(), cookies)
        }
    }
}
