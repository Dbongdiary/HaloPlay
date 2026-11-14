package com.shilapi.xcertplay

import org.junit.Assert.*
import org.junit.Test

class HaloUiAssetPolicyTest {
    @Test fun onlyBundledPublicUiAssetsCanBeRead() {
        assertEquals("ui/index.html", HaloUiAssetPolicy.asset("https://haloplay.local/ui/index.html#home"))
        assertEquals("ui/assets/styles.css", HaloUiAssetPolicy.asset("https://haloplay.local/ui/assets/styles.css"))
        listOf(
            "https://haloplay.local/offline-mfi/identity.pk8",
            "https://haloplay.local/offline-mfi/certificate.p7b",
            "https://haloplay.local/ui/../offline-mfi/identity.pk8",
            "https://haloplay.local/ui/%2e%2e/offline-mfi/identity.pk8",
            "https://haloplay.local/ui/%2f../index.html",
            "https://haloplay.local/ui/./index.html",
            "https://haloplay.local/ui/index.html?file=offline-mfi/identity.pk8",
            "https://haloplay.local:443/ui/index.html",
            "https://evil.example/ui/index.html",
            "https://haloplay.local@evil.example/ui/index.html",
            "https://evil.example@haloplay.local/ui/index.html",
            "http://haloplay.local/ui/index.html",
            "file:///android_asset/offline-mfi/identity.pk8",
            "content://com.haloplay.receiver/private",
            "javascript:alert(1)"
        ).forEach { assertNull(it, HaloUiAssetPolicy.asset(it)) }
    }

    @Test fun navigationCannotLeaveTheSingleAppPage() {
        assertTrue(HaloUiAssetPolicy.isMainPage("https://haloplay.local/ui/index.html#settings"))
        assertFalse(HaloUiAssetPolicy.isMainPage("https://haloplay.local/ui/other.html"))
        assertFalse(HaloUiAssetPolicy.isMainPage("https://haloplay.local/ui/assets/icons.js"))
        assertFalse(HaloUiAssetPolicy.isMainPage("https://example.com"))
    }
}
