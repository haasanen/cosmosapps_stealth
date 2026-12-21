package com.cosmos.unreddit.ui.search

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.core.widget.doOnTextChanged
import androidx.hilt.navigation.fragment.hiltNavGraphViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.navArgs
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.cosmos.unreddit.R
import com.cosmos.unreddit.data.remote.api.reddit.RedditCookieJar
import com.cosmos.unreddit.databinding.FragmentSearchBinding
import com.cosmos.unreddit.ui.base.BaseFragment
import com.cosmos.unreddit.ui.common.adapter.FragmentAdapter
import com.cosmos.unreddit.ui.sort.SortFragment
import com.cosmos.unreddit.util.SearchChallengePortal
import com.cosmos.unreddit.util.SearchUtil
import com.cosmos.unreddit.util.extension.clearSortingListener
import com.cosmos.unreddit.util.extension.getRecyclerView
import com.cosmos.unreddit.util.extension.launchRepeat
import com.cosmos.unreddit.util.extension.scrollToTop
import com.cosmos.unreddit.util.extension.setSortingListener
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Global reddit search, rendered NATIVELY again (2.5.115).
 *
 * History, kept honest: reddit's search pages went JS-gated (reCAPTCHA
 * "prove your humanity"); every native lane was measured blocked (2026-11/12
 * — WebView transport 403s, OkHttp 403s, JSON/RSS/login lanes closed), so
 * 2.5.110 temporarily handed search to the browser. That interim is now
 * removed: the owner ruled the flow must stay inside the app and allowed the
 * challenge screen itself ("It is OK to expose the challenge screen to the
 * user"). The search fetch therefore rides the in-app challenge when
 * reddit's gate demands it ([ChallengeSession] via [SearchChallengePortal]:
 * the user taps the checkbox once, and the cookies + paired user-agent it
 * mints power a purely native fetch+render for the next ~90 s — see
 * [SearchGate]); result taps stay native throughout. No browser ever opens.
 */
@AndroidEntryPoint
class SearchFragment : BaseFragment() {

    private var _binding: FragmentSearchBinding? = null
    private val binding get() = _binding!!

    override val viewModel: SearchViewModel by hiltNavGraphViewModels(R.id.search)

    private val args: SearchFragmentArgs by navArgs()

    @Inject
    lateinit var cookieJar: RedditCookieJar

    private val challengeHandler = SearchChallengePortal.Handler { query ->
        ChallengeSession(requireActivity(), cookieJar).solve(query)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            val query = args.query

            viewModel.setQuery(query)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSearchBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        SearchChallengePortal.install(challengeHandler)
        val query = viewModel.query.value.takeIf { it.isNotBlank() } ?: args.query

        binding.appBar.searchInput.setText(query)

        initResultListener()
        initAppBar()
        initViewPager()
        bindViewModel()

        // Search-as-you-type dropdown (2.5.128): one paced burst per typing
        // pause feeds communities + top posts under the search bar.
        initSuggestionDropdown()

        lifecycleScope.launch {
            delay(250)
            showSearchInput(false)
        }
    }

    private lateinit var suggestionAdapter: SuggestionAdapter

    private fun initSuggestionDropdown() = with(binding) {
        suggestionAdapter = SuggestionAdapter(
            onCommunityClick = { name ->
                // The auto-complete half: go straight to the community,
                // exactly like typing the rest and tapping the first result.
                viewModel.clearSuggestions()
                openSubreddit(name)
            },
            onPostClick = { post ->
                // The "possible answers" half: open the post + comments.
                viewModel.clearSuggestions()
                openRedditLink("https://www.reddit.com/r/${post.subreddit}/comments/${post.id}/")
            }
        )
        suggestionList.layoutManager = LinearLayoutManager(requireContext())
        suggestionList.adapter = suggestionAdapter
        appBar.searchInput.doOnTextChanged { text, _, _, _ ->
            viewModel.onQueryTyped(text?.toString().orEmpty())
        }
    }

