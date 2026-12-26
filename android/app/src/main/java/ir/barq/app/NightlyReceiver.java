package ir.barq.app;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.icu.util.PersianCalendar;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;
import java.util.TimeZone;

/**
 * Nightly check: fetches tomorrow's outages for every saved location
 * (mirrored from the WebView into SharedPreferences) and posts one
 * summary notification. Reschedules itself for the next night.
 */
public class NightlyReceiver extends BroadcastReceiver {
    static final String PREFS = "barq";
    static final String KEY_LOCATIONS = "locations";
    private static final String CHANNEL = "barq-nightly";

    @Override
    public void onReceive(Context context, Intent intent) {
        Scheduler.scheduleAll(context);
        final PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                run(context);
            } catch (Exception ignored) {
                // Silent: the next scheduled check (22:00 or tomorrow) retries.
            } finally {
                pending.finish();
            }
        }).start();
    }

    private void run(Context ctx) throws Exception {
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        JSONArray locs = new JSONArray(prefs.getString(KEY_LOCATIONS, "[]"));
        if (locs.length() == 0) return;

        String tomorrow = jalaliTomorrow();
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < locs.length(); i++) {
            JSONObject loc = locs.optJSONObject(i);
            if (loc == null) continue;
            String pgds = loc.optString("pgds", "");
            String name = loc.optString("name", "موقعیت");
            if (pgds.isEmpty() || "null".equals(pgds)) continue;
            JSONObject req = new JSONObject();
            req.put("fromDate", tomorrow);
            req.put("toDate", tomorrow);
            req.put("city", -1);
            req.put("pgds", pgds);
            Api.Result res = Api.post(Api.BASE + "/outages", req.toString());
            if (res.status < 200 || res.status >= 300) continue;
            JSONArray list = new JSONObject(res.body).optJSONArray("outageList");
            if (body.length() > 0) body.append('\n');
            body.append(name).append(": ");
            if (list == null || list.length() == 0) {
                body.append("بدون خاموشی ثبت‌شده");
            } else {
                body.append("خاموشی ساعت ");
                for (int j = 0; j < list.length(); j++) {
                    if (j > 0) body.append("، ");
                    body.append(faNum(list.getJSONObject(j).optString("outage_time", "")));
                }
            }
        }
        if (body.length() > 0) notify(ctx, body.toString());
    }

    private String jalaliTomorrow() {
        PersianCalendar cal = new PersianCalendar(TimeZone.getTimeZone("Asia/Tehran"));
        cal.add(PersianCalendar.DAY_OF_MONTH, 1);
        return String.format(Locale.US, "%04d/%02d/%02d",
                cal.get(PersianCalendar.YEAR),
                cal.get(PersianCalendar.MONTH) + 1,
                cal.get(PersianCalendar.DAY_OF_MONTH));
    }

    private String faNum(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            sb.append(c >= '0' && c <= '9' ? (char) ('۰' + (c - '0')) : c);
        }
        return sb.toString();
    }

    static void notify(Context ctx, String body) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL, "برنامه خاموشی", NotificationManager.IMPORTANCE_DEFAULT));
        }
        Intent open = new Intent(ctx, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        android.app.Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new android.app.Notification.Builder(ctx, CHANNEL)
                : new android.app.Notification.Builder(ctx);
        b.setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("⚡ برنامه خاموشی فردا")
                .setContentText(body)
                .setStyle(new android.app.Notification.BigTextStyle().bigText(body))
                .setContentIntent(pi)
                .setAutoCancel(true);
        nm.notify(1, b.build());
    }
}
