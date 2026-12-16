# GOOD JOB Shield

**Check APK files before installing them — automatically.**

People receive malicious APKs in Telegram and WhatsApp every day: fake lotteries,
fake bank apps, fake Google Play updates. Shield intercepts the moment of danger.

## How it works

1. **APK handler.** Shield registers as a handler for APK files. When you tap an
   APK in Telegram, Android offers Shield in the chooser next to the package
   installer. Choose Shield once, tap "Always", and every APK is checked first.
2. **Folder watcher.** Shield watches Downloads and Telegram/WhatsApp document
   folders and detects APKs by content (ZIP + AndroidManifest), not by file
   extension — a trojan renamed to `.pdf` or `.jpg` is still caught and you get
   a warning notification.
3. **On-device static scan.** The file is never run and never sent anywhere.
   Shield checks the signing certificate (including the public AOSP test key),
   package name, dangerous permissions (SMS, Accessibility, overlay, device
   admin, VPN, install-other-apps), encrypted payload assets, and fake
   Google Play screens.
4. **Plain-language verdict.** Red / yellow / green screen in Russian, Uzbek or
   English. Red has no install button at all — only "Delete file".

Born on 2026-12-15 after a real Telegram dropper (`UzLoto.apk`, fake Google Play
update installing a hidden payload) was caught and analyzed the same evening.
Shield's first live tests: green on itself, red "DO NOT INSTALL" on the trojan.

## Privacy

- No accounts, no analytics, no network calls.
- Files are scanned on the phone and never uploaded.
- The folder watcher needs "all files access" to see Telegram/Downloads folders;
  it only looks for APK-shaped files and stays silent about clean ones.

## Build

Requires JDK 17 and Android SDK platform 35 + build-tools 35 in `tools/`
(`tools/jdk`, `tools/android-sdk`), then:

```bash
bash build.sh
```

Manual `aapt2` / `javac` / `d8` / `zipalign` / `apksigner` pipeline, no Gradle,
no third-party dependencies. Package `com.goodjobnyc.shield`, minSdk 26.

The build script generates a local prototype signing key if none exists,
with a random password kept in `.keystore-password` (gitignored), or use
your own via `SHIELD_KEYSTORE_PASSWORD`. For public releases, use your own
private release key and keep it and its password out of git.

## Status

Prototype 0.5. Known limits: a normal app cannot silently block installs like
Play Protect; Shield warns and intercepts. Google Play distribution will need
policy review for the all-files-access and install-handoff behaviour.

## License

MIT — this protection should be open to everyone. See [LICENSE](LICENSE).

Made by [GOOD JOB](https://goodjobnyc.com), New York.
