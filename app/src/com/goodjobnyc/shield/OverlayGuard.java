package com.goodjobnyc.shield;

import android.app.AppOpsManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Overlay installer guard (0.15): the layer any user can enable with two
 * ordinary toggles (draw over other apps + usage access), unlike the
 * accessibility guard which Android blocks behind "Restricted setting"
 * for sideloaded apps.
 *
 * Detection lives in WatchService (adaptive UsageStats polling: 200 ms
 * while a file manager / messenger / installer is in front or a fresh
 * suspicious verdict is armed, 1 s otherwise). This class holds the
 * permission checks, the identification logic and the overlay UI.
 * Since 0.17 the verdict is pre-armed at scan time and the overlay is
 * shown before any folder walk or scanning, so the warning beats a
 * fast finger on the Install button; a background scan then refines it.
 *
 * Identification limits, honestly: without accessibility we cannot read
 * the installer window, so we cannot know for certain which file is being
 * installed. We use recency: the newest scan record / fresh APK file from
 * the last 10 minutes is the prime suspect, because the normal flow is
 * download -> Shield scans -> tap file -> installer opens. The warning
 * names that file so the user can tell whether it is the one installing.
 * An old file installed with nothing recent around gets the yellow
 * "not checked" caution instead of silence.
 */
public class OverlayGuard {
    /** How far back a scan record / fresh file still counts as "just now". */
    static final long RECENT_WINDOW_MS = 10L * 60 * 1000;

    public static class Decision {
        public String mode = "none"; // none | red | yellow | caution
        public ScanStore.Record record; // set for red/yellow; also for a
                                        // clean/own-package "none" from a scan
        /** True when a background fresh-file scan should refine this
         *  decision after the overlay (if any) is already on screen. */
        public boolean needsBackgroundScan = false;
    }

    // ---------- pre-armed decision (0.17 speed) ----------
    // The verdict for the newest scan record, computed at scan time so
    // installer-open handling never walks folders or scans files before
    // showing the warning. Refreshed on every recorded scan and on
    // service start (process restart).
    private static volatile Decision armed = null;

    public static void onScanRecorded(Context ctx) {
        refreshArmed(ctx);
    }

    public static void refreshArmed(Context ctx) {
        try {
            long since = System.currentTimeMillis() - RECENT_WINDOW_MS;
            ScanStore.Record newest = ScanStore.newestSince(ctx, since);
            Decision d = new Decision();
            d.record = newest;
            if (newest != null && !ctx.getPackageName().equals(newest.pkg)) {
                if (newest.score >= 50) d.mode = "red";
                else if (newest.score >= 20) d.mode = "yellow";
            }
            armed = d;
        } catch (Exception ignored) { }
    }

    /** True while a fresh suspicious verdict is armed (fast-poll trigger). */
    public static boolean hasFreshSuspicious() {
        Decision a = armed;
        return a != null && a.record != null
                && ("red".equals(a.mode) || "yellow".equals(a.mode))
                && System.currentTimeMillis() - a.record.ts < RECENT_WINDOW_MS;
    }

    public static String keyFor(Decision d) {
        return d.record != null ? d.record.fileName + "|" + d.record.ts : "caution";
    }

    // ---------- permissions ----------

    public static boolean canOverlay(Context ctx) {
        return Settings.canDrawOverlays(ctx);
    }

