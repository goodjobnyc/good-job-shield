# GOOD JOB — APK Shield concept

Idea (2026-12-15, after UzLoto.apk Telegram dropper).
Owner correction: protection must be AUTOMATIC. People forget to check manually,
and an APK can arrive disguised as another file type.

## Product shape: automatic guardian, not manual checker
1. **Phone setup service (immediate, no development)**
   - Play Protect on, Samsung Auto Blocker where available
   - "Install unknown apps" OFF for Telegram, WhatsApp, Chrome, Files
   - Result: a tapped APK in Telegram simply cannot install
2. **Shield Android app (consumer)**
   - Watches Downloads / Telegram / WhatsApp folders (user-granted access)
   - Detects APK by content (ZIP + AndroidManifest magic), not by extension —
     catches .apk renamed to .pdf/.jpg/.zip
   - Static scan on-device: signer (test/debug key), package vs brand,
     dangerous permissions (SMS, Accessibility, overlay, install-packages, VPN),
     encrypted payload assets, fake Google Play screens
   - Instant red warning notification before the user installs; quarantine option
   - Optional Accessibility-based installer guard: sees the system install
     screen, scans that APK, overlays a block warning (opt-in, clearly explained)
   - Honest limit: a normal app cannot silently block installs like Play Protect;
     it warns and intercepts, it does not have system privilege
3. **Managed mode (business/family, strongest)**
   - Device Owner / MDM profile set up by GOOD JOB for fleets, dispatchers,
     parents' phones: sideloading blocked completely, app allowlist,
     automatic scan of anything that lands on the device
   - Paid setup + monthly per-device fee; fits taxi/delivery companies

## Safety/privacy design
- Static analysis only, never execute the file
- On-device scan first; only hash (not the file) may go to server for reputation
- No reading messages/photos; folder access limited to download locations

## Business fit
- Free/cheap consumer Shield = trust + leads for GOOD JOB audits
  ($250 Quick Check / $500 Standard / $1,000 Full)
- Paid: phone setup, family protection, fleet MDM per device/month

## MVP order
1. Setup checklist + service offer on goodjobnyc.com
2. Shield app v1: folder watcher + content detection + local rules + warning
3. Installer guard (Accessibility) as opt-in
4. Managed/Device Owner mode for business clients

## Owner refinement (2026-12-15): APK-open handler
When the owner tapped the APK in Telegram, Android showed a chooser:
Package Installer / Termux. Shield registers as a handler for
`application/vnd.android.package-archive` (VIEW intent), so it appears in
that same chooser. Choosing Shield scans the file first and shows a verdict;
clean -> "Install" button hands off to the system installer, malicious ->
blocked with reasons and a delete option. Setting Shield as "Always" in the
chooser makes every future APK open in Shield automatically — no memory needed.
Android APIs (PackageManager.getPackageArchiveInfo) expose package, permissions
and signing certificate without installing, so the scan is fully on-device.
Limit: a file disguised with a non-APK extension opens in other apps' choosers;
the folder-watcher layer covers that case later.
