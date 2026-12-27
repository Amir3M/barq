'use strict';
/* OFFSOO desktop (Electron): same web UI as Android/PWA, with a native
   bridge (window.BarqNative) for API calls, storage and notifications.
   پیش از تاریکی، باخبر شو */
const { app, BrowserWindow, Tray, Menu, Notification, ipcMain, nativeImage, shell } =
  require('electron');
const path = require('path');
const fs = require('fs');
const https = require('https');
const crypto = require('crypto');

const HOST = 'khamooshi.maztozi.ir';
const API = 'https://' + HOST + '/api';
const TEHRAN_OFFSET_MS = (3 * 60 + 30) * 60000; // UTC+3:30, no DST since 2022

/* ---------- persistent store (userData/offsoo-store.json) ---------- */
let store = { locations: [], settings: { hours: [21, 22, 23] }, schedule: [],
              pin: null, fired: {}, lastNightly: '', nativeCache: '' };
function storePath() { return path.join(app.getPath('userData'), 'offsoo-store.json'); }
function loadStore() {
  try { Object.assign(store, JSON.parse(fs.readFileSync(storePath(), 'utf8'))); } catch (e) {}
}
function saveStore() {
  try { fs.writeFileSync(storePath(), JSON.stringify(store)); } catch (e) {}
}

/* ---------- HTTPS POST with Android-mirroring TLS handling ----------
   The outage site's TLS chain does not validate against system trust
   stores. Only for this exact host we accept the certificate after
   checking validity dates + hostname and pinning its SHA-256
   fingerprint on first use (TOFU); a later change is rejected. */
function postJson(url, json) {
  return new Promise((resolve, reject) => {
    const u = new URL(url);
    if (u.protocol !== 'https:' || u.hostname !== HOST) {
      reject(new Error('Refused non-allowlisted URL: ' + url)); return;
    }
    const payload = Buffer.from(json, 'utf8');
    const req = https.request({
      hostname: u.hostname, path: u.pathname + u.search, method: 'POST',
      rejectUnauthorized: false, // verified manually below (host-only)
      timeout: 20000,
      headers: {
        'Content-Type': 'application/json', 'Accept': 'application/json',
        'Content-Length': payload.length,
        'Origin': 'https://' + HOST, 'Referer': 'https://' + HOST + '/',
        'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 ' +
                      '(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36',
        'Accept-Language': 'fa-IR,fa;q=0.9,en;q=0.8'
      }
    }, (res) => {
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => resolve({ status: res.statusCode,
                                    body: Buffer.concat(chunks).toString('utf8') }));
    });
    req.on('socket', (socket) => {
      socket.on('secureConnect', () => {
        try {
          const cert = socket.getPeerCertificate(true);
          if (!cert || !cert.raw) throw new Error('No certificate presented');
          const now = Date.now();
          if (now < Date.parse(cert.valid_from) || now > Date.parse(cert.valid_to)) {
            throw new Error('Certificate expired or not yet valid');
          }
          const names = ((cert.subjectaltname || '') + ',CN=' +
                         ((cert.subject && cert.subject.CN) || ''))
            .split(',').map((s) => s.trim().replace(/^(DNS|CN)=/, '').toLowerCase());
          if (!names.includes(HOST)) throw new Error('Certificate not issued for ' + HOST);
          const pin = crypto.createHash('sha256').update(cert.raw).digest('hex');
          if (!store.pin) { store.pin = pin; saveStore(); }
          else if (store.pin !== pin) throw new Error('Certificate changed (pin mismatch)');
        } catch (e) { req.destroy(e); }
      });
    });
    req.on('timeout', () => req.destroy(new Error('timeout')));
    req.on('error', reject);
    req.end(payload);
  });
}

/* ---------- notifications ---------- */
function notify(title, body) {
  if (!Notification.isSupported()) return;
  const n = new Notification({ title, body,
    icon: path.join(__dirname, 'renderer', 'icon.png') });
  n.on('click', showWindow);
  n.show();
}
const faNum = (s) => String(s).replace(/\d/g, (d) => '۰۱۲۳۴۵۶۷۸۹'[d]);

