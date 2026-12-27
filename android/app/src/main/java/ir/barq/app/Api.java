package ir.barq.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Minimal JSON POST client for the Mazandaran outage service.
 *
 * The service's TLS chain does not validate against Android's trust store
 * (SSLHandshakeException: Trust anchor for certification path not found —
 * the chain is incomplete or issued by a CA Android does not ship), while
 * desktop/mobile browsers manage to open the site. To reach this one host
 * we therefore fall back, only when default validation fails and only for
 * khamooshi.maztozi.ir, to checking the certificate's validity dates and
 * hostname ourselves and pinning its SHA-256 fingerprint on first use
 * (trust-on-first-use): a later certificate change is rejected. No
 * credentials are ever sent; the data is the public outage schedule.
 */
final class Api {
    static final String BASE = "https://khamooshi.maztozi.ir/api";
    private static final String HOST = "khamooshi.maztozi.ir";
    private static final String PREF_PIN = "cert_pin_sha256";

    static final class Result {
        final int status;
        final String body;
        Result(int status, String body) { this.status = status; this.body = body; }
    }

    static Result post(Context ctx, String url, String json) throws Exception {
        HttpsURLConnection conn = (HttpsURLConnection) new URL(url).openConnection();
        conn.setSSLSocketFactory(sslContext(ctx).getSocketFactory());
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("Origin", "https://khamooshi.maztozi.ir");
        conn.setRequestProperty("Referer", "https://khamooshi.maztozi.ir/");
        conn.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
                + "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36");
        conn.setRequestProperty("Accept-Language", "fa-IR,fa;q=0.9,en;q=0.8");
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(payload.length);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(payload);
        }
        int status = conn.getResponseCode();
        InputStream in = status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
        }
        conn.disconnect();
        return new Result(status, sb.toString());
    }

    private static SSLContext sslContext(Context ctx) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((java.security.KeyStore) null);
        X509TrustManager fallback = null;
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager) fallback = (X509TrustManager) tm;
        }
        final X509TrustManager system = fallback;
        final SharedPreferences prefs =
                ctx.getSharedPreferences(NightlyReceiver.PREFS, Context.MODE_PRIVATE);

        X509TrustManager tm = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                system.checkClientTrusted(chain, authType);
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                try {
                    system.checkServerTrusted(chain, authType);
                    return; // Normal validation passed.
                } catch (CertificateException e) {
                    // Fall through to the pinned check for this one host.
                }
                if (chain == null || chain.length == 0) {
                    throw new CertificateException("Empty certificate chain");
                }
                X509Certificate leaf = chain[0];
                leaf.checkValidity();
                if (!hostnameMatches(leaf, HOST)) {
                    throw new CertificateException(
                            "Certificate is not issued for " + HOST);
                }
                String pin;
                try {
                    pin = sha256Hex(leaf.getEncoded());
                } catch (Exception e) {
                    throw new CertificateException("Cannot fingerprint certificate", e);
                }
                String stored = prefs.getString(PREF_PIN, null);
                if (stored == null) {
                    prefs.edit().putString(PREF_PIN, pin).apply();
                } else if (!stored.equals(pin)) {
                    throw new CertificateException(
                            "Certificate for " + HOST + " changed (pin mismatch)");
                }
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return system.getAcceptedIssuers();
            }
        };
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(null, new TrustManager[]{tm}, null);
        return sc;
    }

    private static boolean hostnameMatches(X509Certificate cert, String host) {
        try {
            Collection<List<?>> sans = cert.getSubjectAlternativeNames();
            if (sans != null) {
                for (List<?> san : sans) {
                    if (san.size() >= 2 && Integer.valueOf(2).equals(san.get(0))
                            && host.equalsIgnoreCase(String.valueOf(san.get(1)))) {
                        return true;
                    }
                }
                return false;
            }
        } catch (Exception ignored) {}
        String dn = cert.getSubjectX500Principal().getName();
        return dn.contains("CN=" + host);
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private Api() {}
}
