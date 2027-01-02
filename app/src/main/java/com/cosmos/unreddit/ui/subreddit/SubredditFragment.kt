package com.cosmos.unreddit.ui.subreddit

import android.content.DialogInterface
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.appcompat.widget.PopupMenu
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.navigation.fragment.navArgs
import androidx.paging.LoadState
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.cosmos.unreddit.R
import com.cosmos.unreddit.UiViewModel
import com.cosmos.unreddit.data.model.Resource
import com.cosmos.unreddit.data.model.db.PostEntity
import com.cosmos.unreddit.data.model.db.SubredditEntity
import com.cosmos.unreddit.data.repository.PostListRepository
import com.cosmos.unreddit.databinding.FragmentSubredditBinding
import com.cosmos.unreddit.databinding.LayoutSubredditAboutBinding
import com.cosmos.unreddit.databinding.LayoutSubredditContentBinding
import com.cosmos.unreddit.ui.base.BaseFragment
import com.cosmos.unreddit.ui.common.widget.PullToRefreshLayout
import com.cosmos.unreddit.ui.common.widget.PullToRefreshView
import com.cosmos.unreddit.ui.loadstate.NetworkLoadStateAdapter
import com.cosmos.unreddit.ui.postlist.FeedDebug
import com.cosmos.unreddit.ui.postlist.PostListAdapter
import com.cosmos.unreddit.ui.postmenu.PostMenuFragment
import com.cosmos.unreddit.ui.sort.SortFragment
import com.cosmos.unreddit.util.DateUtil
import com.cosmos.unreddit.util.extension.addLoadStateListener
import com.cosmos.unreddit.util.extension.applyWindowInsets
import com.cosmos.unreddit.util.extension.betterSmoothScrollToPosition
import com.cosmos.unreddit.util.extension.clearSortingListener
import com.cosmos.unreddit.util.extension.clearWindowInsetsListener
import com.cosmos.unreddit.util.extension.launchRepeat
import com.cosmos.unreddit.util.extension.loadSubredditIcon
import com.cosmos.unreddit.util.extension.onRefreshFromNetwork
import com.cosmos.unreddit.util.extension.setSortingListener
import com.cosmos.unreddit.util.extension.toPixels
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class SubredditFragment : BaseFragment(), PopupMenu.OnMenuItemClickListener,
    PullToRefreshLayout.OnRefreshListener {

    private var _binding: FragmentSubredditBinding? = null
    private val binding get() = _binding!!

    private var _bindingContent: LayoutSubredditContentBinding? = null
    private val bindingContent get() = _bindingContent!!

    private var _bindingAbout: LayoutSubredditAboutBinding? = null
    private val bindingAbout get() = _bindingAbout!!

    override val viewModel: SubredditViewModel by viewModels()

    private val uiViewModel: UiViewModel by activityViewModels()

    /**
     * Hides the bottom navigation while scrolling down and shows it again once
     * the list top is back in view — mirroring the home feed's appbar-offset
     * behavior. The subreddit header is a MotionLayout (no AppBarLayout), so
     * both its progress and the post list's position drive the signal:
     * visible only when the header is fully expanded AND the list is at top.
     */
    private var navigationVisible = true

    private fun updateNavigationVisibility(
        recyclerView: RecyclerView,
        headerProgress: Float
    ) {
        val visible = headerProgress <= HEADER_COLLAPSE_THRESHOLD &&
            !recyclerView.canScrollVertically(-1)
        if (visible != navigationVisible) {
            navigationVisible = visible
            uiViewModel.setNavigationVisibility(visible)
        }
    }

    private val navigationScrollListener =
        object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                updateNavigationVisibility(
                    recyclerView,
                    bindingContent.layoutRoot.progress
                )
            }
        }

    private val args: SubredditFragmentArgs by navArgs()

    private lateinit var postListAdapter: PostListAdapter

    /**
     * Hides the bottom nav while the header is collapsed / the list is scrolled
     * down (see [updateNavigationVisibility]). Registered on the header's
     * ViewTreeObserver, which can outlive the fragment's view: after
     * onDestroyView has nulled the bindings, a frame dispatched before the
     * observer drops the listener NPEs on [bindingContent] (crash on back,
     * 2.5.83: SubredditFragment$$ExternalSyntheticLambda1.onDraw). Removed in
     * onDestroyView; the listener also null-checks defensively, so a late
     * dispatch can never crash.
     */
    private val navigationDrawListener = ViewTreeObserver.OnDrawListener {
        val content = _bindingContent ?: return@OnDrawListener
        updateNavigationVisibility(content.listPost, content.layoutRoot.progress)
    }

    // Last known refresh state of the feed, so retry() can tell whether the
    // post list actually failed (paging 3.1.1 exposes loadStateFlow as a plain
    // Flow, so there is no .value to read).
    private var feedRefreshState: LoadState = LoadState.NotLoading(endOfPaginationReached = false)

    private var isSubscribeEnabled: Boolean
        get() = bindingAbout.subredditSubscribeButton.isEnabled
        set(value) {
            bindingAbout.subredditSubscribeButton.isEnabled = value
        }

    @Inject
    lateinit var repository: PostListRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel.setSubreddit(args.subreddit.removeSuffix("/"))
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSubredditBinding.inflate(inflater, container, false)
        _bindingContent = binding.subredditContent
        _bindingAbout = binding.subredditAbout
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        bindingContent.root.applyWindowInsets(left = false, right = false, bottom = false)

        initResultListener()
        initAppBar()
        initRecyclerView()
        initDrawer()
        bindViewModel()
        bindingAbout.subredditSubscribeButton.setOnClickListener {
            FeedDebug.log("TEMP_UNSUBSCRIBE_DIAG click subreddit=${viewModel.subreddit.value} enabled=${bindingAbout.subredditSubscribeButton.isEnabled} text=${bindingAbout.subredditSubscribeButton.text} subscribed=${viewModel.isSubscribed.value}")
            android.widget.Toast.makeText(
                requireContext(),
                "TEMP unsubscribe diag: ${viewModel.subreddit.value}; subscribed=${viewModel.isSubscribed.value}",
                android.widget.Toast.LENGTH_LONG
            ).show()
            toggleSubscription()
        }
        bindingContent.loadingState.infoRetry.setActionClickListener { retry() }

        viewModel.contentLayoutProgress?.let { bindingContent.layoutRoot.progress = it }
        viewModel.drawerContentLayoutProgress?.let { binding.drawerContent.progress = it }
    }

    override fun applyInsets(view: View) {
        ViewCompat.setOnApplyWindowInsetsListener(view) { rootView, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())

            binding.subredditAbout.subredditName.run {
                updatePadding(
                    paddingLeft,
                    insets.top,
                    paddingRight,
                    paddingBottom
                )
            }

            rootView.clearWindowInsetsListener()

            windowInsets
        }
    }

    private fun bindViewModel() {
        launchRepeat(Lifecycle.State.STARTED) {
            launch {
                viewModel.contentPreferences.collect {
                    postListAdapter.contentPreferences = it
                }
            }

            launch {
                viewModel.searchData.collect {
                    bindingContent.loadingState.infoRetry.hide()
                }
            }

            launch {
                viewModel.subreddit.collect { subreddit ->
                    subreddit.takeIf { it.isNotBlank() }?.let {
                        viewModel.loadSubredditInfo(false)
                    }
                }
            }

            launch {
                viewModel.sorting.collect {
                    bindingContent.sortIcon.setSorting(it)
                }
            }

            launch {
                viewModel.postDataFlow.collectLatest {
                    postListAdapter.submitData(it)
                }
            }

            launch {
                viewModel.about.collect {
                    when (it) {
                        is Resource.Success -> bindInfo(it.data)
                        is Resource.Error -> handleError(it.code)
                        is Resource.Loading -> {
                            // ignore
                        }
                    }
                }
            }

            launch {
                viewModel.isSubscribed.collect { isSubscribed ->
                    with(bindingAbout.subredditSubscribeButton) {
                        visibility = View.VISIBLE
                        text = if (isSubscribed) {
                            getString(R.string.subreddit_button_unsubscribe)
                        } else {
                            getString(R.string.subreddit_button_subscribe)
                        }
                    }
                }
            }

            launch {
                viewModel.isDescriptionCollapsed.collect { isCollapsed ->
                    // TODO: Animate layout changes
                    val maxHeight = if (isCollapsed) {
                        requireContext().toPixels(DESCRIPTION_MAX_HEIGHT).toInt()
                    } else {
                        Integer.MAX_VALUE
                    }
                    ConstraintSet().apply {
                        clone(bindingAbout.layoutRoot)
                        constrainMaxHeight(R.id.subreddit_public_description, maxHeight)
                        applyTo(bindingAbout.layoutRoot)
                    }
                }
            }

            launch {
                viewModel.lastRefresh.collect {
                    val time = getString(R.string.last_refresh, DateUtil.getLocalizedTime(it))
                    (binding.subredditContent.pullRefresh.refreshView as? PullToRefreshView)
                        ?.setLastRefresh(time)
                }
            }
        }
    }

    private fun initRecyclerView() {
        postListAdapter = PostListAdapter(repository, this, this).apply {
            addLoadStateListener(
                bindingContent.listPost,
                bindingContent.loadingState,
                bindingContent.pullRefresh
            ) {
                showRetryBar()
            }
            addLoadStateListener { feedRefreshState = it.source.refresh }
        }
        bindingContent.listPost.apply {
            applyWindowInsets(left = false, top = false, right = false)
            layoutManager = LinearLayoutManager(requireContext())
            addOnScrollListener(navigationScrollListener)
            adapter = postListAdapter.withLoadStateHeaderAndFooter(
                header = NetworkLoadStateAdapter { postListAdapter.retry() },
                footer = NetworkLoadStateAdapter { postListAdapter.retry() }
            )
        }

        // The collapsing header drives the bottom-nav visibility too (the home
        // feed gets this from an AppBarLayout offset; here the header is a
        // MotionLayout, which exposes no progress-change callback in this
        // constraintlayout version). The header collapse is driven by the
        // list scroll, so any redraw of the header during a drag is exactly
        // when the visibility state can change.
        //
        // The listener MUST be removed in onDestroyView: the ViewTreeObserver
        // is owned by the View and outlives the fragment, so without removal it
        // keeps firing on post-death frames and NPEs on _bindingContent (crash
        // on back, 2.5.83).
        bindingContent.layoutRoot.viewTreeObserver.addOnDrawListener(navigationDrawListener)

        bindingContent.pullRefresh.setOnRefreshListener(this)

        launchRepeat(Lifecycle.State.STARTED) {
            postListAdapter.onRefreshFromNetwork {
                scrollToTop()
            }
        }
    }

    private fun initDrawer() {
        with(binding.drawerLayout) {
            setScrimColor(Color.TRANSPARENT)
            drawerElevation = 0F
        }
        bindingAbout.subredditPublicDescription.setOnClickListener {
            viewModel.toggleDescriptionCollapsed()
        }
    }

    private fun initAppBar() {
        with(bindingContent) {
            sortCard.setOnClickListener { showSortDialog() }
            backCard.setOnClickListener { onBackPressed() }
            moreCard.setOnClickListener { showMenu() }
            subredditName.setOnClickListener { scrollToTop() }
            subredditImage.setOnClickListener { scrollToTop() }
        }
    }

    private fun initResultListener() {
        setSortingListener { sorting -> sorting?.let { viewModel.setSorting(it) } }
    }

    private fun bindInfo(about: SubredditEntity) {
        viewModel.isSubredditReachable = true
        with(about) {
            bindingContent.subreddit = this
            bindingAbout.subreddit = this

            bindingContent.subredditImage.loadSubredditIcon(icon)

            if (publicDescription.isNotEmpty()) {
                bindingAbout.subredditPublicDescription.apply {
                    setText(publicDescription)
                    setOnLinkClickListener(this@SubredditFragment)
                }
            } else {
                bindingAbout.subredditPublicDescription.visibility = View.GONE
            }

            if (description.isNotEmpty()) {
                bindingAbout.subredditDescription.apply {
                    setText(description)
                    setOnLinkClickListener(this@SubredditFragment)
                }
            }

            isSubscribeEnabled = true
        }
    }

    private fun handleError(code: Int?) {
        isSubscribeEnabled = true
        when (code) {
            403 -> {
                viewModel.isSubredditReachable = false
                showUnauthorizedDialog()
            }
            404 -> {
                viewModel.isSubredditReachable = false
                showNotFoundDialog()
            }
            else -> showRetryBar()
        }
    }

    private fun retry() {
        if (viewModel.about.value is Resource.Error) {
            viewModel.loadSubredditInfo(true)
        }

        // Only retry the feed when the feed actually failed. The retry bar
        // also shows for a failed subreddit-info load; blindly retrying the
        // posts then re-fetched a healthy feed for nothing.
        // (paging 3.1.1 exposes loadStateFlow as a Flow, not a StateFlow, so
        // the state is tracked via the load-state listener above.)
        if (feedRefreshState is LoadState.Error) {
            postListAdapter.retry()
        }
    }

    private fun showRetryBar() {
        if (!bindingContent.loadingState.infoRetry.isVisible) {
            bindingContent.loadingState.infoRetry.show()
        }
    }

    private fun scrollToTop() {
        bindingContent.listPost.betterSmoothScrollToPosition(0)
    }

    private fun showSearchFragment() {
        navigate(
            SubredditFragmentDirections.openSearch(
                viewModel.subreddit.value,
                viewModel.about.value.dataValue?.icon
            )
        )
    }

    private fun showSortDialog() {
        SortFragment.show(childFragmentManager, viewModel.sorting.value)
    }

    private fun showNotFoundDialog() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_subreddit_not_found_title)
            .setMessage(R.string.dialog_subreddit_not_found_body)
            .setPositiveButton(R.string.dialog_ok) { dialog, _ -> dialog.handleUserAcknowledgement() }
            .setCancelable(false)
            .show()
    }

    private fun showUnauthorizedDialog() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_subreddit_unauthorized_title)
            .setMessage(R.string.dialog_subreddit_unauthorized_body)
            .setPositiveButton(R.string.dialog_ok) { dialog, _ -> dialog.handleUserAcknowledgement() }
            .setCancelable(false)
            .show()
    }

    private fun toggleSubscription() {
        FeedDebug.log("TEMP_UNSUBSCRIBE_DIAG fragment-toggle reachable=${viewModel.isSubredditReachable} enabled=${bindingAbout.subredditSubscribeButton.isEnabled}")
        if (!viewModel.isSubredditReachable) {
            isSubscribeEnabled = false
        }
        viewModel.toggleSubscription()
    }

    private fun showMenu() {
        PopupMenu(requireContext(), binding.subredditContent.moreCard)
            .apply {
                menuInflater.inflate(R.menu.subreddit_menu, this.menu)
                setOnMenuItemClickListener(this@SubredditFragment)
            }
            .show()
    }

    private fun openDrawer() {
        binding.drawerLayout.openDrawer(GravityCompat.END)
    }

    private fun DialogInterface.handleUserAcknowledgement() {
        if (viewModel.isSubscribed.value) {
            // Allow the user to unsubscribe
            dismiss()
        } else {
            onBackPressed()
        }
    }

    override fun onMenuItemClick(menuItem: MenuItem): Boolean {
        when (menuItem.itemId) {
            R.id.search -> showSearchFragment()
            R.id.sidebar -> openDrawer()
            else -> {
                return false
            }
        }
        return true
    }

    override fun onRefresh() {
        postListAdapter.refresh()
    }

    override fun onBackPressed() {
        if (binding.drawerLayout.isDrawerOpen(GravityCompat.END)) {
            binding.drawerLayout.closeDrawer(GravityCompat.END)
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()

        // Remove the nav-visibility draw listener BEFORE nulling the bindings:
        // the ViewTreeObserver outlives the fragment, and a frame can still
        // dispatch it during the back transition (see navigationDrawListener).
        if (_bindingContent != null) {
            val vto = _bindingContent!!.layoutRoot.viewTreeObserver
            if (vto.isAlive) {
                vto.removeOnDrawListener(navigationDrawListener)
            }
        }

        (binding.subredditContent.pullRefresh.refreshView as? PullToRefreshLayout.RefreshCallback)
            ?.reset()

        // Save progress of MotionLayout to restore it in case of fragment recreation
        // currentState is not always properly updated
        viewModel.contentLayoutProgress = bindingContent.layoutRoot.progress
        viewModel.drawerContentLayoutProgress = binding.drawerContent.progress

        clearSortingListener()

        _binding = null
        _bindingContent = null
        _bindingAbout = null
    }

    override fun onLongClick(post: PostEntity) {
        PostMenuFragment.show(parentFragmentManager, post, PostMenuFragment.MenuType.SUBREDDIT)
    }

    override fun onMenuClick(post: PostEntity) {
        PostMenuFragment.show(parentFragmentManager, post, PostMenuFragment.MenuType.SUBREDDIT)
    }

    companion object {
        private const val DESCRIPTION_MAX_HEIGHT = 200F
        /** MotionLayout progress below which the subreddit header is expanded. */
        private const val HEADER_COLLAPSE_THRESHOLD = 0.001F
    }
}
