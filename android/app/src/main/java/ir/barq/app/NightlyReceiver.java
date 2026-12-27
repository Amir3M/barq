package ir.barq.app;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.TreeSet;

/**
 * Nightly background check (enabled hours, default 21/22/23 Asia/Tehran) —
 * the only background update (no morning fetch): fetches today+tomorrow's
 * outages, stores them as native cache JSON for the UI to merge on open,
 * merges start times into the stored schedule (arming the 30/2-minute
 * pre-outage alerts from that data) and notifies once per distinct
 * tomorrow-result that night.
 */
public class NightlyReceiver extends BroadcastReceiver {
    static final String PREFS = Prefs.NAME;
    static final String KEY_LOCATIONS = Prefs.KEY_LOCATIONS;
    static final String CHANNEL = "barq-nightly";
    static final String CHANNEL_ALERTS = "barq-alerts";

    @Override
    public void onReceive(Context context, Intent intent) {
        Scheduler.scheduleAll(context);
        final PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                run(context);
            } catch (Exception ignored) {
                // Silent: the next scheduled check retries.
            } finally {
                pending.finish();
            }
        }).start();
    }

    private void run(Context ctx) throws Exception {
        JSONArray locs = Prefs.locations(ctx);
        if (locs.length() == 0) return;

        String today = jalaliDatePlus(0);
        String tomorrow = jalaliDatePlus(1);
        StringBuilder body = new StringBuilder();
        Map<String, JSONObject> merged = scheduleById(ctx);
        JSONObject cacheEntries = new JSONObject();
        long fetchedAt = System.currentTimeMillis();
        boolean anySuccess = false;

        for (int i = 0; i < locs.length(); i++) {
            JSONObject loc = locs.optJSONObject(i);
            if (loc == null) continue;
            String pgds = loc.optString("pgds", "");
            String name = loc.optString("name", "موقعیت");
            String id = loc.optString("id", name);
            if (pgds.isEmpty() || "null".equals(pgds)) continue;
            JSONObject req = new JSONObject();
            req.put("fromDate", today);
            req.put("toDate", tomorrow);
            req.put("city", -1);
            req.put("pgds", pgds);
            Api.Result res;
            try {
                res = Api.post(ctx, Api.BASE + "/outages", req.toString());
            } catch (Exception e) {
                continue; // Network failure is never "no outage".
            }
            if (res.status < 200 || res.status >= 300) continue;
            JSONArray list = new JSONObject(res.body).optJSONArray("outageList");
            if (list == null) continue;
            anySuccess = true;

            List<Long> starts = new ArrayList<>();
            JSONArray cacheList = new JSONArray();
            StringBuilder tomorrowTimes = new StringBuilder();
            int tomorrowCount = 0;
            for (int j = 0; j < list.length(); j++) {
                JSONObject o = list.optJSONObject(j);
                if (o == null) continue;
                String date = o.optString("outage_date", "").trim();
                String time = o.optString("outage_time", "").trim();
                if (date.isEmpty()) continue;
                int dayOffset = tomorrow.equals(date) ? 1 : 0;
                long start = startEpoch(dayOffset, time);
                if (start > 0) starts.add(start);
                JSONObject entry = new JSONObject();
                entry.put("date", date);
                entry.put("time", time);
                entry.put("planned", o.optBoolean("is_planned", false));
                entry.put("warm", o.optBoolean("is_warm_line", false));
                entry.put("address", o.optString("address", "")
                        .replaceAll("[\\t\\r\\n]+", " ")
                        .replaceAll("\\s+", " ").trim());
                entry.put("reason", o.optString("reason_outage", "").trim());
                entry.put("number", o.isNull("outage_number") ? ""
                        : String.valueOf(o.opt("outage_number")));
                cacheList.put(entry);
                if (dayOffset == 1) {
                    tomorrowCount++;
                    if (tomorrowTimes.length() > 0) tomorrowTimes.append("، ");
                    tomorrowTimes.append(faNum(time));
                }
            }
            mergeStarts(merged, id, name, starts);

            JSONObject cacheEntry = new JSONObject();
            cacheEntry.put("fetchedAt", fetchedAt);
            cacheEntry.put("jalali", today);
            cacheEntry.put("today", today);
            cacheEntry.put("tomorrow", tomorrow);
            cacheEntry.put("list", cacheList);
            cacheEntries.put(id, cacheEntry);

            // Fetch/cache for every location; notify only nightly-on ones.
            if (!Prefs.notifyOn(loc, "nightly")) continue;
            if (body.length() > 0) body.append('\n');
            body.append(name).append(": ");
            body.append(tomorrowCount == 0
                    ? "بدون خاموشی ثبت‌شده" : "خاموشی ساعت " + tomorrowTimes);
        }

        if (!anySuccess) return;
        java.util.Set<String> alive = new java.util.HashSet<>();
        for (int i = 0; i < locs.length(); i++) {
            JSONObject loc = locs.optJSONObject(i);
            if (loc != null) alive.add(loc.optString("id", loc.optString("name", "")));
        }
        merged.keySet().retainAll(alive);
        Prefs.saveSchedule(ctx, new JSONArray(merged.values()));
        // Native cache the UI merges on open (newer-than-local wins), so
        // opening the app needs no entry fetch.
        JSONObject nativeCache = new JSONObject();
        nativeCache.put("fetchedAt", fetchedAt);
        nativeCache.put("entries", cacheEntries);
        Prefs.of(ctx).edit()
                .putString(Prefs.KEY_NATIVE_CACHE, nativeCache.toString()).apply();
        Scheduler.scheduleAll(ctx);

        if (body.length() == 0) return;
        // One notification per distinct tomorrow-result per night: the
        // 21:00 check reports, 22:00/23:00 stay silent unless the
        // schedule was published or changed in the meantime.
        String key = tomorrow + "|" + body.toString().hashCode();
        String last = Prefs.of(ctx).getString(Prefs.KEY_LAST_NIGHTLY, "");
        if (key.equals(last)) return;
        Prefs.of(ctx).edit().putString(Prefs.KEY_LAST_NIGHTLY, key).apply();
        notify(ctx, body.toString());
    }

    /** Existing stored schedule as id -> entry, past starts pruned. */
    private Map<String, JSONObject> scheduleById(Context ctx) throws Exception {
        Map<String, JSONObject> map = new LinkedHashMap<>();
        long cutoff = System.currentTimeMillis() - 2 * 3600_000L;
        JSONArray schedule = Prefs.schedule(ctx);
        for (int i = 0; i < schedule.length(); i++) {
            JSONObject entry = schedule.optJSONObject(i);
            if (entry == null) continue;
            TreeSet<Long> starts = new TreeSet<>();
            JSONArray raw = entry.optJSONArray("starts");
            if (raw != null) {
                for (int j = 0; j < raw.length(); j++) {
                    long start = raw.optLong(j, 0);
                    if (start > cutoff) starts.add(start);
                }
            }
            JSONObject copy = new JSONObject();
            copy.put("id", entry.optString("id", ""));
            copy.put("name", entry.optString("name", "موقعیت"));
            copy.put("starts", new JSONArray(starts));
            map.put(copy.optString("id"), copy);
        }
        return map;
    }

    private void mergeStarts(Map<String, JSONObject> merged, String id,
                             String name, List<Long> starts) throws Exception {
        JSONObject entry = merged.get(id);
        TreeSet<Long> all = new TreeSet<>();
        if (entry != null) {
            JSONArray raw = entry.optJSONArray("starts");
            if (raw != null) {
                for (int i = 0; i < raw.length(); i++) all.add(raw.optLong(i, 0));
            }
        } else {
            entry = new JSONObject();
            entry.put("id", id);
            merged.put(id, entry);
        }
        entry.put("name", name);
        // The fresh fetch replaces today+tomorrow's starts, so an outage
        // the site removed does not keep a stale pre-outage alarm.
        Calendar day = Calendar.getInstance(TimeZone.getTimeZone("Asia/Tehran"));
        day.set(Calendar.HOUR_OF_DAY, 0);
        day.set(Calendar.MINUTE, 0);
        day.set(Calendar.SECOND, 0);
        day.set(Calendar.MILLISECOND, 0);
        long from = day.getTimeInMillis();
        long to = from + 2 * 24 * 3600_000L;
        all.removeIf(start -> start >= from && start < to);
        all.addAll(starts);
        long cutoff = System.currentTimeMillis() - 2 * 3600_000L;
        all.removeIf(start -> start <= cutoff);
        entry.put("starts", new JSONArray(all));
    }

    /** Epoch millis of an outage start "HH:MM" Tehran time, dayOffset days ahead. */
    static long startEpoch(int dayOffset, String time) {
        if (time == null) return 0;
        String latin = time.replaceAll("[^0-9:]", "");
        String[] parts = latin.split(":");
        if (parts.length < 2) return 0;
        try {
            int hh = Integer.parseInt(parts[0]);
            int mm = Integer.parseInt(parts[1]);
            if (hh > 23 || mm > 59) return 0;
            Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Tehran"));
            cal.add(Calendar.DAY_OF_YEAR, dayOffset);
            cal.set(Calendar.HOUR_OF_DAY, hh);
            cal.set(Calendar.MINUTE, mm);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            return cal.getTimeInMillis();
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String jalaliDatePlus(int dayOffset) {
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Tehran"));
        cal.add(Calendar.DAY_OF_YEAR, dayOffset);
        int[] j = gregorianToJalali(
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH));
        return String.format(Locale.US, "%04d/%02d/%02d", j[0], j[1], j[2]);
    }

    /** Gregorian -> Jalali conversion (standard arithmetic algorithm). */
    static int[] gregorianToJalali(int gy, int gm, int gd) {
        int[] gDm = {0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334};
        int jy;
        if (gy > 1600) { jy = 979; gy -= 1600; } else { jy = 0; gy -= 621; }
        int gy2 = gm > 2 ? gy + 1 : gy;
        int days = 365 * gy + (gy2 + 3) / 4 - (gy2 + 99) / 100 + (gy2 + 399) / 400
                - 80 + gd + gDm[gm - 1];
        jy += 33 * (days / 12053);
        days %= 12053;
        jy += 4 * (days / 1461);
        days %= 1461;
        if (days > 365) { jy += (days - 1) / 365; days = (days - 1) % 365; }
        int jm = days < 186 ? 1 + days / 31 : 7 + (days - 186) / 30;
        int jd = 1 + (days < 186 ? days % 31 : (days - 186) % 30);
        return new int[]{jy, jm, jd};
    }

    static String faNum(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            sb.append(c >= '0' && c <= '9' ? (char) ('۰' + (c - '0')) : c);
        }
        return sb.toString();
    }

    static void notify(Context ctx, String body) {
        notify(ctx, "⚡ OFFSOO — برنامه خاموشی فردا", body, 1,
                CHANNEL, NotificationManager.IMPORTANCE_DEFAULT);
    }

    static void notify(Context ctx, String title, String body, int id,
                       String channel, int importance) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(new NotificationChannel(channel,
                    CHANNEL_ALERTS.equals(channel) ? "هشدار قبل از خاموشی" : "برنامه خاموشی",
                    importance));
        }
        Intent open = new Intent(ctx, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        android.app.Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new android.app.Notification.Builder(ctx, channel)
                : new android.app.Notification.Builder(ctx);
        b.setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new android.app.Notification.BigTextStyle().bigText(body))
                .setContentIntent(pi)
                .setAutoCancel(true);
        nm.notify(id, b.build());
    }
}
