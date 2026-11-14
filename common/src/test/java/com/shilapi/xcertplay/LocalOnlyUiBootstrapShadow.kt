package com.shilapi.xcertplay

import android.content.Context
import com.shilapi.xcertplay.orchestration.MfiTarget
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * UI-only fixture: source tests have no provisioned accessory identity. Previously these suites chose
 * USB or remote authentication to avoid provisioning. HaloPlay instead fixes the selection to LOCAL
 * and isolates provisioning here; this shadow is never used by the real authentication tests or APK.
 */
@Implements(DiPlayBootstrap::class, isInAndroidSdk = false)
class LocalOnlyUiBootstrapShadow {
    @Implementation fun ensure(context: Context, mfiTarget: MfiTarget) {
        require(mfiTarget == MfiTarget.LOCAL) { "UI fixture must retain HaloPlay's local-only policy" }
    }
}