/* ---------- Tehran / Jalali helpers ---------- */
function tehranParts(date) {
  const p = {};
  new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Tehran', hour12: false,
    year: 'numeric', month: '2-digit', day: '2-digit',
    hour: '2-digit', minute: '2-digit', second: '2-digit' })
    .formatToParts(date).forEach((x) => { p[x.type] = +x.value; });
  if (p.hour === 24) p.hour = 0;
  return p;
}
function jalaliDateString(epochMs) {
  const p = {};
  new Intl.DateTimeFormat('fa-IR-u-nu-latn', { timeZone: 'Asia/Tehran',
    year: 'numeric', month: '2-digit', day: '2-digit' })
    .formatToParts(new Date(epochMs)).forEach((x) => { p[x.type] = x.value; });
  return p.year + '/' + p.month + '/' + p.day;
}
function outageEpoch(jalaliDate, time, gregDate) {
  const m = /^(\d{1,2}):(\d{2})/.exec(time || '');
  if (!m) return 0;
  return Date.UTC(gregDate.getUTCFullYear(), gregDate.getUTCMonth(),
                  gregDate.getUTCDate(), +m[1], +m[2]) - TEHRAN_OFFSET_MS;
}

/* ---------- nightly tomorrow-check + pre-outage alerts ---------- */
async function nightlyCheck() {
  const tomorrowEpoch = Date.now() + 24 * 3600 * 1000;
  const todayJalali = jalaliDateString(Date.now());
  const tomorrowJalali = jalaliDateString(tomorrowEpoch);
  const tp = tehranParts(new Date());
  const gregToday = new Date(Date.UTC(tp.year, tp.month - 1, tp.day));
  const gregTomorrow = new Date(gregToday.getTime() + 24 * 3600 * 1000);
  const fetchedAt = Date.now();
  const cacheEntries = {};
  const lines = [];
  for (const loc of store.locations || []) {
    if (!loc || !loc.pgds) continue;
    try {
      const r = await postJson(API + '/outages', JSON.stringify(
        { fromDate: todayJalali, toDate: tomorrowJalali, city: -1, pgds: loc.pgds }));
      if (r.status < 200 || r.status >= 300) continue; // never fake "no outage"
      const raw = (JSON.parse(r.body) || {}).outageList || [];
      const list = raw.map((o) => ({
        date: String(o.outage_date || '').trim(),
        time: String(o.outage_time || '').trim(),
        planned: !!o.is_planned, warm: !!o.is_warm_line,
        address: String(o.address || '').replace(/[\t\r\n]+/g, ' ')
                  .replace(/\s+/g, ' ').trim(),
        reason: String(o.reason_outage || '').trim(),
        number: o.outage_number != null ? String(o.outage_number) : ''
      })).filter((o) => o.date);
      cacheEntries[loc.id] = { fetchedAt, jalali: todayJalali,
        today: todayJalali, tomorrow: tomorrowJalali, list };
      const tomorrowList = list.filter((o) => o.date === tomorrowJalali);
      // merge today+tomorrow starts into stored schedule (replace range)
      const dayStart = outageEpoch(todayJalali, '00:00', gregToday);
      const starts = list.map((o) => outageEpoch(o.date, o.time,
        o.date === tomorrowJalali ? gregTomorrow : gregToday)).filter(Boolean);
      let entry = (store.schedule || []).find((e) => e.id === loc.id);
      if (!entry) { entry = { id: loc.id, name: loc.name, notify: loc.notify, starts: [] };
                    store.schedule.push(entry); }
      entry.name = loc.name; entry.notify = loc.notify;
      entry.starts = (entry.starts || [])
        .filter((t) => t < dayStart || t >= dayStart + 2 * 24 * 3600 * 1000)
        .concat(starts).sort((a, b) => a - b);
      if (!loc.notify || loc.notify.nightly !== false) {
        lines.push(tomorrowList.length
          ? loc.name + ': خاموشی فردا ساعت ' +
            tomorrowList.map((o) => faNum(o.time)).join('، ')
          : loc.name + ': فردا خاموشی ثبت نشده است.');
      }
    } catch (e) { /* network error: stay silent, next hour retries */ }
  }
  if (Object.keys(cacheEntries).length) {
    store.nativeCache = JSON.stringify({ fetchedAt, entries: cacheEntries });
  }
  saveStore();
  if (!lines.length) return;
  const hash = crypto.createHash('sha256')
    .update(tomorrowJalali + '|' + lines.join('\n')).digest('hex');
  if (store.lastNightly === hash) return; // 21/22/23 without duplicates
  store.lastNightly = hash; saveStore();
  notify('OFFSOO — برنامه خاموشی فردا', lines.join('\n'));
}

