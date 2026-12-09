package com.shilapi.xcertplay

import android.content.Context
import androidx.activity.ComponentActivity
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ActivityController

/** Contract tests use no receiver credentials, protocol traffic, phone content or real devices. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class HaloNativeFacadeTest {
    private lateinit var controller: ActivityController<ComponentActivity>
    private lateinit var activity: ComponentActivity
    private lateinit var facade: HaloNativeFacade

    @Before fun setUp() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        activity = controller.get()
        listOf("xcertplay_airplay", "diplay", "haloplay_ui", "carplay_picture", "diplay_last_problem").forEach {
            activity.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
        }
        CarPlayBackgroundSession.active = false
        HaloSessionState.reset()
        HaloBikerState.reset()
        HaloRearCamState.reset()
        HaloPackRadarState.reset()
        HaloPackIntercomState.reset()
        PendingReconnect.clear()
        facade = HaloNativeFacade(activity) {}
    }

    @After fun tearDown() {
        facade.onDestroy(); controller.destroy()
        CarPlayBackgroundSession.active = false
        HaloSessionState.reset()
        HaloBikerState.reset()
        HaloRearCamState.reset()
        HaloPackRadarState.reset()
        HaloPackIntercomState.reset()
    }

    private fun call(action: String, vararg pairs: Pair<String, Any>): JSONObject {
        var response: JSONObject? = null
        var replies = 0
        facade.command(action, JSONObject().apply { pairs.forEach { put(it.first, it.second) } }) {
            replies++; response = it
        }
        assertEquals("One response for a synchronous command", 1, replies)
        return requireNotNull(response)
    }

    @Test fun unsupportedCommandsAndPreferenceKeysCannotEscapeCapabilityBoundary() {
        assertEquals("UNKNOWN_ACTION", call("readFile", "path" to "offline-mfi/private-key").getJSONObject("error").getString("code"))
        assertEquals("UNKNOWN_SETTING", call("setSetting", "key" to "remote_mfi_server", "value" to "https://example.invalid").getJSONObject("error").getString("code"))
        assertFalse(call("openSystemSettings", "page" to "arbitrary.intent.action").getBoolean("ok"))
        assertFalse(activity.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).contains("remote_mfi_server"))
    }

    @Test fun settingsRejectInvalidTypesBoundsAndUnsupportedOptionsWithoutChangingValues() {
        val initialFps = AirPlayPersistence.loadFps(activity)
        listOf<Any>(0, 61, 32, "60", 60.5).forEach { value ->
            assertFalse(call("setSetting", "key" to "fps", "value" to value).getBoolean("ok"))
            assertEquals(initialFps, AirPlayPersistence.loadFps(activity))
        }
        assertFalse(call("setSetting", "key" to "autoConnect", "value" to "true").getBoolean("ok"))
        assertFalse(DiPlayPreferences.autoConnect(activity))
        assertFalse(call("setSetting", "key" to "wirelessMode", "value" to "remote").getBoolean("ok"))
        assertFalse(call("setSetting", "key" to "navigationRoute", "value" to 20).getBoolean("ok"))
        assertFalse(call("picture.set", "key" to "unknown", "value" to 100).getBoolean("ok"))
        assertFalse(call("picture.set", "key" to "warmth", "value" to 101).getBoolean("ok"))
    }

    @Test fun savedSettingsUseActualReceiverPreferencesAndStateReadsThemBack() {
        assertTrue(call("setSetting", "key" to "fps", "value" to 60).getBoolean("ok"))
        assertEquals(60, AirPlayPersistence.loadFps(activity))
        assertTrue(call("setSetting", "key" to "uiScale", "value" to 250).getBoolean("ok"))
        assertEquals(250, AirPlayPersistence.loadWidthPhysicalMm(activity))
        assertTrue(call("setSetting", "key" to "navigationGain", "value" to -12).getBoolean("ok"))
        assertEquals(-12, AirPlayPersistence.loadNavigationAudioAttenuationDb(activity))
        assertTrue(call("setSetting", "key" to "theme", "value" to "light").getBoolean("ok"))
        assertEquals(AppAppearance.LIGHT, AirPlayPersistence.loadAppAppearance(activity))
        val settings = facade.getState().getJSONObject("settings")
        assertEquals(60, settings.getInt("fps"))
        assertEquals(250, settings.getInt("uiScale"))
        assertEquals("light", settings.getString("theme"))
    }

    @Test fun networkPasswordsAreWriteOnlyAndOmittingPasswordPreservesIt() {
        val syntheticPassword = "test-only-password-123"
        assertTrue(call("saveNetwork", "mode" to "manual", "ssid" to "Test network", "password" to syntheticPassword).getBoolean("ok"))
        assertEquals(syntheticPassword, AirPlayPersistence.loadManualHotspotPassphrase(activity))
        assertTrue(call("saveNetwork", "mode" to "manual", "ssid" to "Renamed test network").getBoolean("ok"))
        assertEquals(syntheticPassword, AirPlayPersistence.loadManualHotspotPassphrase(activity))
        val state = facade.getState()
        assertFalse(state.toString().contains(syntheticPassword))
        assertTrue(state.getJSONObject("connection").getBoolean("manualPasswordSet"))
        assertFalse(state.has("credentials"))
        assertFalse(state.has("identity"))
        assertFalse(call("saveNetwork", "mode" to "manual", "ssid" to "Test", "password" to "short").getBoolean("ok"))
        assertEquals(syntheticPassword, AirPlayPersistence.loadManualHotspotPassphrase(activity))
    }

    @Test fun idleDoesNotClaimAConnectedIphoneOrInventSafeAreaDimensions() {
        val state = facade.getState()
        assertFalse(state.getJSONObject("session").getBoolean("active"))
        assertFalse(state.getJSONObject("session").getBoolean("videoReady"))
        assertFalse(state.getJSONObject("capabilities").getBoolean("projectionHost"))
        assertFalse(state.getJSONObject("safeArea").getBoolean("available"))
        assertFalse(call("safeArea.set", "left" to 0, "top" to 0, "right" to 0, "bottom" to 0).getBoolean("ok"))
        assertFalse(call("siri").getBoolean("ok"))
        assertFalse(call("openProjection").getBoolean("ok"))
    }

    @Test fun anAudioSessionDoesNotHideTheNativeNoPictureWarning() {
        CarPlayBackgroundSession.active = true
        HaloSessionState.update(phase = "error", videoReady = false, lastError = "No video arrived.")
        val session = facade.getState().getJSONObject("session")
        assertTrue(session.getBoolean("active"))
        assertFalse(session.getBoolean("videoReady"))
        assertEquals("No video arrived.", session.getString("message"))
    }

    @Test fun schemaOnlyAdvertisesControlsTheTypedSetterAccepts() {
        val state = facade.getState()
        val settings = state.getJSONObject("settings")
        val groups = state.getJSONArray("settingsSchema")
        val keys = mutableSetOf<String>()
        for (groupIndex in 0 until groups.length()) {
            val items = groups.getJSONObject(groupIndex).getJSONArray("items")
            for (itemIndex in 0 until items.length()) {
                val item = items.getJSONObject(itemIndex)
                val key = item.getString("key")
                assertTrue("Unique setting: $key", keys.add(key))
                assertTrue(settings.has(key))
                assertTrue(item.getString("type") in setOf("toggle", "select", "range"))
                if (item.getBoolean("requiresReconnect")) assertTrue(item.getString("description").contains("next connection"))
            }
        }
        assertEquals(settings.length(), keys.size)
    }

    @Test fun glassPersonalizationSettingsPersistAndValidateBounds() {
        assertTrue(call("setSetting", "key" to "accent", "value" to "amber").getBoolean("ok"))
        assertTrue(call("setSetting", "key" to "wallpaper", "value" to "stealth").getBoolean("ok"))
        assertTrue(call("setSetting", "key" to "floatingPill", "value" to false).getBoolean("ok"))
        assertFalse(call("setSetting", "key" to "accent", "value" to "neon_invalid").getBoolean("ok"))
        assertFalse(call("setSetting", "key" to "wallpaper", "value" to "invalid_wp").getBoolean("ok"))
        val state = facade.getState()
        val settings = state.getJSONObject("settings")
        assertEquals("amber", settings.getString("accent"))
        assertEquals("stealth", settings.getString("wallpaper"))
        assertFalse(settings.getBoolean("floatingPill"))
        assertFalse(state.getJSONObject("customWallpaper").getBoolean("available"))
        assertTrue(call("wallpaper.clear").getBoolean("ok"))
    }

    @Test fun bikerSettingsAndEmergencyContactMaskingWorkWithinCapabilityBoundary() {
        assertTrue(call("setSetting", "key" to "gloveMode", "value" to true).getBoolean("ok"))
        assertTrue(call("setSetting", "key" to "sunlightBoost", "value" to true).getBoolean("ok"))
        assertTrue(call("setSetting", "key" to "handlebarProfile", "value" to "wonderwheel").getBoolean("ok"))
        assertTrue(call("setSetting", "key" to "speedUnit", "value" to "mph").getBoolean("ok"))
        assertTrue(call("setSetting", "key" to "ignitionAutoStart", "value" to true).getBoolean("ok"))
        assertTrue(call("setSetting", "key" to "crashAlertEnabled", "value" to true).getBoolean("ok"))
        assertFalse(call("setSetting", "key" to "handlebarProfile", "value" to "invalid_remote").getBoolean("ok"))

        assertTrue(call("biker.rainLock", "enabled" to true).getBoolean("ok"))
        assertTrue(HaloBikerState.rainLockActive)
        assertTrue(call("biker.rainLock", "enabled" to false).getBoolean("ok"))
        assertFalse(HaloBikerState.rainLockActive)

        val secretPhone = "+1 555 867 5309"
        assertTrue(call("biker.setEmergencyContact", "phone" to secretPhone).getBoolean("ok"))
        val state = facade.getState()
        assertFalse("Full emergency phone must not be exposed back to JS", state.toString().contains("867"))
        assertTrue(state.getJSONObject("biker").getBoolean("emergencyContactSet"))
        assertEquals("•••5309", state.getJSONObject("biker").getString("emergencyContactHint"))
        assertFalse(call("biker.setEmergencyContact", "phone" to "not-a-phone!!!").getBoolean("ok"))
    }

    @Test fun packRadarIntercomAndRearCamCommandsValidateInputs() {
        assertTrue(call("setSetting", "key" to "rearCamSource", "value" to "wifi_stream").getBoolean("ok"))
        assertTrue(call("setSetting", "key" to "packIntercomMode", "value" to "vox").getBoolean("ok"))
        assertTrue(call("rearcam.setUrl", "url" to "http://10.5.5.9:8080/live").getBoolean("ok"))
        assertFalse(call("rearcam.setUrl", "url" to "https://public.example.com/feed").getBoolean("ok"))
        assertTrue(call("pack.setCode", "code" to "alps26").getBoolean("ok"))
        assertFalse(call("pack.setCode", "code" to "bad code!").getBoolean("ok"))
        assertTrue(call("pack.ptt", "active" to true).getBoolean("ok"))
        assertTrue(call("pack.mute", "muted" to true).getBoolean("ok"))
        val state = facade.getState()
        assertEquals("ALPS26", state.getJSONObject("packRadar").getString("packCode"))
        assertTrue(state.getJSONObject("packIntercom").getBoolean("ptt"))
        assertTrue(state.getJSONObject("packIntercom").getBoolean("muted"))
        assertEquals("http://10.5.5.9:8080/live", state.getJSONObject("rearCam").getString("streamUrl"))
    }
}
