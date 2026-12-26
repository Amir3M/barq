package ir.barq.app;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Hosts the BARQ web UI in a WebView. API calls are bridged to native
 * HTTP (window.BarqNative.post) so the browser CORS policy does not apply.
 */
public class MainActivity extends Activity {
    private WebView webView;
    private final ExecutorService io = Executors.newCachedThreadPool();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }

        webView = new WebView(this);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setGeolocationEnabled(true);
        s.setAllowFileAccess(true);
        webView.setWebViewClient(new WebViewClient());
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
        });
        webView.addJavascriptInterface(new Bridge(), "BarqNative");
        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");

        Scheduler.scheduleAll(this);
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    private final class Bridge {
        /** Called from JS: BarqNative.post(url, jsonBody, callbackId) */
        @JavascriptInterface
        public void post(String url, String json, String callbackId) {
            io.execute(() -> {
                boolean ok;
                int status;
                String body;
                try {
                    Api.Result r = Api.post(url, json);
                    ok = true;
                    status = r.status;
                    body = r.body;
                } catch (Exception e) {
                    ok = false;
                    status = 0;
                    body = "";
                }
                String js = "window.__barqNativeCallback("
                        + JSONObject.quote(callbackId) + "," + ok + "," + status + ","
                        + JSONObject.quote(body) + ")";
                runOnUiThread(() -> webView.evaluateJavascript(js, null));
            });
        }

        /** Mirrors saved locations for the nightly background check. */
        @JavascriptInterface
        public void saveLocations(String json) {
            getSharedPreferences(NightlyReceiver.PREFS, MODE_PRIVATE)
                    .edit()
                    .putString(NightlyReceiver.KEY_LOCATIONS, json)
                    .apply();
        }

        @JavascriptInterface
        public void notify(String title, String body) {
            runOnUiThread(() -> NightlyReceiver.notify(MainActivity.this, body));
        }
    }
}
