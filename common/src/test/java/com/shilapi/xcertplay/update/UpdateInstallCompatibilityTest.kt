package com.shilapi.xcertplay.update

import android.Manifest
import android.content.pm.PackageManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * HaloPlay intentionally removes the upstream self-updater and its APK-sharing provider.
 * The previous installer/fallback tests are replaced by the new manifest boundary contract;
 * update parsing, checksums, exports and unrelated FileProvider path tests remain intact.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25, 28, 33])
class UpdateInstallCompatibilityTest {
    @Test fun theRemovedUpdateProviderCannotShareCachedApks() {
        val context = RuntimeEnvironment.getApplication()
        assertNull(context.packageManager.resolveContentProvider(
            "${context.packageName}.update-apks", PackageManager.GET_META_DATA))
    }

    @Test fun theAppDoesNotRequestPermissionToInstallOtherPackages() {
        val context = RuntimeEnvironment.getApplication()
        val packageInfo = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        assertFalse(packageInfo.requestedPermissions.orEmpty().contains(Manifest.permission.REQUEST_INSTALL_PACKAGES))
    }
}