    private fun bindViewModel() {
        launchRepeat(Lifecycle.State.STARTED) {
            launch {
                viewModel.query.collect { query ->
                    query.takeIf { it.isNotBlank() }?.let {
                        binding.appBar.label.text = query
                    }
                }
            }

            launch {
                viewModel.sorting.collect {
                    binding.appBar.sortIcon.setSorting(it)
                }
            }

            launch {
                // Dropdown visibility follows payload only: an empty burst
                // (lane cooling, blocked, or query==submitted) hides it, so
                // the panel never shows stale rows or a spinner (2.5.128).
                viewModel.suggestions.collect {
                    binding.suggestionList.isVisible = !it.isEmpty
                    suggestionAdapter.submitList(it.items())
                }
            }
        }
    }

    private fun initViewPager() {
        val fragments = listOf(
            FragmentAdapter.Page(R.string.tab_search_post, SearchPostFragment::class.java),
            FragmentAdapter.Page(
                R.string.tab_search_subreddit,
                SearchSubredditFragment::class.java
            ),
            FragmentAdapter.Page(R.string.tab_search_user, SearchUserFragment::class.java)
        )

        val fragmentAdapter = FragmentAdapter(this, fragments)

        binding.viewPager.apply {
            adapter = fragmentAdapter
            offscreenPageLimit = 2
            getRecyclerView()?.overScrollMode = RecyclerView.OVER_SCROLL_NEVER
        }

        binding.tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                // 2.5.125 (mimic the website): an unopened tab fetches nothing;
                // its first selection is what starts its single initial load.
                tab?.let { viewModel.markTabVisited(it.position) }
            }

            override fun onTabUnselected(tab: TabLayout.Tab?) {
                // ignore
            }

            override fun onTabReselected(tab: TabLayout.Tab?) {
                tab?.let { binding.viewPager.scrollToTop(it.position) }
            }
        })

        TabLayoutMediator(binding.tabs, binding.viewPager) { tab, position ->
            tab.setText(fragments[position].title)
        }.attach()
    }

    private fun initAppBar() {
        with(binding.appBar) {
            label.setOnClickListener { showSearchInput(true) }
            root.setOnClickListener { showSearchInput(true) }
            searchInput.apply {
                addTarget(backCard)
                addTarget(label)
                addTarget(sortCard)
                addTarget(sortIcon)
                addTarget(cancelCard)
                setSearchActionListener {
                    handleSearchAction(it)
                }
            }
            sortCard.setOnClickListener { showSortDialog() }
            backCard.setOnClickListener { onBackPressed() }
            cancelCard.setOnClickListener { showSearchInput(false) }
        }
    }

    private fun initResultListener() {
        setSortingListener { sorting -> sorting?.let { viewModel.setSorting(it) } }
    }

    private fun showSearchInput(show: Boolean) {
        binding.appBar.searchInput.apply {
            show(binding.appBar.root, show) {
                with(binding.appBar) {
                    backCard.isVisible = !show
                    label.isVisible = !show
                    sortCard.isVisible = !show
                    sortIcon.isVisible = !show
                    cancelCard.isVisible = show
                }
            }
            setSelection(text?.length ?: 0)
        }
    }

    private fun handleSearchAction(query: String) {
        val subreddit = SearchUtil.subredditShortcut(query)
        if (subreddit != null) {
            // `r/<name>` is a direct navigation, not a search: open it
            // whichever tab is active.
            openSubreddit(subreddit)
            showSearchInput(false)
        } else if (SearchUtil.isQueryValid(query)) {
            viewModel.setQuery(query)
            showSearchInput(false)
        }
    }

    private fun showSortDialog() {
        SortFragment.show(
            childFragmentManager,
            viewModel.sorting.value,
            SortFragment.SortType.SEARCH
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        SearchChallengePortal.clearIfCurrent(challengeHandler)
        clearSortingListener()
        _binding = null
    }

    companion object {
        const val TAG = "SearchFragment"
    }
}
