package com.cosmos.unreddit.ui.search

/**
 * Pure decision logic for the challenge dialog's patient hard-block reloads
 * (2.5.126). Extracted from [ChallengeSession] because the inline version had
 * a real bug, reproduced from the owner's 12-20 device capture (build 225):
 * the 3.5 s re-probe loop counts the SAME stuck page again on every tick, and
 * the old code incremented the reload counter per *count*, not per *load* —
 * so 'reload 2/2' was logged at 14608ms while its loadUrl was only scheduled
 * for ~20.6s, and the next tick (17767ms) declared 'hard-block x2' BEFORE
 * that reload ever ran. Net effect: one real reload, then quit early.
 *
 * Rules encoded here:
 * - a page load opens a new epoch ([onPageLoad]);
 * - a block is counted at most ONCE per epoch ([onBlockTick]);
 * - counting a block when the reload budget is spent gives up; while the
 *   budget remains, it schedules a reload with 3s/6s/... linear backoff;
 * - an already-counted block (same epoch) never counts and never gives up —
 *   it just waits for the scheduled reload to produce a NEW page.
 */
class ChallengeBlockPatience(val maxReloads: Int = 2) {

    sealed interface Decision {
        /** block on this page already counted — do nothing, the reload timer runs */
        data object Wait : Decision

        /** this block is a NEW page's answer: reload after [afterMs] */
        data class Reload(val afterMs: Long, val attempt: Int) : Decision

        /** a new page answered block again with the budget spent */
        data object GiveUp : Decision
    }

    private var loadEpoch = 0
    private var countedEpoch = -1

    /** Number of reloads actually scheduled so far (== pages beyond the first). */
    var reloads = 0
        private set

    fun onPageLoad() {
        loadEpoch++
    }

    fun onBlockTick(): Decision {
        if (countedEpoch == loadEpoch) return Decision.Wait
        countedEpoch = loadEpoch
        return if (reloads < maxReloads) {
            reloads++
            Decision.Reload(afterMs = 3_000L * reloads, attempt = reloads)
        } else {
            Decision.GiveUp
        }
    }
}
