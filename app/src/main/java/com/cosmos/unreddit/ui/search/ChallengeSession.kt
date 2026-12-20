package com.cosmos.unreddit.ui.search

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.cosmos.unreddit.R
import com.cosmos.unreddit.data.remote.api.reddit.RedditCookieJar
import com.cosmos.unreddit.ui.postlist.FeedDebug
import com.cosmos.unreddit.util.SearchGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The in-app "prove your humanity" challenge screen (2.5.115; the owner
 * explicitly allowed exposing it: "It is OK to expose the challenge screen
 * to the user").
 *
 * Why a WebView and what it is NOT: reddit's search gate is a Google reCAPTCHA
 * checkbox — it only runs where Google's JavaScript runs, and native HTTP can
 * never mint that attestation (measured exhaustively 2026-11/12: every native
 * search lane 403s or login-walls). The WebView here loads ONE reddit search
 * page, the user taps the checkbox if the interstitial appears (the page's own
 * PoW solve happens without the user), and the app then throws this WebView
 * away: results themselves are fetched and rendered by the native stack
 * (SSR parser + native cards), never inside it. It is a key, not a browser.
 *
 * Grant mechanics (rounds 2026-11-26 → 12-08, this network): passing mints a
 * handful of reddit cookies that let a plain native request return the FULL
 * results page for only ~1-2 minutes, and cross-client replays of a solved
 * session keep failing — consistent with the grant being paired to the
 * user-agent that earned it (the device log settles the pairing; the harvest
 * and the gate below make the paired case cheap to support either way).
 * Hence [solve] harvests the WebView's WHOLE cookie jar (HttpOnly included —
 * `CookieManager.getCookie()` hides exactly the cookies that matter, and
 * `WebView.getCookies` is reached reflectively because the compile stub here
 * lacks it), replays it into the shared native jar, and hands the WebView's
 * de-webview-ed user-agent to [SearchGate].
 */
class ChallengeSession(private val activity: Activity, private val jar: RedditCookieJar) {

    /** @return true only when the challenge page reported actual result cards. */
    suspend fun solve(query: String): Boolean = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val done = AtomicBoolean(false)
            val main = Handler(Looper.getMainLooper())
            var dialog: AlertDialog? = null
            // 2.5.126 (owner: the raw reddit block page reads like a dead end):
            // during hard-block backoff a banner states what the app is doing —
            // brief refusal, automatic retry — instead of reddit's text alone.
            val banner = android.widget.TextView(activity).apply {
                visibility = android.view.View.GONE
                setBackgroundColor(0xE61F1F1F.toInt())
                setTextColor(android.graphics.Color.WHITE)
                gravity = android.view.Gravity.CENTER
                textSize = 14f
                val pad = (12 * activity.resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
            }
            val web = WebView(activity)
            val dialogRoot = android.widget.FrameLayout(activity).apply {
                addView(
                    web,
                    android.widget.FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                addView(
                    banner,
                    android.widget.FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        android.view.Gravity.BOTTOM
                    )
                )
            }
            val gateUa = SearchGate.browserUserAgent(
                WebSettings.getDefaultUserAgent(activity)
            )
            web.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                userAgentString = gateUa
            }
            CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

            fun finish(success: Boolean, why: String) {
                if (!done.compareAndSet(false, true)) return
                FeedDebug.log("challenge done success=$success reason=$why len-web=${web.url?.length ?: 0}")
                main.post {
                    runCatching { dialog?.dismiss() }
                    runCatching { (web.parent as? android.view.ViewGroup)?.removeView(web) }
                    runCatching { web.destroy() }
                }
                cont.resumeWith(Result.success(success))
            }

            val timeout = Runnable { finish(false, "timeout-90s") }
            val blockPatience = ChallengeBlockPatience()
            val challengeUrl = "https://www.reddit.com/search/?q=${android.net.Uri.encode(query)}"

