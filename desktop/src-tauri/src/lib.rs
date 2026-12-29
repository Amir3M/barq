//! OFFSOO desktop (Tauri v2): same web UI as Android/PWA, with a native
//! bridge (window.BarqNative) for API calls, storage and notifications.
//! Uses the OS webview (WebView2 / WKWebView / WebKitGTK) instead of
//! bundling Chromium, so binaries are a few MB. پیش از تاریکی، باخبر شو

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use chrono::{Datelike, NaiveDate, NaiveDateTime, NaiveTime, TimeZone, Timelike, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use tauri::menu::{MenuBuilder, MenuItemBuilder};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Manager, State, WebviewUrl, WebviewWindowBuilder, WindowEvent};
use tauri_plugin_notification::{NotificationExt, PermissionState};

const HOST: &str = "khamooshi.maztozi.ir";
const API: &str = "https://khamooshi.maztozi.ir/api";

/* ---------------- persistent store (app_data_dir/offsoo-store.json) ---------------- */

#[derive(Serialize, Deserialize, Clone)]
#[serde(default)]
struct Store {
    locations: Value,
    settings: Value,
    schedule: Value,
    pin: Option<String>,
    fired: HashMap<String, i64>,
    #[serde(rename = "lastNightly")]
    last_nightly: String,
    #[serde(rename = "nativeCache")]
    native_cache: String,
}

impl Default for Store {
    fn default() -> Self {
        Store {
            locations: json!([]),
            settings: json!({ "hours": [21, 22, 23] }),
            schedule: json!([]),
            pin: None,
            fired: HashMap::new(),
            last_nightly: String::new(),
            native_cache: String::new(),
        }
    }
}

struct AppState {
    store: Mutex<Store>,
    /// Shared with the TLS verifier; persisted into the store after use.
    pin: Arc<Mutex<Option<String>>>,
    data_dir: PathBuf,
    quitting: AtomicBool,
}

impl AppState {
    fn save(&self) {
        let mut store = self.store.lock().unwrap();
        store.pin = self.pin.lock().unwrap().clone();
        let _ = std::fs::create_dir_all(&self.data_dir);
        if let Ok(text) = serde_json::to_string(&*store) {
            let _ = std::fs::write(self.data_dir.join("offsoo-store.json"), text);
        }
    }
    fn load(data_dir: PathBuf) -> Self {
        let store: Store = std::fs::read_to_string(data_dir.join("offsoo-store.json"))
            .ok()
            .and_then(|t| serde_json::from_str(&t).ok())
            .unwrap_or_default();
        let pin = Arc::new(Mutex::new(store.pin.clone()));
        AppState {
            store: Mutex::new(store),
            pin,
            data_dir,
            quitting: AtomicBool::new(false),
        }
    }
}

/* ---------------- HTTPS POST with Android-mirroring TLS handling ----------------
The outage site's TLS chain does not validate against system trust
stores. Only for this exact host we accept the certificate after
checking validity dates + hostname and pinning its SHA-256
fingerprint on first use (TOFU); a later change is rejected. This is
done with a custom rustls verifier so no other host is affected. */

mod tls_pin {
    use std::sync::{Arc, Mutex};

    use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
    use rustls::crypto::{verify_tls12_signature, verify_tls13_signature, CryptoProvider};
    use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
    use rustls::{DigitallySignedStruct, Error, SignatureScheme};
    use sha2::{Digest, Sha256};
    use x509_parser::extensions::{GeneralName, ParsedExtension};
    use x509_parser::prelude::FromDer;

    pub struct PinVerifier {
        pub host: String,
        pub pin: Arc<Mutex<Option<String>>>,
        provider: Arc<CryptoProvider>,
    }

    impl PinVerifier {
        pub fn new(host: &str, pin: Arc<Mutex<Option<String>>>) -> Self {
            PinVerifier {
                host: host.to_string(),
                pin,
                provider: Arc::new(rustls::crypto::ring::default_provider()),
            }
        }
        pub fn client_config(&self) -> Result<rustls::ClientConfig, String> {
            let config = rustls::ClientConfig::builder_with_provider(self.provider.clone())
                .with_safe_default_protocol_versions()
                .map_err(|e| e.to_string())?
                .dangerous()
                .with_custom_certificate_verifier(Arc::new(PinVerifier {
                    host: self.host.clone(),
                    pin: self.pin.clone(),
                    provider: self.provider.clone(),
                }))
                .with_no_client_auth();
            Ok(config)
        }
    }

