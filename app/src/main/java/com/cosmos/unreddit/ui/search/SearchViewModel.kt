package com.cosmos.unreddit.ui.search

import androidx.lifecycle.viewModelScope
import com.cosmos.unreddit.ui.postlist.FeedDebug
import kotlinx.coroutines.launch
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.filter
import androidx.paging.map
import com.cosmos.unreddit.data.local.mapper.PostMapper2
import com.cosmos.unreddit.data.local.mapper.SubredditMapper2
import com.cosmos.unreddit.data.local.mapper.UserMapper2
import com.cosmos.unreddit.data.model.Data
import com.cosmos.unreddit.data.model.Sort
import com.cosmos.unreddit.data.model.Sorting
import com.cosmos.unreddit.data.model.TimeSorting
import com.cosmos.unreddit.data.model.User
import com.cosmos.unreddit.data.model.db.PostEntity
import com.cosmos.unreddit.data.model.db.SubredditEntity
import com.cosmos.unreddit.data.model.preferences.ContentPreferences
import com.cosmos.unreddit.data.remote.api.reddit.model.AboutChild
import com.cosmos.unreddit.data.remote.api.reddit.model.AboutUserChild
import com.cosmos.unreddit.data.repository.PostListRepository
import com.cosmos.unreddit.data.repository.PreferencesRepository
import com.cosmos.unreddit.di.DispatchersModule
import com.cosmos.unreddit.ui.base.BaseViewModel
import com.cosmos.unreddit.util.PostUtil
import com.cosmos.unreddit.util.extension.updateValue
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import com.cosmos.unreddit.data.remote.api.reddit.model.PostChild
import com.cosmos.unreddit.data.remote.api.reddit.source.CurrentSource
import com.cosmos.unreddit.util.RateCooldown
import kotlinx.coroutines.FlowPreview
import javax.inject.Inject

