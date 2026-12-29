package ir.barq.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Looper;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Hosts the OFFSOO web UI in a WebView.
 *
 * API calls are bridged to native code (window.BarqNative.post). The primary
 * route runs fetch() inside a hidden WebView loaded from the outage site's
 * own origin, so requests look exactly like the site's own browser traffic
 * (no CORS, same TLS/headers). A plain HttpURLConnection route
 * (BarqNative.postNative) is kept as fallback.
 */
public class MainActivity extends Activity {
    private WebView webView;
    private WebView hiddenView;
    private boolean hiddenReady = false;
    private final Queue<String[]> pending = new ArrayDeque<>();
    private final ExecutorService io = Executors.newCachedThreadPool();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean statusDark = true;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }

        statusDark = (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        // Edge-to-edge BEFORE any content: without this (and without the
        // display-cutout mode) Samsung/OneUI letterboxes the punch-hole
        // camera area with a pure-black strip above the app background.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        }
        applyStatusBar();
        webView = new WebView(this);
        webView.setBackgroundColor(statusDark
                ? Color.parseColor("#0c0c0e") : Color.parseColor("#f5f5f3"));
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setGeolocationEnabled(true);
        s.setAllowFileAccess(true);
        s.setSupportMultipleWindows(true);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    // External links (e.g. the official outage site) open in
                    // the user's browser instead of doing nothing.
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception ignored) {}
                    return true;
                }
                return false;
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(
                    String origin, GeolocationPermissions.Callback callback) {
                if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                        != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION}, 2);
                }
                callback.invoke(origin, true, false);
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog,
                                          boolean isUserGesture, android.os.Message resultMsg) {
                WebView tmp = new WebView(MainActivity.this);
                tmp.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                        try {
                            startActivity(new Intent(Intent.ACTION_VIEW, req.getUrl()));
                        } catch (Exception ignored) {}
                        return true;
                    }
                });
                WebView.WebViewTransport transport =
                        (WebView.WebViewTransport) resultMsg.obj;
                transport.setWebView(tmp);
                resultMsg.sendToTarget();
                return true;
            }
        });
        webView.addJavascriptInterface(new Bridge(), "BarqNative");
        FrameLayout rootView = new FrameLayout(this);
        rootView.setBackgroundColor(statusDark
                ? Color.parseColor("#0c0c0e") : Color.parseColor("#f5f5f3"));
        rootView.setFitsSystemWindows(false);
        rootView.setPadding(0, 0, 0, 0);
        webView.setFitsSystemWindows(false);
        webView.setPadding(0, 0, 0, 0);
        rootView.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(rootView);
        applyStatusBar();
        webView.loadUrl("file:///android_asset/index.html");

        Scheduler.scheduleAll(this);
        // Continue an update that was waiting for install permission.
        UpdateDownloader.onResume(this);
    }

    /** Status bar is fully hidden (immersive); swiping from the top edge
     *  reveals it transiently and it hides itself again. Theme changes via
     *  the setStatusBar bridge only update colors, never unhide it.
     *  The custom centered date/time pill is drawn by the UI at the top. */
    private void applyStatusBar() {
        int bg = statusDark ? Color.parseColor("#0c0c0e") : Color.parseColor("#f5f5f3");
        // Every layer behind/around the page uses the app background so the
        // hidden-status-bar area is never a black strip.
        getWindow().setBackgroundDrawable(new ColorDrawable(bg));
        getWindow().getDecorView().setBackgroundColor(bg);
        View content = getWindow().findViewById(android.R.id.content);
        if (content != null) content.setBackgroundColor(bg);
        if (webView != null) webView.setBackgroundColor(bg);
        // Transparent: the page/window background (bg) shows through,
        // so the top area is exactly the app background, never black.
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(
                statusDark ? Color.parseColor("#101115") : Color.parseColor("#e9e9e6"));
        if (Build.VERSION.SDK_INT >= 29) {
            getWindow().setStatusBarContrastEnforced(false);
            getWindow().setNavigationBarContrastEnforced(false);
        }
        View decor = getWindow().getDecorView();
        decor.setFitsSystemWindows(false);
        decor.setPadding(0, 0, 0, 0);
        if (content != null) { content.setFitsSystemWindows(false); content.setPadding(0,0,0,0); }
        if (Build.VERSION.SDK_INT >= 30) {
            // Let content draw into the status-bar area (page bg fills it).
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                c.setSystemBarsAppearance(
                        statusDark ? 0 : WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
                c.hide(WindowInsets.Type.statusBars());
            }
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            if (!statusDark && Build.VERSION.SDK_INT >= 23) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            }
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyStatusBar();
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyStatusBar();
        // Re-arm alarms: exact-alarm permission or settings may have
        // changed while the app was in the background.
        Scheduler.scheduleAll(this);
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    /** Lazily creates the hidden same-origin WebView used for API calls. */
    private void ensureHidden() {
        if (hiddenView != null) return;
        hiddenView = new WebView(this);
        WebSettings s = hiddenView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        hiddenView.addJavascriptInterface(new Bridge(), "BarqNative");
        hiddenView.setWebViewClient(new WebViewClient() {
            @Override
            public void onReceivedSslError(WebView view,
                                           android.webkit.SslErrorHandler handler,
                                           android.net.http.SslError error) {
                // The outage site's TLS chain does not validate against
                // Android's trust store; proceed only for that exact host.
                // The native route additionally pins the certificate.
                String url = error.getUrl();
                if (url != null && url.startsWith("https://khamooshi.maztozi.ir/")) {
                    handler.proceed();
                } else {
                    handler.cancel();
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (!hiddenReady) {
                    hiddenReady = true;
                    String[] req;
                    while ((req = pending.poll()) != null) runHidden(req[0], req[1], req[2]);
                }
            }
        });
        hiddenView.loadUrl("https://khamooshi.maztozi.ir/");
    }

    private void runHidden(String url, String json, String callbackId) {
        String script = "(function(){"
                + "fetch(" + JSONObject.quote(url) + ",{method:'POST',"
                + "headers:{'Content-Type':'application/json','Accept':'application/json'},"
                + "body:" + JSONObject.quote(json) + "})"
                + ".then(function(r){return r.text().then(function(t){"
                + "BarqNative.result(" + JSONObject.quote(callbackId) + ",true,r.status,t);});})"
                + ".catch(function(e){BarqNative.result(" + JSONObject.quote(callbackId)
                + ",false,0,String(e));});"
                + "})()";
        hiddenView.evaluateJavascript(script, null);
    }

    private void deliver(String callbackId, boolean ok, int status, String body) {
        String js = "window.__barqNativeCallback("
                + JSONObject.quote(callbackId) + "," + ok + "," + status + ","
                + JSONObject.quote(body) + ")";
        ui.post(() -> webView.evaluateJavascript(js, null));
    }

    private final class Bridge {
        /** Primary route: same-origin fetch inside the hidden WebView. */
        @JavascriptInterface
        public void post(String url, String json, String callbackId) {
            ui.post(() -> {
                ensureHidden();
                if (hiddenReady) runHidden(url, json, callbackId);
                else pending.add(new String[]{url, json, callbackId});
            });
        }

        /** Fallback route: plain native HTTP. */
        @JavascriptInterface
        public void postNative(String url, String json, String callbackId) {
            io.execute(() -> {
                try {
                    Api.Result r = Api.post(MainActivity.this, url, json);
                    deliver(callbackId, true, r.status, r.body);
                } catch (Exception e) {
                    deliver(callbackId, false, 0,
                            e.getClass().getSimpleName() + ": " + e.getMessage());
                }
            });
        }

        /** Called from the hidden WebView with the fetch outcome. */
        @JavascriptInterface
        public void result(String callbackId, boolean ok, int status, String body) {
            deliver(callbackId, ok, status, body);
        }

        /** Schedule JSON stored by the nightly background check; the UI
         *  merges it on open when newer than its local cache. */
        @JavascriptInterface
        public String getNativeCache() {
            return getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
                    .getString(Prefs.KEY_NATIVE_CACHE, "");
        }

        /** Mirrors saved locations for the nightly background check. */
        @JavascriptInterface
        public void saveLocations(String json) {
            getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
                    .edit()
                    .putString(Prefs.KEY_LOCATIONS, json)
                    .apply();
            Scheduler.scheduleAll(MainActivity.this);
        }

        /** Mirrors notification settings and re-arms every alarm. */
        @JavascriptInterface
        public void saveSettings(String json) {
            getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
                    .edit()
                    .putString(Prefs.KEY_SETTINGS, json)
                    .apply();
            Scheduler.scheduleAll(MainActivity.this);
        }

        /** Mirrors known outage start times for pre-outage alerts. */
        @JavascriptInterface
        public void saveSchedule(String json) {
            getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
                    .edit()
                    .putString(Prefs.KEY_SCHEDULE, json)
                    .apply();
            Scheduler.scheduleAll(MainActivity.this);
        }

        /** Mirrors history/feedback store (v1.5.0) for persistence. */
        @JavascriptInterface
        public void saveHistory(String json) {
            getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
                    .edit()
                    .putString(Prefs.KEY_HISTORY, json)
                    .apply();
        }

        @JavascriptInterface
        public String getHistory() {
            return getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
                    .getString(Prefs.KEY_HISTORY, "");
        }

        @JavascriptInterface
        public boolean notificationGranted() {
            return Build.VERSION.SDK_INT < 33
                    || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                            == PackageManager.PERMISSION_GRANTED;
        }

        /** Requests the notification permission; returns current grant. */
        @JavascriptInterface
        public boolean requestNotificationPermission() {
            if (notificationGranted()) return true;
            ui.post(() -> requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1));
            return false;
        }

        @JavascriptInterface
        public boolean exactAlarmGranted() {
            android.app.AlarmManager am = (android.app.AlarmManager)
                    getSystemService(ALARM_SERVICE);
            return am != null && Scheduler.exactAllowed(am);
        }

        /** Opens the system exact-alarm settings page for this app. */
        @JavascriptInterface
        public void requestExactAlarm() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
            ui.post(() -> {
                try {
                    startActivity(new Intent(
                            android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.parse("package:" + getPackageName())));
                } catch (Exception e) {
                    try {
                        startActivity(new Intent(
                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:" + getPackageName())));
                    } catch (Exception ignored) {}
                }
            });
        }

        /** In-app update: download the release APK, then system install. */
        @JavascriptInterface
        public void downloadUpdate(String url, String name) {
            ui.post(() -> UpdateDownloader.download(MainActivity.this,
                    script -> webView.evaluateJavascript(script, null), url));
        }

        /** UI theme -> status bar color/icon contrast. */
        @JavascriptInterface
        public void setStatusBar(boolean dark) {
            ui.post(() -> { statusDark = dark; applyStatusBar(); });
        }

        @JavascriptInterface
        public String getVersion() {
            try {
                return getPackageManager()
                        .getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void notify(String title, String body) {
            ui.post(() -> NightlyReceiver.notify(MainActivity.this, body));
        }
    }
}
