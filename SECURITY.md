# Security and privacy

HaloPlay is a private experimental receiver. It is not an Apple-certified accessory, and this repository does not establish a licence to reuse the third-party accessory identity. The build derives from DiPlay/xcertplay; original copyright and GPL/AGPL notices remain in the source and `docs/THIRD_PARTY_NOTICES.md`. Private access does not remove the obligations that apply when binaries or source are shared with recipients.

## What “local” means

The Android interface is bundled in the APK. Receiver authentication runs locally, with no account, billing service, hosted authentication fallback or online update check. Wi-Fi/Bluetooth and Android’s network permission are still needed for phone-to-phone communication. The current HaloPlay interface does not expose the legacy local settings-transfer HTTP server; its old activity is not registered in this build. Siri, Maps, streaming and other iPhone apps can use the iPhone’s own internet connection.

Permissions such as Bluetooth/nearby devices and microphone are requested for their corresponding features. Review Android’s prompts and use only the permissions you need. Do not change connection settings while driving.

HaloPlay itself does not ask testers to create an account, pay, supply an account password or enter a one-time account code. Android/iPhone Bluetooth pairing confirmations and operating-system permission prompts are separate. Private GitHub access may require GitHub sign-in to download the APK; that sign-in is not part of HaloPlay.

## Protections in the current source

- Session and media-control requests require completed PairVerify authentication before the receiver accepts them. Discovery and pairing remain reachable so the iPhone can establish a session.
- The control listener allows at most 16 simultaneous control sessions. An unverified connection has a 60-second socket read-idle timeout; this is an idle limit, not a fixed total pairing deadline or a guarantee against denial of service.
- The release disables Android app backup and debugging. Manifest restrictions reduce externally reachable app components, including disabling the vehicle-only entry point in this phone build.
- Android cleartext HTTP traffic is disabled. That setting does **not** add encryption to native CarPlay sockets or prove that all protocol traffic is encrypted.
- The interface uses a local-origin WebMessagePort, restricted UI-asset routes and a Content Security Policy. WebView network, file and content access are blocked. Its asset handler serves permitted files under `ui/`, not the runtime authentication assets.
- Receiver diagnostic logging filters sensitive payload/location/credential messages and redacts identifiers. This reduces exposure; it is not a promise that every possible Android or third-party log is free of private data.
- Release R8 shrinking, optimization and obfuscation make casual source inspection harder. They do not prevent reverse engineering or extraction of embedded assets.

These are implemented safeguards, not a claim that the app is fully secure. Local authentication and live video were observed on the connected Samsung and iPhone after release obfuscation, and the owner confirmed music and Siri both work. The final session-cleanup regression run exercised 1,809 receiver tests (one skipped) and 60 interface/security tests with no failures. This is limited device and source verification, not an independent security audit or broad device certification.

The inherited pairing flow uses a fixed setup PIN. PairVerify protects established control sessions, but it does not establish exclusive admission for every device on a shared local network; prefer the tested Bluetooth/Wi-Fi Direct flow with trusted devices. USB transport retains the upstream physical USB-multiplexed trust behavior and has not received equivalent end-to-end device testing in this release.

## APKs and keys

**The signed APK contains its runtime authentication identity. A recipient can extract those assets from the APK.** Encrypting the recovery archive protects the backed-up signing/runtime inputs at rest; it does not make the distributed APK’s embedded identity secret. Repository privacy, app signing and archive encryption solve different problems. None makes the app “unhackable.”

The APK-signing private key is not required to install or run the app and is not embedded in the APK. It is needed to produce compatible updates. Keep both the age recovery key and the recovered signing folder outside this checkout, offline where practical, and available only to trusted maintainers. Store at least two protected copies of the recovery key in separate places. Losing it prevents recovery of the encrypted archives; sharing it gives access to their contents, including signing material.

The public signing-certificate SHA256 for this release line is:

```text
91cd628357253f1b8865cc6d6e03a400428930cb5d0f3d5629b2c6b07cc0eb12
```

`SHA256SUMS` detects a changed or corrupted downloaded file. It cannot prove authenticity if an attacker can replace both the APK and the checksum list. Protect GitHub access, review changes, and compare the signing certificate when tooling is available. The install script never silently uninstalls an incompatible app to bypass Android’s signature check.

## Backup and build hygiene

There are no `.gitignore` files in the working repository. Normal recovery and build tools require external directories so plaintext private inputs and newly generated build products do not appear in the checkout. Do not copy the recovery key into this repository, place secrets in command-line arguments, enable shell tracing while handling passwords, or use `git add .` after manually introducing private files.

The historical workspace archive also contains sensitive generated artifacts and caches. Restore it to a private external folder, inspect it before running old tools, and treat any embedded machine-specific paths as historical. Deleting a temporary file is not a guarantee of secure erasure on an SSD or a backed-up filesystem.

## Compatibility limits and reporting

A successful connection on a tested phone pair does not guarantee every Android device, every transport, long-term reliability or acceptance by future iOS versions. There is no artificial subscription or app expiry in this build; lifetime operation cannot be promised.

Report problems privately to the repository owner. Remove phone names, Bluetooth/network identifiers, location, passwords, pairing data and authentication material from screenshots or logs before sharing. If signing or recovery material is exposed, contact the owner before creating more releases; changing an Android signing identity also affects update compatibility.
