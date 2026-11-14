# HaloPlay private receiver

This is the installed HaloPlay Android receiver, distinct from the earlier interface prototype.

## Operation

One Android APK contains the Bluetooth/iAP2 connection flow, local accessory authentication,
Wi-Fi Direct and wired transports, CarPlay video decoding, audio and microphone handling,
touch input, and the HaloPlay connection/settings interface. It does not launch or bind the
installed DiPlay application. The iPhone renders the CarPlay dashboard; HaloPlay styles its
own Android screens and supplies its own return-to-receiver icon. The APK bundles the reference
glass interface locally. An origin-restricted WebMessagePort connects its controls to Android;
the original native decoder, audio paths and touch mapper continue to handle CarPlay. No
browser, web hosting, CDN or downloaded interface is required. Only public ui/ assets can be
served to this interface; authentication and signing inputs cannot be read through the bridge.

Opening the CarPlay tab enters an immersive full-screen projection. HaloPlay's header, rail,
frame and background are hidden. Android Back reveals the local controls without disconnecting;
the existing two-finger settings gesture remains available. Returning to CarPlay restores the
full-screen stream. The native surface stays alive behind settings and dialogs.

The default Aurora appearance follows the supplied design. Optional Top Gun: Maverick Darkstar
artwork changes HaloPlay's surrounding interface only. It does not change the opaque video
rendered by the iPhone. Choose an available wallpaper in CarPlay Settings → Wallpaper.
Picture controls can adjust the whole video on supported TextureView decoders and can be reset;
they are unavailable on the SurfaceView fallback. Darkstar image credit: Lockheed Martin,
via https://newatlas.com/aircraft/lockheed-martin-top-gun-darkstar-hypersonic-jet-concept/.

Online update checks and downloads are disabled. The app selects local authentication only,
including after importing settings. There is no remote-authentication fallback, account,
subscription, billing integration, or artificial app expiry. Android network permission is
required for local phone-to-phone traffic. The interface does not start a web server. iPhone navigation,
streaming, Siri, and other iPhone apps can still use their own internet connections.

## Provenance and credentials

Adapted from DiPlay source commit 615b32ce0b40cd0b99ce94ba23a512001553684f,
which incorporates the xcertplay receiver. Existing GPL/AGPL notices and third-party licence
texts are retained. See LICENSE and docs/THIRD_PARTY_NOTICES.md. HaloPlay adds local glass
styling, phone-oriented defaults, its own app identity, and the local-only policies above.
This is a private experimental build, not an Apple-certified product.

At the owner's explicit request, the private APK uses the two local authentication assets
from their verified DiPlay-0.2.22.apk. These inputs are kept outside this source tree and
excluded from the source archive. No claim is made that the recovered third-party identity
has been licensed for HaloPlay reuse. Future iOS compatibility, continued credential
acceptance and lifetime operation are not established by a successful current connection.
The APK must be treated as the owner's private build; it is not published to a website.

## Build

Use Android SDK37, JDK25, Gradle9.5, build-tools36.0.0 and NDK28.2.13676358.
The Gradle wrapper pins the distribution checksum. Set ANDROID_HOME to the SDK directory.
Build dependencies download from the repositories declared in settings.gradle.kts; they are
not runtime authentication services.

An ordinary `./gradlew :mobile:assembleDebug` build contains no accessory identity.
For a provisioned private build, point HALOPLAY_AUTH_ASSETS_DIR at an external private
asset directory containing the expected offline-mfi runtime assets. No credentials are
provided by this source archive. Never put these assets or an APK-signing keystore in Git.

Use `:mobile:assembleStandaloneDebug` to validate explicit provisioning for development.
For release, supply ANDROID_KEYSTORE_PATH, ANDROID_KEYSTORE_PASSWORD, ANDROID_KEY_ALIAS
and ANDROID_KEY_PASSWORD privately in the process environment and run
`:mobile:verifyStandaloneAuthentication :mobile:assembleRelease --no-configuration-cache`.
Do not save signing environment values in logs or source files.

The upstream AGENTS.md records the complete unit/lint/build checks. Real iPhone connection,
audio, touch, Siri, reconnection and long-session stability still require physical-device
verification; compilation alone does not establish them.