@HiltViewModel
class SearchViewModel @Inject constructor(
    private val repository: PostListRepository,
    preferencesRepository: PreferencesRepository,
    private val postMapper: PostMapper2,
    private val subredditMapper: SubredditMapper2,
    private val userMapper: UserMapper2,
    private val source: CurrentSource,
    @DispatchersModule.DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher
) : BaseViewModel(preferencesRepository, repository) {

    val contentPreferences: Flow<ContentPreferences> =
        preferencesRepository.getContentPreferences()

    private val _sorting: MutableStateFlow<Sorting> = MutableStateFlow(DEFAULT_SORTING)
    val sorting: StateFlow<Sorting> = _sorting


    private val _query: MutableStateFlow<String> = MutableStateFlow("")
    val query: StateFlow<String> get() = _query

    // region search-as-you-type suggestions (2.5.128)
    //
    // The typed text is NOT the submitted query: _query only changes on submit
    // (Enter), and the result screens keep their "one search = one generation
    // bump" semantics untouched. Suggestions ride their own burst: one pair of
    // SSR search GETs (communities + posts — the same pages the submit path
    // already fetches, no new endpoint) fired only after the user PAUSED
    // typing for SUGGEST_DEBOUNCE_MS, and only while the rate lane is open
    // (background politeness — a burst into a cooling lane is skipped whole).
    // flatMapLatest cancels the older burst mid-flight, so continuous typing
    // costs at most one request pair per pause.
    private val _typedQuery = MutableStateFlow("")
    private val _suggestions = MutableStateFlow(Suggestions.EMPTY)
    val suggestions: StateFlow<Suggestions> = _suggestions.asStateFlow()

    fun onQueryTyped(text: String) {
        if (text.trim().length < SUGGEST_MIN_LENGTH) {
            // Filtered queries never reach the debounce chain, so clear here
            // — otherwise the last burst's rows would linger under a cleared
            // or one-letter input.
            _suggestions.value = Suggestions.EMPTY
        }
        _typedQuery.updateValue(text)
    }

    /** Hide the dropdown without touching the typed text (row tapped). */
    fun clearSuggestions() {
        _suggestions.value = Suggestions.EMPTY
    }
    // endregion

    /**
     * Monotonic search generation. A plain [MutableStateFlow] for the query alone
     * CONFLATES an identical resubmit (`updateValue("linux")` when it's already
     * "linux" emits nothing), so [searchData] would not re-emit, [data] would not
     * restart, and [cachedIn] would hand back the SAME in-memory results — the
     * 2026-09-18 "search again after switching VPN country shows the old
     * subreddits" report. Bumping this on every explicit submit forces a fresh
     * network fetch even for an unchanged term.
     */
    private val _searchGeneration: MutableStateFlow<Long> = MutableStateFlow(0L)

    /**
     * Tab positions whose data must load. The search screen pre-creates all
     * three ViewPager pages, and every pre-created page used to collect (and
     * therefore fetch) immediately — one search cost three requests (owner
     * rule 12-19: mimic the website, minimum requests). Only tabs the user
     * has actually opened may fetch; the posts tab (the default page) is
     * always opened, communities and users join on first open.
     */
    private val _visitedTabs = MutableStateFlow(setOf(TAB_POST))

    fun markTabVisited(position: Int) {
        if (position !in _visitedTabs.value) {
            _visitedTabs.updateValue(_visitedTabs.value + position)
        }
    }

    private val _lastRefreshPost: MutableStateFlow<Long> =
        MutableStateFlow(System.currentTimeMillis())
    val lastRefreshPost: StateFlow<Long> = _lastRefreshPost.asStateFlow()

    private val _lastRefreshSubreddit: MutableStateFlow<Long> =
        MutableStateFlow(System.currentTimeMillis())
    val lastRefreshSubreddit: StateFlow<Long> = _lastRefreshSubreddit.asStateFlow()

    private val _lastRefreshUser: MutableStateFlow<Long> =
        MutableStateFlow(System.currentTimeMillis())
    val lastRefreshUser: StateFlow<Long> = _lastRefreshUser.asStateFlow()

    val postDataFlow: Flow<PagingData<PostEntity>>
    val subredditDataFlow: Flow<PagingData<SubredditEntity>>
    val userDataFlow: Flow<PagingData<User>>

    private val searchData: Flow<Pair<Data.Fetch, Long>> = combine(
        query,
        sorting,
        _searchGeneration
    ) { q, s, generation ->
        Data.Fetch(q, s) to generation
    }

    private val userData: Flow<Data.User> = combine(
        historyIds,
        savedPostIds,
        contentPreferences
    ) { history, saved, prefs ->
        Data.User(history, saved, prefs)
    }

    val data: Flow<Pair<Data.Fetch, Data.User>> = searchData
        .dropWhile { it.first.query.isBlank() }
        .flatMapLatest { search -> userData.take(1).map { search.first to it } }

    init {
        postDataFlow = data
            .flatMapLatest { data -> getPosts(data.first, data.second) }
            .onEach { _lastRefreshPost.value = System.currentTimeMillis() }
            .cachedIn(viewModelScope)

        // 2.5.125 (owner rule 12-19: mimic the website + minimum requests):
        // reddit.com's search makes ONE request; communities and users are
        // fetched only when those tabs are opened. The ViewPager pre-creates
        // all three pages (offscreenPageLimit = 2), so every pre-created tab
        // used to collect its flow immediately — device log 12-19 18:58:50
        // shows one search costing three GETs (.108/.110/.112). Unopened tabs
        // now emit nothing until first opened; opening a tab starts its
        // single initial load then, exactly like the site.
        subredditDataFlow = combine(data, _visitedTabs) { fetch, visited ->
            fetch to (TAB_SUBREDDIT in visited)
        }.distinctUntilChanged().flatMapLatest { (fetch, opened) ->
            if (opened) {
                getSubreddits(fetch.first, fetch.second)
                    .onEach { _lastRefreshSubreddit.value = System.currentTimeMillis() }
            } else {
                emptyFlow()
            }
        }.cachedIn(viewModelScope)

        userDataFlow = combine(data, _visitedTabs) { fetch, visited ->
            fetch to (TAB_USER in visited)
        }.distinctUntilChanged().flatMapLatest { (fetch, opened) ->
            if (opened) {
                getUsers(fetch.first, fetch.second)
                    .onEach { _lastRefreshUser.value = System.currentTimeMillis() }
            } else {
                emptyFlow()
            }
        }.cachedIn(viewModelScope)

        // Suggestion bursts (2.5.128). debounce here = quiet period AFTER the
        // last keystroke; flatMapLatest kills a burst that is still in flight
        // when the user resumes typing, so a burst's request pair is at most
        // one communities + one posts GET, and continuous typing pays nothing.
        observeSuggestions()
    }

    @OptIn(FlowPreview::class)
    private fun observeSuggestions() {
        viewModelScope.launch {
            _typedQuery
                .map { it.trim() }
                .distinctUntilChanged()
                .filter { it.length >= SUGGEST_MIN_LENGTH }
                .debounce(SUGGEST_DEBOUNCE_MS)
                .flatMapLatest { typed ->
                    flow { emit(if (shouldSuggestFor(typed, _query.value)) suggestNow(typed) else Suggestions.EMPTY) }
                }
                .collect { _suggestions.value = it }
        }
    }

    /**
     * One suggestion burst: community hits + top posts for [typed], via the
     * SAME one-request-per-page search lane the submit path rides (measured
     * 12-20: the logged-out site itself fires no typeahead XHRs while typing,
     * and the retired typeahead endpoints are 404/hard-blocked anonymously —
     * see SuggestionItem.kt). Skipped whole while the rate lane is cooling
     * (background jobs never wait, 2.5.125 doctrine); every failure degrades
     * to "no suggestions this burst", logged with its cause, never swallowed.
     */
    private suspend fun suggestNow(typed: String): Suggestions {
        if (RateCooldown.remainingMs(System.currentTimeMillis()) > 0L) {
            FeedDebug.log("suggest skip: lane cooling, q=$typed")
            return Suggestions.EMPTY
        }
        val started = System.currentTimeMillis()
        return try {
            val subs = source.searchSubreddit(typed, null, null, null)
                .data?.children.orEmpty()
                .mapNotNull { (it as? AboutChild)?.data?.displayName?.takeIf(String::isNotEmpty) }
                .distinct()
                .take(SUGGEST_MAX_SUBS)
            val posts = source.searchPost(typed, null, null, null)
                .data?.children.orEmpty()
                .mapNotNull { child ->
                    (child as? PostChild)?.data?.let { p ->
                        PostSuggestion(
                            id = p.name.removePrefix("t3_"),
                            subreddit = p.subreddit,
                            title = p.title
                        )
                    }
                }
                .take(SUGGEST_MAX_POSTS)
            FeedDebug.log(
                "suggest ok: q=$typed subs=${subs.size} posts=${posts.size} " +
                    "${System.currentTimeMillis() - started}ms"
            )
            Suggestions(subs, posts)
        } catch (t: Throwable) {
            FeedDebug.logException("suggest failed: q=$typed", t)
            Suggestions.EMPTY
        }
    }

    private fun getPosts(
        data: Data.Fetch,
        user: Data.User
    ): Flow<PagingData<PostEntity>> {
        return repository.searchPost(data.query, data.sorting)
            .map { pagingData ->
                PostUtil.filterPosts(pagingData, user, postMapper, defaultDispatcher)
            }
    }

    private fun getSubreddits(
        data: Data.Fetch,
        user: Data.User
    ): Flow<PagingData<SubredditEntity>> {
        return repository.searchSubreddit(data.query, data.sorting)
            .map { pagingData ->
                pagingData
                    .map { subredditMapper.dataToEntity((it as AboutChild).data) }
                    .filter { user.contentPreferences.showNsfw || !it.over18 }
            }
            .flowOn(defaultDispatcher)
    }

    private fun getUsers(
        data: Data.Fetch,
        user: Data.User
    ): Flow<PagingData<User>> {
        return repository.searchUser(data.query, data.sorting)
            .map { pagingData ->
                pagingData
                    .map { userMapper.dataToEntity((it as AboutUserChild).data) }
                    .filter { user.contentPreferences.showNsfw || !it.over18 }
            }
            .flowOn(defaultDispatcher)
    }

    fun setSorting(sorting: Sorting) {
        _sorting.updateValue(sorting)
    }

    fun setQuery(query: String) {
        _query.updateValue(query)
        // The submitted query's RESULTS are the suggestion — retire the
        // dropdown so it never duplicates the screen behind it (2.5.128).
        _suggestions.value = Suggestions.EMPTY
        // A search is an explicit act: even an UNCHANGED term must refetch (the
        // user may have switched VPN country, so the same query now maps to a
        // different geo-localized result set). The StateFlow above would otherwise
        // conflate it away — see _searchGeneration.
        _searchGeneration.updateValue(_searchGeneration.value + 1L)
    }

    companion object {
        private val DEFAULT_SORTING = Sorting(Sort.RELEVANCE, TimeSorting.ALL)

        // ViewPager2 page positions (SearchFragment.initViewPager order).
        const val TAB_POST = 0
        const val TAB_SUBREDDIT = 1
        const val TAB_USER = 2
    }
}
