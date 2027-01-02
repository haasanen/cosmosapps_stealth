package com.cosmos.unreddit.ui.subreddit

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room.Room
import com.cosmos.unreddit.data.local.RedditDatabase
import com.cosmos.unreddit.data.local.mapper.PostMapper2
import com.cosmos.unreddit.data.local.mapper.SubredditMapper2
import com.cosmos.unreddit.data.model.RedditText
import com.cosmos.unreddit.data.model.Resource
import com.cosmos.unreddit.data.model.db.SubredditEntity
import com.cosmos.unreddit.data.remote.api.reddit.source.CurrentSource
import com.cosmos.unreddit.data.remote.api.reddit.source.RedditOfficialSource
import com.cosmos.unreddit.data.repository.PostListRepository
import com.cosmos.unreddit.data.repository.PreferencesRepository
import com.cosmos.unreddit.di.NetworkModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SubredditUnsubscribeRegressionTest {

    @Test
    fun subscriptionToggleUsesCanonicalNameInsteadOfDecorativeDisplayName() = runBlocking {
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
            val preferencesRepository = PreferencesRepository(TestDataStore(), database)
            val viewModel = SubredditViewModel(
                repository,
                preferencesRepository,
                PostMapper2(Dispatchers.Default),
                SubredditMapper2(Dispatchers.Default),
                Dispatchers.Default
            )
            viewModel.setSubreddit("Piracy")
            setAbout(
                viewModel,
                SubredditEntity(
                    wikiEnabled = false,
                    displayName = "PIRACY: SAIL THE HIGH SEAS",
                    header = null,
                    title = "Piracy",
                    primaryColor = 0,
                    activeUserCount = null,
                    icon = null,
                    subscribers = null,
                    quarantine = false,
                    publicDescription = RedditText(),
                    keyColor = 0,
                    backgroundColor = 0,
                    over18 = false,
                    description = RedditText(),
                    url = "/r/Piracy/",
                    created = 0
                )
            )

            repository.subscribe("Piracy", 1)
            val subscriptionName = SubredditViewModel::class.java
                .getDeclaredMethod("getSubredditName")
                .apply { isAccessible = true }
                .invoke(viewModel) as String
            repository.unsubscribe(subscriptionName, 1)

            val remaining = database.subscriptionDao()
                .getSubscriptionsFromProfile(1)
                .first()
            assertTrue(
                "unsubscribe used '$subscriptionName' and left ${remaining.map { it.name }}",
                remaining.isEmpty()
            )

            repository.subscribe(subscriptionName, 1)
            val subscribed = database.subscriptionDao()
                .getSubscriptionsFromProfile(1)
                .first()
            assertEquals(listOf("Piracy"), subscribed.map { it.name })
        } finally {
            database.close()
        }
    }

    private fun setAbout(viewModel: SubredditViewModel, entity: SubredditEntity) {
        val field = SubredditViewModel::class.java.getDeclaredField("_about")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val about = field.get(viewModel) as MutableStateFlow<Resource<SubredditEntity>>
        about.value = Resource.Success(entity)
    }

    private class TestDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow<Preferences>(emptyPreferences())
        override val data: Flow<Preferences> = state

        override suspend fun updateData(
            transform: suspend (Preferences) -> Preferences
        ): Preferences {
            val updated = transform(state.value)
            state.value = updated
            return updated
        }
    }
}