            fun reprobe() {
                if (done.get()) return@reprobe
                web.evaluateJavascript(PROBE_JS) { raw ->
                    val text = raw.removeSurrounding("\"")
                        .replace("\\\"", "\"")
                        .replace("\\n", " ")
                    val count = text.substringBefore('|', "").toIntOrNull() ?: 0
                    when {
                        count > 0 -> adoptAndFinish(web, gateUa) { finish(true, "cards=$count") }
                        text.contains("blocked by network security", ignoreCase = true) -> {
                            // 2.5.121: these blocks are often BURST-created (our
                            // own pre-challenge 403 flood — measured 19 requests
                            // in 3.5s) and expire in seconds; reload patiently
                            // before declaring defeat.
                            // 2.5.126 (owner capture 12-20 02:14, build 225):
                            // the OLD rule counted every probe TICK, so this
                            // 3.5 s loop made the session quit at ~8 s having
                            // performed only ONE reload — 'reload 2/2' was
                            // logged while its loadUrl had not even fired yet.
                            // [ChallengeBlockPatience] counts per PAGE LOAD:
                            // every budgeted reload actually runs, and defeat
                            // is only declared on a genuinely new blocked page.
                            when (val d = blockPatience.onBlockTick()) {
                                is ChallengeBlockPatience.Decision.Reload -> {
                                    FeedDebug.log(
                                        "challenge hit network-security block; " +
                                            "reload ${d.attempt}/${blockPatience.maxReloads} " +
                                            "after ${d.afterMs}ms backoff"
                                    )
                                    banner.text = activity.getString(
                                        R.string.challenge_block_retrying,
                                        d.attempt,
                                        blockPatience.maxReloads
                                    )
                                    banner.visibility = android.view.View.VISIBLE
                                    main.postDelayed({
                                        if (!done.get()) web.loadUrl(challengeUrl)
                                    }, d.afterMs)
                                }
                                ChallengeBlockPatience.Decision.Wait -> {
                                    // Block on this page already counted; the
                                    // reload timer is running — an anomaly-only
                                    // log stays silent here (owner doctrine).
                                }
                                ChallengeBlockPatience.Decision.GiveUp ->
                                    finish(false, "hard-block x${blockPatience.reloads}")
                            }
                        }
                        else -> {
                            // challenge (or its interstitial) still on screen —
                            // the user taps it; the re-probe loop notices the pass
                            // even when solving does not trigger a page reload.
                            // Re-sweep each tick: reddit re-appends the overlapping
                            // fixed footer when the captcha frame renders late.
                            banner.visibility = android.view.View.GONE
                            sweepFooter(web)
                            FeedDebug.log("challenge page open: ${text.take(120)}")
                            main.postDelayed({ reprobe() }, 3_500)
                        }
                    }
                }
            }