    impl std::fmt::Debug for PinVerifier {
        fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
            f.debug_struct("PinVerifier")
                .field("host", &self.host)
                .finish()
        }
    }

    impl ServerCertVerifier for PinVerifier {
        fn verify_server_cert(
            &self,
            end_entity: &CertificateDer<'_>,
            _intermediates: &[CertificateDer<'_>],
            server_name: &ServerName<'_>,
            _ocsp_response: &[u8],
            now: UnixTime,
        ) -> Result<ServerCertVerified, Error> {
            let name = match server_name {
                ServerName::DnsName(d) => d.as_ref().to_ascii_lowercase(),
                _ => return Err(Error::General("non-DNS server name".into())),
            };
            if name != self.host {
                return Err(Error::General(format!("refused host {name}")));
            }
            let (_, cert) = x509_parser::certificate::X509Certificate::from_der(end_entity)
                .map_err(|e| Error::General(format!("bad certificate: {e}")))?;
            let now_ts = now.as_secs() as i64;
            let validity = cert.validity();
            if now_ts < validity.not_before.timestamp() || now_ts > validity.not_after.timestamp() {
                return Err(Error::General(
                    "certificate expired or not yet valid".into(),
                ));
            }
            let mut names: Vec<String> = Vec::new();
            for ext in cert.extensions() {
                if let ParsedExtension::SubjectAlternativeName(san) = ext.parsed_extension() {
                    for gn in &san.general_names {
                        if let GeneralName::DNSName(d) = gn {
                            names.push(d.to_ascii_lowercase());
                        }
                    }
                }
            }
            if names.is_empty() {
                for cn in cert.subject().iter_common_name() {
                    if let Ok(v) = cn.as_str() {
                        names.push(v.to_ascii_lowercase());
                    }
                }
            }
            if !names.iter().any(|n| n == &self.host) {
                return Err(Error::General(format!(
                    "certificate not issued for {}",
                    self.host
                )));
            }
            let digest = Sha256::digest(end_entity.as_ref());
            let pin: String = digest.iter().map(|b| format!("{b:02x}")).collect();
            let mut stored = self.pin.lock().unwrap();
            match &*stored {
                None => *stored = Some(pin),
                Some(existing) if *existing != pin => {
                    return Err(Error::General("certificate changed (pin mismatch)".into()));
                }
                _ => {}
            }
            Ok(ServerCertVerified::assertion())
        }

        fn verify_tls12_signature(
            &self,
            message: &[u8],
            cert: &CertificateDer<'_>,
            dss: &DigitallySignedStruct,
        ) -> Result<HandshakeSignatureValid, Error> {
            verify_tls12_signature(
                message,
                cert,
                dss,
                &self.provider.signature_verification_algorithms,
            )
        }

        fn verify_tls13_signature(
            &self,
            message: &[u8],
            cert: &CertificateDer<'_>,
            dss: &DigitallySignedStruct,
        ) -> Result<HandshakeSignatureValid, Error> {
            verify_tls13_signature(
                message,
                cert,
                dss,
                &self.provider.signature_verification_algorithms,
            )
        }

        fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
            self.provider
                .signature_verification_algorithms
                .supported_schemes()
        }
    }
}

#[derive(Serialize)]
struct PostResult {
    status: u16,
    body: String,
}

