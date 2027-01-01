package com.cosmos.unreddit.ui.subreddit

import android.app.Activity
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import com.cosmos.unreddit.R
import com.cosmos.unreddit.databinding.LayoutSubredditAboutBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SubredditSubscribeButtonTest {

    @Test
    fun visibleUnsubscribeButtonReceivesTouchBeforeAboutLoads() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val context = ContextThemeWrapper(activity, R.style.AppTheme)
        val parent = FrameLayout(context)
        activity.setContentView(parent)
        val binding = LayoutSubredditAboutBinding.inflate(LayoutInflater.from(context), parent, false)
        parent.addView(
            binding.root,
            FrameLayout.LayoutParams(1080, 1920)
        )
        val button = binding.subredditSubscribeButton
        button.visibility = View.VISIBLE
        button.text = "Unsubscribe"
        assertTrue("the visible unsubscribe button must be enabled before about loads", button.isEnabled)
        var clicks = 0
        button.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                view.performClick()
            }
            true
        }
        button.setOnClickListener { clicks++ }
        parent.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
        )
        parent.layout(0, 0, 1080, 1920)
        val location = IntArray(2)
        button.getLocationInWindow(location)
        val x = location[0] + button.width / 2
        val y = location[1] + button.height / 2
        val downTime = System.currentTimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), 0)
        val up = MotionEvent.obtain(downTime, downTime + 16, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), 0)
        parent.dispatchTouchEvent(down)
        parent.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
        assertEquals("the touch must reach the visible unsubscribe button", 1, clicks)
    }
}