    public static boolean hasUsageAccess(Context ctx) {
        try {
            AppOpsManager ops = ctx.getSystemService(AppOpsManager.class);
            int mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(), ctx.getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isReady(Context ctx) {
        return canOverlay(ctx) && hasUsageAccess(ctx);
    }

    // ---------- identification ----------

    /**
     * Instant decision for installer-open: no folder walk, no scanning.
     * Uses the pre-armed verdict when a fresh scan record exists;
     * otherwise answers "caution" immediately so the overlay blocks the
     * Install tap while the background scan refines the decision.
     */
    public static Decision evaluateFast(Context ctx) {
        Decision d = new Decision();
        long now = System.currentTimeMillis();
        long shieldInstallAt = ctx.getSharedPreferences("shield", Context.MODE_PRIVATE)
                .getLong("shield_install_at", 0);
        if (now - shieldInstallAt < 30_000) {
            d.mode = "none";
            return d;
        }
        Decision a = armed;
        if (a == null || a.record == null
                || now - a.record.ts >= RECENT_WINDOW_MS) {
            refreshArmed(ctx);
            a = armed;
        }
        d.needsBackgroundScan = true;
        if (a != null && a.record != null
                && now - a.record.ts < RECENT_WINDOW_MS) {
            d.mode = a.mode;
            d.record = a.record;
        } else {
            d.mode = "caution"; // nothing recent: unknown install
            d.record = null;
        }
        return d;
    }

    /**
     * Full decision with fresh-file scanning. Runs in the background
     * after evaluateFast() has already put an overlay on screen (or
     * stayed silent for a clean armed verdict); the result can upgrade
     * the warning, or dismiss a caution when the newest file is clean.
     */
    public static Decision evaluateWithScan(Context ctx) {
        Decision d = new Decision();
        long now = System.currentTimeMillis();
        // Install launched from Shield's verdict screen: user already saw
        // the verdict and approved. Do not warn about our own install.
        long shieldInstallAt = ctx.getSharedPreferences("shield", Context.MODE_PRIVATE)
                .getLong("shield_install_at", 0);
        if (now - shieldInstallAt < 30_000) {
            d.mode = "none";
            return d;
        }
        long since = now - RECENT_WINDOW_MS;

        ScanStore.Record newest = ScanStore.newestSince(ctx, since);

        // Scan fresh APK files that are newer than the newest record (or
        // all fresh ones when there is no record, e.g. watcher is off).
        // Files older than the window are not scanned here: if the user
        // installs an old file, the honest answer is "not checked".
        long freshAfter = newest != null ? Math.max(since, newest.ts) : since;
        List<File> fresh = freshApkFiles(freshAfter);
        int scanned = 0;
        for (File f : fresh) {
            if (scanned >= 4) break;
            if (ScanStore.hasRecordFor(ctx, f)) continue;
            MainActivity.scanPath(ctx, f); // records into ScanStore
            scanned++;
        }
        if (scanned > 0) newest = ScanStore.newestSince(ctx, since);

        if (newest == null) {
            d.mode = "caution"; // nothing recent: unknown install
            return d;
        }
        d.record = newest;
        if (ctx.getPackageName().equals(newest.pkg)) {
            d.mode = "none"; // updating Shield itself
            return d;
        }
        if (newest.score >= 50) {
            d.mode = "red";
        } else if (newest.score >= 20) {
            d.mode = "yellow";
        } else {
            d.mode = "none"; // newest recent file is clean: stay silent
        }
        return d;
    }

    private static List<File> freshApkFiles(long afterTs) {
        List<File> out = new ArrayList<>();
        try {
            for (File dir : WatchService.watchDirs()) {
                collectFresh(dir, 0, afterTs, out);
            }
        } catch (Exception ignored) { }
        Collections.sort(out, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        // Keep only real APKs (content check), newest first.
        List<File> apks = new ArrayList<>();
        for (File f : out) {
            if (apks.size() >= 8) break;
            if (WatchService.looksLikeApk(f)) apks.add(f);
        }
        return apks;
    }

    private static void collectFresh(File dir, int depth, long afterTs, List<File> out) {
        if (depth > 3 || out.size() > 200) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) collectFresh(f, depth + 1, afterTs, out);
            else if (f.lastModified() > afterTs
                    && f.length() >= 10_000 && f.length() <= 300_000_000L) {
                out.add(f);
            }
        }
    }

    // ---------- overlay UI (mirrors GuardActivity) ----------

    private static View currentView;
    private static volatile String showingMode = null;
    private static volatile String showingKey = null;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** Last "continue anyway" choice, so re-entering the installer for the
     *  same file within a few minutes does not warn again. */
    public static volatile String lastContinueKey = null;
    public static volatile long lastContinueAt = 0;

    public static boolean isShowing() {
        return currentView != null;
    }

    public static String showingMode() {
        return showingMode;
    }

    public static String showingKey() {
        return showingKey;
    }

    public static void show(final Context ctx, final Decision d) {
        showOrUpgrade(ctx, d);
    }

    /** Shows the warning, replacing a caution/lower warning already on
     *  screen when the background scan refines the decision. */
    public static void showOrUpgrade(final Context ctx, final Decision d) {
        MAIN.post(() -> {
            if (!canOverlay(ctx)) return;
            try {
                WindowManager wm = ctx.getSystemService(WindowManager.class);
                if (currentView != null) {
                    try { wm.removeView(currentView); } catch (Exception ignored) { }
                    currentView = null;
                }
                View v = buildView(ctx, d);
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT);
                lp.gravity = Gravity.TOP | Gravity.START;
                wm.addView(v, lp);
                currentView = v;
                showingMode = d.mode;
                showingKey = keyFor(d);
                v.requestFocus();
            } catch (Exception ignored) {
                currentView = null;
                showingMode = null;
                showingKey = null;
            }
        });
    }

