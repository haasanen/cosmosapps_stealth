package com.cosmos.unreddit.ui.search

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the 2.5.126 fix by replaying the owner's 12-20 02:14 capture (build
 * 225) against both the OLD inline rule and the new [ChallengeBlockPatience].
 *
 * Capture event order (ms from app start, two identical sessions; first one):
 *   9900   dialog opens -> load #1 starts
 *  10885   probe tick: 'challenge page open: 0|Reddit|'
 *  11195   probe tick: block detected        -> old: 'reload 1/2', +3000ms
 *  14262   page open after reload #1
 *  14401   probe tick: not-blocked branch
 *  14608   probe tick: SAME stuck page, block again -> old: 'reload 2/2',
 *          schedules a loadUrl for ~20.6s that will never matter
 *  17767   probe tick: SAME stuck page again -> old: done 'hard-block x2'
 * The user saw: block page, 3 s, block page, ~3 s, error — exactly one reload.
 */
class ChallengeBlockPatienceTest {

    @Test
    fun `old rule gave up at the third tick of ONE stuck page after a single reload`() {
        // Old inline semantics: every block-detecting tick incremented the
        // counter. A tick under the budget 'scheduled' a loadUrl with a
        // done-flag guard; the third tick declared defeat, which cancelled
        // the LAST scheduled load before its timer could fire.
        // Timings taken from the capture (ms): tick 11195 -> reload #1 timer
        // fires 14262; tick 14608 -> reload #2 timer due 20608; tick 17767 ->
        // defeat. The capture shows exactly ONE 'page open' after 'reload 1/2'
        // and none after 'reload 2/2'.
        var counter = 0
        var scheduled = 0
        var executed = 0
        var done = false

        counter++ // tick 11195
        if (counter <= 2) { scheduled++; executed++ /* timer fired 14262 < defeat */ }
        counter++ // tick 14608
        if (counter <= 2) scheduled++ // 'reload 2/2' logged; timer due 20608 — after defeat below
        counter++ // tick 17767
        if (counter > 2) done = true // 'hard-block x2' -> done flag blocks the pending loadUrl

        assertEquals("old code scheduled two reloads (capture shows both log lines)", 2, scheduled)
        assertEquals("old code only ever RELOADED once", 1, executed)
        assertEquals("old code quit at the third tick of one stuck page", true, done)
    }

    @Test
    fun `new rule counts blocks per page load so every reload budgeted actually runs`() {
        val p = ChallengeBlockPatience(maxReloads = 2)

        p.onPageLoad() // 9900 dialog opens
        assertEquals(
            ChallengeBlockPatience.Decision.Reload(3_000L, 1),
            p.onBlockTick() // 11195 first block answer
        )
        assertEquals(ChallengeBlockPatience.Decision.Wait, p.onBlockTick()) // 14401-ish same page

        p.onPageLoad() // reload #1 produced a NEW page
        assertEquals(
            ChallengeBlockPatience.Decision.Reload(6_000L, 2),
            p.onBlockTick() // the new page also answers block
        )
        assertEquals(ChallengeBlockPatience.Decision.Wait, p.onBlockTick()) // same page again

        p.onPageLoad() // reload #2 produced a NEW page
        assertEquals(
            ChallengeBlockPatience.Decision.GiveUp,
            p.onBlockTick() // budget spent, but only after a THIRD real load
        )
        assertEquals("both budgeted reloads ran", 2, p.reloads)
    }

    @Test
    fun `one block on a fresh page earns exactly one scheduled reload`() {
        val p = ChallengeBlockPatience()
        p.onPageLoad()
        assertEquals(
            ChallengeBlockPatience.Decision.Reload(3_000L, 1),
            p.onBlockTick()
        )
        assertEquals("repeat ticks on the same page never double-schedule",
            ChallengeBlockPatience.Decision.Wait, p.onBlockTick())
        assertEquals("first block still earns its reload", 1, p.reloads)
    }
}