async fn post_json(state: &AppState, url: &str, json_body: &str) -> Result<PostResult, String> {
    let parsed = reqwest::Url::parse(url).map_err(|e| e.to_string())?;
    if parsed.scheme() != "https" || parsed.host_str() != Some(HOST) {
        return Err(format!("Refused non-allowlisted URL: {url}"));
    }
    let verifier = tls_pin::PinVerifier::new(HOST, state.pin.clone());
    let client = reqwest::Client::builder()
        .use_preconfigured_tls(verifier.client_config()?)
        .timeout(Duration::from_secs(20))
        .build()
        .map_err(|e| e.to_string())?;
    let resp = client
        .post(parsed)
        .header("Content-Type", "application/json")
        .header("Accept", "application/json")
        .header("Origin", format!("https://{HOST}"))
        .header("Referer", format!("https://{HOST}/"))
        .header(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 \
             (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36",
        )
        .header("Accept-Language", "fa-IR,fa;q=0.9,en;q=0.8")
        .body(json_body.to_string())
        .send()
        .await
        .map_err(|e| e.to_string())?;
    let status = resp.status().as_u16();
    let body = resp.text().await.map_err(|e| e.to_string())?;
    state.save(); // persist a possibly newly pinned fingerprint
    Ok(PostResult { status, body })
}

/* ---------------- notifications ---------------- */

fn show_notification(app: &AppHandle, title: &str, body: &str) {
    let _ = app.notification().builder().title(title).body(body).show();
}

fn fa_num(s: &str) -> String {
    s.chars()
        .map(|c| match c {
            '0'..='9' => char::from_u32('۰' as u32 + (c as u32 - '0' as u32)).unwrap(),
            _ => c,
        })
        .collect()
}

/* ---------------- Tehran / Jalali helpers ---------------- */

fn tehran_now() -> chrono::DateTime<chrono_tz::Tz> {
    Utc::now().with_timezone(&chrono_tz::Asia::Tehran)
}

/// Gregorian -> Jalali (arithmetic calendar; verified against known dates
/// in the tests below, e.g. 2026-12-27 -> 1405/10/06).
fn gregorian_to_jalali(gy: i32, gm: u32, gd: u32) -> (i32, u32, u32) {
    let g_d_m = [0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334];
    let gy2 = if gm > 2 { gy + 1 } else { gy };
    let mut days = 355666 + 365 * gy + (gy2 + 3) / 4 - (gy2 + 99) / 100
        + (gy2 + 399) / 400
        + gd as i32
        + g_d_m[(gm - 1) as usize];
    let mut jy = -1595 + 33 * (days / 12053);
    days %= 12053;
    jy += 4 * (days / 1461);
    days %= 1461;
    if days > 365 {
        jy += (days - 1) / 365;
        days = (days - 1) % 365;
    }
    let (jm, jd) = if days < 186 {
        (1 + days / 31, 1 + days % 31)
    } else {
        (7 + (days - 186) / 30, 1 + (days - 186) % 30)
    };
    (jy, jm as u32, jd as u32)
}

fn jalali_date_string(date: NaiveDate) -> String {
    let (jy, jm, jd) = gregorian_to_jalali(date.year(), date.month(), date.day());
    format!("{jy:04}/{jm:02}/{jd:02}")
}

/// Epoch ms of a Tehran wall-clock time on a Gregorian date.
fn tehran_epoch_ms(date: NaiveDate, time: &str) -> Option<i64> {
    let mut parts = time.split(':');
    let h: u32 = parts.next()?.trim().parse().ok()?;
    let m: u32 = parts.next()?.trim().parse().ok()?;
    let naive = NaiveDateTime::new(date, NaiveTime::from_hms_opt(h, m, 0)?);
    chrono_tz::Asia::Tehran
        .from_local_datetime(&naive)
        .single()
        .map(|dt| dt.timestamp_millis())
}

/* ---------------- nightly tomorrow-check + pre-outage alerts ---------------- */

fn clean_text(v: &Value) -> String {
    v.as_str()
        .unwrap_or("")
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
}

async fn nightly_check(app: AppHandle) {
    let state = app.state::<AppState>();
    let locations: Vec<Value> = state
        .store
        .lock()
        .unwrap()
        .locations
        .as_array()
        .cloned()
        .unwrap_or_default();
    let today = tehran_now().date_naive();
    let tomorrow = today + chrono::Duration::days(1);
    let today_jalali = jalali_date_string(today);
    let tomorrow_jalali = jalali_date_string(tomorrow);
    let fetched_at = Utc::now().timestamp_millis();
    let mut cache_entries = serde_json::Map::new();
    let mut lines: Vec<String> = Vec::new();

    for loc in &locations {
        let pgds = loc.get("pgds").and_then(|v| v.as_str()).unwrap_or("");
        if pgds.is_empty() {
            continue;
        }
        let name = loc.get("name").and_then(|v| v.as_str()).unwrap_or("موقعیت");
        let req = json!({
            "fromDate": today_jalali, "toDate": tomorrow_jalali,
            "city": -1, "pgds": pgds
        })
        .to_string();
        let resp = match post_json(&state, &format!("{API}/outages"), &req).await {
            Ok(r) if (200..300).contains(&r.status) => r,
            _ => continue, // never fake "no outage" on network/HTTP errors
        };
        let parsed: Value = serde_json::from_str(&resp.body).unwrap_or(json!({}));
        let raw = parsed
            .get("outageList")
            .and_then(|v| v.as_array())
            .cloned()
            .unwrap_or_default();
        let list: Vec<Value> = raw
            .iter()
            .map(|o| {
                json!({
                    "date": clean_text(o.get("outage_date").unwrap_or(&Value::Null)),
                    "time": clean_text(o.get("outage_time").unwrap_or(&Value::Null)),
                    "planned": o.get("is_planned").and_then(|v| v.as_bool()).unwrap_or(false),
                    "warm": o.get("is_warm_line").and_then(|v| v.as_bool()).unwrap_or(false),
                    "address": clean_text(o.get("address").unwrap_or(&Value::Null)),
                    "reason": clean_text(o.get("reason_outage").unwrap_or(&Value::Null)),
                    "number": o.get("outage_number").map(|v| match v {
                        Value::String(s) => s.clone(),
                        other => other.to_string(),
                    }).unwrap_or_default(),
                })
            })
            .filter(|o| !o["date"].as_str().unwrap_or("").is_empty())
            .collect();
        if let Some(id) = loc.get("id") {
            cache_entries.insert(
                id.to_string().trim_matches('"').to_string(),
                json!({
                    "fetchedAt": fetched_at, "jalali": today_jalali,
                    "today": today_jalali, "tomorrow": tomorrow_jalali,
                    "list": list,
                }),
            );
        }
        let tomorrow_times: Vec<String> = list
            .iter()
            .filter(|o| o["date"].as_str() == Some(tomorrow_jalali.as_str()))
            .map(|o| fa_num(o["time"].as_str().unwrap_or("")))
            .collect();
        // Merge today+tomorrow starts into the stored schedule (replace range).
        let day_start = tehran_epoch_ms(today, "00:00").unwrap_or(0);
        let starts: Vec<i64> = list
            .iter()
            .filter_map(|o| {
                let greg = if o["date"].as_str() == Some(tomorrow_jalali.as_str()) {
                    tomorrow
                } else {
                    today
                };
                tehran_epoch_ms(greg, o["time"].as_str().unwrap_or(""))
            })
            .collect();
        {
            let mut store = state.store.lock().unwrap();
            if !store.schedule.is_array() {
                store.schedule = json!([]);
            }
            let schedule = store.schedule.as_array_mut().unwrap();
            let pos = schedule.iter().position(|e| e.get("id") == loc.get("id"));
            let entry = match pos {
                Some(i) => &mut schedule[i],
                None => {
                    schedule.push(json!({
                        "id": loc.get("id").cloned().unwrap_or(Value::Null),
                        "name": name, "notify": loc.get("notify").cloned().unwrap_or(json!({})),
                        "starts": []
                    }));
                    schedule.last_mut().unwrap()
                }
            };
            entry["name"] = json!(name);
            entry["notify"] = loc.get("notify").cloned().unwrap_or(json!({}));
            let mut merged: Vec<i64> = entry["starts"]
                .as_array()
                .map(|a| {
                    a.iter()
                        .filter_map(|v| v.as_i64())
                        .filter(|t| *t < day_start || *t >= day_start + 2 * 24 * 3600 * 1000)
                        .collect()
                })
                .unwrap_or_default();
            merged.extend(starts);
            merged.sort_unstable();
            // Keep every distinct start (overlapping outages included);
            // drop only exact duplicates.
            merged.dedup();
            entry["starts"] = json!(merged);
        }
        let nightly_on = loc
            .get("notify")
            .and_then(|n| n.get("nightly"))
            .and_then(|v| v.as_bool())
            != Some(false);
        if nightly_on {
            if tomorrow_times.is_empty() {
                lines.push(format!("{name}: فردا خاموشی ثبت نشده است."));
            } else {
                lines.push(format!(
                    "{name}: خاموشی فردا ساعت {}",
                    tomorrow_times.join("، ")
                ));
            }
        }
    }

    if !cache_entries.is_empty() {
        state.store.lock().unwrap().native_cache =
            json!({ "fetchedAt": fetched_at, "entries": cache_entries }).to_string();
    }
    state.save();
    if lines.is_empty() {
        return;
    }
    let digest = Sha256::digest(format!("{tomorrow_jalali}|{}", lines.join("\n")).as_bytes());
    let hash: String = digest.iter().map(|b| format!("{b:02x}")).collect();
    {
        let mut store = state.store.lock().unwrap();
        if store.last_nightly == hash {
            return; // 21/22/23 without duplicates
        }
        store.last_nightly = hash;
    }
    state.save();
    show_notification(&app, "OFFSOO — برنامه خاموشی فردا", &lines.join("\n"));
}

fn pre_outage_tick(app: &AppHandle) {
    let state = app.state::<AppState>();
    let now = Utc::now().timestamp_millis();
    let mut to_notify: Vec<String> = Vec::new();
    let mut changed = false;
    {
        let mut store = state.store.lock().unwrap();
        let schedule = store.schedule.as_array().cloned().unwrap_or_default();
        for entry in &schedule {
            let notify_cfg = entry.get("notify").cloned().unwrap_or(json!({}));
            let name = entry
                .get("name")
                .and_then(|v| v.as_str())
                .unwrap_or("موقعیت");
            let id = entry.get("id").cloned().unwrap_or(Value::Null);
            for start in entry["starts"].as_array().cloned().unwrap_or_default() {
                let start = match start.as_i64() {
                    Some(s) => s,
                    None => continue,
                };
                for (key, mins, label) in [("pre30", 30i64, "۳۰ دقیقه"), ("pre2", 2i64, "۲ دقیقه")]
                {
                    if notify_cfg.get(key).and_then(|v| v.as_bool()) == Some(false) {
                        continue;
                    }
                    let at = start - mins * 60000;
                    let fired_id = format!("{id}:{start}:{key}");
                    if now >= at && now < start && !store.fired.contains_key(&fired_id) {
                        store.fired.insert(fired_id, now);
                        changed = true;
                        let start_tehran = chrono::DateTime::from_timestamp_millis(start)
                            .map(|dt| dt.with_timezone(&chrono_tz::Asia::Tehran));
                        let hhmm = start_tehran
                            .map(|dt| format!("{:02}:{:02}", dt.hour(), dt.minute()))
                            .unwrap_or_default();
                        to_notify
                            .push(format!("{label} تا خاموشی {name} (ساعت {})", fa_num(&hhmm)));
                    }
                }
            }
        }
        let before = store.fired.len();
        store.fired.retain(|_, t| now - *t <= 3 * 24 * 3600 * 1000);
        if store.fired.len() != before {
            changed = true;
        }
    }
    if changed {
        state.save();
    }
    for body in to_notify {
        show_notification(app, "OFFSOO — هشدار خاموشی", &body);
    }
}

async fn scheduler_loop(app: AppHandle) {
    let mut last_nightly_key = String::new();
    loop {
        {
            let state = app.state::<AppState>();
            let tp = tehran_now();
            let hours: Vec<i64> = state
                .store
                .lock()
                .unwrap()
                .settings
                .get("hours")
                .and_then(|v| v.as_array())
                .map(|a| a.iter().filter_map(|v| v.as_i64()).collect())
                .filter(|h: &Vec<i64>| !h.is_empty())
                .unwrap_or_else(|| vec![21, 22, 23]);
            let key = format!("{}-{}-{}:{}", tp.year(), tp.month(), tp.day(), tp.hour());
            if hours.contains(&(tp.hour() as i64)) && tp.minute() == 0 && last_nightly_key != key {
                last_nightly_key = key;
                nightly_check(app.clone()).await;
            }
        }
        pre_outage_tick(&app);
        tokio::time::sleep(Duration::from_secs(20)).await;
    }
}

/* ---------------- JS bridge (window.BarqNative) ----------------
Injected via initialization_script so the shared UI sees the exact
surface it expects from Android. post/postNative deliver results via
window.__barqNativeCallback(id, ok, status, text). getNativeCache()
and notificationGranted() are synchronous in the UI, so their values
are preloaded here and refreshed asynchronously; when the native
cache arrives after UI init we re-run mergeNativeCache()+render(). */

const BRIDGE_JS: &str = r#"
(function () {
  if (window.BarqNative) return;
  var nativeCache = '';
  var notifGranted = true;
  function inv(cmd, args) { return window.__TAURI__.core.invoke(cmd, args || {}); }
  function deliver(id, ok, status, text) {
    if (typeof window.__barqNativeCallback === 'function') {
      window.__barqNativeCallback(id, ok, status, text);
    }
  }
  function doPost(url, json, callbackId) {
    inv('post_native', { url: url, json: json })
      .then(function (r) { deliver(callbackId, true, r.status, r.body); })
      .catch(function (e) { deliver(callbackId, false, 0, String(e)); });
  }
  function save(cmd) {
    return function (json) { inv(cmd, { json: json }).catch(function () {}); };
  }
  window.BarqNative = {
    post: doPost,
    postNative: doPost,
    saveLocations: save('save_locations'),
    saveSettings: save('save_settings'),
    saveSchedule: save('save_schedule'),
    getNativeCache: function () { return nativeCache; },
    notify: function (title, body) {
      inv('notify', { title: title, body: body }).catch(function () {});
    },
    notificationGranted: function () { return notifGranted; },
    requestNotificationPermission: function () {
      inv('request_notification_permission')
        .then(function (g) {
          notifGranted = !!g;
          if (window.syncNotifyBtn) window.syncNotifyBtn();
        })
        .catch(function () {});
    },
    platform: 'desktop',
    downloadUpdate: function (url, name) {
      return inv('download_update', { url: url, name: name });
    },
    exactAlarmGranted: function () { return true; },
    requestExactAlarm: function () { /* desktop timers are exact while running */ }
  };
  function preload() {
    if (!window.__TAURI__ || !window.__TAURI__.core) {
      setTimeout(preload, 50);
      return;
    }
    inv('get_native_cache')
      .then(function (v) {
        nativeCache = v || '';
        if (nativeCache && window.mergeNativeCache) {
          window.mergeNativeCache();
          if (window.render) window.render();
        }
      })
      .catch(function () {});
    inv('notification_granted')
      .then(function (g) {
        notifGranted = !!g;
        if (window.syncNotifyBtn) window.syncNotifyBtn();
      })
      .catch(function () {});
  }
  preload();
})();
"#;

/* ---------------- Tauri commands ---------------- */

#[tauri::command]
async fn post_native(
    state: State<'_, AppState>,
    url: String,
    json: String,
) -> Result<PostResult, String> {
    post_json(&state, &url, &json).await
}

#[tauri::command]
async fn post(state: State<'_, AppState>, url: String, json: String) -> Result<PostResult, String> {
    post_json(&state, &url, &json).await
}

fn save_value(state: &AppState, key: &str, json_text: &str) {
    if let Ok(value) = serde_json::from_str::<Value>(json_text) {
        let mut store = state.store.lock().unwrap();
        match key {
            "locations" => store.locations = value,
            "settings" => store.settings = value,
            "schedule" => store.schedule = value,
            _ => {}
        }
        drop(store);
        state.save();
    }
}

#[tauri::command]
fn save_locations(state: State<'_, AppState>, json: String) {
    save_value(&state, "locations", &json);
}

#[tauri::command]
fn save_settings(state: State<'_, AppState>, json: String) {
    save_value(&state, "settings", &json);
}

#[tauri::command]
fn save_schedule(state: State<'_, AppState>, json: String) {
    save_value(&state, "schedule", &json);
}

#[tauri::command]
fn get_native_cache(state: State<'_, AppState>) -> Option<String> {
    let cache = state.store.lock().unwrap().native_cache.clone();
    if cache.is_empty() {
        None
    } else {
        Some(cache)
    }
}

#[tauri::command]
fn notify(app: AppHandle, title: String, body: String) {
    show_notification(&app, &title, &body);
}

#[tauri::command]
fn notification_granted(app: AppHandle) -> bool {
    matches!(
        app.notification().permission_state(),
        Ok(PermissionState::Granted)
    )
}

#[tauri::command]
fn request_notification_permission(app: AppHandle) -> bool {
    let granted = matches!(
        app.notification().request_permission(),
        Ok(PermissionState::Granted)
    );
    if granted {
        show_notification(&app, "OFFSOO", "اعلان‌ها فعال‌اند؛ پیش از تاریکی، باخبر شو.");
    }
    granted
}

#[tauri::command]
fn exact_alarm_granted() -> bool {
    true
}

#[tauri::command]
fn request_exact_alarm() {}

/* ---------------- in-app update download ----------------
Downloads the platform installer from the GitHub release (GitHub hosts
only) into the user's Downloads folder and opens it; the user confirms
the install. No silent self-replacement. */

#[tauri::command]
async fn download_update(
    state: State<'_, AppState>,
    app: AppHandle,
    url: String,
    name: String,
) -> Result<String, String> {
    let parsed = reqwest::Url::parse(&url).map_err(|e| e.to_string())?;
    let host = parsed.host_str().unwrap_or("");
    let github = host == "github.com"
        || host.ends_with(".github.com")
        || host.ends_with(".githubusercontent.com");
    if parsed.scheme() != "https" || !github {
        return Err("Refused non-GitHub update URL".into());
    }
    let safe_name: String = name
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_'))
        .collect();
    if safe_name.is_empty()
        || !(safe_name.ends_with(".exe")
            || safe_name.ends_with(".dmg")
            || safe_name.ends_with(".deb"))
    {
        return Err("Unexpected installer name".into());
    }
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(300))
        .build()
        .map_err(|e| e.to_string())?;
    let resp = client
        .get(parsed)
        .header("User-Agent", "OFFSOO-Desktop")
        .send()
        .await
        .map_err(|e| e.to_string())?;
    if !resp.status().is_success() {
        return Err(format!("download HTTP {}", resp.status()));
    }
    let bytes = resp.bytes().await.map_err(|e| e.to_string())?;
    let dir = app
        .path()
        .download_dir()
        .unwrap_or_else(|_| state.data_dir.clone());
    std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
    let dest = dir.join(&safe_name);
    std::fs::write(&dest, &bytes).map_err(|e| e.to_string())?;
    open_external(&dest.to_string_lossy());
    Ok(dest.to_string_lossy().into_owned())
}

