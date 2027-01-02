package com.cosmos.unreddit.ui.postdetails

import android.app.Activity
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.FrameLayout
import com.cosmos.unreddit.R
import com.cosmos.unreddit.data.model.MediaType
import com.cosmos.unreddit.data.model.PostType
import com.cosmos.unreddit.data.model.PosterType
import com.cosmos.unreddit.data.model.Sort
import com.cosmos.unreddit.data.model.Sorting
import com.cosmos.unreddit.data.model.db.PostEntity
import com.cosmos.unreddit.data.model.preferences.ContentPreferences
import com.cosmos.unreddit.data.remote.api.reddit.model.Crosspost
import com.cosmos.unreddit.ui.postlist.PostListAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PostAdapterCrosspostRegressionTest {

    @Test
    fun `payload rebind moves the crosspost click to the new target`() {
        val fixture = Fixture()
        fixture.holder.bind(fixture.entity("outer-a").copy(crosspost = fixture.entity("target-a")))

        fixture.holder.update(fixture.entity("outer-b").copy(crosspost = fixture.entity("target-b")))
        fixture.crosspostRoot.performClick()

        assertEquals(listOf("target-b"), fixture.clickedPostIds)
    }

    @Test
    fun `payload rebind clears a stale crosspost listener`() {
        val fixture = Fixture()
        fixture.holder.bind(fixture.entity("outer-a").copy(crosspost = fixture.entity("target-a")))

        fixture.holder.update(fixture.entity("plain"))

        assertFalse(fixture.crosspostRoot.hasOnClickListeners())
        assertEquals(View.GONE, fixture.crosspostRoot.visibility)
    }

    @Test
    fun `metadata-only crosspost cannot inherit the previous full target`() {
        val fixture = Fixture()
        fixture.holder.bind(fixture.entity("outer-a").copy(crosspost = fixture.entity("target-a")))

        fixture.holder.update(
            fixture.entity("outer-scrap").copy(
                crosspostScrap = Crosspost("author", "r/subreddit", "scrap title", null)
            )
        )

        assertFalse(fixture.crosspostRoot.hasOnClickListeners())
        assertEquals(View.VISIBLE, fixture.crosspostRoot.visibility)
    }

    private class Fixture {
        private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        private val context = ContextThemeWrapper(activity, R.style.AppTheme)
        private val parent = FrameLayout(context)
        val clickedPostIds = mutableListOf<String>()

        private val listener = object : PostListAdapter.PostClickListener {
            override fun onClick(post: PostEntity) {
                clickedPostIds += post.id
            }

            override fun onLongClick(post: PostEntity) = Unit
            override fun onMenuClick(post: PostEntity) = Unit
            override fun onImageClick(post: PostEntity) = Unit
            override fun onVideoClick(post: PostEntity) = Unit
            override fun onLinkClick(post: PostEntity) = Unit
            override fun onSaveClick(post: PostEntity) = Unit
        }

        private val adapter = PostAdapter(
            ContentPreferences(
                showNsfw = false,
                showNsfwPreview = false,
                showSpoilerPreview = false,
                autoplayPreviews = false
            ),
            listener
        )

        val holder = adapter.onCreateViewHolder(parent, 0)
        val crosspostRoot: View = holder.itemView.findViewById(R.id.include_crosspost)

        fun entity(id: String): PostEntity = PostEntity(
            id = id,
            subreddit = "test",
            title = id,
            ratio = 100,
            totalAwards = 0,
            isOC = false,
            score = "1",
            type = PostType.TEXT,
            domain = "",
            isSelf = true,
            selfTextHtml = null,
            suggestedSorting = Sorting(Sort.HOT),
            isOver18 = false,
            preview = null,
            isSpoiler = false,
            isArchived = false,
            isLocked = false,
            posterType = PosterType.REGULAR,
            author = "author",
            commentsNumber = "0",
            permalink = "/r/test/comments/$id",
            isStickied = false,
            url = "",
            created = 0L,
            mediaType = MediaType.NO_MEDIA,
            mediaUrl = ""
        )
    }
}
