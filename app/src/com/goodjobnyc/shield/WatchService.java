package com.goodjobnyc.shield;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Environment;
import android.os.FileObserver;
import android.os.IBinder;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Foreground service hosting two protection layers:
 *  - folder watchdog (FileObserver on Download/Telegram/WhatsApp),
 *  - overlay installer guard (UsageStats polling for the installer
 *    coming to the foreground; see OverlayGuard).
 * It runs when either layer is enabled, with a single notification.
 */
public class WatchService extends Service {
    private final List<FileObserver> observers = new ArrayList<>();
    private final ExecutorService exec = Executors.newSingleThreadExecutor();

    // Overlay guard polling state (poll thread only, except volatile).
    private volatile boolean polling = false;
    private Thread pollThread;
    private volatile String foregroundPkg = null;
    private String foregroundClass = null;
    private volatile boolean installerSession = false;
    private boolean sessionHandled = false;
    private volatile int sessionId = 0;
    private volatile String shownMode = null; // mode of overlay this session
    private long lastWarningAt = 0;
    private boolean firstPoll = true;
    // Cached readiness (permission checks are binder calls; at 200 ms
    // polling they would cost more than the usage query itself).
    private boolean readyCache = false;
    private boolean accessibilityCache = false;
    private long readyCheckedAt = 0;

    // Apps an APK install is typically launched from: while one is in
    // front, poll fast so the installer is caught within ~200 ms.
    private static final java.util.Set<String> RISK_FOREGROUND =
            new HashSet<>(java.util.Arrays.asList(
                    "com.sec.android.app.myfiles",          // Samsung My Files
                    "com.google.android.apps.nbu.files",    // Files by Google
                    "com.android.documentsui",
                    "com.google.android.documentsui",
                    "com.mi.android.globalFileexplorer",
                    "com.coloros.filemanager",
                    "org.telegram.messenger",
                    "com.whatsapp",
                    "com.android.chrome",
                    "com.sec.android.app.sbrowser"));

    private static boolean isRiskForeground(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (RISK_FOREGROUND.contains(pkg)) return true;
        String p = pkg.toLowerCase(Locale.ROOT);
        return p.contains("filemanager") || p.contains("myfiles")
                || p.contains("documentsui") || p.contains("fileexplorer");
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                "shield_watch", "GOOD JOB Shield", NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(
                "shield_alerts", "GOOD JOB Shield alerts", NotificationManager.IMPORTANCE_HIGH));
        SharedPreferences prefs = getSharedPreferences("shield", MODE_PRIVATE);
        boolean watcherOn = prefs.getBoolean("watcher", false);
        boolean overlayOn = OverlayGuard.isReady(this);
        int lang = MainActivity.lang(this);
        String text;
        if (watcherOn && overlayOn) {
            text = lang == 1 ? "Papkalar va o'rnatuvchi ekrani kuzatilmoqda"
                    : lang == 2 ? "Watching folders and the installer screen"
                    : "Сторожим папки и экран установщика";
        } else if (overlayOn) {
            text = lang == 1 ? "O'rnatuvchi himoyasi yoqilgan: APK o'rnatishdan oldin ogohlantirish"
                    : lang == 2 ? "Installer guard is on: warning before APK installation"
                    : "Защита установщика включена: предупреждение перед установкой APK";
        } else {
            text = lang == 1 ? "Papkalar kuzatilmoqda: niqoblangan APKlar tekshiriladi"
                    : lang == 2 ? "Watching folders: disguised APKs are checked"
                    : "Сторожим папки: замаскированные APK проверяются";
        }
        Notification n = new Notification.Builder(this, "shield_watch")
                .setContentTitle("GOOD JOB Shield")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setOngoing(true)
                .build();
        startForeground(1, n);

