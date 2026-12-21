package com.cosmos.unreddit.ui.search

/**
 * Search-as-you-type suggestion payload (2.5.128).
 *
 * Owner request 12-20: "on reddit.com, as you type, the search gives search
 * suggestions and possible answers... you often don't need to type your whole
 * query". Measured before implementing (headful Chromium on the same egress,
 * 12-20 23:5x): the logged-out website itself fires ZERO typeahead requests
 * while typing (injected value confirmed, ResourceObserver saw no fetch/XHR),
 * and every retired typeahead endpoint (svc/search/typeahead,
 * desktopapi v1/v2 typeahead, search/autocomplete) answers 404 or the hard
 * "network security" block from an anonymous client. The ONE suggestion-quality
 * signal an anonymous client can still retrieve is the very SSR search the
 * submit path already rides (challenge-tolerant since 2.5.115). So this screen
 * fetches exactly that, once per typing burst, background-polite: the
 * community hits are the auto-complete, the top posts are the possible
 * answers. No new endpoint, no login, no new rate exposure beyond the submit
 * path's own budget.
 */
data class PostSuggestion(
    val id: String,
    val subreddit: String,
    val title: String
)

/** One dropdown row: either a community name or a post title. */
sealed interface SuggestionItem {
    data class Community(val name: String) : SuggestionItem
    data class Post(val post: PostSuggestion) : SuggestionItem
}

data class Suggestions(val subreddits: List<String>, val posts: List<PostSuggestion>) {
    val isEmpty: Boolean get() = subreddits.isEmpty() && posts.isEmpty()

    fun items(): List<SuggestionItem> {
        // Target-typed locals so map() infers R = SuggestionItem (explicit
        // single type arg is not allowed for the Iterable extension here).
        val communities: List<SuggestionItem> = subreddits.map { SuggestionItem.Community(it) }
        val answers: List<SuggestionItem> = posts.map { SuggestionItem.Post(it) }
        return communities + answers
    }

    companion object {
        val EMPTY = Suggestions(emptyList(), emptyList())
    }
}

/**
 * Pure decision: does this typed text deserve a network burst right now?
 * - too short: reddit.com's own box fires nothing before 2 characters
 *   (single letters return every community on reddit);
 * - identical to the already-submitted query: the visible result screen IS
 *   the suggestion, fetching again would be a duplicate request;
 * - blank/whitespace-only: nothing to suggest.
 * Debounce (quiet period) and stale-job cancellation live in the ViewModel
 * flow; this function is the policy that stays JVM-testable.
 */
fun shouldSuggestFor(typed: String, submitted: String, minLength: Int = SUGGEST_MIN_LENGTH): Boolean {
    val t = typed.trim()
    return t.length >= minLength && t != submitted.trim()
}

const val SUGGEST_MIN_LENGTH = 2
const val SUGGEST_DEBOUNCE_MS = 400L
const val SUGGEST_MAX_SUBS = 4
const val SUGGEST_MAX_POSTS = 5
