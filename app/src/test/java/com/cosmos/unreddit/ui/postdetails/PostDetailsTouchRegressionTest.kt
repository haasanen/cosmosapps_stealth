package com.cosmos.unreddit.ui.postdetails

import android.app.Activity
import android.graphics.Color
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.cosmos.unreddit.R
import com.cosmos.unreddit.ui.common.ElasticDragDismissFrameLayout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PostDetailsTouchRegressionTest {

    @Test
    fun titleTapDoesNotReachListUnderDetailOverlay() {
        val fixture = DetailOverlayFixture()

        fixture.tap(fixture.title)

        assertEquals("the list underneath the detail overlay received the tap", 0, fixture.underlyingClicks)
    }

    @Test
    fun detailOverlayHasNoPressedRipple() {
        val fixture = DetailOverlayFixture()

        assertEquals(
            "the full-screen detail overlay must not paint a theme-colored pressed ripple",
            Color.TRANSPARENT,
            fixture.overlayRippleColor
        )
    }

    @Test
    fun detailControlStillReceivesTap() {
        val fixture = DetailOverlayFixture()
        fixture.image.visibility = View.VISIBLE
        fixture.image.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                view.performClick()
            }
            true
        }
        fixture.image.setOnClickListener { fixture.detailClicks++ }
        fixture.layout()

        fixture.tap(fixture.image)

        assertEquals(1, fixture.detailClicks)
        assertEquals(0, fixture.underlyingClicks)
    }

    private class DetailOverlayFixture {
        private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        private val context = ContextThemeWrapper(activity, R.style.AppTheme)
        private val parent = FrameLayout(context)
        private val overlay: ElasticDragDismissFrameLayout
        val title: TextView
        val image: View

        var underlyingClicks = 0
        var detailClicks = 0

        val overlayRippleColor: Int
            get() = overlay.rippleColor.defaultColor

        init {
            activity.setContentView(parent)
            val underlying = View(context).apply {
                setOnTouchListener { view, event ->
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        view.performClick()
                    }
                    true
                }
                setOnClickListener { underlyingClicks++ }
            }
            parent.addView(underlying, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))

            overlay = LayoutInflater.from(context).inflate(
                R.layout.fragment_post_details,
                parent,
                false
            ) as ElasticDragDismissFrameLayout
            // Isolate the overlay's touch dispatch from PullToRefreshLayout, which
            // has its own independent gesture handling in the full screen.
            overlay.findViewById<View>(R.id.pull_refresh)?.let {
                (it.parent as ViewGroup).removeView(it)
            }
            val header = LayoutInflater.from(context).inflate(
                R.layout.item_post_header,
                overlay,
                false
            )
            overlay.addView(header, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))
            parent.addView(overlay, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))

            title = overlay.findViewById<TextView>(R.id.text_post_title)
                ?: error("detail title was not inflated")
            title.text = "Open post title"
            image = overlay.findViewById<View>(R.id.image_post)
                ?: error("detail image was not inflated")
            layout()
        }

        fun layout() {
            val width = 1080
            val height = 1920
            parent.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            parent.layout(0, 0, width, height)
        }

        fun tap(view: View) {
            val location = IntArray(2)
            view.getLocationInWindow(location)
            val x = location[0] + view.width / 2
            val y = location[1] + view.height / 2
            val downTime = System.currentTimeMillis()
            val down = MotionEvent.obtain(
                downTime, downTime, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), 0
            )
            val up = MotionEvent.obtain(
                downTime, downTime + 16, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), 0
            )
            // The test listeners performClick on ACTION_UP because Robolectric
            // does not synthesize View's pressed-state click for these events.
            parent.dispatchTouchEvent(down)
            parent.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
        }
    }
}
