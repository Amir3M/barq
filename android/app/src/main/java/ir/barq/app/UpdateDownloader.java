package ir.barq.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-app update: downloads the release APK (GitHub only) with progress
 * reported to the UI (window.__barqUpdateProgress / __barqUpdateDone),
 * then hands it to the system installer via UpdateFileProvider.
 * Never installs silently: the user confirms in the system installer,
 * and the unknown-sources permission is requested first if missing.
 */
final class UpdateDownloader {
    interface Js {
        void eval(String script);
    }

    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final Handler UI = new Handler(Looper.getMainLooper());

    /** URL waiting for the unknown-sources permission; resumed on return. */
    private static volatile String pendingUrl;
    private static volatile Js pendingJs;
    private static final AtomicBoolean BUSY = new AtomicBoolean(false);

    static void download(Activity activity, Js js, String url) {
        if (!isGithubUrl(url)) {
            done(js, false, "لینک به‌روزرسانی معتبر نیست.");
            return;
        }
        if (!BUSY.compareAndSet(false, true)) return; /* one at a time */
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            /* Remember the request: when the user returns from Settings
               with the permission granted, onResume continues by itself,
               so no second tap is needed. */
            pendingUrl = url;
            pendingJs = js;
            BUSY.set(false);
            try {
                activity.startActivity(new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName())));
            } catch (Exception ignored) {}
            done(js, false,
                    "اجازه نصب را فعال کن؛ بعد از برگشت، دانلود و نصب خودکار ادامه پیدا می‌کند.");
            return;
        }
        IO.execute(() -> {
            try {
                File dir = new File(activity.getCacheDir(), "updates");
                if (!dir.exists() && !dir.mkdirs()) throw new Exception("mkdir");
                File apk = new File(dir, "offsoo-android.apk");
                File marker = new File(dir, "offsoo-android.url");
                /* Already downloaded this exact release and it is a valid
                   zip/APK: install immediately, no re-download. */
                if (!(apk.isFile() && apk.length() > 0
                        && url.equals(readMarker(marker)) && isZip(apk))) {
                    File tmp = new File(dir, "offsoo-android.apk.part");
                    downloadTo(url, tmp, pct -> UI.post(() ->
                            js.eval("window.__barqUpdateProgress&&window.__barqUpdateProgress("
                                    + pct + ")")));
                    if (!isZip(tmp)) throw new Exception("bad apk");
                    if (apk.exists() && !apk.delete()) throw new Exception("replace");
                    if (!tmp.renameTo(apk)) throw new Exception("rename");
                    Files.write(marker.toPath(),
                            url.getBytes(StandardCharsets.UTF_8));
                }
                UI.post(() -> {
                    BUSY.set(false);
                    if (install(activity, apk)) {
                        done(js, true, null);
                    } else {
                        done(js, false, "باز کردن نصب‌کننده ممکن نشد.");
                    }
                });
            } catch (Exception e) {
                BUSY.set(false);
                UI.post(() -> done(js, false,
                        "دانلود به‌روزرسانی ممکن نشد؛ اتصال اینترنت را بررسی کن."));
            }
        });
    }

    /** Called from MainActivity.onResume: continue a permission-pending
        update automatically once unknown-sources is allowed. */
    static void onResume(Activity activity) {
        String url = pendingUrl;
        Js js = pendingJs;
        if (url == null || js == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            return; /* still not granted; keep waiting */
        }
        pendingUrl = null;
        pendingJs = null;
        download(activity, js, url);
    }

    private static String readMarker(File marker) {
        try {
            return new String(Files.readAllBytes(marker.toPath()),
                    StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isZip(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] magic = new byte[2];
            return in.read(magic) == 2 && magic[0] == 'P' && magic[1] == 'K';
        } catch (Exception e) {
            return false;
        }
    }

    private static void done(Js js, boolean ok, String msg) {
        String arg = msg == null ? "null"
                : org.json.JSONObject.quote(msg);
        js.eval("window.__barqUpdateDone&&window.__barqUpdateDone(" + ok + "," + arg + ")");
    }

    private static boolean isGithubUrl(String url) {
        try {
            URL u = new URL(url);
            String host = u.getHost();
            return "https".equals(u.getProtocol())
                    && (host.equals("github.com") || host.endsWith(".github.com")
                        || host.endsWith(".githubusercontent.com"));
        } catch (Exception e) {
            return false;
        }
    }

    private interface Progress {
        void on(int pct);
    }

    private static void downloadTo(String url, File dest, Progress progress)
            throws Exception {
        String current = url;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection conn =
                    (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("User-Agent", "OFFSOO-Android");
            int status = conn.getResponseCode();
            if (status >= 300 && status < 400) {
                String next = conn.getHeaderField("Location");
                conn.disconnect();
                if (next == null || !isGithubUrl(next)) {
                    throw new Exception("bad redirect");
                }
                current = next;
                continue;
            }
            if (status != 200) throw new Exception("http " + status);
            long total = conn.getContentLengthLong();
            long read = 0;
            int lastPct = -1;
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(dest)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    read += n;
                    if (total > 0) {
                        int pct = (int) Math.min(100, read * 100 / total);
                        if (pct != lastPct) {
                            lastPct = pct;
                            progress.on(pct);
                        }
                    }
                }
                out.flush();
                out.getFD().sync();
            } finally {
                conn.disconnect();
            }
            if (total > 0 && read != total) throw new Exception("truncated");
            progress.on(100);
            return;
        }
        throw new Exception("too many redirects");
    }

    private static boolean install(Activity activity, File apk) {
        try {
            Uri uri = new Uri.Builder()
                    .scheme("content")
                    .authority(activity.getPackageName() + ".fileprovider")
                    .appendPath(apk.getName())
                    .build();
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            /* v1.7.2 fix: the installer popup did not appear on the first
               tap. Two causes addressed:
               1) FLAG_ACTIVITY_NEW_TASK put the PackageInstaller in a
                  separate task that Samsung/OneUI left behind the app;
                  launching from the Activity in the same task brings it
                  to the front immediately.
               2) The read grant must also ride in ClipData, otherwise it
                  is lost when PackageInstaller forwards the intent to its
                  own activity and it can silently abort. */
            intent.setClipData(ClipData.newRawUri("", uri));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(intent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private UpdateDownloader() {}
}
