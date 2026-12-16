package com.goodjobnyc.shield;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.List;
import java.util.Locale;

/**
 * On-device history of scan verdicts, used by the installer guard to
 * recognize what the system installer is about to install.
 * Stored in SharedPreferences as a small JSON array (newest last).
 */
public class ScanStore {
    private static final String KEY = "scan_records_v1";
    private static final int MAX_RECORDS = 100;
    private static final Object LOCK = new Object();

    public static class Record {
        public String label = "";
        public String pkg = "";
        public String fileName = "";
        public String path = "";
        public long mtime = 0;
        public int score = 0;
        public String reasons = ""; // newline-joined, Russian source strings
        public long ts = 0;
    }

    public static void record(Context ctx, MainActivity.Result r, File file) {
        if (r == null) return;
        synchronized (LOCK) {
            try {
                SharedPreferences prefs = ctx.getSharedPreferences("shield", Context.MODE_PRIVATE);
                JSONArray arr = load(prefs);
                String path = file != null ? file.getAbsolutePath() : "";
                // Drop older records for the same file or same package+label.
                JSONArray kept = new JSONArray();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    boolean sameFile = !path.isEmpty() && path.equals(o.optString("path"));
                    boolean sameApp = !r.pkg.isEmpty() && r.pkg.equals(o.optString("pkg"))
                            && r.fileName.equals(o.optString("file"));
                    if (!sameFile && !sameApp) kept.put(o);
                }
                JSONObject o = new JSONObject();
                o.put("label", r.appLabel);
                o.put("pkg", r.pkg);
                o.put("file", r.fileName);
                o.put("path", path);
                o.put("mtime", file != null ? file.lastModified() : 0);
                o.put("score", r.score);
                o.put("reasons", String.join("\n", r.reasons));
                o.put("ts", System.currentTimeMillis());
                kept.put(o);
                while (kept.length() > MAX_RECORDS) kept.remove(0);
                prefs.edit().putString(KEY, kept.toString()).apply();
            } catch (Exception ignored) { }
        }
        // Pre-arm the overlay guard verdict so installer-open handling
        // never has to scan or walk folders before warning (0.17).
        OverlayGuard.onScanRecorded(ctx);
    }

    public static boolean hasRecordFor(Context ctx, File f) {
        synchronized (LOCK) {
            try {
                JSONArray arr = load(ctx.getSharedPreferences("shield", Context.MODE_PRIVATE));
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    if (f.getAbsolutePath().equals(o.optString("path"))
                            && f.lastModified() == o.optLong("mtime")) return true;
                }
            } catch (Exception ignored) { }
            return false;
        }
    }

    /**
     * Finds the newest record whose app label, file name or package appears
     * in the installer window texts. Returns null when nothing matches.
     */
    public static Record findMatch(Context ctx, List<String> windowTexts) {
        if (windowTexts == null || windowTexts.isEmpty()) return null;
        synchronized (LOCK) {
            try {
                JSONArray arr = load(ctx.getSharedPreferences("shield", Context.MODE_PRIVATE));
                for (int i = arr.length() - 1; i >= 0; i--) {
                    JSONObject o = arr.getJSONObject(i);
                    Record rec = fromJson(o);
                    if (matches(rec, windowTexts)) return rec;
                }
            } catch (Exception ignored) { }
            return null;
        }
    }

    /** Newest record scanned at or after sinceTs, or null. */
    public static Record newestSince(Context ctx, long sinceTs) {
        synchronized (LOCK) {
            try {
                JSONArray arr = load(ctx.getSharedPreferences("shield", Context.MODE_PRIVATE));
                for (int i = arr.length() - 1; i >= 0; i--) {
                    JSONObject o = arr.getJSONObject(i);
                    if (o.optLong("ts") >= sinceTs) return fromJson(o);
                }
            } catch (Exception ignored) { }
            return null;
        }
    }

    private static boolean matches(Record rec, List<String> texts) {
        String[] candidates = {rec.label, rec.fileName, rec.pkg};
        for (String cand : candidates) {
            if (cand == null || cand.trim().length() < 3) continue;
            String c = cand.trim().toLowerCase(Locale.ROOT);
            for (String t : texts) {
                if (t == null) continue;
                String text = t.trim().toLowerCase(Locale.ROOT);
                if (text.equals(c)) return true;
                // Substring only for distinctive names, to avoid generic hits.
                if (c.length() >= 5 && text.contains(c)) return true;
            }
        }
        return false;
    }

    private static JSONArray load(SharedPreferences prefs) {
        try {
            String s = prefs.getString(KEY, null);
            if (s != null) return new JSONArray(s);
        } catch (Exception ignored) { }
        return new JSONArray();
    }

    private static Record fromJson(JSONObject o) {
        Record r = new Record();
        r.label = o.optString("label");
        r.pkg = o.optString("pkg");
        r.fileName = o.optString("file");
        r.path = o.optString("path");
        r.mtime = o.optLong("mtime");
        r.score = o.optInt("score");
        r.reasons = o.optString("reasons");
        r.ts = o.optLong("ts");
        return r;
    }
}
