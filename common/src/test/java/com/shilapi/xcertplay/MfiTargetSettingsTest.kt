package com.shilapi.xcertplay

import android.app.AlertDialog
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.MfiTarget
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.util.ReflectionHelpers

/** HaloPlay replaces the upstream target chooser with a fixed local authentication policy. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 33], qualifiers = "en", manifest = Config.NONE)
class MfiTargetSettingsTest {
    private lateinit var controller: ActivityController<DiPlayActivity>
    private lateinit var activity: DiPlayActivity
    private lateinit var page: LinearLayout

    @Before fun setUp() {
        controller = Robolectric.buildActivity(DiPlayActivity::class.java)
        activity = controller.get()
        activity.setTheme(android.R.style.Theme_Material_NoActionBar)
        activity.getSharedPreferences("xcertplay_airplay", 0).edit().clear().commit()
        CarPlayBackgroundSession.clear()
        controller.setup().visible()
    }

    @After fun tearDown() {
        controller.pause().stop().destroy()
        CarPlayBackgroundSession.clear()
    }

    @Test fun connectionSettingsCannotSelectADongleOrAuthenticationServer() {
        renderConnection()
        assertTrue(views(page).filterIsInstance<Button>().none {
            it.text.startsWith(activity.getString(R.string.mfi_certificate_signing_target))
        })
        assertTrue(views(page).none { it.tag is MfiTarget })
        assertEquals(MfiTarget.LOCAL, AirPlayPersistence.loadMfiTarget(activity))
    }

    @Test fun staleRemotePreferenceDoesNotRestoreTheTargetChooser() {
        activity.getSharedPreferences("xcertplay_airplay", 0).edit()
            .putString("mfi_target", MfiTarget.REMOTE.name).commit()
        renderConnection()
        assertTrue(views(page).filterIsInstance<Button>().none {
            it.text.startsWith(activity.getString(R.string.mfi_certificate_signing_target))
        })
        assertTrue(views(page).none { it.tag is MfiTarget })
        assertEquals(MfiTarget.LOCAL, AirPlayPersistence.loadMfiTarget(activity))
    }

    private fun renderConnection() {
        ReflectionHelpers.setField(activity, "page", "settings")
        ReflectionHelpers.setField(activity, "settingsCategory", SettingsCategory.CONNECTION)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "render")
        page = ReflectionHelpers.getField<ScrollView>(activity, "rootScroll").getChildAt(0) as LinearLayout
    }

    private fun views(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(views(view.getChildAt(index)))
    }
}
