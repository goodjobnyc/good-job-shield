# GOOD JOB Shield

**Check APK files before installing them — automatically.**

People receive malicious APKs in Telegram and WhatsApp every day: fake lotteries,
fake bank apps, fake Google Play updates. Shield intercepts the moment of danger.

## Download

Get the ready-to-install APK from
[GitHub Releases](https://github.com/goodjobnyc/good-job-shield/releases) —
open the latest release and download `GOOD-JOB-Shield-<version>.apk`.
Open it on the phone and allow installation from this source if Android asks.
Play Protect may warn because the app is not from Google Play; that is
expected for direct downloads. Each release lists the APK's SHA-256 so you
can verify the file. Then open Shield → Settings and turn on the folder
watcher and the installer guard.

## How it works

1. **APK handler.** Shield registers as a handler for APK files. When you tap an
   APK in Telegram, Android offers Shield in the chooser next to the package
   installer. Choose Shield once, tap "Always", and every APK is checked first.
2. **Folder watcher.** Shield watches Downloads and Telegram/WhatsApp document
   folders and detects APKs by content (ZIP + AndroidManifest), not by file
   extension — a trojan renamed to `.pdf` or `.jpg` is still caught and you get
   a warning notification.
3. **Installer guard for everyone (overlay).** Some file managers, Samsung
   My Files included, open the system installer directly and never show the
   chooser. With two ordinary switches — "display over other apps" and
   "usage access" — Shield notices the installer opening and puts its verdict
   on top of it: red for dangerous files, yellow for files it has not checked,
   silence for clean ones. No "restricted settings" step, which stops most
   people cold.
4. **Maximum layer (accessibility, optional).** For those who want it, an
   accessibility service reads the installer's own window and matches the app
   being installed against Shield's scan history by name. Android may ask you
   to allow restricted settings first; that is exactly why this layer is
   optional and not the main one.
5. **On-device static scan.** The file is never run and never sent anywhere.
   Shield checks the signing certificate (including the public AOSP test key),
   package name, dangerous permissions (SMS, Accessibility, overlay, device
   admin, VPN, install-other-apps), encrypted payload assets, and fake
   Google Play screens.
6. **Plain-language verdict.** Red / yellow / green screen in Russian, Uzbek or
   English. Red has no install button at all — only "Delete file".

Born on 2026-12-15 after a real Telegram dropper (`UzLoto.apk`, fake Google Play
update installing a hidden payload) was caught and analyzed the same evening.
Shield's first live tests: green on itself, red "DO NOT INSTALL" on the trojan.

## Privacy

- No accounts, no analytics, no network calls.
- Files are scanned on the phone and never uploaded.
- The folder watcher needs "all files access" to see Telegram/Downloads folders;
  it only looks for APK-shaped files and stays silent about clean ones.
- The overlay installer guard uses usage access only to notice that the system
  installer came to the foreground, and identifies the file by the most recent
  scan (last 10 minutes) — it cannot read the installer's window.
- The optional accessibility layer reads text only inside the installer's
  window, to match the app name against scan history. Nothing leaves the phone.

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

Prototype 0.19: folder watcher + APK handler + overlay installer guard, with
the accessibility layer as an optional maximum. 0.19 brings a modern
interface: a short main screen with protection status at a glance, a Settings
screen (language, watcher, installer-guard steps, maximum protection, default
APK handler) and an About section. Lab-tested on a Galaxy A15 (Android 16):
watchdog warning ~2.7 s after a file lands in Downloads, red overlay drawn
~265 ms after the installer opens, clean files silent, unknown files get a
yellow caution. The green verdict's "Install"
button hands off to the system installer and, the first time, walks the user
through granting Shield the install permission instead of failing silently.
0.17 pre-arms the overlay verdict at scan time and polls faster while a file
manager or messenger is in front, so the warning lands within ~200 ms of the
installer opening. 0.18 fixes language selection: when the user never picked
a language manually, every warning (overlay, accessibility guard, folder
watcher notification) now follows the system locale like the main UI does,
instead of defaulting to Russian. Known limits: a normal app
cannot silently block installs like Play Protect; Shield warns and intercepts.
The overlay guard identifies files by scan freshness, not by hash, so two
downloads inside the same 10 minutes can confuse it — the warning always
names the file it means. Google Play distribution will need policy review
for the all-files-access and install-handoff behaviour.

## License

MIT — this protection should be open to everyone. See [LICENSE](LICENSE).

Made by [GOOD JOB](https://goodjobnyc.com), New York.
