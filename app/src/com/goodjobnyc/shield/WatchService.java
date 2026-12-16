package com.goodjobnyc.shield;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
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
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public class WatchService extends Service {
    private final List<FileObserver> observers = new ArrayList<>();
    private final ExecutorService exec = Executors.newSingleThreadExecutor();

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                "shield_watch", "GOOD JOB Shield", NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(
                "shield_alerts", "GOOD JOB Shield alerts", NotificationManager.IMPORTANCE_HIGH));
        int lang = getSharedPreferences("shield", MODE_PRIVATE).getInt("lang", 0);
        String text = lang == 1 ? "Papkalar kuzatilmoqda: niqoblangan APKlar tekshiriladi"
                : lang == 2 ? "Watching folders: disguised APKs are checked"
                : "Сторожим папки: замаскированные APK проверяются";
        Notification n = new Notification.Builder(this, "shield_watch")
                .setContentTitle("GOOD JOB Shield")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setOngoing(true)
                .build();
        startForeground(1, n);
        startWatching();
        return START_STICKY;
    }

    private List<File> watchDirs() {
        File root = Environment.getExternalStorageDirectory();
        String[] rel = {
                "Download",
                "Telegram/Telegram Documents",
                "Android/media/org.telegram.messenger/Telegram/Telegram Documents",
                "WhatsApp/Media/WhatsApp Documents",
                "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents",
                "Documents"
        };
        List<File> dirs = new ArrayList<>();
        for (String r : rel) {
            File d = new File(root, r);
            if (d.isDirectory()) dirs.add(d);
        }
        return dirs;
    }

    private void startWatching() {
        for (FileObserver o : observers) o.stopWatching();
        observers.clear();
        for (File dir : watchDirs()) {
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
            // Initial sweep of recent files in this folder.
            exec.execute(() -> {
                File[] files = dir.listFiles();
                if (files == null) return;
                long cutoff = System.currentTimeMillis() - 30L * 24 * 3600 * 1000;
                for (File f : files) {
                    if (f.isFile() && f.lastModified() > cutoff) checkFile(f);
                }
            });
        }
    }

    private boolean looksLikeApk(File f) {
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

    private void checkFile(File f) {
        try {
            if (!f.isFile() || f.length() < 10000 || f.length() > 300_000_000L) return;
            SharedPreferences prefs = getSharedPreferences("shield", MODE_PRIVATE);
            String key = f.getAbsolutePath() + "|" + f.length() + "|" + f.lastModified();
            Set<String> seen = new HashSet<>(prefs.getStringSet("seen", new HashSet<>()));
            if (seen.contains(key)) return;
            if (!looksLikeApk(f)) return;
            seen.add(key);
            if (seen.size() > 500) seen.clear();
            prefs.edit().putStringSet("seen", seen).apply();

            MainActivity.Result r = MainActivity.scanPath(this, f);
            if (r.score < 20) return; // clean: stay silent

            int lang = prefs.getInt("lang", 0);
            boolean red = r.score >= 50;
            String title = red
                    ? (lang == 1 ? "O'RNATMANG: " : lang == 2 ? "DO NOT INSTALL: " : "НЕ УСТАНАВЛИВАТЬ: ") + f.getName()
                    : (lang == 1 ? "EHTIYOT BO'LING: " : lang == 2 ? "CAUTION: " : "ОСТОРОЖНО: ") + f.getName();
            String body = r.reasons.isEmpty() ? "" : r.reasons.get(0);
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
        } catch (Exception ignored) { }
    }

    @Override
    public void onDestroy() {
        for (FileObserver o : observers) o.stopWatching();
        exec.shutdownNow();
        super.onDestroy();
    }
}
