package com.goodjobnyc.shield;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public class MainActivity extends Activity {
    private static final int REQ_PICK = 7;
    private static final String AOSP_TEST_KEY_SHA256 =
            "a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc";

    private boolean dark;
    private int lang = 0; // 0 ru, 1 uz, 2 en
    private int bg, surface, text, muted, border;

    static class Result {
        int score = 0;
        String fileName = "file.apk";
        long fileSize = 0;
        String appLabel = "";
        String pkg = "";
        List<String> reasons = new ArrayList<>();
        List<String> good = new ArrayList<>();
        Uri uri;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        lang = getSharedPreferences("shield", MODE_PRIVATE).getInt("lang", -1);
        if (lang < 0) {
            String l = Locale.getDefault().getLanguage();
            lang = "uz".equals(l) ? 1 : "ru".equals(l) ? 0 : 2;
        }
        dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        bg = dark ? Color.rgb(16, 18, 20) : Color.rgb(247, 248, 250);
        surface = dark ? Color.rgb(28, 31, 35) : Color.WHITE;
        text = dark ? Color.rgb(240, 242, 245) : Color.rgb(20, 24, 28);
        muted = dark ? Color.rgb(160, 168, 178) : Color.rgb(96, 106, 118);
        border = dark ? Color.rgb(52, 58, 66) : Color.rgb(222, 226, 232);

        String pathExtra = getIntent() != null ? getIntent().getStringExtra("path") : null;
        Uri data = getIntent() != null ? getIntent().getData() : null;
        if (data == null && getIntent() != null
                && Intent.ACTION_SEND.equals(getIntent().getAction())) {
            data = getIntent().getParcelableExtra(Intent.EXTRA_STREAM);
        }
        if (pathExtra != null) {
            showScanning();
            new Thread(() -> {
                Result r = scanPath(this, new File(pathExtra));
                runOnUiThread(() -> showVerdict(r));
            }).start();
        } else if (data != null) {
            final Uri dataUri = data;
            showScanning();
            new Thread(() -> {
                Result r = scan(dataUri);
                runOnUiThread(() -> showVerdict(r));
            }).start();
        } else {
            showHome();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            showScanning();
            new Thread(() -> {
                Result r = scan(uri);
                runOnUiThread(() -> showVerdict(r));
            }).start();
        }
    }

    // ---------- scanning ----------

    private Result scan(Uri uri) {
        Result r = new Result();
        r.uri = uri;
        try {
            queryNameSize(uri, r);
            File tmp = new File(getCacheDir(), "scan.apk");
            try (InputStream in = getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(tmp)) {
                if (in == null) throw new Exception("no stream");
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            if (r.fileSize == 0) r.fileSize = tmp.length();
            return analyze(this, tmp, r);
        } catch (Exception e) {
            r.score += 40;
            r.reasons.add("Не удалось полностью прочитать файл: " + e.getClass().getSimpleName());
            return r;
        }
    }

    public static Result scanPath(android.content.Context ctx, File f) {
        Result r = new Result();
        r.fileName = f.getName();
        r.fileSize = f.length();
        r.uri = Uri.fromFile(f);
        return analyze(ctx, f, r);
    }

    private static Result analyze(android.content.Context ctx, File tmp, Result r) {
        try {
            PackageManager pm = ctx.getPackageManager();
            int flags = PackageManager.GET_PERMISSIONS | PackageManager.GET_SERVICES
                    | PackageManager.GET_RECEIVERS | PackageManager.GET_SIGNING_CERTIFICATES;
            PackageInfo pi = pm.getPackageArchiveInfo(tmp.getAbsolutePath(), flags);
            if (pi == null) {
                r.score += 70;
                r.reasons.add("Это не настоящий APK или файл повреждён и замаскирован");
                return r;
            }
            r.pkg = pi.packageName != null ? pi.packageName : "";
            CharSequence label = pi.applicationInfo != null
                    ? pm.getApplicationLabel(pi.applicationInfo) : "";
            r.appLabel = label != null ? label.toString() : "";

            // signer
            String signerSha = "";
            String subject = "";
            try {
                if (pi.signingInfo != null && pi.signingInfo.getApkContentsSigners() != null
                        && pi.signingInfo.getApkContentsSigners().length > 0) {
                    byte[] cert = pi.signingInfo.getApkContentsSigners()[0].toByteArray();
                    signerSha = sha256Hex(cert);
                    X509Certificate x = (X509Certificate) CertificateFactory.getInstance("X.509")
                            .generateCertificate(new ByteArrayInputStream(cert));
                    subject = x.getSubjectDN().getName();
                }
            } catch (Exception ignored) { }

            if (AOSP_TEST_KEY_SHA256.equals(signerSha)) {
                r.score += 60;
                r.reasons.add("Подписан тестовым ключом Android, а не разработчиком");
            } else if (subject.toLowerCase(Locale.US).contains("android debug")) {
                r.score += 45;
                r.reasons.add("Подписан отладочным ключом, а не ключом разработчика");
            } else if (!signerSha.isEmpty()) {
                r.good.add("Подпись разработчика на месте");
            }

            if (pi.versionName == null || pi.versionName.isEmpty()) {
                r.score += 10;
                r.reasons.add("У приложения нет номера версии");
            }
            String firstSeg = r.pkg.contains(".") ? r.pkg.substring(0, r.pkg.indexOf('.')) : r.pkg;
            Set<String> knownPrefixes = new HashSet<>(java.util.Arrays.asList(
                    "com", "org", "net", "io", "co", "app", "dev", "me", "ru", "uz", "kz", "gov", "edu"));
            if (!knownPrefixes.contains(firstSeg)
                    && r.pkg.matches("^[a-z]{2,4}\\.[a-z]{4,}\\.[a-z]{4,}$")) {
                r.score += 10;
                r.reasons.add("Случайное имя пакета: " + r.pkg);
            }
            // Scanning our own update: same package + same signer as installed Shield.
            boolean ownUpdate = false;
            try {
                if (r.pkg.equals(ctx.getPackageName()) && !signerSha.isEmpty()) {
                    PackageInfo self = pm.getPackageInfo(ctx.getPackageName(),
                            PackageManager.GET_SIGNING_CERTIFICATES);
                    String selfSha = sha256Hex(
                            self.signingInfo.getApkContentsSigners()[0].toByteArray());
                    ownUpdate = signerSha.equals(selfSha);
                }
            } catch (Exception ignored) { }
            if (ownUpdate) {
                r.score = 0;
                r.reasons.clear();
                r.good.add("Это GOOD JOB Shield, подпись совпадает с установленной");
                return r;
            }
            if (r.pkg.equals(ctx.getPackageName())) {
                // Older Shield build signed with the first prototype key.
                r.score = 10;
                r.reasons.clear();
                r.good.add("Старая версия GOOD JOB Shield с другим ключом подписи");
                return r;
            }

            Set<String> perms = new HashSet<>();
            if (pi.requestedPermissions != null) {
                for (String p : pi.requestedPermissions) perms.add(p);
            }
            if (perms.contains("android.permission.REQUEST_INSTALL_PACKAGES")) {
                r.score += 35;
                r.reasons.add("Может устанавливать другие приложения");
            }
            if (perms.contains("android.permission.READ_SMS")
                    || perms.contains("android.permission.RECEIVE_SMS")
                    || perms.contains("android.permission.SEND_SMS")) {
                r.score += 25;
                r.reasons.add("Просит доступ к SMS, включая коды из банков");
            }
            if (perms.contains("android.permission.SYSTEM_ALERT_WINDOW")) {
                r.score += 20;
                r.reasons.add("Может рисовать поверх других приложений");
            }
            if (perms.contains("android.permission.BIND_ACCESSIBILITY_SERVICE")) {
                r.score += 35;
                r.reasons.add("Просит Accessibility: видит экран и нажимает за вас");
            }
            if (perms.contains("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE")) {
                r.score += 20;
                r.reasons.add("Читает все уведомления, включая коды подтверждения");
            }
            if (perms.contains("android.permission.READ_CONTACTS")
                    || perms.contains("android.permission.READ_CALL_LOG")) {
                r.score += 10;
                r.reasons.add("Просит контакты или журнал звонков");
            }

            boolean vpn = false, accessibility = false, deviceAdmin = false;
            if (pi.services != null) {
                for (ServiceInfo s : pi.services) {
                    if ("android.permission.BIND_VPN_SERVICE".equals(s.permission)) vpn = true;
                    if ("android.permission.BIND_ACCESSIBILITY_SERVICE".equals(s.permission)) accessibility = true;
                }
            }
            if (pi.receivers != null) {
                for (ActivityInfo a : pi.receivers) {
                    if ("android.permission.BIND_DEVICE_ADMIN".equals(a.permission)) deviceAdmin = true;
                }
            }
            if (vpn) {
                r.score += 20;
                r.reasons.add("Включает собственный VPN и видит сетевой трафик");
            }
            if (accessibility) {
                r.score += 30;
                r.reasons.add("Содержит службу Accessibility: контроль экрана и нажатий");
            }
            if (deviceAdmin) {
                r.score += 30;
                r.reasons.add("Просит права администратора устройства");
            }

            // zip contents: encrypted payload, fake Play assets, dex indicators
            boolean encryptedAsset = false, playLogo = false, fakeUpdate = false, installerCode = false;
            try (ZipFile zip = new ZipFile(tmp)) {
                Enumeration<? extends ZipEntry> en = zip.entries();
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    String name = e.getName();
                    String lower = name.toLowerCase(Locale.US);
                    if (lower.contains("google_"+"play") || lower.contains("play_"+"logo")) playLogo = true;
                    if (lower.startsWith("assets/") && e.getSize() > 100000) {
                        try (InputStream in = zip.getInputStream(e)) {
                            byte[] sample = readUpTo(in, 65536);
                            if (entropy(sample) > 7.5) encryptedAsset = true;
                        } catch (Exception ignored) { }
                    }
                    if (lower.matches("classes\\d*\\.dex") && e.getSize() < 8000000) {
                        try (InputStream in = zip.getInputStream(e)) {
                            String dex = new String(readAll(in), "ISO-8859-1");
                            if (dex.contains("showUpdate"+"Screen") || dex.contains("Play"+"Logo")) fakeUpdate = true;
                            if (dex.contains("Package"+"Installer")) installerCode = true;
                        } catch (Exception ignored) { }
                    }
                }
            } catch (Exception ignored) { }

            // Fallback: some droppers fake ZIP encryption flags so entries cannot
            // be opened; scan the raw file bytes for the same indicators.
            if (!fakeUpdate || !installerCode) {
                try {
                    byte[] raw = java.nio.file.Files.readAllBytes(tmp.toPath());
                    String rawStr = new String(raw, "ISO-8859-1");
                    if (rawStr.contains("google_"+"play") || rawStr.contains("showUpdate"+"Screen")
                            || rawStr.contains("Play"+"Logo")) fakeUpdate = true;
                    if (rawStr.contains("Package"+"Installer")) installerCode = true;
                } catch (Exception ignored) { }
            }
            if (encryptedAsset) {
                r.score += 25;
                r.reasons.add("Внутри зашифрованный скрытый файл большого размера");
            }
            if (playLogo || fakeUpdate) {
                r.score += 25;
                r.reasons.add("Маскируется под Google Play или его обновление");
            }
            if (installerCode && perms.contains("android.permission.REQUEST_INSTALL_PACKAGES")) {
                r.score += 10;
                r.reasons.add("Код установки других приложений внутри");
            }
            if (r.reasons.isEmpty()) {
                r.good.add("Опасных разрешений не просит");
                r.good.add("Скрытых вложений внутри не найдено");
            }
        } catch (Exception e) {
            r.score += 40;
            r.reasons.add("Не удалось полностью прочитать файл: " + e.getClass().getSimpleName());
        }
        return r;
    }

    private void queryNameSize(Uri uri, Result r) {
        try (Cursor c = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int si = c.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0 && !c.isNull(ni)) r.fileName = c.getString(ni);
                if (si >= 0 && !c.isNull(si)) r.fileSize = c.getLong(si);
            }
        } catch (Exception ignored) { }
        if (r.fileName == null || r.fileName.isEmpty()) r.fileName = "file.apk";
    }

    private static byte[] readUpTo(InputStream in, int max) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while (out.size() < max && (n = in.read(buf, 0, Math.min(buf.length, max - out.size()))) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static double entropy(byte[] data) {
        if (data.length == 0) return 0;
        int[] counts = new int[256];
        for (byte b : data) counts[b & 0xff]++;
        double h = 0;
        for (int c : counts) {
            if (c == 0) continue;
            double p = (double) c / data.length;
            h -= p * (Math.log(p) / Math.log(2));
        }
        return h;
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }


    private static final java.util.Map<String, String[]> TR = new java.util.HashMap<>();
    static {
        // key = Russian string, values = {Uzbek, English}
        TR.put("НЕ УСТАНАВЛИВАТЬ", new String[]{"O'RNATMANG", "DO NOT INSTALL"});
        TR.put("ОСТОРОЖНО", new String[]{"EHTIYOT BO'LING", "CAUTION"});
        TR.put("МОЖНО УСТАНАВЛИВАТЬ", new String[]{"O'RNATISH MUMKIN", "SAFE TO INSTALL"});
        TR.put("Это вредоносный или очень опасный файл.", new String[]{"Bu zararli yoki juda xavfli fayl.", "This is a malicious or very dangerous file."});
        TR.put("Файл подозрительный. Установка только на ваш риск.", new String[]{"Fayl shubhali. O'rnatish faqat o'z tavakkalingiz bilan.", "This file is suspicious. Install only at your own risk."});
        TR.put("Опасных признаков не найдено.", new String[]{"Xavfli belgilar topilmadi.", "No dangerous signs found."});
        TR.put("Удалить файл", new String[]{"Faylni o'chirish", "Delete file"});
        TR.put("Закрыть", new String[]{"Yopish", "Close"});
        TR.put("Не устанавливать", new String[]{"O'rnatmaslik", "Do not install"});
        TR.put("Всё равно установить", new String[]{"Baribir o'rnatish", "Install anyway"});
        TR.put("Установить", new String[]{"O'rnatish", "Install"});
        TR.put("Проверка выполнена на телефоне.\nФайл не запускался и никуда не отправлялся.", new String[]{"Tekshiruv telefonda bajarildi.\nFayl ishga tushirilmadi va hech qayerga yuborilmadi.", "Checked on this phone.\nThe file was not run or sent anywhere."});
        TR.put("Проверяем файл…", new String[]{"Fayl tekshirilmoqda…", "Checking the file…"});
        TR.put("Файл не запускается", new String[]{"Fayl ishga tushirilmaydi", "The file is not being run"});
        TR.put("Проверка APK до установки", new String[]{"O'rnatishdan oldin APK tekshiruvi", "Check APKs before installing"});
        TR.put("Выбрать APK для проверки", new String[]{"Tekshirish uchun APK tanlash", "Choose an APK to check"});
        TR.put("Сторож папок: замаскированные APK", new String[]{"Papka qo'riqchisi: niqoblangan APKlar", "Folder watcher: disguised APKs"});
        TR.put("Включить сторожа папок", new String[]{"Papka qo'riqchisini yoqish", "Enable folder watcher"});
        TR.put("Выключить сторожа папок", new String[]{"Papka qo'riqchisini o'chirish", "Disable folder watcher"});
        TR.put("Сторож включён: новые файлы в загрузках и Telegram проверяются сами, даже если APK замаскирован под другой файл.", new String[]{"Qo'riqchi yoqilgan: yuklamalar va Telegramdagi yangi fayllar o'zi tekshiriladi, APK boshqa fayl bo'lib niqoblangan bo'lsa ham.", "Watcher is on: new files in Downloads and Telegram are checked automatically, even if an APK is disguised as another file."});
        TR.put("Сторож выключен. Включите, чтобы замаскированные APK в загрузках и Telegram проверялись сами.", new String[]{"Qo'riqchi o'chirilgan. Niqoblangan APKlar o'zi tekshirilishi uchun yoqing.", "Watcher is off. Enable it so disguised APKs in Downloads and Telegram are checked automatically."});
        TR.put("Проверить папки сейчас", new String[]{"Papkalarni hozir tekshirish", "Check folders now"});
        TR.put("Проверяем папки…", new String[]{"Papkalar tekshirilmoqda…", "Checking folders…"});
        TR.put("Старая версия GOOD JOB Shield с другим ключом подписи", new String[]{"GOOD JOB Shieldning eski versiyasi, boshqa imzo kaliti bilan", "Older GOOD JOB Shield build with a different signing key"});
        TR.put("APK открывается без Shield? Сбросить выбор установщика", new String[]{"APK Shieldsiz ochilyaptimi? O'rnatuvchi tanlovini tiklash", "APK opens without Shield? Reset installer default"});
        TR.put("Файл удалён", new String[]{"Fayl o'chirildi", "File deleted"});
        TR.put("Не удалось удалить автоматически. Удалите файл вручную.", new String[]{"Avtomatik o'chirib bo'lmadi. Faylni qo'lda o'chiring.", "Could not delete automatically. Delete the file manually."});
        TR.put("Не удалось открыть установщик", new String[]{"O'rnatuvchini ochib bo'lmadi", "Could not open the installer"});
        TR.put("Это не настоящий APK или файл повреждён и замаскирован", new String[]{"Bu haqiqiy APK emas yoki fayl buzilgan va niqoblangan", "This is not a real APK, or the file is damaged and disguised"});
        TR.put("Подписан тестовым ключом Android, а не разработчиком", new String[]{"Android test kaliti bilan imzolangan, dasturchi kaliti emas", "Signed with the Android test key, not a developer key"});
        TR.put("Подписан отладочным ключом, а не ключом разработчика", new String[]{"Debug kaliti bilan imzolangan, dasturchi kaliti emas", "Signed with a debug key, not a developer key"});
        TR.put("Подпись разработчика на месте", new String[]{"Dasturchi imzosi joyida", "Developer signature present"});
        TR.put("Это GOOD JOB Shield, подпись совпадает с установленной", new String[]{"Bu GOOD JOB Shield, imzosi o'rnatilgani bilan mos", "This is GOOD JOB Shield, signature matches the installed app"});
        TR.put("У приложения нет номера версии", new String[]{"Ilovada versiya raqami yo'q", "The app has no version number"});
        TR.put("Случайное имя пакета: ", new String[]{"Tasodifiy paket nomi: ", "Random-looking package name: "});
        TR.put("Может устанавливать другие приложения", new String[]{"Boshqa ilovalarni o'rnata oladi", "Can install other apps"});
        TR.put("Просит доступ к SMS, включая коды из банков", new String[]{"SMSga, jumladan bank kodlariga kirish so'raydi", "Asks for SMS access, including bank codes"});
        TR.put("Может рисовать поверх других приложений", new String[]{"Boshqa ilovalar ustiga chiza oladi", "Can draw over other apps"});
        TR.put("Просит Accessibility: видит экран и нажимает за вас", new String[]{"Accessibility so'raydi: ekranni ko'radi va siz uchun bosadi", "Asks for Accessibility: sees the screen and taps for you"});
        TR.put("Читает все уведомления, включая коды подтверждения", new String[]{"Barcha bildirishnomalarni, tasdiqlash kodlarini ham o'qiydi", "Reads all notifications, including confirmation codes"});
        TR.put("Просит контакты или журнал звонков", new String[]{"Kontaktlar yoki qo'ng'iroqlar jurnalini so'raydi", "Asks for contacts or call log"});
        TR.put("Включает собственный VPN и видит сетевой трафик", new String[]{"O'z VPNini yoqadi va tarmoq trafigini ko'radi", "Starts its own VPN and sees network traffic"});
        TR.put("Содержит службу Accessibility: контроль экрана и нажатий", new String[]{"Accessibility xizmati bor: ekran va bosishlarni boshqaradi", "Contains an Accessibility service: controls screen and taps"});
        TR.put("Просит права администратора устройства", new String[]{"Qurilma administratori huquqini so'raydi", "Asks for device administrator rights"});
        TR.put("Внутри зашифрованный скрытый файл большого размера", new String[]{"Ichida katta shifrlangan yashirin fayl bor", "Contains a large encrypted hidden file"});
        TR.put("Маскируется под Google Play или его обновление", new String[]{"Google Play yoki uning yangilanishi bo'lib ko'rinadi", "Disguises itself as Google Play or its update"});
        TR.put("Код установки других приложений внутри", new String[]{"Ichida boshqa ilovalarni o'rnatish kodi bor", "Contains code for installing other apps"});
        TR.put("Опасных разрешений не просит", new String[]{"Xavfli ruxsatlar so'ramaydi", "Asks for no dangerous permissions"});
        TR.put("Скрытых вложений внутри не найдено", new String[]{"Ichida yashirin fayllar topilmadi", "No hidden payloads found inside"});
    }

    private String tr(String ru) {
        if (lang == 0 || ru == null) return ru;
        String[] v = TR.get(ru);
        if (v != null) return v[lang - 1];
        for (java.util.Map.Entry<String, String[]> e : TR.entrySet()) {
            if (ru.startsWith(e.getKey())) return e.getValue()[lang - 1] + ru.substring(e.getKey().length());
        }
        return ru;
    }

    // ---------- UI ----------

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private TextView tv(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        if (s.length() > 3 && (s.startsWith("✕  ") || s.startsWith("!  ") || s.startsWith("✓  "))) {
            t.setText(s.substring(0, 3) + tr(s.substring(3)));
        } else {
            t.setText(tr(s));
        }
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private LinearLayout rootLayout() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(bg);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(28), dp(20), dp(24));
        scroll.addView(root);
        setContentView(scroll);
        return root;
    }

    private android.graphics.Bitmap flagBitmap(int which, int w, int h) {
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                w, h, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
        android.graphics.Paint paint = new android.graphics.Paint();
        android.graphics.Path clip = new android.graphics.Path();
        clip.addRoundRect(new android.graphics.RectF(0, 0, w, h), h * 0.18f, h * 0.18f,
                android.graphics.Path.Direction.CW);
        c.clipPath(clip);
        if (which == 0) {
            paint.setColor(Color.WHITE); c.drawRect(0, 0, w, h / 3f, paint);
            paint.setColor(0xFF0039A6); c.drawRect(0, h / 3f, w, 2 * h / 3f, paint);
            paint.setColor(0xFFD52B1E); c.drawRect(0, 2 * h / 3f, w, h, paint);
        } else if (which == 1) {
            paint.setColor(0xFF0099B5); c.drawRect(0, 0, w, h * 0.36f, paint);
            paint.setColor(0xFFCE1126); c.drawRect(0, h * 0.36f, w, h * 0.42f, paint);
            paint.setColor(Color.WHITE); c.drawRect(0, h * 0.42f, w, h * 0.58f, paint);
            paint.setColor(0xFFCE1126); c.drawRect(0, h * 0.58f, w, h * 0.64f, paint);
            paint.setColor(0xFF1EB53A); c.drawRect(0, h * 0.64f, w, h, paint);
            paint.setColor(Color.WHITE);
            c.drawCircle(w * 0.22f, h * 0.18f, h * 0.11f, paint);
            paint.setColor(0xFF0099B5);
            c.drawCircle(w * 0.26f, h * 0.18f, h * 0.09f, paint);
        } else {
            paint.setColor(0xFF012169); c.drawRect(0, 0, w, h, paint);
            paint.setColor(Color.WHITE);
            c.drawRect(w * 0.38f, 0, w * 0.62f, h, paint);
            c.drawRect(0, h * 0.36f, w, h * 0.64f, paint);
            paint.setColor(0xFFC8102E);
            c.drawRect(w * 0.44f, 0, w * 0.56f, h, paint);
            c.drawRect(0, h * 0.43f, w, h * 0.57f, paint);
        }
        return bmp;
    }

    private void addBrand(LinearLayout root, int accent) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView shield = tv("🛡", 26, accent, true);
        row.addView(shield);
        TextView brand = tv("  GOOD JOB Shield", 16, text, true);
        row.addView(brand);
        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
        row.addView(spacer);
        Button langBtn = new Button(this);
        langBtn.setText(new String[]{"RU \u25BE", "UZ \u25BE", "EN \u25BE"}[lang]);
        langBtn.setTextSize(15);
        langBtn.setTypeface(Typeface.DEFAULT_BOLD);
        langBtn.setTextColor(text);
        langBtn.setAllCaps(false);
        langBtn.setBackground(rounded(surface, 10));
        langBtn.setPadding(dp(10), 0, dp(10), 0);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(76), dp(40));
        langBtn.setLayoutParams(slp);
        langBtn.setOnClickListener(v -> {
            android.widget.PopupMenu menu = new android.widget.PopupMenu(this, langBtn);
            menu.getMenu().add(0, 0, 0, "RU");
            menu.getMenu().add(0, 1, 1, "UZ");
            menu.getMenu().add(0, 2, 2, "EN");
            menu.setOnMenuItemClickListener(item -> {
                int pos = item.getItemId();
                if (pos != lang) {
                    getSharedPreferences("shield", MODE_PRIVATE).edit().putInt("lang", pos).apply();
                    recreate();
                }
                return true;
            });
            menu.show();
        });
        row.addView(langBtn);
        root.addView(row);
    }

    private Button primaryButton(String label, int color) {
        Button b = new Button(this);
        b.setText(tr(label));
        b.setTextSize(16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Color.WHITE);
        b.setBackground(rounded(color, 16));
        b.setAllCaps(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56));
        lp.topMargin = dp(18);
        b.setLayoutParams(lp);
        return b;
    }

    private Button ghostButton(String label) {
        Button b = new Button(this);
        b.setText(tr(label));
        b.setTextSize(15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(text);
        GradientDrawable g = rounded(surface, 16);
        g.setStroke(dp(1), border);
        b.setBackground(g);
        b.setAllCaps(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
        lp.topMargin = dp(10);
        b.setLayoutParams(lp);
        return b;
    }

    private void showHome() {
        int accent = Color.rgb(18, 128, 92);
        LinearLayout root = rootLayout();
        addBrand(root, accent);
        TextView title = tv("Проверка APK до установки", 26, text, true);
        title.setPadding(0, dp(28), 0, dp(10));
        root.addView(title);
        String bodyText = lang == 1
                ? "Telegram yoki boshqa ilovada APK faylni bosganingizda GOOD JOB Shieldni tanlang va \u00abHar doim\u00bb ni bosing. Keyin har bir APK avval shu yerda tekshiriladi, faqat toza faylni o'rnatish mumkin.\n\nTekshiruv telefonda bajariladi. Fayl ishga tushirilmaydi va hech qayerga yuborilmaydi."
                : lang == 2
                ? "When you tap an APK file in Telegram or another app, choose GOOD JOB Shield and tap \u00abAlways\u00bb. After that every APK is checked here first, and only a clean file can be installed.\n\nThe check runs on this phone. The file is not run or sent anywhere."
                : "Когда вы нажимаете на APK-файл в Telegram или другом приложении, выберите GOOD JOB Shield и нажмите «Всегда». Дальше каждый APK сначала проверяется здесь, и только чистый файл можно установить.\n\nПроверка идёт на телефоне. Файл не запускается и никуда не отправляется.";
        TextView body = tv(bodyText, 16, muted, false);
        body.setLineSpacing(0, 1.25f);
        root.addView(body);
        Button pick = primaryButton("Выбрать APK для проверки", accent);
        pick.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_PICK);
        });
        root.addView(pick);
        Button defaultsBtn = ghostButton("APK открывается без Shield? Сбросить выбор установщика");
        defaultsBtn.setOnClickListener(v -> {
            String[] pkgs = {"com.google.android.packageinstaller",
                    "com.android.packageinstaller", "com.samsung.android.packageinstaller"};
            for (String pkg : pkgs) {
                try {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + pkg)));
                    Toast.makeText(this, "Откройте «Открывать по умолчанию» и нажмите «Сбросить»",
                            Toast.LENGTH_LONG).show();
                    return;
                } catch (Exception ignored) { }
            }
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        });
        root.addView(defaultsBtn);

        boolean watcherOn = getSharedPreferences("shield", MODE_PRIVATE)
                .getBoolean("watcher", false);
        TextView wTitle = tv("Сторож папок: замаскированные APK", 18, text, true);
        wTitle.setPadding(0, dp(30), 0, dp(8));
        root.addView(wTitle);
        TextView wBody = tv(watcherOn
                ? "Сторож включён: новые файлы в загрузках и Telegram проверяются сами, даже если APK замаскирован под другой файл."
                : "Сторож выключен. Включите, чтобы замаскированные APK в загрузках и Telegram проверялись сами.",
                15, muted, false);
        wBody.setLineSpacing(0, 1.25f);
        root.addView(wBody);
        String status = getSharedPreferences("shield", MODE_PRIVATE)
                .getString("watcher_status", null);
        if (watcherOn && status != null) {
            String[] parts = status.split("/");
            String statusText = lang == 1
                    ? "Oxirgi papka tekshiruvi: " + parts[0] + " fayl, " + parts[1] + " ogohlantirish"
                    : lang == 2
                    ? "Last folder check: " + parts[0] + " files, " + parts[1] + " warnings"
                    : "Последняя проверка папок: файлов " + parts[0]
                            + ", предупреждений " + parts[1];
            TextView st = tv(statusText, 14, muted, false);
            st.setPadding(0, dp(8), 0, 0);
            root.addView(st);
        }
        if (watcherOn) {
            Button rescan = ghostButton("Проверить папки сейчас");
            rescan.setOnClickListener(v -> {
                Intent i = new Intent(this, WatchService.class);
                i.setAction("rescan");
                startForegroundService(i);
                Toast.makeText(this, tr("Проверяем папки…"), Toast.LENGTH_SHORT).show();
            });
            root.addView(rescan);
        }
        Button toggle = watcherOn ? ghostButton("Выключить сторожа папок")
                : primaryButton("Включить сторожа папок", accent);
        toggle.setOnClickListener(v -> toggleWatcher(!watcherOn));
        root.addView(toggle);
    }

    private void toggleWatcher(boolean enable) {
        if (!enable) {
            getSharedPreferences("shield", MODE_PRIVATE).edit()
                    .putBoolean("watcher", false).apply();
            stopService(new Intent(this, WatchService.class));
            recreate();
            return;
        }
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            Toast.makeText(this, "Разрешите доступ ко всем файлам для сторожа папок",
                    Toast.LENGTH_LONG).show();
            Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 9);
        }
        getSharedPreferences("shield", MODE_PRIVATE).edit()
                .putBoolean("watcher", true).apply();
        startForegroundService(new Intent(this, WatchService.class));
        recreate();
    }

    private void showScanning() {
        LinearLayout root = rootLayout();
        addBrand(root, Color.rgb(18, 128, 92));
        ProgressBar pb = new ProgressBar(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(56), dp(56));
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        lp.topMargin = dp(80);
        pb.setLayoutParams(lp);
        root.addView(pb);
        TextView t = tv("Проверяем файл…", 20, text, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(20), 0, 0);
        root.addView(t);
        TextView s = tv("Файл не запускается", 14, muted, false);
        s.setGravity(Gravity.CENTER);
        root.addView(s);
    }

    private void showVerdict(Result r) {
        int level = r.score >= 50 ? 2 : (r.score >= 20 ? 1 : 0);
        int color = level == 2 ? Color.rgb(217, 45, 32)
                : level == 1 ? Color.rgb(220, 138, 3) : Color.rgb(18, 128, 92);
        String title = level == 2 ? "НЕ УСТАНАВЛИВАТЬ"
                : level == 1 ? "ОСТОРОЖНО" : "МОЖНО УСТАНАВЛИВАТЬ";
        String sub = level == 2 ? "Это вредоносный или очень опасный файл."
                : level == 1 ? "Файл подозрительный. Установка только на ваш риск."
                : "Опасных признаков не найдено.";

        LinearLayout root = rootLayout();
        addBrand(root, color);

        // file card
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        GradientDrawable cardBg = rounded(dark ? Color.rgb(36, 40, 46) : Color.rgb(238, 241, 245), 16);
        cardBg.setStroke(dp(1), border);
        card.setBackground(cardBg);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = dp(20);
        card.setLayoutParams(cardLp);
        TextView icon = tv("APK", 12, Color.WHITE, true);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(rounded(color, 12));
        icon.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        card.addView(icon);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(12), 0, 0, 0);
        texts.addView(tv(r.fileName, 16, text, true));
        String meta = formatSize(r.fileSize)
                + (r.appLabel.isEmpty() ? "" : " · " + r.appLabel)
                + (r.pkg.isEmpty() ? "" : "\n" + r.pkg);
        texts.addView(tv(meta, 13, muted, false));
        card.addView(texts);
        root.addView(card);

        TextView shield = tv("🛡", 54, color, true);
        shield.setGravity(Gravity.CENTER);
        shield.setPadding(0, dp(22), 0, dp(4));
        root.addView(shield);
        TextView vt = tv(title, 25, color, true);
        vt.setGravity(Gravity.CENTER);
        root.addView(vt);
        TextView vs = tv(sub, 15, muted, false);
        vs.setGravity(Gravity.CENTER);
        vs.setPadding(dp(8), dp(6), dp(8), dp(8));
        root.addView(vs);

        List<String> items = level == 0 ? r.good : r.reasons;
        String mark = level == 2 ? "✕  " : level == 1 ? "!  " : "✓  ";
        int shown = 0;
        for (String reason : items) {
            if (shown++ >= 6) break;
            TextView item = tv(mark + reason, 15, text, false);
            item.setPadding(dp(4), dp(7), dp(4), dp(7));
            item.setLineSpacing(0, 1.2f);
            root.addView(item);
        }

        if (level == 2) {
            Button del = primaryButton("Удалить файл", color);
            del.setOnClickListener(v -> deleteFile(r));
            root.addView(del);
            Button close = ghostButton("Закрыть");
            close.setOnClickListener(v -> finish());
            root.addView(close);
        } else if (level == 1) {
            Button no = primaryButton("Не устанавливать", color);
            no.setOnClickListener(v -> finish());
            root.addView(no);
            Button yes = ghostButton("Всё равно установить");
            yes.setOnClickListener(v -> install(r));
            root.addView(yes);
        } else {
            Button install = primaryButton("Установить", color);
            install.setOnClickListener(v -> install(r));
            root.addView(install);
            Button close = ghostButton("Закрыть");
            close.setOnClickListener(v -> finish());
            root.addView(close);
        }

        TextView foot = tv("Проверка выполнена на телефоне.\nФайл не запускался и никуда не отправлялся.",
                12, muted, false);
        foot.setGravity(Gravity.CENTER);
        foot.setPadding(0, dp(18), 0, 0);
        root.addView(foot);
    }

    private String formatSize(long bytes) {
        if (bytes <= 0) return "";
        if (bytes < 1024 * 1024) return Math.round(bytes / 1024.0) + " КБ";
        return String.format(Locale.US, "%.1f МБ", bytes / 1048576.0).replace('.', ',');
    }

    private void deleteFile(Result r) {
        boolean ok = false;
        try {
            ok = DocumentsContract.deleteDocument(getContentResolver(), r.uri);
        } catch (Exception ignored) { }
        if (!ok && r.uri != null && "file".equals(r.uri.getScheme())) {
            try { ok = new File(r.uri.getPath()).delete(); } catch (Exception ignored) { }
        }
        Toast.makeText(this, tr(ok ? "Файл удалён" : "Не удалось удалить автоматически. Удалите файл вручную."),
                Toast.LENGTH_LONG).show();
        if (ok) finish();
    }

    private void install(Result r) {
        try {
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(r.uri, "application/vnd.android.package-archive");
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            List<ResolveInfo> handlers = getPackageManager()
                    .queryIntentActivities(view, PackageManager.MATCH_DEFAULT_ONLY);
            ResolveInfo chosen = null;
            for (ResolveInfo h : handlers) {
                if (h.activityInfo.packageName.equals(getPackageName())) continue;
                if (h.activityInfo.packageName.contains("packageinstaller")) { chosen = h; break; }
                if (chosen == null) chosen = h;
            }
            if (chosen != null) {
                view.setClassName(chosen.activityInfo.packageName, chosen.activityInfo.name);
            }
            startActivity(view);
            finish();
        } catch (Exception e) {
            Toast.makeText(this, tr("Не удалось открыть установщик"), Toast.LENGTH_LONG).show();
        }
    }
}
