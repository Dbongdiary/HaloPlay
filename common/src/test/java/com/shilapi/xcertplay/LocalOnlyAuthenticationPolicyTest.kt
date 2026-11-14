package com.shilapi.xcertplay

import com.shilapi.xcertplay.orchestration.MfiTarget
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** HaloPlay application policy; no credentials or live authentication are involved. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LocalOnlyAuthenticationPolicyTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("xcertplay_airplay", 0)

    @Before @After fun clear() { prefs.edit().clear().commit() }

    @Test fun absentUnknownAndLegacyTargetsAlwaysResolveToLocal() {
        assertEquals(MfiTarget.LOCAL, AirPlayPersistence.loadMfiTarget(context))
        for (stored in MfiTarget.entries.map { it.name } + "UNKNOWN_FUTURE_TARGET") {
            prefs.edit().putString("mfi_target", stored).commit()
            assertEquals(stored, MfiTarget.LOCAL, AirPlayPersistence.loadMfiTarget(context))
        }
    }

    @Test fun savingANonLocalTargetFailsWithoutChangingTheSavedLocalChoice() {
        AirPlayPersistence.saveMfiTarget(context, MfiTarget.LOCAL)
        for (target in MfiTarget.entries.filter { it != MfiTarget.LOCAL }) {
            assertThrows(IllegalArgumentException::class.java) {
                AirPlayPersistence.saveMfiTarget(context, target)
            }
            assertEquals(MfiTarget.LOCAL.name, prefs.getString("mfi_target", null))
            assertEquals(MfiTarget.LOCAL, AirPlayPersistence.loadMfiTarget(context))
        }
    }
}