        String action = intent != null ? intent.getAction() : null;
        if ("rescan".equals(action)) {
            prefs.edit().remove("seen").apply();
            startWatching(true);
        } else if ("stop_watching".equals(action)) {
            stopWatching();
        } else if (watcherOn && observers.isEmpty()) {
            startWatching(false);
        } else if (!watcherOn && !observers.isEmpty()) {
            stopWatching();
        }
        ensurePolling();
        OverlayGuard.refreshArmed(this); // verdict ready before any install
        return START_STICKY;
    }

    static List<File> watchDirs() {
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

    // ---------- folder watchdog ----------

    private void startWatching(boolean force) {
        if (!observers.isEmpty() && !force) return;
        stopWatching();
        List<File> allDirs = new ArrayList<>();
        for (File d : watchDirs()) collectDirs(d, 0, allDirs);
        for (File dir : allDirs) {
            FileObserver observer = new FileObserver(dir,
                    FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO | FileObserver.CREATE) {
                @Override
                public void onEvent(int event, String path) {
                    if (path == null) return;
                    File f = new File(dir, path);
                    exec.execute(() -> {
                        try { Thread.sleep(2000); } catch (InterruptedException ignored) { }
                        checkFile(f);
                    });
                }
            };
            observer.startWatching();
            observers.add(observer);
        }
        // Initial sweep of recent files, recursively.
        exec.execute(() -> {
            long cutoff = System.currentTimeMillis() - 30L * 24 * 3600 * 1000;
            int[] counts = {0, 0};
            for (File dir : watchDirs()) sweep(dir, 0, cutoff, counts);
            getSharedPreferences("shield", MODE_PRIVATE).edit()
                    .putString("watcher_status", counts[0] + "/" + counts[1]).apply();
        });
    }

    private void stopWatching() {
        for (FileObserver o : observers) o.stopWatching();
        observers.clear();
    }

    private void collectDirs(File dir, int depth, List<File> out) {
        if (depth > 3 || !dir.isDirectory()) return;
        out.add(dir);
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) if (k.isDirectory()) collectDirs(k, depth + 1, out);
    }

    private void sweep(File dir, int depth, long cutoff, int[] counts) {
        if (depth > 4) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) sweep(f, depth + 1, cutoff, counts);
            else if (f.lastModified() > cutoff) {
                counts[0]++;
                if (checkFile(f)) counts[1]++;
            }
        }
    }

    static boolean looksLikeApk(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] magic = new byte[4];
            if (in.read(magic) != 4) return false;
            if (magic[0] != 'P' || magic[1] != 'K') return false;
        } catch (Exception e) {
            return false;
        }
        try (ZipFile zip = new ZipFile(f)) {
            boolean manifest = false, dex = false;
            java.util.Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                String name = en.nextElement().getName();
                if (name.equals("AndroidManifest.xml")) manifest = true;
                if (name.matches("classes\\d*\\.dex")) dex = true;
            }
            return manifest && dex;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean checkFile(File f) {
        try {
            if (!f.isFile() || f.length() < 10000 || f.length() > 300_000_000L) return false;
            SharedPreferences prefs = getSharedPreferences("shield", MODE_PRIVATE);
            String key = f.getAbsolutePath() + "|" + f.length() + "|" + f.lastModified();
            Set<String> seen = new HashSet<>(prefs.getStringSet("seen", new HashSet<>()));
            if (seen.contains(key)) return false;
            if (!looksLikeApk(f)) return false;
            seen.add(key);
            if (seen.size() > 500) seen.clear();
            prefs.edit().putStringSet("seen", seen).apply();

            MainActivity.Result r = MainActivity.scanPath(this, f);
            if (r.score < 20) return false; // clean: stay silent

            int lang = MainActivity.lang(this);
            boolean red = r.score >= 50;
            String title = red
                    ? (lang == 1 ? "O'RNATMANG: " : lang == 2 ? "DO NOT INSTALL: " : "НЕ УСТАНАВЛИВАТЬ: ") + f.getName()
                    : (lang == 1 ? "EHTIYOT BO'LING: " : lang == 2 ? "CAUTION: " : "ОСТОРОЖНО: ") + f.getName();
            String body = r.reasons.isEmpty() ? "" : MainActivity.tr(this, r.reasons.get(0));
            Intent open = new Intent(this, MainActivity.class);
            open.putExtra("path", f.getAbsolutePath());
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, key.hashCode(), open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification n = new Notification.Builder(this, "shield_alerts")
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build();
            getSystemService(NotificationManager.class).notify(key.hashCode(), n);
            return true;
        } catch (Exception ignored) { return false; }
    }

    // ---------- overlay installer guard polling ----------

    private void ensurePolling() {
        if (polling) return;
        polling = true;
        pollThread = new Thread(() -> {
            while (polling) {
                try {
                    pollTick();
                } catch (Exception ignored) { }
                try {
                    Thread.sleep(pollIntervalMs());
                } catch (InterruptedException e) {
                    break;
                }
            }
        }, "shield-overlay-poll");
        pollThread.setDaemon(true);
        pollThread.start();
    }

    /**
     * Adaptive polling (0.17): 200 ms while an install is plausible
     * (file manager / messenger / browser / installer in front, or a
     * fresh suspicious verdict armed), 1 s otherwise — the old fixed
     * rate, so idle battery cost does not grow — and 2 s while stood
     * down (permissions missing or accessibility guard in charge).
     */
    private long pollIntervalMs() {
        if (!readyCache || accessibilityCache) return 2000;
        if (installerSession || isRiskForeground(foregroundPkg)
                || OverlayGuard.hasFreshSuspicious()) return 200;
        return 1000;
    }

    private void refreshReadiness() {
        long now = System.currentTimeMillis();
        if (now - readyCheckedAt < 2000) return;
        readyCheckedAt = now;
        readyCache = OverlayGuard.isReady(this);
        accessibilityCache = InstallerGuardService.isEnabled(this);
    }

    private void pollTick() {
        // Stand down when permissions are missing or the accessibility
        // guard is on (it handles the installer itself; no doubles).
        refreshReadiness();
        if (!readyCache || accessibilityCache) {
            installerSession = false;
            sessionHandled = false;
            foregroundPkg = null;
            return;
        }
        String[] fg = queryForeground(firstPoll ? 60_000 : 5_000);
        firstPoll = false;
        if (fg == null) return; // no events in window: foreground unchanged
        String pkg = fg[0];
        String cls = fg[1];
        boolean changed = !pkg.equals(foregroundPkg)
                || (cls != null && !cls.equals(foregroundClass));
        foregroundPkg = pkg;
        foregroundClass = cls;
        if (!changed && installerSession) return;

        if (!InstallerGuardService.isInstaller(pkg)) {
            installerSession = false;
            sessionHandled = false;
            shownMode = null;
            return;
        }
        // Installer is in the foreground.
        if (!installerSession) {
            installerSession = true;
            sessionHandled = false;
            shownMode = null;
            sessionId++;
        }
        if (cls != null && cls.toLowerCase(Locale.ROOT).contains("uninstall")) {
            sessionHandled = true; // uninstall dialog: not our business
            return;
        }
        if (sessionHandled || OverlayGuard.isShowing()) return;
        sessionHandled = true;
        final int session = sessionId;

        // Instant pre-armed decision: no folder walk, no scanning, so
        // the overlay lands before a fast finger reaches Install.
        OverlayGuard.Decision d = OverlayGuard.evaluateFast(this);
        long now = System.currentTimeMillis();
        if (!"none".equals(d.mode)) {
            // User already chose "continue" for this file moments ago.
            String key = OverlayGuard.keyFor(d);
            boolean suppressed = (key.equals(OverlayGuard.lastContinueKey)
                    && now - OverlayGuard.lastContinueAt < 180_000)
                    || now - lastWarningAt < 10_000; // anti-spam cooldown
            if (!suppressed) {
                // The installer must still be in front.
                String[] fg2 = queryForeground(3_000);
                if (fg2 != null && !InstallerGuardService.isInstaller(fg2[0])) {
                    installerSession = false;
                    sessionHandled = false;
                    shownMode = null;
                    foregroundPkg = fg2[0];
                    foregroundClass = fg2[1];
                    return;
                }
                lastWarningAt = now;
                shownMode = d.mode;
                OverlayGuard.show(this, d);
            }
        }
        // Refine in the background: scan fresh files that arrived after
        // the armed record (or all fresh ones when nothing was armed).
        // Dedicated thread: the watchdog executor queues 2 s sleeps.
        if (d.needsBackgroundScan) {
            Thread t = new Thread(() -> refineDecision(session),
                    "shield-overlay-refine");
            t.setDaemon(true);
            t.start();
        }
    }

    private static int rank(String mode) {
        if ("red".equals(mode)) return 3;
        if ("yellow".equals(mode)) return 2;
        if ("caution".equals(mode)) return 1;
        return 0;
    }

    /**
     * Background refinement after the instant decision: full fresh-file
     * scan, then upgrade the on-screen warning if the newest file is
     * worse than what was shown, warn late if silence was wrong, or
     * dismiss a caution when the newest file turns out clean.
     */
    private void refineDecision(int session) {
        try {
            OverlayGuard.Decision d2 = OverlayGuard.evaluateWithScan(this);
            if (session != sessionId || !installerSession) return;
            // Installer must still be in front (scan may have taken a while).
            String[] fg = queryForeground(5_000);
            if (fg != null && !InstallerGuardService.isInstaller(fg[0])) return;
            long now = System.currentTimeMillis();
            String key = OverlayGuard.keyFor(d2);
            if (key.equals(OverlayGuard.lastContinueKey)
                    && now - OverlayGuard.lastContinueAt < 180_000) return;

            if ("none".equals(d2.mode)) {
                // Newest fresh file is clean (or Shield itself): a
                // caution overlay is no longer needed.
                if ("caution".equals(shownMode) && d2.record != null) {
                    shownMode = null;
                    OverlayGuard.dismiss(this);
                }
                return;
            }
            if ("caution".equals(d2.mode)) return; // nothing new learned
            boolean showing = OverlayGuard.isShowing();
            if (showing && rank(d2.mode) < rank(shownMode)) return;
            if (showing && rank(d2.mode) == rank(shownMode)
                    && key.equals(OverlayGuard.showingKey())) return;
            if (!showing && now - lastWarningAt < 10_000) return; // cooldown
            lastWarningAt = now;
            shownMode = d2.mode;
            OverlayGuard.showOrUpgrade(this, d2);
        } catch (Exception ignored) { }
    }

    /**
     * Latest foreground package/class from usage events, or null when the
     * window holds no resume/pause events. Event type 1 is
     * ACTIVITY_RESUMED (MOVE_TO_FOREGROUND before API 29), 2 is
     * ACTIVITY_PAUSED. A pause with no later resume means nothing is in
     * the foreground (screen off / home), reported as empty package.
     */
    private String[] queryForeground(long windowMs) {
        try {
            UsageStatsManager usm = getSystemService(UsageStatsManager.class);
            long now = System.currentTimeMillis();
            UsageEvents events = usm.queryEvents(now - windowMs, now);
            if (events == null) return null;
            UsageEvents.Event e = new UsageEvents.Event();
            String pkg = null;
            String cls = null;
            boolean any = false;
            while (events.hasNextEvent()) {
                events.getNextEvent(e);
                int type = e.getEventType();
                if (type == 1) { // resumed
                    pkg = e.getPackageName();
                    cls = e.getClassName();
                    any = true;
                } else if (type == 2) { // paused
                    if (pkg != null && pkg.equals(e.getPackageName())) {
                        pkg = "";
                        cls = null;
                    }
                    any = true;
                }
            }
            if (!any || pkg == null) return null;
            return new String[]{pkg, cls};
        } catch (Exception ex) {
            return null;
        }
    }

    @Override
    public void onDestroy() {
        polling = false;
        if (pollThread != null) pollThread.interrupt();
        OverlayGuard.dismiss(this);
        stopWatching();
        exec.shutdownNow();
        super.onDestroy();
    }
}
