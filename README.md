# HaloPlay

A private, experimental Android CarPlay receiver with a glass interface. CarPlay opens as an immersive iPhone stream; Android Back brings up HaloPlay’s controls. Appearance, connection, device and help screens run locally inside the APK.

The prebuilt **`releases/HaloPlay-0.2.1-private.apk`** is ready to install. Rebuilding the source needs a development toolchain and the separately held recovery key. No app account, subscription, authentication server, jailbreak or dongle is required by this build. Continued operation on every future iOS/Android release is not guaranteed.

## Install on Android

Download the APK from this private repository, open it on Android and allow installation from the app that opened it. Review the permission prompts yourself. Do not uninstall an existing HaloPlay installation just to update it: installing the signed APK over it normally preserves settings.

GitHub access is needed to download a private repository; that is separate from using HaloPlay. The APK does not ask for a GitHub account.

For installation from a Mac or Linux computer, install [Android Platform Tools](https://developer.android.com/tools/releases/platform-tools), enable USB debugging on Android, connect a data cable and approve the computer on the unlocked phone. The helper needs Git and Python 3.9+; it does **not** need the Android SDK, NDK or a JDK just to install the prebuilt APK.

```sh
git clone git@github.com:Dbongdiary/HaloPlay.git
cd HaloPlay
sh tools/install.sh --launch
```

The script pulls fast-forward updates, checks the APK against `SHA256SUMS`, finds ADB and runs `adb install -r`. If Android build tools and a working Java runtime are already present, it also checks the signing certificate. Android always validates APK signatures during installation. It never uninstalls the app, downgrades it or erases app data automatically.

Useful options:

```sh
sh tools/install.sh --no-pull --dry-run
sh tools/install.sh --adb /path/to/adb --serial DEVICE_SERIAL --launch
sh tools/install.sh --apk releases/HaloPlay-0.2.1-private.apk --no-pull
```

If there is more than one ready Android device, select one with `--serial`. If Android rejects an update because its signature differs, stop and check the installed app; the helper will not remove it to work around the error.

## First connection

Open HaloPlay while parked. Use **Connection setup** to choose wireless or USB. For wireless, keep Bluetooth and Wi-Fi enabled, pair the devices in Android Bluetooth settings, then choose the iPhone in HaloPlay. Approve the requested connection on the iPhone. The interface reports the receiver’s actual state.

HaloPlay’s optional Maverick background changes its surrounding interface. CarPlay’s own wallpaper remains an iPhone setting, chosen inside the CarPlay Settings app.

## Rebuild the receiver

The pinned toolchain is **JDK 25, Gradle 9.5.0, Android Gradle Plugin 9.3.0, Android SDK 37.0, build-tools 36.0.0 and NDK 28.2.13676358**. The wrapper verifies its Gradle distribution checksum. Java/Kotlin bytecode targets remain Java 11. Native Speex and the four configured Android ABIs are preserved.

Install [Android Command-line Tools](https://developer.android.com/studio#command-line-tools-only) or Android Studio, plus JDK 25. Android Studio’s bundled JBR 25 is usable when that is the version installed. Otherwise use a JDK 25 distribution such as [Temurin](https://adoptium.net/temurin/releases/?version=25). Set `JAVA_HOME` if automatic detection cannot find it.

```sh
sh tools/bootstrap.sh --sdk /absolute/path/to/android-sdk
```

This uses Google’s `sdkmanager` to download the pinned SDK/NDK packages. It does not automatically accept licence prompts. Initial setup needs internet access and several gigabytes of free space; the first Gradle build also downloads dependencies from the repositories declared in `settings.gradle.kts`. These downloads are build-time dependencies, not runtime authentication services. Toolchain availability on the chosen host still matters; the private release was built on macOS, and the portable Linux scripts are not evidence of a completed Linux build.

The helper keeps the `sdkmanager` workflow tested for this build. Google now recommends [Android CLI for new SDK management workflows](https://developer.android.com/tools/sdkmanager); that migration is not claimed as tested here.

Recover the small encrypted build-input archive using [RECOVERY.md](RECOVERY.md), then build into a **new folder outside the checkout**:

```sh
sh tools/build.sh \
  --sdk /absolute/path/to/android-sdk \
  --private-dir /absolute/private/haloplay-inputs \
  --work-dir /absolute/private/haloplay-build-01 \
  --cache-dir /absolute/private/haloplay-gradle-cache
```

The helper copies source to that separate workspace, loads signing inputs only into the build process, disables Gradle’s configuration cache and verifies the resulting APK’s signing certificate. It prints the APK path and SHA256, never passwords or key contents. Build intermediates and the APK contain the runtime identity, so keep the workspace private.

Use `--offline` only after the required dependencies are cached. For the source checks without private authentication inputs:

```sh
sh tools/build.sh --checks \
  --sdk /absolute/path/to/android-sdk \
  --work-dir /absolute/private/haloplay-checks-01 \
  --cache-dir /absolute/private/haloplay-gradle-cache
```

This runs the unit, lint and assembly tasks listed in `AGENTS.md`, plus release lint. It is a repeatable build procedure, not a claim that independently rebuilt APKs will have identical bytes or that every physical device combination has been tested.

## What is backed up

- Receiver source, local UI assets, licences, tools and the signed APK are directly available in the private repository.
- `recovery/private-build.tar.age` holds the small encrypted runtime/signing bundle needed for a normal private rebuild.
- `recovery/workspace/` holds the encrypted historical workspace snapshot split into Git-sized parts, with its ordered manifest and checksums. It preserves the project’s generated builds, Gradle cache, private inputs, tools and QA evidence. It is separate from the small build bundle and is not needed to install the APK.
- The **age recovery key stays outside GitHub**. Without it, the encrypted archives cannot be recovered.

No `.gitignore` files are used in the working repository, as requested. Decrypted inputs, new builds and caches are deliberately kept outside the checkout. System-wide Android SDK/JDK installations are toolchain prerequisites, not files contained in the project backup.

See [SECURITY.md](SECURITY.md), [RECOVERY.md](RECOVERY.md), `HALOPLAY.md`, `LICENSE` and `docs/THIRD_PARTY_NOTICES.md` for the practical limits and provenance.
