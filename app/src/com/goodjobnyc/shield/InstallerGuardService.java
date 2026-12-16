package com.goodjobnyc.shield;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Installer guard: watches for the system package installer window
 * (e.g. when an APK is opened from Samsung My Files, bypassing Shield)
 * and warns before the user taps Install.
 *
 * Window content is read ONLY inside installer packages. Everything
 * stays on-device; no network, no logging of other apps' screens.
 */
public class InstallerGuardService extends AccessibilityService {
    private static final Set<String> INSTALLERS = new HashSet<>(Arrays.asList(
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.samsung.android.packageinstaller",
            "com.miui.packageinstaller"));

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean sessionActive = false;   // installer is in foreground
    private boolean sessionHandled = false;  // verdict already applied this session
    private boolean evaluating = false;
    private long lastWarningAt = 0;

    static boolean isInstaller(String pkg) {
        return pkg != null && (INSTALLERS.contains(pkg) || pkg.contains("packageinstaller"));
    }

    /** True when this accessibility guard is switched on in system settings. */
    public static boolean isEnabled(android.content.Context ctx) {
        try {
            if (android.provider.Settings.Secure.getInt(ctx.getContentResolver(),
                    android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
                return false;
            }
            String services = android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(),
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (services == null) return false;
            String mine = ctx.getPackageName() + "/" + InstallerGuardService.class.getName();
            String mineShort = ctx.getPackageName() + "/.InstallerGuardService";
            for (String s : services.split(":")) {
                if (s.equalsIgnoreCase(mine) || s.equalsIgnoreCase(mineShort)) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }
        CharSequence pkgCs = event.getPackageName();
        String pkg = pkgCs != null ? pkgCs.toString() : "";
        if (pkg.equals(getPackageName())) return; // never react to Shield itself

        if (!isInstaller(pkg)) {
            // Another app came to the foreground: installer session is over.
            sessionActive = false;
            sessionHandled = false;
            return;
        }
        CharSequence cls = event.getClassName();
        if (cls != null && cls.toString().toLowerCase(Locale.ROOT).contains("uninstall")) {
            sessionActive = true;
            sessionHandled = true; // uninstall dialog: not our business
            return;
        }
        if (!sessionActive) {
            sessionActive = true;
            sessionHandled = false;
        }
        if (!sessionHandled && !evaluating) {
            evaluating = true;
            // Give the installer a moment to draw the app name.
            handler.postDelayed(() -> evaluate(0), 700);
        }
    }

    private void evaluate(int attempt) {
        if (!sessionActive || sessionHandled) {
            evaluating = false;
            return;
        }
        // Install launched from Shield's verdict screen: user already saw
        // the verdict and approved. Do not warn about our own install.
        long shieldInstallAt = getSharedPreferences("shield", MODE_PRIVATE)
                .getLong("shield_install_at", 0);
        if (System.currentTimeMillis() - shieldInstallAt < 30_000) {
            sessionHandled = true;
            evaluating = false;
            return;
        }
        List<String> texts = collectWindowTexts();
        if (isUninstallScreen(texts)) {
            sessionHandled = true;
            evaluating = false;
            return;
        }
        ScanStore.Record rec = ScanStore.findMatch(this, texts);
        if (rec != null) {
            sessionHandled = true;
            evaluating = false;
            if (rec.score >= 20) showWarning(rec);
            // Known clean file: stay silent, let the install proceed.
            return;
        }
        if (containsShieldLabel(texts)) {
            // Installing/updating Shield itself with no suspicious record.
            sessionHandled = true;
            evaluating = false;
            return;
        }
        if (attempt < 2) {
            // Label may not be drawn yet; look again shortly.
            handler.postDelayed(() -> evaluate(attempt + 1), 700);
            return;
        }
        // Unknown: try to identify by scanning recent files in watched
        // folders whose app label matches the installer window, then decide.
        new Thread(() -> {
            scanRecentMatching(texts);
            handler.post(() -> {
                evaluating = false;
                if (!sessionActive || sessionHandled) return;
                ScanStore.Record r2 = ScanStore.findMatch(this, texts);
                sessionHandled = true;
                if (r2 != null) {
                    if (r2.score >= 20) showWarning(r2);
                } else {
                    showCaution(texts);
                }
            });
        }).start();
    }

    private void showWarning(ScanStore.Record rec) {
        long now = System.currentTimeMillis();
        if (now - lastWarningAt < 10_000) return; // anti-spam cooldown
        lastWarningAt = now;
        Intent i = new Intent(this, GuardActivity.class);
        i.putExtra("mode", rec.score >= 50 ? "red" : "yellow");
        i.putExtra("label", rec.label.isEmpty() ? rec.fileName : rec.label);
        i.putExtra("file", rec.fileName);
        i.putExtra("reasons", rec.reasons);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(i);
    }

    private void showCaution(List<String> texts) {
        long now = System.currentTimeMillis();
        if (now - lastWarningAt < 10_000) return;
        lastWarningAt = now;
        Intent i = new Intent(this, GuardActivity.class);
        i.putExtra("mode", "caution");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(i);
    }

    // ---------- window reading (installer packages only) ----------

    private List<String> collectWindowTexts() {
        List<String> out = new ArrayList<>();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) {
            collect(root, out, 0);
            root.recycle();
        }
        return out;
    }

    private void collect(AccessibilityNodeInfo node, List<String> out, int depth) {
        if (node == null || depth > 12 || out.size() > 200) return;
        CharSequence t = node.getText();
        if (t != null && t.length() > 0) out.add(t.toString());
        CharSequence d = node.getContentDescription();
        if (d != null && d.length() > 0) out.add(d.toString());
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collect(child, out, depth + 1);
                child.recycle();
            }
        }
    }

    private boolean isUninstallScreen(List<String> texts) {
        for (String t : texts) {
            String s = t.toLowerCase(Locale.ROOT);
            if (s.contains("uninstall") || s.contains("удалить это приложение")
                    || s.contains("хотите удалить") || s.contains("o'chirmoqchimisiz")) {
                return true;
            }
        }
        return false;
    }

    private boolean containsShieldLabel(List<String> texts) {
        for (String t : texts) {
            if (t.trim().equalsIgnoreCase("GOOD JOB Shield")) return true;
        }
        return false;
    }

    // ---------- fallback identification via recent files ----------

    private void scanRecentMatching(List<String> windowTexts) {
        try {
            List<File> candidates = new ArrayList<>();
            long cutoff = System.currentTimeMillis() - 3L * 24 * 3600 * 1000;
            for (File dir : watchDirs()) collectRecent(dir, 0, cutoff, candidates);
            Collections.sort(candidates,
                    (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            PackageManager pm = getPackageManager();
            int analyzed = 0;
            for (File f : candidates) {
                if (analyzed >= 6) break;
                if (ScanStore.hasRecordFor(this, f)) continue;
                if (!WatchService.looksLikeApk(f)) continue;
                // Cheap label check first; full scan only on a label match.
                String label = "";
                try {
                    PackageInfo pi = pm.getPackageArchiveInfo(f.getAbsolutePath(), 0);
                    if (pi != null && pi.applicationInfo != null) {
                        CharSequence cs = pm.getApplicationLabel(pi.applicationInfo);
                        if (cs != null) label = cs.toString();
                    }
                } catch (Exception ignored) { }
                boolean labelMatches = false;
                if (!label.isEmpty()) {
                    for (String t : windowTexts) {
                        if (t.trim().equalsIgnoreCase(label.trim())) labelMatches = true;
                    }
                }
                if (!labelMatches && analyzed >= 2) continue;
                MainActivity.Result r = MainActivity.scanPath(this, f);
                ScanStore.record(this, r, f);
                analyzed++;
                if (labelMatches) break;
            }
        } catch (Exception ignored) { }
    }

    private List<File> watchDirs() {
        File root = Environment.getExternalStorageDirectory();
        String[] rel = {
                "Download",
                "Telegram/Telegram Documents",
                "Android/media/org.telegram.messenger/Telegram/Telegram Documents",
                "WhatsApp/Media/WhatsApp Documents",
                "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents",
                "Documents",
                "Android/media/org.telegram.messenger",
                "Telegram"
        };
        List<File> dirs = new ArrayList<>();
        for (String r : rel) {
            File d = new File(root, r);
            if (d.isDirectory()) dirs.add(d);
        }
        return dirs;
    }

    private void collectRecent(File dir, int depth, long cutoff, List<File> out) {
        if (depth > 3 || out.size() > 300) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) collectRecent(f, depth + 1, cutoff, out);
            else if (f.lastModified() > cutoff
                    && f.length() >= 10_000 && f.length() <= 150_000_000L) {
                out.add(f);
            }
        }
    }

    @Override
    public void onInterrupt() { }
}
