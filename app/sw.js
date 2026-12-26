/* برق‌یاب مازندران — سرویس‌ورکر
   - کش پوسته برنامه برای باز شدن آفلاین
   - بررسی پس‌زمینه (Periodic Background Sync) در مرورگرهایی که پشتیبانی می‌کنند:
     برنامه فردای موقعیت‌های ذخیره‌شده را می‌گیرد و اگر ساعت تهران ۲۰ به بعد بود اعلان می‌دهد.
   نکته: بدون سرور، اجرای دقیق ساعت ۲۱/۲۲ در پس‌زمینه تضمینی نیست؛ زمان‌بندی دست مرورگر است. */
const CACHE = "barq-v1";
const SHELL = ["./", "./index.html", "./manifest.webmanifest", "./icon-192.png", "./icon-512.png"];
const API = "https://khamooshi.maztozi.ir/api";

self.addEventListener("install", e => {
  e.waitUntil(caches.open(CACHE).then(c => c.addAll(SHELL)).then(() => self.skipWaiting()));
});
self.addEventListener("activate", e => {
  e.waitUntil(
    caches.keys().then(keys => Promise.all(keys.filter(k => k !== CACHE).map(k => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});
self.addEventListener("fetch", e => {
  const url = new URL(e.request.url);
  if (e.request.method !== "GET") return;               // درخواست‌های API کش نمی‌شوند
  if (url.origin === location.origin) {
    e.respondWith(
      caches.match(e.request, { ignoreSearch: true }).then(hit =>
        hit || fetch(e.request).then(res => {
          const copy = res.clone();
          caches.open(CACHE).then(c => c.put(e.request, copy));
          return res;
        }).catch(() => caches.match("./index.html"))
      )
    );
  }
});

function tehranParts(date) {
  const p = new Intl.DateTimeFormat("fa-IR-u-nu-latn", {
    timeZone: "Asia/Tehran", year: "numeric", month: "2-digit", day: "2-digit",
    hour: "2-digit", hour12: false
  }).formatToParts(date);
  const o = {}; p.forEach(x => o[x.type] = x.value); return o;
}
const jalali = d => { const o = tehranParts(d); return `${o.year}/${o.month}/${o.day}`; };
const faNum = s => String(s).replace(/\d/g, d => "۰۱۲۳۴۵۶۷۸۹"[d]);

function idbGet(key) {
  return new Promise(resolve => {
    try {
      const req = indexedDB.open("barq", 1);
      req.onupgradeneeded = () => req.result.createObjectStore("kv");
      req.onsuccess = () => {
        const get = req.result.transaction("kv").objectStore("kv").get(key);
        get.onsuccess = () => resolve(get.result || []);
        get.onerror = () => resolve([]);
      };
      req.onerror = () => resolve([]);
    } catch (e) { resolve([]); }
  });
}

async function nightlyCheck() {
  const hour = +tehranParts(new Date()).hour;
  if (hour < 20 && hour > 1) return; // فقط حوالی شب اعلان بده
  const locs = await idbGet("locations");
  if (!locs.length) return;
  const tomorrow = jalali(new Date(Date.now() + 86400000));
  const lines = [];
  for (const loc of locs) {
    if (!loc.pgds) continue;
    try {
      const res = await fetch(API + "/outages", {
        method: "POST", headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ fromDate: tomorrow, toDate: tomorrow, city: -1, pgds: loc.pgds })
      });
      const data = await res.json();
      const list = (data.outageList || []).filter(o => o.outage_date === tomorrow);
      const EMOJI = { home: "🏠", work: "💼", gym: "🏋️", school: "🏫", hospital: "🏥", shop: "🏪", family: "👨‍👩‍👧", star: "⭐", pin: "📍" };
      lines.push(`${EMOJI[loc.icon] || "📍"} ${loc.name}: ` +
        (list.length ? "خاموشی ساعت " + list.map(o => faNum(o.outage_time)).join("، ") : "بدون خاموشی ثبت‌شده"));
    } catch (e) { /* سکوت؛ دفعه بعد دوباره تلاش می‌شود */ }
  }
  if (lines.length) {
    await self.registration.showNotification("⚡ برنامه خاموشی فردا", {
      body: lines.join("\n"), icon: "icon-192.png", dir: "rtl", lang: "fa", tag: "barq-nightly"
    });
  }
}
self.addEventListener("periodicsync", e => {
  if (e.tag === "barq-check") e.waitUntil(nightlyCheck());
});
self.addEventListener("sync", e => {
  if (e.tag === "barq-check") e.waitUntil(nightlyCheck());
});
self.addEventListener("notificationclick", e => {
  e.notification.close();
  e.waitUntil(clients.matchAll({ type: "window" }).then(cs => {
    if (cs.length) return cs[0].focus();
    return clients.openWindow("./index.html");
  }));
});
