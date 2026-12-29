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
    static final String KEY_ALARM_CODES = "pre_outage_alarm_codes"; // legacy <=1.3.x
    /** [{code,id,start,minutes}] of armed pre-outage alarms, for cancel. */
    static final String KEY_ALARMS = "pre_outage_alarms";
    static final String KEY_LAST_NIGHTLY = "last_nightly_notified";
    /** Schedule JSON fetched by the nightly background check, read by
     *  the UI on open via BarqNative.getNativeCache(). */
    static final String KEY_NATIVE_CACHE = "native_cache";
    static final String KEY_HISTORY = "history_v1";

    static SharedPreferences of(Context ctx) {
        return ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    /**
     * Global settings: nightly check hours only. Which alerts fire is a
     * per-location choice (loc.notify), mirrored with the locations.
     */
    static final class Settings {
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

    /** Per-location alert toggle ("nightly" / "pre30" / "pre2"), default on. */
    static boolean notifyOn(JSONObject loc, String key) {
        if (loc == null) return true;
        JSONObject n = loc.optJSONObject("notify");
        return n == null || n.optBoolean(key, true);
    }

    /** Location object by id (fallback: by name), or null if deleted. */
    static JSONObject locationById(Context ctx, String id, String name) {
        JSONArray locs = locations(ctx);
        JSONObject byName = null;
        for (int i = 0; i < locs.length(); i++) {
            JSONObject loc = locs.optJSONObject(i);
            if (loc == null) continue;
            if (id != null && id.equals(loc.optString("id", ""))) return loc;
            if (name != null && name.equals(loc.optString("name", ""))) byName = loc;
        }
        return byName;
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
