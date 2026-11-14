package com.shilapi.xcertplay

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Switch
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.setup.DiLinkGeneration
import com.shilapi.xcertplay.setup.SetupGuide
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** The setup guide's features step names the car it suggests for, and no car when the version is not known. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w1000dp-h700dp-land")
class SetupFeaturesDescriptionTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val opened = mutableListOf<DiPlayActivity>()

    @Before fun setUp() = clearSettings()

    @After fun tearDown() {
        opened.forEach { it.finish() }
        AppAppearanceRuntime.resetForTest()
        clearSettings()
    }

    private fun clearSettings() {
        context.getSharedPreferences("diplay", 0).edit().clear().commit()
        context.getSharedPreferences("xcertplay_airplay", 0).edit().clear().commit()
    }

    private fun featuresStep(): DiPlayActivity = Robolectric.buildActivity(
        DiPlayActivity::class.java,
        Intent(context, DiPlayActivity::class.java).putExtra("page", "setup"),
    ).setup().get().also {
        opened += it
        ReflectionHelpers.setField(it, "setupStep", SetupGuide.STEP_FEATURES)
        ReflectionHelpers.callInstanceMethod<Unit>(it, "render")
    }

    private fun texts(screen: DiPlayActivity): List<String> =
        descendants(screen.window.decorView).filterIsInstance<TextView>().map { it.text.toString() }.toList()

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    @Test fun anUnknownCarIsNotNamed() {
        DiLinkGeneration.save(context, DiLinkGeneration.UNKNOWN)
        val screen = featuresStep()
        val shown = texts(screen)
        assertTrue(shown.toString(), screen.getString(R.string.setup_features_description_unknown) in shown)
        assertFalse(shown.toString(), shown.any { screen.getString(R.string.dilink_not_sure) in it })
    }

    @Test fun aKnownCarIsNamed() {
        // A confirmed generation alone no longer turns phone onboarding into vehicle setup.
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = "com.byd.carsettings"
            applicationInfo = ApplicationInfo().apply {
                packageName = "com.byd.carsettings"
                flags = ApplicationInfo.FLAG_SYSTEM
            }
        })
        DiLinkGeneration.save(context, DiLinkGeneration.DILINK_4)
        val screen = featuresStep()
        val shown = texts(screen)
        assertTrue(shown.toString(),
            screen.getString(R.string.setup_features_description, screen.getString(R.string.dilink_4)) in shown)
    }

    @Test fun phoneFeaturesOfferOnlyAutoConnectAndLocationEvenWithStaleVehiclePreferences() {
        assertFalse(CarHotspotSetup.isBydHeadUnit(context))
        DiLinkGeneration.save(context, DiLinkGeneration.DILINK_3)
        AirPlayPersistence.saveAdbClusterEnabled(context, true)
        val screen = featuresStep()
        val shown = texts(screen)
        val switches = descendants(screen.window.decorView).filterIsInstance<Switch>().toList()
        assertEquals(2, switches.size)
        assertTrue(screen.getString(R.string.connect_when_diplay_opens) in shown)
        assertTrue(screen.getString(R.string.report_location_to_iphone) in shown)
        val vehicleOnly = listOf(
            R.string.carplay_map_on_instrument_cluster_experimental,
            R.string.adb_cluster_activity_mode,
            R.string.carplay_calls_on_dashboard,
            R.string.setup_cluster_route_conflict,
            R.string.setup_badge_tested,
            R.string.setup_badge_experimental,
            R.string.setup_badge_adb,
        )
        for (text in vehicleOnly) assertFalse(screen.getString(text), screen.getString(text) in shown)
        // Hiding onboarding extras must not erase a user's advanced vehicle setting.
        assertTrue(AirPlayPersistence.loadAdbClusterEnabled(context))
    }
}