            web.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    // 2.5.126: every NEW page opens a fresh epoch for the block
                    // counter — the old per-tick counting quit after one reload
                    // (see ChallengeBlockPatience kdoc).
                    blockPatience.onPageLoad()
                    sweepFooter(view)
                    if (!done.get()) reprobe()
                }
            }

            val created = AlertDialog.Builder(activity)
                .setView(dialogRoot)
                .setOnCancelListener { finish(false, "user-dismissed") }
                .create()
            dialog = created
            // 2.5.119 (owner screenshot): in the dialog's small viewport
            // reddit's FIXED-position legal footer ("User Agreement / Privacy
            // Policy / Content Policy / Help" + copyright) draws ON TOP of the
            // reCAPTCHA box and steals its taps — the checkbox is clickable
            // only where nothing covers it. Full-screen viewport + footer
            // sweep below restore the layout every browser gets for free.
            created.window?.apply {
                setLayout(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                )
                setBackgroundDrawable(
                    android.graphics.drawable.ColorDrawable(android.graphics.Color.WHITE)
                )
            }
            web.setBackgroundColor(android.graphics.Color.WHITE)
            main.postDelayed(timeout, TIMEOUT_MS)
            created.setOnDismissListener { main.removeCallbacks(timeout) }
            FeedDebug.log("challenge session open len-url=${challengeUrl.length} webview-ua=$gateUa")
            web.loadUrl(challengeUrl)
            created.show()
            cont.invokeOnCancellation {
                main.removeCallbacks(timeout)
                runCatching { if (created.isShowing) created.cancel() }
            }
        }
    }

    /**
     * Harvest + replay + close out. `WebView.getCookies` delivers its list
     * asynchronously (posted on the main thread), so the harvest is a
     * callback handshake: first non-empty answer wins, a 2 s silence (or any
     * reflection miss) falls through to the CookieManager header view — which
     * hides HttpOnly cookies, so it is only the fallback, and the log names
     * the path + counts so the device log settles which one ran.
     */
    private fun adoptAndFinish(web: WebView, gateUa: String, then: () -> Unit) {
        val settled = AtomicBoolean(false)

        fun adopt(cookies: List<okhttp3.Cookie>, via: String) {
            if (!settled.compareAndSet(false, true)) return
            if (cookies.isEmpty()) {
                // A pass that carries no cookies cannot be replayed natively —
                // log it loudly, this is the whole point of the session.
                FeedDebug.log("challenge PASSED but zero cookies captured via=$via — native retry will re-challenge")
            }
            RedditCookieJar.replayInto(jar, cookies)
            CookieManager.getInstance().flush()
            SearchGate.adopt(gateUa, System.currentTimeMillis())
            FeedDebug.log("challenge adopted via=$via cookies=${cookies.size} names=${cookies.joinToString(",") { it.name }}")
            then()
        }

        fun fromHeader() {
            val header = CookieManager.getInstance().getCookie("https://www.reddit.com") ?: ""
            adopt(RedditCookieJar.parseCookieHeader(header), "cookie-header")
        }

        Handler(Looper.getMainLooper()).postDelayed({ if (!settled.get()) fromHeader() }, 2_000)
        try {
            val method = WebView::class.java.getMethod("getCookies", ValueCallback::class.java)
            val callback = object : ValueCallback<List<*>> {
                override fun onReceiveValue(list: List<*>?) {
                    val cookies = (list ?: emptyList<Any?>()).mapNotNull { raw ->
                        val element = raw ?: return@mapNotNull null
                        try {
                            cookieFromReflected(element)
                        } catch (e: Exception) {
                            FeedDebug.logException("reflect cookie element failed", e)
                            null
                        }
                    }
                    if (cookies.isNotEmpty()) adopt(cookies, "getCookies") else fromHeader()
                }
            }
            method.invoke(web, callback)
        } catch (e: Exception) {
            FeedDebug.logException("WebView.getCookies unavailable on this device", e)
            fromHeader()
        }
    }

    /**
     * Duck-typed element -> okhttp cookie (the WebCookie class is hidden and
     * absent from the compile stub; every getter access is reflection, and
     * the domain falls back to the apex host the grant belongs to).
     */
    private fun cookieFromReflected(c: Any): okhttp3.Cookie? {
        val name = c.javaClass.getMethod("getName").invoke(c) as? String ?: return null
        val value = c.javaClass.getMethod("getValue").invoke(c) as? String ?: return null
        val domain = (c.javaClass.getMethod("getDomain").invoke(c) as? String)
            ?.trimStart('.') ?: "reddit.com"
        val path = (c.javaClass.getMethod("getPath").invoke(c) as? String) ?: "/"
        val secure = (c.javaClass.getMethod("isSecure").invoke(c) as? Boolean) ?: true
        return okhttp3.Cookie.Builder()
            .name(name)
            .value(value)
            .domain(domain)
            .path(path)
            .apply { if (secure) secure() }
            .build()
    }

    /**
     * Remove the challenge page's FIXED/ABSOLUTE-position legal footer. On a
     * phone-sized viewport reddit's interstitial stacks the copyright line and
     * the User-Agreement/Privacy/Content-Policy/Help links directly over the
     * reCAPTCHA iframe (owner screenshot 12-08 23:07), and those links — being
     * on top — swallow every tap aimed at the checkbox. Only floating layers
     * are removed; in-flow footers sit harmlessly at the bottom and stay.
     * Removal (not display:none) also frees the hit-test layer.
     */
    private fun sweepFooter(web: WebView) {
        web.evaluateJavascript(FOOTER_SWEEP_JS) { raw ->
            val removed = raw.removeSurrounding("\"").substringBefore('|', "0").toIntOrNull() ?: 0
            if (removed > 0) FeedDebug.log("challenge footer swept: $removed floating layers removed")
        }
    }

    companion object {
        private const val TIMEOUT_MS = 90_000L
        // "<removed count>|<remaining footer text length>"
        private const val FOOTER_SWEEP_JS =
            "(() => { let n = 0; for (const e of document.querySelectorAll('footer, [class*=\"footer\" i], [id*=\"footer\" i]'))" +
                "{ const s = getComputedStyle(e); if (s.position === 'fixed' || s.position === 'absolute') { e.remove(); n++; } }" +
                " return n + '|' + ((document.body && document.body.innerText) || '').length; })()"
        // "<card count>|<title>|<first 300 chars of visible text>"
        private const val PROBE_JS =
            "(() => { const n = document.querySelectorAll('shreddit-post')" +
                ".length; const t = ((document.body && document.body.innerText) || '')" +
                ".slice(0, 300).replace(/\\s+/g, ' '); return n + '|' + (document.title || '')" +
                ".slice(0, 80) + '|' + t; })()"

        /** Unwrap ContextThemeWrapper/ContextWrapper chains to the host Activity. */
        fun activityFrom(context: Context): Activity? {
            var ctx: Context = context
            while (true) {
                if (ctx is Activity) return ctx
                ctx = (ctx as? ContextWrapper)?.baseContext ?: return null
            }
        }
    }
}
