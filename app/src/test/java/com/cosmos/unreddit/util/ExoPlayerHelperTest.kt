package com.cosmos.unreddit.util

import android.content.ContextWrapper
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExoPlayerHelperTest {

    @Test
    fun concurrentHelpersDoNotShareALockedCacheFolder() {
        val application = RuntimeEnvironment.getApplication()
        val cacheRoot = File(
            application.cacheDir,
            "exo-player-helper-test-${System.nanoTime()}"
        ).apply { mkdirs() }
        val context = object : ContextWrapper(application) {
            override fun getCacheDir(): File = cacheRoot
        }
        var first: ExoPlayerHelper? = null
        var second: ExoPlayerHelper? = null
        try {
            first = ExoPlayerHelper(context)
            second = ExoPlayerHelper(context)
            assertTrue(first !== second)
        } finally {
            second?.clearCache()
            first?.clearCache()
            cacheRoot.deleteRecursively()
        }
    }
}