/* ---------------- window + tray ---------------- */

fn show_window(app: &AppHandle) {
    if let Some(win) = app.get_webview_window("main") {
        let _ = win.show();
        let _ = win.set_focus();
    }
}

fn open_external(url: &str) {
    #[cfg(target_os = "windows")]
    let _ = std::process::Command::new("cmd")
        .args(["/C", "start", "", url])
        .spawn();
    #[cfg(target_os = "macos")]
    let _ = std::process::Command::new("open").arg(url).spawn();
    #[cfg(all(unix, not(target_os = "macos")))]
    let _ = std::process::Command::new("xdg-open").arg(url).spawn();
}

pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_notification::init())
        .setup(|app| {
            let data_dir = app
                .path()
                .app_data_dir()
                .unwrap_or_else(|_| PathBuf::from("."));
            app.manage(AppState::load(data_dir));

            let win = WebviewWindowBuilder::new(app, "main", WebviewUrl::App("index.html".into()))
                .title("OFFSOO")
                .inner_size(460.0, 820.0)
                .min_inner_size(360.0, 560.0)
                .initialization_script(BRIDGE_JS)
                .on_navigation(|url| {
                    // External links (official outage site) open in the
                    // system browser instead of replacing the app UI.
                    match url.scheme() {
                        "http" | "https" => {
                            let host = url.host_str().unwrap_or("");
                            if host == "tauri.localhost" || host == "localhost" {
                                true
                            } else {
                                open_external(url.as_str());
                                false
                            }
                        }
                        _ => true,
                    }
                })
                .build()?;
            let app_handle = app.handle().clone();
            win.on_window_event(move |event| {
                if let WindowEvent::CloseRequested { api, .. } = event {
                    let state = app_handle.state::<AppState>();
                    if !state.quitting.load(Ordering::SeqCst) {
                        api.prevent_close();
                        if let Some(w) = app_handle.get_webview_window("main") {
                            let _ = w.hide();
                        }
                    }
                }
            });

            // Tray: show / check tomorrow / quit. Closing the window keeps
            // the app in the tray so alerts keep firing.
            let show_item = MenuItemBuilder::with_id("show", "نمایش OFFSOO").build(app)?;
            let check_item = MenuItemBuilder::with_id("check", "بررسی برنامه فردا").build(app)?;
            let quit_item = MenuItemBuilder::with_id("quit", "خروج").build(app)?;
            let menu = MenuBuilder::new(app)
                .items(&[&show_item, &check_item, &quit_item])
                .build()?;
            let mut tray = TrayIconBuilder::with_id("main")
                .tooltip("OFFSOO — پیش از تاریکی، باخبر شو")
                .menu(&menu)
                .show_menu_on_left_click(false)
                .on_menu_event(|app, event| match event.id().as_ref() {
                    "show" => show_window(app),
                    "check" => {
                        let handle = app.clone();
                        tauri::async_runtime::spawn(nightly_check(handle));
                    }
                    "quit" => {
                        app.state::<AppState>()
                            .quitting
                            .store(true, Ordering::SeqCst);
                        app.exit(0);
                    }
                    _ => {}
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    } = event
                    {
                        show_window(tray.app_handle());
                    }
                });
            if let Some(icon) = app.default_window_icon() {
                tray = tray.icon(icon.clone());
            }
            let _ = tray.build(app);

            let handle = app.handle().clone();
            tauri::async_runtime::spawn(scheduler_loop(handle));
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            post_native,
            post,
            save_locations,
            save_settings,
            save_schedule,
            get_native_cache,
            notify,
            notification_granted,
            request_notification_permission,
            exact_alarm_granted,
            request_exact_alarm,
            download_update
        ])
        .run(tauri::generate_context!())
        .expect("error while running OFFSOO");
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn jalali_known_dates() {
        assert_eq!(gregorian_to_jalali(2026, 12, 26), (1405, 10, 5));
        assert_eq!(gregorian_to_jalali(2026, 12, 27), (1405, 10, 6));
        assert_eq!(gregorian_to_jalali(2027, 3, 21), (1406, 1, 1)); // Nowruz
        assert_eq!(gregorian_to_jalali(2025, 3, 20), (1403, 12, 30)); // leap Esfand
    }

    #[test]
    fn overlapping_starts_both_kept() {
        // 09:00 and 09:45 the same day: distinct starts survive dedup,
        // exact duplicates do not.
        let day = NaiveDate::from_ymd_opt(2026, 12, 27).unwrap();
        let a = tehran_epoch_ms(day, "09:00").unwrap();
        let b = tehran_epoch_ms(day, "09:45").unwrap();
        let mut starts = vec![b, a, a];
        starts.sort_unstable();
        starts.dedup();
        assert_eq!(starts, vec![a, b]);
        // In-outage until the latest end (start + 2h each).
        assert!(b + 2 * 3600 * 1000 > a + 2 * 3600 * 1000);
    }

    #[test]
    fn tehran_epoch_offset() {
        // 11:00 Tehran == 07:30 UTC (UTC+3:30, no DST).
        let ms = tehran_epoch_ms(NaiveDate::from_ymd_opt(2026, 12, 27).unwrap(), "11:00").unwrap();
        let utc = chrono::DateTime::from_timestamp_millis(ms).unwrap();
        assert_eq!(utc.format("%H:%M").to_string(), "07:30");
    }
}
