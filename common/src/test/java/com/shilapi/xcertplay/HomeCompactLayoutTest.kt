package com.shilapi.xcertplay

import android.content.Intent
import android.graphics.Rect
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayController
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class HomeCompactLayoutTest {
    @Config(qualifiers = "en-w891dp-h400dp-land", shadows = [LocalOnlyUiBootstrapShadow::class])
    @Test fun connectedPhoneKeepsOpenAndDisconnectFullyVisibleAndRestoresPickerAfterStopping() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        DiPlayPreferences.savePhone(context, "00:11:22:33:44:55", "Test iPhone")
        AirPlayPersistence.saveWirelessEnabled(context, true)
        val session = mock(CarPlayController::class.java)
        val sink = mock(AndroidMediaSink::class.java)
        CarPlayBackgroundSession.store(session, sink, 891, 400, Any(),
            CarPlaySessionDisplay(891, 400, Surface.ROTATION_90, false, false, 891, 400)) {}
        CarPlayBackgroundSession.active = true
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java,
            Intent(context, DiPlayActivity::class.java).putExtra("page", "home")).setup().visible()
        val screen = controller.get()
        try {
            val root = screen.window.decorView
            fun layout() {
                val density = screen.resources.displayMetrics.density
                root.measure(View.MeasureSpec.makeMeasureSpec((891 * density).toInt(), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec((400 * density).toInt(), View.MeasureSpec.EXACTLY))
                root.layout(0, 0, root.measuredWidth, root.measuredHeight)
            }
            fun button(text: String): Button {
                val buttons = descendants(root).filterIsInstance<Button>().toList()
                // SettingButton styles the selected phone with spans; compare its visible text.
                return buttons.singleOrNull { it.text.toString() == text }
                    ?: throw AssertionError("Expected one button '$text'; found: ${buttons.map { it.text.toString() }}")
            }
            layout()
            val open = button(screen.getString(R.string.open_carplay))
            val disconnect = button(screen.getString(R.string.disconnect))
            val picker = button(screen.getString(R.string.choose_iphone_prefix) + "Test iPhone")
            assertEquals(View.GONE, picker.visibility)
            assertTrue(descendants(root).filterIsInstance<TextView>().any { it.text == "Test iPhone" && it.isShown })
            assertEquals(0, descendants(root).filterIsInstance<ScrollView>().single().scrollY)
            for (action in listOf(open, disconnect)) {
                val visible = Rect()
                assertTrue(action.getGlobalVisibleRect(visible))
                assertEquals("${action.text} must be fully visible", action.height, visible.height())
                assertTrue(action.height >= (52 * screen.resources.displayMetrics.density).toInt())
            }
            open.performClick()
            assertEquals(CarPlayHostActivity::class.java.name,
                shadowOf(screen).nextStartedActivity?.component?.className)

            CarPlayBackgroundSession.clear()
            ReflectionHelpers.callInstanceMethod<Unit>(screen, "refreshStatus")
            layout()
            assertEquals(View.VISIBLE, picker.visibility)
            assertEquals(View.GONE, disconnect.visibility)
            assertEquals(screen.getString(R.string.connect_phone), open.text.toString())
        } finally {
            CarPlayBackgroundSession.clear()
            controller.pause().stop().destroy()
            context.getSharedPreferences("diplay", 0).edit().clear().commit()
            context.getSharedPreferences("xcertplay_airplay", 0).edit().clear().commit()
        }
    }

    @Config(qualifiers = "en-w900dp-h400dp-land")
    @Test fun compactLandscapeKeepsWirelessAndUsbInSeparateColumns() {
        verifyCompactArrangement(landscape = true)
    }

    @Config(qualifiers = "en-w400dp-h900dp-port")
    @Test fun compactPortraitStacksWirelessBeforeUsb() {
        verifyCompactArrangement(landscape = false)
    }

    private fun verifyCompactArrangement(landscape: Boolean) {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java).setup()
        val activity = controller.get()
        val root = activity.window.decorView
        val metrics = activity.resources.displayMetrics
        val config = activity.resources.configuration
        val width = (config.screenWidthDp * metrics.density).toInt()
        val height = (config.screenHeightDp * metrics.density).toInt()
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
        fun text(id: Int) = descendants(root).filterIsInstance<TextView>()
            .single { it.text == activity.getString(id) }
        val connect = text(R.string.connect_phone)
        val usb = text(R.string.connect_with_usb)
        val connectPosition = IntArray(2).also(connect::getLocationOnScreen)
        val usbPosition = IntArray(2).also(usb::getLocationOnScreen)
        if (landscape) assertTrue(usbPosition[0] >= connectPosition[0] + connect.width)
        else assertTrue(usbPosition[1] >= connectPosition[1] + connect.height)
        assertTrue(text(R.string.car_home).visibility == View.VISIBLE)
        assertFalse(descendants(root).filterIsInstance<TextView>().any {
            it.text == activity.getString(R.string.a_familiar_drive) ||
                it.text == activity.getString(R.string.plug_your_iphone_into_a_usb_data_port_allow_carplay_when_y)
        })
        controller.pause().stop().destroy()
    }

    @Config(qualifiers = "en-w2667dp-h1333dp")
    @Test fun fullSizeMultiWindowKeepsTheFullHome() {
        assertFalse(homeIsCompact(multiWindow = true))
    }

    @Config(qualifiers = "en-w1333dp-h400dp")
    @Test fun shortWindowUsesTheCompactHome() {
        assertTrue(homeIsCompact(multiWindow = true))
    }

    @Config(qualifiers = "en-w500dp-h800dp")
    @Test fun narrowWindowUsesTheCompactHome() {
        assertTrue(homeIsCompact(multiWindow = false))
    }

    private fun homeIsCompact(multiWindow: Boolean): Boolean {
        val activity = Robolectric.buildActivity(DiPlayActivity::class.java).setup().get()
        shadowOf(activity).setInMultiWindowMode(multiWindow)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "render")
        val hero = activity.getString(R.string.a_familiar_drive)
        return descendants(activity.window.decorView).filterIsInstance<TextView>().none { it.text == hero }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
}
