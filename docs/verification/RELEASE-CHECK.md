# HaloPlay 0.2.1 private release verification

Verified on 14 November 2026.

- Signed release build completed; Android APK signature v2 verified. Version code 3.
- APK SHA256: `3189fefb3c9771813507605af7987bed27151688e93f2eb3887b313483e6ab14`.
- All seven bundled UI assets match the final source. R8 mapping was generated; private build intermediates are preserved only in the encrypted historical snapshot.
- Latest full shared suite: 1,809 tests, zero failures/errors, one skipped. The 60 selected common interface/security tests also passed.
- Earlier complete CI/unit/lint/assembly verification and the 20-case responsive interface checks are preserved alongside this report. See their scope and dates; these are not a claim of an independent security audit.
- Final APK installed as an update on the connected Samsung. Live CarPlay video and local authentication were observed; no fatal exception or sensitive protocol log marker was observed in the inspected process log. DiPlay was not running.
- Owner confirmed music and Siri work on the R8 security build. Earlier touch and immersive screen behavior were verified. The final additional session-cleanup change passed its regression and full shared tests.
- The small encrypted recovery bundle was decrypted with the checked-in helper into a temporary external directory; all four recovered files matched the original inputs byte for byte. The test directory was removed.
- The install helper passed checksum verification in dry-run mode; its 14 synthetic tests passed.

The test phone reports Samsung SM-A235F (Android 14); the owner originally described it as an A20. Evidence does not establish compatibility with every Samsung model, USB transport, every iPhone/iOS release or long unattended sessions. CarPlay wallpaper is controlled by the iPhone; Maverick artwork affects HaloPlay's own interface only.

Backup helper checks: 28 tests passed, including malformed archive and exact inventory coverage cases. Three snapshot enumeration tests passed, including explicit recovery-key exclusion and rejection of symbolic links.

The complete encrypted workspace snapshot was restored successfully: 43,581 files and 4,421,118,489 original bytes. Every restored file matched its encrypted inventory. The external recovery key and generated upload destination are absent from the recovered snapshot. See `workspace-recovery.json`.
