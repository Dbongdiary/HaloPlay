package com.shilapi.xcertplay

import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.update.UpdateAvailability
import com.shilapi.xcertplay.update.UpdateRelease
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w900dp-h600dp-land")
class UpdateHomeAvailabilityTest {
    private val application: Application = RuntimeEnvironment.getApplication()

    @After fun clear() = UpdateAvailability.clearAllForTest(application)

    // HaloPlay intentionally has no update UI, including for metadata left by an older build.
    @Test fun cachedUpdateDoesNotCreateAHomeActionOrAboutDownloadFlow() {
        val release = release()
        UpdateAvailability.save(application, release)
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java).setup()
        val activity = controller.get()
        val text = activity.getString(R.string.update_available_home)
        assertFalse(descendants(activity.window.decorView).filterIsInstance<TextView>().any { it.text == text })
        ReflectionHelpers.setField(activity, "page", "settings")
        ReflectionHelpers.setField(activity, "settingsCategory", SettingsCategory.ABOUT)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "render")
        val removedActions = setOf(
            activity.getString(R.string.update_download),
            activity.getString(R.string.update_check),
            activity.getString(R.string.settings_background_update_checks),
        )
        assertFalse(descendants(activity.window.decorView).filterIsInstance<TextView>().any {
            it.text.toString() in removedActions
        })
        controller.pause().stop().destroy()
    }

    @Config(sdk = [29], qualifiers = "en-w400dp-h900dp-port")
    @Test fun compactHomeAlsoOmitsCachedUpdateActions() {
        val release = release()
        UpdateAvailability.save(application, release)
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java).setup()
        val activity = controller.get()
        assertFalse(descendants(activity.window.decorView).filterIsInstance<TextView>().any {
            it.text == activity.getString(R.string.update_available_home)
        })
        controller.pause().stop().destroy()
    }

    @Test fun returningFromBackgroundDoesNotResurfaceCachedUpdateMetadata() {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java).setup()
        val activity = controller.get()
        val text = activity.getString(R.string.update_available_home)
        fun shown() = descendants(activity.window.decorView).filterIsInstance<TextView>().any { it.text == text }
        assertFalse(shown())

        // Simulate legacy metadata arriving while the UI is stopped; it remains unavailable.
        controller.pause().stop()
        UpdateAvailability.save(application, release())
        controller.start().resume()

        assertFalse(shown())
        controller.pause().stop().destroy()
    }

    private fun release() = UpdateRelease(
        tagName = "v99.0.0",
        apkName = "DiPlay.apk",
        apkUrl = "https://example.com/DiPlay.apk",
        checksumsUrl = "https://example.com/SHA256SUMS.txt",
    )

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            yieldAll(descendants(view.getChildAt(index)))
        }
    }
}
