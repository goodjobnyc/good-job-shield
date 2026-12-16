package com.goodjobnyc.shield;

import android.app.Activity;
import android.app.AlertDialog;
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
import java.io.FileInputStream;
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
    private String screen = "home";
    private Result pendingInstall = null; // waiting for install permission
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
        lang = lang(this);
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
        } else if (savedInstanceState != null
                && "settings".equals(savedInstanceState.getString("screen"))) {
            showSettings();
        } else {
            showHome();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString("screen", screen);
    }

    @Override
    public void onBackPressed() {
        if ("settings".equals(screen)) showHome();
        else super.onBackPressed();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Refresh watcher/guard status after returning from system settings.
        if ("home".equals(screen)) showHome();
        else if ("settings".equals(screen)) showSettings();
        // User granted "install unknown apps" in settings: continue install.
        if (pendingInstall != null && getPackageManager().canRequestPackageInstalls()) {
            Result r = pendingInstall;
            pendingInstall = null;
            install(r);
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
            Result result = analyze(this, tmp, r);
            ScanStore.record(this, result, null);
            return result;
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
        Result result = analyze(ctx, f, r);
        ScanStore.record(ctx, result, f);
        return result;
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
        TR.put("Сделать Shield главным для APK", new String[]{"Shieldni APK uchun asosiy qilish", "Make Shield the default for APKs"});
        TR.put("Файл удалён", new String[]{"Fayl o'chirildi", "File deleted"});
        TR.put("Не удалось удалить автоматически. Удалите файл вручную.", new String[]{"Avtomatik o'chirib bo'lmadi. Faylni qo'lda o'chiring.", "Could not delete automatically. Delete the file manually."});
        TR.put("Не удалось открыть установщик", new String[]{"O'rnatuvchini ochib bo'lmadi", "Could not open the installer"});
        TR.put("Нужно разрешение на установку", new String[]{"O'rnatishga ruxsat kerak", "Install permission needed"});
        TR.put("Чтобы открыть установщик, разрешите Shield устанавливать приложения. Это одноразовая настройка: включите переключатель «Разрешить из этого источника» и вернитесь назад — установка продолжится сама.", new String[]{"O'rnatuvchini ochish uchun Shieldga ilovalarni o'rnatishga ruxsat bering. Bu bir martalik sozlama: «Ushbu manbadan ruxsat berish» tugmasini yoqing va orqaga qayting — o'rnatish o'zi davom etadi.", "To open the installer, allow Shield to install apps. This is a one-time setting: turn on \"Allow from this source\" and come back — the install will continue by itself."});
        TR.put("Открыть настройки", new String[]{"Sozlamalarni ochish", "Open settings"});
        TR.put("Отмена", new String[]{"Bekor qilish", "Cancel"});
        TR.put("Не удалось открыть настройки", new String[]{"Sozlamalarni ochib bo'lmadi", "Could not open settings"});
        TR.put("Не удалось подготовить файл к установке", new String[]{"Faylni o'rnatishga tayyorlab bo'lmadi", "Could not prepare the file for installation"});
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
        TR.put("Защита установщика", new String[]{"O'rnatuvchi himoyasi", "Installer guard"});
        TR.put("Включена: если APK откроют через файловый менеджер мимо Shield, перед установкой появится предупреждение.", new String[]{"Yoqilgan: APK fayl menejeri orqali Shieldni chetlab ochilsa, o'rnatishdan oldin ogohlantirish chiqadi.", "On: if an APK is opened from a file manager bypassing Shield, a warning appears before installation."});
        TR.put("Выключена. Включите, чтобы Shield предупреждал прямо на экране установщика, даже если APK открыли через файловый менеджер.", new String[]{"O'chirilgan. APK fayl menejeri orqali ochilsa ham Shield o'rnatuvchi ekranida ogohlantirishi uchun yoqing.", "Off. Enable it so Shield warns right on the installer screen, even if the APK was opened from a file manager."});
        TR.put("Включить защиту установщика", new String[]{"O'rnatuvchi himoyasini yoqish", "Enable installer guard"});
        TR.put("Настройки защиты установщика", new String[]{"O'rnatuvchi himoyasi sozlamalari", "Installer guard settings"});
        TR.put("Shield уже проверял этот файл. Это вредоносный или очень опасный файл.", new String[]{"Shield bu faylni tekshirgan. Bu zararli yoki juda xavfli fayl.", "Shield has already checked this file. It is malicious or very dangerous."});
        TR.put("Shield уже проверял этот файл. Он подозрительный.", new String[]{"Shield bu faylni tekshirgan. U shubhali.", "Shield has already checked this file. It is suspicious."});
        TR.put("Всё равно продолжить", new String[]{"Baribir davom etish", "Continue anyway"});
        TR.put("Shield не проверял этот файл. Проверьте его перед установкой — это займёт несколько секунд.", new String[]{"Shield bu faylni tekshirmagan. O'rnatishdan oldin tekshiring — bir necha soniya oladi.", "Shield has not checked this file. Check it before installing — it takes a few seconds."});
        TR.put("Открыть Shield и проверить", new String[]{"Shieldni ochib tekshirish", "Open Shield and check"});
        TR.put("Продолжить установку", new String[]{"O'rnatishni davom ettirish", "Continue installation"});
        TR.put("Если APK откроют через файловый менеджер мимо Shield, предупреждение появится прямо на экране установщика. Включается двумя обычными разрешениями ниже.", new String[]{"APK fayl menejeri orqali Shieldni chetlab ochilsa, ogohlantirish o'rnatuvchi ekranining o'zida chiqadi. Quyidagi ikki oddiy ruxsat bilan yoqiladi.", "If an APK is opened from a file manager bypassing Shield, a warning appears right on the installer screen. It turns on with the two ordinary permissions below."});
        TR.put("Шаг 1: разрешить поверх других приложений", new String[]{"1-qadam: boshqa ilovalar ustiga chizishga ruxsat berish", "Step 1: allow drawing over other apps"});
        TR.put("✓ Поверх других приложений: разрешено", new String[]{"✓ Boshqa ilovalar usti: ruxsat berilgan", "✓ Draw over other apps: allowed"});
        TR.put("Шаг 2: разрешить статистику использования", new String[]{"2-qadam: foydalanish statistikasiga ruxsat berish", "Step 2: allow usage access"});
        TR.put("✓ Статистика использования: разрешена", new String[]{"✓ Foydalanish statistikasi: ruxsat berilgan", "✓ Usage access: allowed"});
        TR.put("На шаге 2 откроется список приложений: найдите GOOD JOB Shield и включите переключатель.", new String[]{"2-qadamda ilovalar ro'yxati ochiladi: GOOD JOB Shieldni topib, tugmani yoqing.", "Step 2 opens a list of apps: find GOOD JOB Shield and turn the switch on."});
        TR.put("Максимальная защита (доступность)", new String[]{"Maksimal himoya (maxsus imkoniyatlar)", "Maximum protection (accessibility)"});
        TR.put("Включена: Shield видит название приложения в установщике и предупреждает точнее. Защита поверх экрана при этом отдыхает.", new String[]{"Yoqilgan: Shield o'rnatuvchida ilova nomini ko'radi va aniqroq ogohlantiradi. Ekran ustidagi himoya bu payt dam oladi.", "On: Shield sees the app name in the installer and warns more precisely. The overlay guard stands down meanwhile."});
        TR.put("Необязательно. Точнее обычной защиты, но Android может попросить сначала разрешить ограниченные настройки для Shield.", new String[]{"Ixtiyoriy. Oddiy himoyadan aniqroq, lekin Android avval Shield uchun cheklangan sozlamalarga ruxsat berishni so'rashi mumkin.", "Optional. More precise than the standard guard, but Android may first ask you to allow restricted settings for Shield."});
        TR.put("Включить максимальную защиту", new String[]{"Maksimal himoyani yoqish", "Enable maximum protection"});
        TR.put("Настройки максимальной защиты", new String[]{"Maksimal himoya sozlamalari", "Maximum protection settings"});
        TR.put("Shield только что проверял файл ниже — он вредоносный или очень опасный. Если устанавливается именно он, не устанавливайте.", new String[]{"Shield quyidagi faylni hozirgina tekshirdi — u zararli yoki juda xavfli. Aynan shu o'rnatilayotgan bo'lsa, o'rnatmang.", "Shield just checked the file below — it is malicious or very dangerous. If this is the one being installed, do not install it."});
        TR.put("Shield только что проверял файл ниже — он подозрительный. Если устанавливается именно он, лучше не устанавливать.", new String[]{"Shield quyidagi faylni hozirgina tekshirdi — u shubhali. Aynan shu o'rnatilayotgan bo'lsa, o'rnatmaslik yaxshiroq.", "Shield just checked the file below — it is suspicious. If this is the one being installed, better not install it."});
        TR.put("Настройки", new String[]{"Sozlamalar", "Settings"});
        TR.put("Защита включена", new String[]{"Himoya yoqilgan", "Protection is on"});
        TR.put("Защита включена частично", new String[]{"Himoya qisman yoqilgan", "Protection is partly on"});
        TR.put("Защита выключена", new String[]{"Himoya o'chirilgan", "Protection is off"});
        TR.put("Все слои защиты работают.", new String[]{"Barcha himoya qatlamlari ishlayapti.", "All protection layers are working."});
        TR.put("Основные слои работают. Максимальную защиту можно включить в настройках.", new String[]{"Asosiy qatlamlar ishlayapti. Maksimal himoyani sozlamalarda yoqish mumkin.", "The main layers are working. Maximum protection can be enabled in Settings."});
        TR.put("Включите остальные слои в настройках.", new String[]{"Qolgan qatlamlarni sozlamalarda yoqing.", "Enable the remaining layers in Settings."});
        TR.put("Включите защиту в настройках — это пара переключателей.", new String[]{"Himoyani sozlamalarda yoqing — bu bir nechta tugma.", "Turn protection on in Settings — it takes a couple of switches."});
        TR.put("Сторож папок", new String[]{"Papka qo'riqchisi", "Folder watcher"});
        TR.put("Максимальная защита", new String[]{"Maksimal himoya", "Maximum protection"});
        TR.put("Включено", new String[]{"Yoqilgan", "On"});
        TR.put("Выключено", new String[]{"O'chirilgan", "Off"});
        TR.put("Язык", new String[]{"Til", "Language"});
        TR.put("Как в телефоне (авто)", new String[]{"Telefondagidek (avto)", "Same as phone (auto)"});
        TR.put("APK по умолчанию", new String[]{"Standart APK ilovasi", "Default app for APKs"});
        TR.put("Когда вы нажимаете на APK-файл в Telegram или другом приложении, выберите GOOD JOB Shield и нажмите «Всегда». Дальше каждый APK сначала проверяется здесь, и только чистый файл можно установить.", new String[]{"Telegram yoki boshqa ilovada APK faylni bosganingizda GOOD JOB Shieldni tanlang va \u00abHar doim\u00bb ni bosing. Keyin har bir APK avval shu yerda tekshiriladi, faqat toza faylni o'rnatish mumkin.", "When you tap an APK file in Telegram or another app, choose GOOD JOB Shield and tap \u00abAlways\u00bb. After that every APK is checked here first, and only a clean file can be installed."});
        TR.put("О программе", new String[]{"Dastur haqida", "About"});
        TR.put("Версия", new String[]{"Versiya", "Version"});
        TR.put("GOOD JOB Shield проверяет APK-файлы до установки и предупреждает о мошеннических приложениях из мессенджеров и файловых менеджеров.", new String[]{"GOOD JOB Shield APK fayllarni o'rnatishdan oldin tekshiradi va messenjerlar hamda fayl menejerlaridan kelgan firibgar ilovalar haqida ogohlantiradi.", "GOOD JOB Shield checks APK files before installation and warns about scam apps from messengers and file managers."});
        TR.put("Проверка идёт на телефоне. Файл не запускается и никуда не отправляется.", new String[]{"Tekshiruv telefonda bajariladi. Fayl ishga tushirilmaydi va hech qayerga yuborilmaydi.", "The check runs on this phone. The file is not run or sent anywhere."});
        TR.put("Открытый исходный код", new String[]{"Ochiq manba kodi", "Open source"});
        TR.put("Не удалось открыть выбор приложения", new String[]{"Ilova tanlashni ochib bo'lmadi", "Could not open the app chooser"});
        TR.put("Разрешите доступ ко всем файлам для сторожа папок", new String[]{"Papka qo'riqchisi uchun barcha fayllarga ruxsat bering", "Allow all-files access for the folder watcher"});
    }

    private String tr(String ru) {
        return translate(lang, ru);
    }

    /** Effective language: manual choice wins; otherwise system locale
     *  (ru -> Russian, uz -> Uzbek, anything else -> English). Shared by
     *  every component so warnings match the main UI even when the user
     *  never picked a language manually (0.18 fix). */
    public static int lang(android.content.Context ctx) {
        int l = ctx.getSharedPreferences("shield", MODE_PRIVATE).getInt("lang", -1);
        if (l >= 0) return l;
        String sys = Locale.getDefault().getLanguage();
        return "uz".equals(sys) ? 1 : "ru".equals(sys) ? 0 : 2;
    }

    /** Translation for other components; language comes from preferences. */
    public static String tr(android.content.Context ctx, String ru) {
        return translate(lang(ctx), ru);
    }

    private static String translate(int lang, String ru) {
        if (ru != null && ru.length() > 3
                && (ru.startsWith("✕  ") || ru.startsWith("!  ") || ru.startsWith("✓  "))) {
            return ru.substring(0, 3) + translate(lang, ru.substring(3));
        }
        if (lang == 0 || ru == null) return ru;
        String[] v = TR.get(ru);
        if (v != null) return v[lang - 1];
        for (java.util.Map.Entry<String, String[]> e : TR.entrySet()) {
            if (ru.startsWith(e.getKey())) return e.getValue()[lang - 1] + ru.substring(e.getKey().length());
        }
        return ru;
    }

    // ---------- UI ----------

    private static final int ACCENT = Color.rgb(18, 128, 92);
    private static final int AMBER = Color.rgb(220, 138, 3);
    private static final int RED = Color.rgb(217, 45, 32);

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
        root.setPadding(dp(20), dp(28), dp(20), dp(28));
        scroll.addView(root);
        setContentView(scroll);
        return root;
    }

    /** Card container: rounded surface with a hairline border. */
    private LinearLayout card(int fill) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(18), dp(18), dp(18), dp(18));
        GradientDrawable g = rounded(fill, 20);
        g.setStroke(dp(1), border);
        c.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        c.setLayoutParams(lp);
        return c;
    }

    private TextView sectionTitle(String s) {
        TextView t = tv(s, 17, text, true);
        return t;
    }

    private TextView bodyText(String s) {
        TextView t = tv(s, 14, muted, false);
        t.setLineSpacing(0, 1.3f);
        t.setPadding(0, dp(6), 0, 0);
        return t;
    }

    private Button baseButton(String label, int fill, int labelColor, boolean bordered) {
        Button b = new Button(this);
        b.setText(tr(label));
        b.setTextSize(15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(labelColor);
        GradientDrawable g = rounded(fill, 16);
        if (bordered) g.setStroke(dp(1), border);
        b.setBackground(g);
        b.setAllCaps(false);
        b.setSingleLine(false);
        b.setStateListAnimator(null);
        b.setElevation(0);
        b.setMinHeight(dp(52));
        b.setPadding(dp(16), dp(12), dp(16), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        b.setLayoutParams(lp);
        return b;
    }

    private Button primaryButton(String label, int color) {
        return baseButton(label, color, Color.WHITE, false);
    }

    private Button ghostButton(String label) {
        return baseButton(label, surface, text, true);
    }

    private Button pillButton(String label) {
        Button b = new Button(this);
        b.setText(tr(label));
        b.setTextSize(13);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(text);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setStateListAnimator(null);
        b.setElevation(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        GradientDrawable g = rounded(surface, 999);
        g.setStroke(dp(1), border);
        b.setBackground(g);
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)));
        return b;
    }

    private void addBrand(LinearLayout root, boolean withSettings) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(tv("🛡", 21, ACCENT, true));
        row.addView(tv(" GOOD JOB Shield", 15, text, true));
        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
        row.addView(spacer);
        if (withSettings) {
            Button settings = pillButton("Настройки");
            settings.setOnClickListener(v -> showSettings());
            row.addView(settings);
            View gap = new View(this);
            gap.setLayoutParams(new LinearLayout.LayoutParams(dp(8), 1));
            row.addView(gap);
        }
        Button langBtn = pillButton(new String[]{"RU ▾", "UZ ▾", "EN ▾"}[lang]);
        langBtn.setOnClickListener(v -> {
            android.widget.PopupMenu menu = new android.widget.PopupMenu(this, langBtn);
            menu.getMenu().add(0, 0, 0, "RU");
            menu.getMenu().add(0, 1, 1, "UZ");
            menu.getMenu().add(0, 2, 2, "EN");
            menu.setOnMenuItemClickListener(item -> {
                int pos = item.getItemId();
                if (pos != lang) {
                    getSharedPreferences("shield", MODE_PRIVATE).edit()
                            .putInt("lang", pos).apply();
                    recreate();
                }
                return true;
            });
            menu.show();
        });
        row.addView(langBtn);
        root.addView(row);
    }

    /** Keep the polling/watch service alive when the overlay guard is ready. */
    private void ensureGuardService() {
        boolean overlayReady = OverlayGuard.isReady(this);
        getSharedPreferences("shield", MODE_PRIVATE).edit()
                .putBoolean("overlay_guard", overlayReady).apply();
        if (overlayReady) {
            startForegroundService(new Intent(this, WatchService.class));
        }
    }

    private LinearLayout layerRow(String name, boolean on) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(7), 0, dp(7));
        TextView dot = tv("●", 12, on ? ACCENT : muted, true);
        row.addView(dot);
        TextView label = tv("  " + tr(name), 15, text, false);
        row.addView(label);
        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
        row.addView(spacer);
        row.addView(tv(on ? "Включено" : "Выключено", 14, on ? ACCENT : muted, true));
        return row;
    }

    private void showHome() {
        screen = "home";
        ensureGuardService();
        boolean watcherOn = getSharedPreferences("shield", MODE_PRIVATE)
                .getBoolean("watcher", false);
        boolean overlayOn = OverlayGuard.isReady(this);
        boolean maxOn = isGuardEnabled();
        boolean core = watcherOn && overlayOn;
        boolean partial = !core && (watcherOn || overlayOn || maxOn);
        int stateColor = core ? ACCENT : partial ? AMBER : RED;

        LinearLayout root = rootLayout();
        addBrand(root, true);

        // Protection status card.
        int tint = dark
                ? (core ? Color.rgb(18, 40, 32) : partial ? Color.rgb(44, 34, 16) : Color.rgb(42, 26, 24))
                : (core ? Color.rgb(226, 244, 236) : partial ? Color.rgb(252, 240, 218) : Color.rgb(250, 230, 228));
        LinearLayout status = card(tint);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView bigShield = tv("🛡", 40, stateColor, true);
        head.addView(bigShield);
        LinearLayout headTexts = new LinearLayout(this);
        headTexts.setOrientation(LinearLayout.VERTICAL);
        headTexts.setPadding(dp(14), 0, 0, 0);
        headTexts.addView(tv(core ? "Защита включена"
                : partial ? "Защита включена частично" : "Защита выключена",
                20, text, true));
        TextView sub = tv(core
                ? (maxOn ? "Все слои защиты работают."
                        : "Основные слои работают. Максимальную защиту можно включить в настройках.")
                : partial ? "Включите остальные слои в настройках."
                : "Включите защиту в настройках — это пара переключателей.",
                14, muted, false);
        sub.setLineSpacing(0, 1.3f);
        sub.setPadding(0, dp(4), 0, 0);
        headTexts.addView(sub);
        head.addView(headTexts);
        status.addView(head);
        View divider = new View(this);
        divider.setBackgroundColor(border);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        dlp.topMargin = dp(14);
        dlp.bottomMargin = dp(6);
        divider.setLayoutParams(dlp);
        status.addView(divider);
        status.addView(layerRow("Сторож папок", watcherOn));
        status.addView(layerRow("Защита установщика", overlayOn));
        status.addView(layerRow("Максимальная защита", maxOn));
        root.addView(status);

        // Primary action.
        Button pick = primaryButton("Выбрать APK для проверки", ACCENT);
        pick.setTextSize(16);
        pick.setMinHeight(dp(60));
        pick.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_PICK);
        });
        root.addView(pick);

        // Folder watcher status + quick check.
        LinearLayout watcherCard = card(surface);
        watcherCard.addView(sectionTitle("Сторож папок"));
        String statusLine = null;
        String stored = getSharedPreferences("shield", MODE_PRIVATE)
                .getString("watcher_status", null);
        if (watcherOn && stored != null) {
            String[] parts = stored.split("/");
            if (parts.length == 2) {
                statusLine = lang == 1
                        ? "Oxirgi papka tekshiruvi: " + parts[0] + " fayl, " + parts[1] + " ogohlantirish"
                        : lang == 2
                        ? "Last folder check: " + parts[0] + " files, " + parts[1] + " warnings"
                        : "Последняя проверка папок: файлов " + parts[0]
                                + ", предупреждений " + parts[1];
            }
        }
        watcherCard.addView(bodyText(statusLine != null ? statusLine
                : watcherOn
                ? "Сторож включён: новые файлы в загрузках и Telegram проверяются сами, даже если APK замаскирован под другой файл."
                : "Сторож выключен. Включите, чтобы замаскированные APK в загрузках и Telegram проверялись сами."));
        if (watcherOn) {
            Button rescan = ghostButton("Проверить папки сейчас");
            rescan.setOnClickListener(v -> {
                Intent i = new Intent(this, WatchService.class);
                i.setAction("rescan");
                startForegroundService(i);
                Toast.makeText(this, tr("Проверяем папки…"), Toast.LENGTH_SHORT).show();
            });
            watcherCard.addView(rescan);
        } else {
            Button enable = primaryButton("Включить сторожа папок", ACCENT);
            enable.setOnClickListener(v -> toggleWatcher(true));
            watcherCard.addView(enable);
        }
        root.addView(watcherCard);

        TextView foot = tv("Проверка идёт на телефоне. Файл не запускается и никуда не отправляется.",
                12, muted, false);
        foot.setGravity(Gravity.CENTER);
        foot.setPadding(dp(8), dp(20), dp(8), 0);
        foot.setLineSpacing(0, 1.3f);
        root.addView(foot);
    }

    private void showSettings() {
        screen = "settings";
        ensureGuardService();
        LinearLayout root = rootLayout();

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        Button back = pillButton("←");
        back.setTextSize(17);
        back.setOnClickListener(v -> showHome());
        head.addView(back);
        TextView title = tv("  " + tr("Настройки"), 22, text, true);
        head.addView(title);
        root.addView(head);

        // Language.
        LinearLayout langCard = card(surface);
        langCard.addView(sectionTitle("Язык"));
        int manual = getSharedPreferences("shield", MODE_PRIVATE).getInt("lang", -1);
        String[] langLabels = {"Как в телефоне (авто)", "Русский", "O'zbek", "English"};
        for (int i = 0; i < langLabels.length; i++) {
            final int choice = i - 1; // -1 auto, 0 ru, 1 uz, 2 en
            boolean selected = manual == choice;
            Button opt = ghostButton((selected ? "✓  " : "") + langLabels[i]);
            if (selected) {
                opt.setTextColor(ACCENT);
                GradientDrawable g = rounded(surface, 16);
                g.setStroke(dp(2), ACCENT);
                opt.setBackground(g);
            }
            opt.setOnClickListener(v -> {
                if (choice < 0) {
                    getSharedPreferences("shield", MODE_PRIVATE).edit()
                            .remove("lang").apply();
                } else {
                    getSharedPreferences("shield", MODE_PRIVATE).edit()
                            .putInt("lang", choice).apply();
                }
                recreate();
            });
            langCard.addView(opt);
        }
        root.addView(langCard);

        // Folder watcher.
        boolean watcherOn = getSharedPreferences("shield", MODE_PRIVATE)
                .getBoolean("watcher", false);
        LinearLayout watcherCard = card(surface);
        watcherCard.addView(sectionTitle("Сторож папок: замаскированные APK"));
        watcherCard.addView(bodyText(watcherOn
                ? "Сторож включён: новые файлы в загрузках и Telegram проверяются сами, даже если APK замаскирован под другой файл."
                : "Сторож выключен. Включите, чтобы замаскированные APK в загрузках и Telegram проверялись сами."));
        Button toggle = watcherOn ? ghostButton("Выключить сторожа папок")
                : primaryButton("Включить сторожа папок", ACCENT);
        toggle.setOnClickListener(v -> toggleWatcher(!watcherOn));
        watcherCard.addView(toggle);
        root.addView(watcherCard);

        // Installer guard (overlay, two ordinary toggles).
        boolean overlayReady = OverlayGuard.isReady(this);
        LinearLayout guardCard = card(surface);
        guardCard.addView(sectionTitle("Защита установщика"));
        guardCard.addView(bodyText(overlayReady
                ? "Включена: если APK откроют через файловый менеджер мимо Shield, перед установкой появится предупреждение."
                : "Если APK откроют через файловый менеджер мимо Shield, предупреждение появится прямо на экране установщика. Включается двумя обычными разрешениями ниже."));
        boolean canOverlay = OverlayGuard.canOverlay(this);
        Button step1 = canOverlay
                ? ghostButton("✓ Поверх других приложений: разрешено")
                : primaryButton("Шаг 1: разрешить поверх других приложений", ACCENT);
        step1.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                Toast.makeText(this, tr("Не удалось открыть настройки"),
                        Toast.LENGTH_LONG).show();
            }
        });
        guardCard.addView(step1);
        boolean usageOk = OverlayGuard.hasUsageAccess(this);
        Button step2 = usageOk
                ? ghostButton("✓ Статистика использования: разрешена")
                : primaryButton("Шаг 2: разрешить статистику использования", ACCENT);
        step2.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS));
            } catch (Exception e) {
                Toast.makeText(this, tr("Не удалось открыть настройки"),
                        Toast.LENGTH_LONG).show();
            }
        });
        guardCard.addView(step2);
        if (!usageOk) {
            guardCard.addView(bodyText(
                    "На шаге 2 откроется список приложений: найдите GOOD JOB Shield и включите переключатель."));
        }
        root.addView(guardCard);

        // Maximum protection (accessibility).
        boolean guardOn = isGuardEnabled();
        LinearLayout maxCard = card(surface);
        maxCard.addView(sectionTitle("Максимальная защита (доступность)"));
        maxCard.addView(bodyText(guardOn
                ? "Включена: Shield видит название приложения в установщике и предупреждает точнее. Защита поверх экрана при этом отдыхает."
                : "Необязательно. Точнее обычной защиты, но Android может попросить сначала разрешить ограниченные настройки для Shield."));
        Button guardBtn = ghostButton(guardOn
                ? "Настройки максимальной защиты" : "Включить максимальную защиту");
        guardBtn.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } catch (Exception e) {
                Toast.makeText(this, tr("Не удалось открыть настройки"),
                        Toast.LENGTH_LONG).show();
            }
        });
        maxCard.addView(guardBtn);
        root.addView(maxCard);

        // Default APK handler.
        LinearLayout defCard = card(surface);
        defCard.addView(sectionTitle("APK по умолчанию"));
        defCard.addView(bodyText(
                "Когда вы нажимаете на APK-файл в Telegram или другом приложении, выберите GOOD JOB Shield и нажмите «Всегда». Дальше каждый APK сначала проверяется здесь, и только чистый файл можно установить."));
        Button defaultsBtn = ghostButton("Сделать Shield главным для APK");
        defaultsBtn.setOnClickListener(v -> {
            try {
                File setup = new File(getCacheDir(), "setup.apk");
                java.nio.file.Files.copy(
                        new File(getApplicationInfo().sourceDir).toPath(),
                        setup.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                Uri uri = Uri.parse("content://com.goodjobnyc.shield.files/setup.apk");
                Intent view = new Intent(Intent.ACTION_VIEW);
                view.setDataAndType(uri, "application/vnd.android.package-archive");
                view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(view);
            } catch (Exception e) {
                Toast.makeText(this, tr("Не удалось открыть выбор приложения"),
                        Toast.LENGTH_LONG).show();
            }
        });
        defCard.addView(defaultsBtn);
        root.addView(defCard);

        // About.
        LinearLayout aboutCard = card(surface);
        aboutCard.addView(sectionTitle("О программе"));
        TextView ver = tv("GOOD JOB Shield · " + tr("Версия") + " 0.19", 15, text, true);
        ver.setPadding(0, dp(8), 0, 0);
        aboutCard.addView(ver);
        aboutCard.addView(bodyText(
                "GOOD JOB Shield проверяет APK-файлы до установки и предупреждает о мошеннических приложениях из мессенджеров и файловых менеджеров."));
        aboutCard.addView(bodyText(
                "Проверка идёт на телефоне. Файл не запускается и никуда не отправляется."));
        TextView osLabel = tv("Открытый исходный код", 14, muted, false);
        osLabel.setPadding(0, dp(14), 0, 0);
        aboutCard.addView(osLabel);
        TextView osUrl = tv("github.com/goodjobnyc/good-job-shield", 15, ACCENT, true);
        osUrl.setPadding(0, dp(2), 0, dp(6));
        osUrl.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/goodjobnyc/good-job-shield")));
            } catch (Exception ignored) { }
        });
        aboutCard.addView(osUrl);
        TextView credit = tv("GOOD JOB Cybersecurity", 13, muted, false);
        credit.setPadding(0, dp(8), 0, 0);
        aboutCard.addView(credit);
        root.addView(aboutCard);
    }

    private boolean isGuardEnabled() {
        return InstallerGuardService.isEnabled(this);
    }

    private void toggleWatcher(boolean enable) {
        if (!enable) {
            getSharedPreferences("shield", MODE_PRIVATE).edit()
                    .putBoolean("watcher", false).apply();
            if (OverlayGuard.isReady(this)) {
                // Service stays up for overlay polling; just stop watching.
                Intent i = new Intent(this, WatchService.class);
                i.setAction("stop_watching");
                startForegroundService(i);
            } else {
                stopService(new Intent(this, WatchService.class));
            }
            recreate();
            return;
        }
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            Toast.makeText(this, tr("Разрешите доступ ко всем файлам для сторожа папок"),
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
        screen = "scanning";
        LinearLayout root = rootLayout();
        addBrand(root, false);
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
        screen = "verdict";
        int level = r.score >= 50 ? 2 : (r.score >= 20 ? 1 : 0);
        int color = level == 2 ? Color.rgb(217, 45, 32)
                : level == 1 ? Color.rgb(220, 138, 3) : Color.rgb(18, 128, 92);
        String title = level == 2 ? "НЕ УСТАНАВЛИВАТЬ"
                : level == 1 ? "ОСТОРОЖНО" : "МОЖНО УСТАНАВЛИВАТЬ";
        String sub = level == 2 ? "Это вредоносный или очень опасный файл."
                : level == 1 ? "Файл подозрительный. Установка только на ваш риск."
                : "Опасных признаков не найдено.";

        LinearLayout root = rootLayout();
        addBrand(root, false);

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
        // Without the per-app "install unknown apps" grant the system
        // installer closes instantly and silently. Ask for it once, with
        // an explanation, and continue automatically on return (onResume).
        if (!getPackageManager().canRequestPackageInstalls()) {
            pendingInstall = r;
            new AlertDialog.Builder(this)
                    .setTitle(tr("Нужно разрешение на установку"))
                    .setMessage(tr("Чтобы открыть установщик, разрешите Shield устанавливать приложения. Это одноразовая настройка: включите переключатель «Разрешить из этого источника» и вернитесь назад — установка продолжится сама."))
                    .setPositiveButton(tr("Открыть настройки"), (d, w) -> {
                        try {
                            Intent i = new Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + getPackageName()));
                            startActivity(i);
                        } catch (Exception e) {
                            Toast.makeText(this, tr("Не удалось открыть настройки"),
                                    Toast.LENGTH_LONG).show();
                        }
                    })
                    .setNegativeButton(tr("Отмена"), (d, w) -> pendingInstall = null)
                    .show();
            return;
        }
        pendingInstall = null;
        // Copy the APK into our own cache and hand the installer our
        // provider URI. The original URI belongs to another app (Telegram,
        // file manager, share) and the installer often cannot read it;
        // a file:// path would fail the same way.
        new Thread(() -> {
            try {
                File dst = new File(getCacheDir(), "install.apk");
                InputStream in = r.uri != null && "file".equals(r.uri.getScheme())
                        ? new FileInputStream(new File(r.uri.getPath()))
                        : getContentResolver().openInputStream(r.uri);
                if (in == null) throw new Exception("no stream");
                try (InputStream src = in;
                     FileOutputStream out = new FileOutputStream(dst)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = src.read(buf)) > 0) out.write(buf, 0, n);
                }
                runOnUiThread(this::launchInstaller);
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this,
                        tr("Не удалось подготовить файл к установке"),
                        Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    private void launchInstaller() {
        try {
            Uri uri = Uri.parse("content://com.goodjobnyc.shield.files/install.apk");
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(uri, "application/vnd.android.package-archive");
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            List<ResolveInfo> handlers = getPackageManager()
                    .queryIntentActivities(view, PackageManager.MATCH_DEFAULT_ONLY);
            ResolveInfo chosen = null;
            for (ResolveInfo h : handlers) {
                if (h.activityInfo.packageName.equals(getPackageName())) continue;
                if (h.activityInfo.packageName.contains("packageinstaller")) { chosen = h; break; }
                if (chosen == null) chosen = h;
            }
            if (chosen == null) {
                Toast.makeText(this, tr("Не удалось открыть установщик"),
                        Toast.LENGTH_LONG).show();
                return;
            }
            view.setClassName(chosen.activityInfo.packageName, chosen.activityInfo.name);
            // The user approved this install in Shield: our own overlay /
            // accessibility guards must not warn about it again.
            getSharedPreferences("shield", MODE_PRIVATE).edit()
                    .putLong("shield_install_at", System.currentTimeMillis()).apply();
            startActivity(view);
            // Stay on the verdict screen: if the installer closes or the
            // user cancels, they land back here, not on the home screen.
        } catch (Exception e) {
            Toast.makeText(this, tr("Не удалось открыть установщик"),
                    Toast.LENGTH_LONG).show();
        }
    }
}
