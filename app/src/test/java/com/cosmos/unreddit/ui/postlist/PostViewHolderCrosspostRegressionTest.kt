package com.cosmos.unreddit.ui.postlist

import android.app.Activity
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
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
import com.cosmos.unreddit.databinding.ItemPostTextBinding
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PostViewHolderCrosspostRegressionTest {

    private val preferences = ContentPreferences(
        showNsfw = false,
        showNsfwPreview = false,
        showSpoilerPreview = false,
        autoplayPreviews = false
    )

    @Test
    fun `payload update replaces crosspost metadata`() {
        val fixture = Fixture()
        fixture.holder.bind(
            fixture.entity("outer-a").copy(crosspost = fixture.entity("target-a")),
            preferences
        )

        fixture.holder.update(
            fixture.entity("outer-b").copy(crosspost = fixture.entity("target-b"))
        )

        assertEquals("r/target-b", fixture.binding.includePostInfo.textCrosspostSubreddit.text)
        assertEquals("author-target-b", fixture.binding.includePostInfo.textCrosspostAuthor.text)
    }

    @Test
    fun `payload update hides crosspost metadata for an ordinary post`() {
        val fixture = Fixture()
        fixture.holder.bind(
            fixture.entity("outer-a").copy(crosspost = fixture.entity("target-a")),
            preferences
        )

        fixture.holder.update(fixture.entity("plain"))

        assertEquals(View.GONE, fixture.binding.includePostInfo.groupCrosspost.visibility)
    }

    private class Fixture {
        private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        private val context = ContextThemeWrapper(activity, R.style.AppTheme)
        private val parent = FrameLayout(context)
        val binding = ItemPostTextBinding.inflate(LayoutInflater.from(context), parent, false)
        val holder = TestPostViewHolder(binding, object : PostListAdapter.Listener {
            override fun onClick(position: Int, isLong: Boolean) = Unit
            override fun onMediaClick(position: Int) = Unit
            override fun onMenuClick(position: Int) = Unit
            override fun onSaveClick(position: Int) = Unit
        })

        fun entity(id: String): PostEntity = PostEntity(
            id = id,
            subreddit = if (id.startsWith("target-")) "r/$id" else "test",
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
            author = "author-$id",
            commentsNumber = "0",
            permalink = "/r/test/comments/$id",
            isStickied = false,
            url = "",
            created = 0L,
            mediaType = MediaType.NO_MEDIA,
            mediaUrl = ""
        )
    }

    private class TestPostViewHolder(
        binding: ItemPostTextBinding,
        listener: PostListAdapter.Listener
    ) : PostViewHolder(
        binding.root,
        binding.includePostInfo,
        binding.includePostMetrics,
        binding.includePostFlairs,
        listener
    )
}
