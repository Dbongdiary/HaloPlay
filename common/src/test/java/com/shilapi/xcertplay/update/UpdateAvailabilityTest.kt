package com.shilapi.xcertplay.update

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25, 29, 35])
class UpdateAvailabilityTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @After fun clear() = UpdateAvailability.clearAllForTest(context)

    // HaloPlay keeps upstream diagnostic coverage but disables every update entry point.
    @Test fun cachedNewerReleasesAreNeverOffered() {
        val release = release("v0.2.16")
        UpdateAvailability.save(context, release)

        assertNull(UpdateAvailability.available(context, "0.2.15"))
    }

    @Test fun installedVersionCannotReenableAnUpdateOffer() {
        UpdateAvailability.save(context, release("v0.2.16"))

        assertNull(UpdateAvailability.available(context, "0.2.16"))
        assertNull(UpdateAvailability.available(context, "0.2.15"))
    }

    @Test fun backgroundChecksDefaultOffAndCannotBeEnabled() {
        assertFalse(UpdateAvailability.backgroundChecksEnabled(context))
        UpdateAvailability.saveBackgroundChecksEnabled(context, true)
        assertFalse(UpdateAvailability.backgroundChecksEnabled(context))
        assertFalse(context.getSharedPreferences("diplay_update_availability", 0)
            .getBoolean("background_checks", true))
        UpdateAvailability.saveBackgroundChecksEnabled(context, false)
        assertFalse(UpdateAvailability.backgroundChecksEnabled(context))
    }

    @Test fun anOldEnabledPreferenceDoesNotRestartUpdateChecks() {
        context.getSharedPreferences("diplay_update_availability", 0).edit()
            .putBoolean("background_checks", true).commit()
        assertFalse(UpdateAvailability.backgroundChecksEnabled(context))
        assertFalse(UpdateAvailability.shouldCheck(context, Long.MAX_VALUE))
    }

    @Test fun reportShowsStateWithRelativeAges() {
        assertEquals(
            "Update check: background=off; lastSuccess=never; cachedRelease=none; lastResult=none (never); lastInstall=none (never)",
            UpdateAvailability.report(context, 10_000_000L),
        )
        UpdateAvailability.save(context, release("v0.2.16"))
        UpdateAvailability.recordAttempt(context, 10_000_000L - 5 * 60_000)
        UpdateAvailability.recordResult(context, 10_000_000L - 60_000, "no validated network (attempt 2)")
        UpdateAvailability.recordInstall(context, 10_000_000L - 2 * 60_000, "chooser uri=public installers=2")
        UpdateAvailability.saveBackgroundChecksEnabled(context, false)
        assertEquals(
            "Update check: background=off; lastSuccess=5 min ago; cachedRelease=v0.2.16; " +
                "lastResult=no validated network (attempt 2) (1 min ago); " +
                "lastInstall=chooser uri=public installers=2 (2 min ago)",
            UpdateAvailability.report(context, 10_000_000L),
        )
    }

    @Test fun elapsedTimeAndClockResetsCannotRestartUpdateChecks() {
        val now = 10L * UpdateAvailability.CHECK_INTERVAL_MILLIS
        assertFalse(UpdateAvailability.shouldCheck(context, now))
        UpdateAvailability.recordAttempt(context, now)

        assertFalse(UpdateAvailability.shouldCheck(context, now + UpdateAvailability.CHECK_INTERVAL_MILLIS - 1))
        assertFalse(UpdateAvailability.shouldCheck(context, now + UpdateAvailability.CHECK_INTERVAL_MILLIS))
        assertFalse(UpdateAvailability.shouldCheck(context, now - 1))
    }

    private fun release(tag: String) = UpdateRelease(
        tagName = tag,
        apkName = "DiPlay-$tag.apk",
        apkUrl = "https://example.com/DiPlay-$tag.apk",
        checksumsUrl = "https://example.com/SHA256SUMS.txt",
    )
}
