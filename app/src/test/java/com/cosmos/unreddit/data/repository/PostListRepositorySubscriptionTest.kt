package com.cosmos.unreddit.data.repository

import androidx.room.Room
import com.cosmos.unreddit.data.local.RedditDatabase
import com.cosmos.unreddit.data.remote.api.reddit.source.CurrentSource
import com.cosmos.unreddit.data.remote.api.reddit.source.RedditOfficialSource
import com.cosmos.unreddit.di.NetworkModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PostListRepositorySubscriptionTest {

    @Test
    fun duplicateSubscribeIsIdempotent() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val database = Room.inMemoryDatabaseBuilder(context, RedditDatabase::class.java)
            .addCallback(RedditDatabase.Callback())
            .build()
        try {
            val officialSource = RedditOfficialSource(
                OkHttpClient(),
                NetworkModule.provideRedditMoshi(),
                Dispatchers.Default
            )
            val repository = PostListRepository(
                CurrentSource(officialSource),
                database,
                Dispatchers.Default,
                Dispatchers.Default
            )

            repository.subscribe("Android", 1, "old-icon")
            repository.subscribe("Android", 1, "new-icon")

            val subscriptions = database.subscriptionDao()
                .getSubscriptionsFromProfile(1)
                .first()
            assertEquals(1, subscriptions.size)
            assertEquals("new-icon", subscriptions.single().icon)
        } finally {
            database.close()
        }
    }
}