function preOutageTick() {
  const now = Date.now();
  let changed = false;
  for (const entry of store.schedule || []) {
    const n = entry.notify || {};
    for (const start of entry.starts || []) {
      for (const [key, mins, label] of [['pre30', 30, '۳۰ دقیقه'],
                                        ['pre2', 2, '۲ دقیقه']]) {
        if (n[key] === false) continue;
        const at = start - mins * 60000;
        const id = entry.id + ':' + start + ':' + key;
        if (now >= at && now < start && !store.fired[id]) {
          store.fired[id] = now; changed = true;
          const tp = tehranParts(new Date(start));
          const hhmm = String(tp.hour).padStart(2, '0') + ':' +
                       String(tp.minute).padStart(2, '0');
          notify('OFFSOO — هشدار خاموشی',
                 label + ' تا خاموشی ' + (entry.name || 'موقعیت') +
                 ' (ساعت ' + faNum(hhmm) + ')');
        }
      }
    }
  }
  // prune fired markers older than 3 days
  for (const k of Object.keys(store.fired)) {
    if (now - store.fired[k] > 3 * 24 * 3600 * 1000) { delete store.fired[k]; changed = true; }
  }
  if (changed) saveStore();
}

let lastNightlyHourKey = '';
function schedulerTick() {
  const tp = tehranParts(new Date());
  const hours = (store.settings && store.settings.hours) || [21, 22, 23];
  const key = tp.year + '-' + tp.month + '-' + tp.day + ':' + tp.hour;
  if (hours.includes(tp.hour) && tp.minute === 0 && lastNightlyHourKey !== key) {
    lastNightlyHourKey = key;
    nightlyCheck();
  }
  preOutageTick();
}

/* ---------- window + tray ---------- */
let win = null, tray = null, quitting = false;
function showWindow() {
  if (!win) createWindow();
  else { win.show(); win.focus(); }
}
function createWindow() {
  win = new BrowserWindow({
    width: 460, height: 820, minWidth: 360, minHeight: 560,
    title: 'OFFSOO', backgroundColor: '#101114',
    icon: path.join(__dirname, 'renderer', 'icon.png'),
    webPreferences: { preload: path.join(__dirname, 'preload.js'),
                      contextIsolation: true, nodeIntegration: false }
  });
  win.setMenuBarVisibility(false);
  win.loadFile(path.join(__dirname, 'renderer', 'index.html'));
  win.webContents.setWindowOpenHandler(({ url }) => {
    if (/^https?:\/\//.test(url)) shell.openExternal(url);
    return { action: 'deny' };
  });
  win.on('close', (e) => { // keep running in tray for alerts
    if (!quitting) { e.preventDefault(); win.hide(); }
  });
  win.on('closed', () => { win = null; });
}
function createTray() {
  try {
    const img = nativeImage.createFromPath(
      path.join(__dirname, 'renderer', 'icon.png')).resize({ width: 32, height: 32 });
    tray = new Tray(img);
    tray.setToolTip('OFFSOO — پیش از تاریکی، باخبر شو');
    tray.setContextMenu(Menu.buildFromTemplate([
      { label: 'نمایش OFFSOO', click: showWindow },
      { label: 'بررسی برنامه فردا', click: () => nightlyCheck() },
      { type: 'separator' },
      { label: 'خروج', click: () => { quitting = true; app.quit(); } }
    ]));
    tray.on('click', showWindow);
  } catch (e) { /* tray unavailable on some Linux desktops */ }
}

/* ---------- IPC bridge ---------- */
ipcMain.on('offsoo:post', async (event, { url, json, callbackId }) => {
  try {
    const r = await postJson(url, json);
    event.sender.send('offsoo:result',
      { callbackId, ok: true, status: r.status, text: r.body });
  } catch (e) {
    event.sender.send('offsoo:result',
      { callbackId, ok: false, status: 0, text: String(e && e.message || e) });
  }
});
ipcMain.on('offsoo:save', (_event, { key, json }) => {
  try { store[key] = JSON.parse(json); saveStore(); } catch (e) {}
});
ipcMain.on('offsoo:notify', (_event, { title, body }) => notify(title, body));
ipcMain.on('offsoo:get-native-cache', (event) => {
  event.returnValue = store.nativeCache || '';
});
ipcMain.on('offsoo:notification-granted', (event) => {
  event.returnValue = Notification.isSupported();
});
ipcMain.on('offsoo:request-notification', () => {
  notify('OFFSOO', 'اعلان‌ها فعال‌اند؛ پیش از تاریکی، باخبر شو.');
});

if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  app.on('second-instance', showWindow);
  app.whenReady().then(() => {
    loadStore();
    createWindow();
    createTray();
    setInterval(schedulerTick, 20000);
    schedulerTick();
    app.on('activate', showWindow); // macOS dock click
  });
  app.on('before-quit', () => { quitting = true; });
  app.on('window-all-closed', () => { /* stay in tray; quit from tray menu */ });
}
