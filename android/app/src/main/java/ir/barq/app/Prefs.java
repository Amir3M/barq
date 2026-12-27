package ir.barq.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * SharedPreferences mirror of the web UI state: locations, notification
 * settings and the known outage schedule (start times as epoch millis),
 * pushed from JS through the BarqNative bridge so alarms can be armed
 * while the app is closed.
 */
final class Prefs {
    static final String NAME = "barq";
    static final String KEY_LOCATIONS = "locations";
    static final String KEY_SETTINGS = "settings";
    static final String KEY_SCHEDULE = "schedule";
    static final String KEY_ALARM_CODES = "pre_outage_alarm_codes";
    static final String KEY_LAST_NIGHTLY = "last_nightly_notified";

    static SharedPreferences of(Context ctx) {
        return ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    /** Notification settings with the same defaults as the web UI. */
    static final class Settings {
        boolean nightly = true;
        boolean pre30 = true;
        boolean pre2 = true;
        final List<Integer> hours = new ArrayList<>();

        Settings() {
            hours.add(21);
            hours.add(22);
            hours.add(23);
        }
    }

    static Settings settings(Context ctx) {
        Settings s = new Settings();
        try {
            String raw = of(ctx).getString(KEY_SETTINGS, null);
            if (raw == null) return s;
            JSONObject o = new JSONObject(raw);
            s.nightly = o.optBoolean("nightly", true);
            s.pre30 = o.optBoolean("pre30", true);
            s.pre2 = o.optBoolean("pre2", true);
            JSONArray h = o.optJSONArray("hours");
            if (h != null) {
                s.hours.clear();
                for (int i = 0; i < h.length(); i++) {
                    int hour = h.optInt(i, -1);
                    if (hour >= 0 && hour <= 23 && !s.hours.contains(hour)) {
                        s.hours.add(hour);
                    }
                }
            }
        } catch (Exception ignored) {
            // Corrupt settings fall back to defaults.
        }
        return s;
    }

    static JSONArray locations(Context ctx) {
        try {
            return new JSONArray(of(ctx).getString(KEY_LOCATIONS, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    /** [{id, name, starts:[epochMs, ...]}, ...] */
    static JSONArray schedule(Context ctx) {
        try {
            return new JSONArray(of(ctx).getString(KEY_SCHEDULE, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    static void saveSchedule(Context ctx, JSONArray schedule) {
        of(ctx).edit().putString(KEY_SCHEDULE, schedule.toString()).apply();
    }

    private Prefs() {}
}