    public static void dismiss(final Context ctx) {
        MAIN.post(() -> {
            if (currentView == null) return;
            try {
                ctx.getSystemService(WindowManager.class).removeView(currentView);
            } catch (Exception ignored) { }
            currentView = null;
            showingMode = null;
            showingKey = null;
        });
    }

    private static String tr(Context ctx, String ru) {
        return MainActivity.tr(ctx, ru);
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    private static GradientDrawable rounded(Context ctx, int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(ctx, radiusDp));
        return g;
    }

    private static View buildView(final Context ctx, final Decision d) {
        boolean dark = (ctx.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        final int bg = dark ? Color.rgb(16, 18, 20) : Color.rgb(247, 248, 250);
        final int surface = dark ? Color.rgb(28, 31, 35) : Color.WHITE;
        final int text = dark ? Color.rgb(240, 242, 245) : Color.rgb(20, 24, 28);
        final int muted = dark ? Color.rgb(160, 168, 178) : Color.rgb(96, 106, 118);
        final int border = dark ? Color.rgb(52, 58, 66) : Color.rgb(222, 226, 232);
        final boolean caution = "caution".equals(d.mode);
        final boolean red = "red".equals(d.mode);
        final int color = red ? Color.rgb(217, 45, 32) : Color.rgb(220, 138, 3);

        ScrollView scroll = new ScrollView(ctx);
        scroll.setBackgroundColor(bg);
        scroll.setFocusable(true);
        scroll.setFocusableInTouchMode(true);
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(ctx, 20), dp(ctx, 36), dp(ctx, 20), dp(ctx, 24));
        scroll.addView(root);

        // Header (same as GuardActivity)
        root.addView(tv(ctx, "🛡  GOOD JOB Shield", 16, text, true));
        TextView shield = tv(ctx, "🛡", 60, color, true);
        shield.setGravity(Gravity.CENTER);
        shield.setPadding(0, dp(ctx, 26), 0, dp(ctx, 4));
        root.addView(shield);
        TextView title = tv(ctx, red ? "НЕ УСТАНАВЛИВАТЬ" : "ОСТОРОЖНО", 26, color, true);
        title.setGravity(Gravity.CENTER);
        root.addView(title);
        String sub = caution
                ? "Shield не проверял этот файл. Проверьте его перед установкой — это займёт несколько секунд."
                : red
                ? "Shield только что проверял файл ниже — он вредоносный или очень опасный. Если устанавливается именно он, не устанавливайте."
                : "Shield только что проверял файл ниже — он подозрительный. Если устанавливается именно он, лучше не устанавливать.";
        TextView vs = tv(ctx, sub, 16, muted, false);
        vs.setGravity(Gravity.CENTER);
        vs.setPadding(dp(ctx, 8), dp(ctx, 8), dp(ctx, 8), dp(ctx, 8));
        vs.setLineSpacing(0, 1.25f);
        root.addView(vs);

        if (!caution && d.record != null) {
            String label = d.record.label.isEmpty() ? d.record.fileName : d.record.label;
            if (!label.isEmpty()) {
                TextView name = tv(ctx, label, 18, text, true);
                name.setGravity(Gravity.CENTER);
                name.setPadding(0, dp(ctx, 6), 0, 0);
                root.addView(name);
            }
            if (!d.record.fileName.isEmpty() && !d.record.fileName.equals(label)) {
                TextView fn = tv(ctx, d.record.fileName, 14, muted, false);
                fn.setGravity(Gravity.CENTER);
                root.addView(fn);
            }
            if (!d.record.reasons.isEmpty()) {
                int shown = 0;
                for (String reason : d.record.reasons.split("\n")) {
                    if (reason.trim().isEmpty() || shown++ >= 6) continue;
                    TextView item = tv(ctx, (red ? "✕  " : "!  ") + reason.trim(),
                            15, text, false);
                    item.setPadding(dp(ctx, 4), dp(ctx, 7), dp(ctx, 4), dp(ctx, 7));
                    item.setLineSpacing(0, 1.2f);
                    root.addView(item);
                }
            }
        }

        if (caution) {
            Button check = primaryButton(ctx, "Открыть Shield и проверить",
                    Color.rgb(18, 128, 92));
            check.setOnClickListener(v -> {
                dismiss(ctx);
                Intent i = new Intent(ctx, MainActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                ctx.startActivity(i);
            });
            root.addView(check);
            Button cont = ghostButton(ctx, "Продолжить установку", surface, text, border);
            cont.setOnClickListener(v -> {
                lastContinueKey = "caution";
                lastContinueAt = System.currentTimeMillis();
                dismiss(ctx);
            });
            root.addView(cont);
        } else {
            Button no = primaryButton(ctx, "Не устанавливать", color);
            no.setOnClickListener(v -> {
                dismiss(ctx);
                goHome(ctx);
            });
            root.addView(no);
            Button yes = ghostButton(ctx, "Всё равно продолжить", surface, text, border);
            yes.setOnClickListener(v -> {
                if (d.record != null) {
                    lastContinueKey = d.record.fileName + "|" + d.record.ts;
                    lastContinueAt = System.currentTimeMillis();
                }
                dismiss(ctx);
            });
            root.addView(yes);
        }

        // Back: red/yellow = do not install (go home); caution = back to installer.
        scroll.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_BACK
                    && event.getAction() == KeyEvent.ACTION_UP) {
                dismiss(ctx);
                if (!caution) goHome(ctx);
                return true;
            }
            return false;
        });
        return scroll;
    }

    private static void goHome(Context ctx) {
        Intent home = new Intent(Intent.ACTION_MAIN);
        home.addCategory(Intent.CATEGORY_HOME);
        home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(home);
    }

    private static TextView tv(Context ctx, String s, int sp, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(tr(ctx, s));
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private static Button primaryButton(Context ctx, String label, int color) {
        Button b = new Button(ctx);
        b.setText(tr(ctx, label));
        b.setTextSize(17);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Color.WHITE);
        b.setBackground(rounded(ctx, color, 16));
        b.setAllCaps(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, 60));
        lp.topMargin = dp(ctx, 22);
        b.setLayoutParams(lp);
        return b;
    }

    private static Button ghostButton(Context ctx, String label,
                                      int surface, int text, int border) {
        Button b = new Button(ctx);
        b.setText(tr(ctx, label));
        b.setTextSize(15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(text);
        GradientDrawable g = rounded(ctx, surface, 16);
        g.setStroke(dp(ctx, 1), border);
        b.setBackground(g);
        b.setAllCaps(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, 52));
        lp.topMargin = dp(ctx, 12);
        b.setLayoutParams(lp);
        return b;
    }
}
