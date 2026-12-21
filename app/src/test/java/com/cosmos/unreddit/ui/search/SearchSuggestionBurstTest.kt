package com.cosmos.unreddit.ui.search

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 2.5.128 request budget for search-as-you-type: the burst chain mirrors
 * SearchViewModel.observeSuggestions exactly (same operators, same policy
 * function) and counts actual network entries ("started"), so the contract
 * "continuous typing costs at most one request pair per pause" is pinned in
 * a test, not argued. Real clock (no coroutines-test on the classpath), with
 * margins well outside the 400 ms quiet period.
 */
class SearchSuggestionBurstTest {

    private class Model {
        val typed = MutableStateFlow("")
        var submitted = ""
        var laneOpen = true
        val started = mutableListOf<String>()      // bursts that hit the network
        val emitted = mutableListOf<Suggestions>() // dropdown states

        suspend fun suggest(typed: String): Suggestions {
            if (!laneOpen) return Suggestions.EMPTY // lane check precedes any fetch
            started += typed
            delay(120)                              // network+parse stand-in
            return Suggestions(listOf(typed), emptyList())
        }
    }

    @OptIn(FlowPreview::class)
    private fun runChain(model: Model, body: suspend CoroutineScope.() -> Unit) = runBlocking {
        val job = launch {
            model.typed
                .map { it.trim() }
                .distinctUntilChanged()
                .filter { it.length >= SUGGEST_MIN_LENGTH }
                .debounce(SUGGEST_DEBOUNCE_MS)
                .flatMapLatest { t ->
                    flow { emit(if (shouldSuggestFor(t, model.submitted)) model.suggest(t) else Suggestions.EMPTY) }
                }
                .collect { model.emitted += it }
        }
        try {
            body(this)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `no burst while typing continues`() {
        val m = Model()
        runChain(m) {
            m.typed.value = "l"; delay(80)
            m.typed.value = "li"; delay(80)
            m.typed.value = "lin"; delay(80)         // 240 ms < quiet period
            delay(60)
            assertEquals(emptyList<String>(), m.started)
            delay(SUGGEST_DEBOUNCE_MS + 200)         // now quiet
            assertEquals(listOf("lin"), m.started)   // exactly ONE burst
        }
    }

    @Test
    fun `a pause per word pays a burst per pause and nothing extra`() {
        val m = Model()
        runChain(m) {
            m.typed.value = "linux"; delay(SUGGEST_DEBOUNCE_MS + 300)
            m.typed.value = "linux k"; delay(80)     // resume typing
            m.typed.value = "linux ke"; delay(80)
            delay(SUGGEST_DEBOUNCE_MS + 300)         // second pause
            assertEquals(listOf("linux", "linux ke"), m.started)
            delay(600)                               // idle afterwards
            assertEquals(2, m.started.size)          // nothing extra fires
        }
    }

    @Test
    fun `typing the already-submitted query costs zero requests`() {
        val m = Model()
        runChain(m) {
            m.submitted = "lin"
            m.typed.value = "lin"
            delay(SUGGEST_DEBOUNCE_MS + 300)
            assertEquals(emptyList<String>(), m.started)
            assertEquals(listOf(Suggestions.EMPTY), m.emitted)
        }
    }

    @Test
    fun `a cooling lane skips the burst whole`() {
        val m = Model()
        runChain(m) {
            m.laneOpen = false
            m.typed.value = "graphene"
            delay(SUGGEST_DEBOUNCE_MS + 300)
            assertEquals(emptyList<String>(), m.started) // not a single request
            assertEquals(listOf(Suggestions.EMPTY), m.emitted)
        }
    }

    @Test
    fun `resuming typing leaves the stale burst undelivered`() {
        val m = Model()
        runChain(m) {
            m.typed.value = "lin"
            delay(SUGGEST_DEBOUNCE_MS + 60)          // burst 1 is mid-flight (120 ms fetch)
            assertEquals(listOf("lin"), m.started)
            m.typed.value = "linus"                  // user keeps typing
            delay(SUGGEST_DEBOUNCE_MS + 400)         // burst 2 completes
            assertEquals(listOf("lin", "linus"), m.started)
            val last = m.emitted.last()
            assertEquals(listOf("linus"), last.subreddits) // latest state shown
        }
    }
}
