package ir.barq.app;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Calendar;
import java.util.TimeZone;

/**
 * Arms every background alarm from the mirrored settings + schedule:
 *  - nightly checks at the enabled hours (default 21/22/23 Asia/Tehran)
 *    fetching today+tomorrow's outages into the native cache (the only
 *    background update; there is no morning fetch),
 *  - pre-outage alerts 30 and 2 minutes before each known outage start,
 *    armed from that nightly-cached data.
 * Safe to call repeatedly (app start, boot, settings change, receivers):
 * previously armed pre-outage alarms are cancelled and re-armed.
 */
final class Scheduler {
    static final String EXTRA_MODE = "mode";
    static final String MODE_NIGHTLY = "nightly";
    static final String MODE_MORNING = "morning";
    static final String EXTRA_NAME = "name";
    static final String EXTRA_ID = "id";
    static final String EXTRA_START_MS = "start_ms";
    static final String EXTRA_MINUTES_BEFORE = "minutes_before";

    private static final int CODE_MORNING = 630;

    static void scheduleAll(Context ctx) {
        Prefs.Settings s = Prefs.settings(ctx);
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;

        // Nightly tomorrow-checks at the enabled hours; cancel the rest.
        // Always armed: per-location "nightly" toggles decide who is
        // notified, and the fetch also arms tomorrow's pre-outage alerts.
        for (int hour = 0; hour < 24; hour++) {
            PendingIntent pi = checkIntent(ctx, MODE_NIGHTLY, hour);
            if (s.hours.contains(hour)) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,
                        nextTehran(hour, 0), pi);
            } else {
                am.cancel(pi);
            }
        }
        // No morning fetch (updates happen from 21:00 onward only);
        // cancel the legacy 06:30 alarm armed by older versions.
        am.cancel(checkIntent(ctx, MODE_MORNING, 6));

        schedulePreOutage(ctx, am);
    }

    private static PendingIntent checkIntent(Context ctx, String mode, int hour) {
        Intent intent = new Intent(ctx, NightlyReceiver.class);
        intent.putExtra(EXTRA_MODE, mode);
        int code = MODE_MORNING.equals(mode) ? CODE_MORNING : 2000 + hour * 100;
        return PendingIntent.getBroadcast(ctx, code, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Next occurrence of hh:mm Asia/Tehran, today or tomorrow. */
    static long nextTehran(int hour, int minute) {
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Tehran"));
        cal.set(Calendar.HOUR_OF_DAY, hour);
        cal.set(Calendar.MINUTE, minute);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        if (cal.getTimeInMillis() <= System.currentTimeMillis()) {
            cal.add(Calendar.DAY_OF_YEAR, 1);
        }
        return cal.getTimeInMillis();
    }

    /** Unique identity per (location, outage start, minutes-before), so
     *  overlapping outages (e.g. 09:00 and 09:45 the same day) each keep
     *  their own 30/2-minute alarms instead of replacing each other.
     *  PendingIntent identity ignores extras, so the data URI carries it. */
    static android.net.Uri alarmData(String id, long startMs, int minutesBefore) {
        return android.net.Uri.parse("offsoo://preoutage/"
                + android.net.Uri.encode(id) + "/" + startMs + "/" + minutesBefore);
    }

    static int alarmCode(String id, long startMs, int minutesBefore) {
        return 1_000_000 + Math.abs(
                (id + "|" + startMs + "|" + minutesBefore).hashCode() % 1_000_000_000);
    }

    private static void cancelAlarm(Context ctx, AlarmManager am, int code,
                                    android.net.Uri data) {
        Intent intent = new Intent(ctx, PreOutageReceiver.class);
        if (data != null) intent.setData(data);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, code, intent,
                PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
        if (pi != null) {
            am.cancel(pi);
            pi.cancel();
        }
    }

    private static void schedulePreOutage(Context ctx, AlarmManager am) {
        // Cancel whatever was armed last time so removed/changed outages
        // and disabled toggles do not leave stale alarms behind.
        try {
            // Legacy format (<=1.3.x): bare request codes, no data URI.
            JSONArray old = new JSONArray(
                    Prefs.of(ctx).getString(Prefs.KEY_ALARM_CODES, "[]"));
            for (int i = 0; i < old.length(); i++) {
                cancelAlarm(ctx, am, old.optInt(i), null);
            }
            Prefs.of(ctx).edit().remove(Prefs.KEY_ALARM_CODES).apply();
        } catch (Exception ignored) {}
        try {
            JSONArray old = new JSONArray(
                    Prefs.of(ctx).getString(Prefs.KEY_ALARMS, "[]"));
            for (int i = 0; i < old.length(); i++) {
                JSONObject a = old.optJSONObject(i);
                if (a == null) continue;
                cancelAlarm(ctx, am, a.optInt("code"),
                        alarmData(a.optString("id", ""), a.optLong("start"),
                                a.optInt("minutes")));
            }
        } catch (Exception ignored) {}

        JSONArray alarms = new JSONArray();
        long now = System.currentTimeMillis();
        JSONArray schedule = Prefs.schedule(ctx);
        for (int i = 0; i < schedule.length(); i++) {
            JSONObject entry = schedule.optJSONObject(i);
            if (entry == null) continue;
            String id = entry.optString("id", "");
            String name = entry.optString("name", "موقعیت");
            JSONArray starts = entry.optJSONArray("starts");
            if (starts == null) continue;
            JSONObject loc = Prefs.locationById(ctx, id, name);
            if (loc == null) continue; // Location deleted: no alerts.
            boolean pre30 = Prefs.notifyOn(loc, "pre30");
            boolean pre2 = Prefs.notifyOn(loc, "pre2");
            if (!pre30 && !pre2) continue;
            // Every distinct start gets its own alerts, including
            // overlapping outages; only exact duplicates are dropped.
            java.util.TreeSet<Long> distinct = new java.util.TreeSet<>();
            for (int j = 0; j < starts.length(); j++) {
                long start = starts.optLong(j, 0);
                if (start > now) distinct.add(start);
            }
            for (long start : distinct) {
                if (pre30) arm(ctx, am, alarms, id, name, start, 30, now);
                if (pre2) arm(ctx, am, alarms, id, name, start, 2, now);
            }
        }
        Prefs.of(ctx).edit()
                .putString(Prefs.KEY_ALARMS, alarms.toString()).apply();
    }

    private static void arm(Context ctx, AlarmManager am, JSONArray alarms,
                            String id, String name, long startMs,
                            int minutesBefore, long now) {
        long at = startMs - minutesBefore * 60_000L;
        if (at <= now) return;
        int code = alarmCode(id, startMs, minutesBefore);
        Intent intent = new Intent(ctx, PreOutageReceiver.class);
        intent.setData(alarmData(id, startMs, minutesBefore));
        intent.putExtra(EXTRA_ID, id);
        intent.putExtra(EXTRA_NAME, name);
        intent.putExtra(EXTRA_START_MS, startMs);
        intent.putExtra(EXTRA_MINUTES_BEFORE, minutesBefore);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, code, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        if (exactAllowed(am)) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        } else {
            // No exact-alarm permission: a one-minute window is the
            // tightest inexact option and keeps the 2-minute alert useful.
            am.setWindow(AlarmManager.RTC_WAKEUP, at, 60_000L, pi);
        }
        try {
            JSONObject a = new JSONObject();
            a.put("code", code);
            a.put("id", id);
            a.put("start", startMs);
            a.put("minutes", minutesBefore);
            alarms.put(a);
        } catch (Exception ignored) {}
    }

    static boolean exactAllowed(AlarmManager am) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || am.canScheduleExactAlarms();
    }

    private Scheduler() {}
}
