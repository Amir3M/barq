package ir.barq.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Fires 30 / 2 minutes before a known outage start and posts the alert,
 * unless that alert was disabled in settings after the alarm was armed.
 */
public class PreOutageReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        int minutes = intent.getIntExtra(Scheduler.EXTRA_MINUTES_BEFORE, 0);
        long startMs = intent.getLongExtra(Scheduler.EXTRA_START_MS, 0);
        String name = intent.getStringExtra(Scheduler.EXTRA_NAME);
        if (name == null || name.isEmpty()) name = "موقعیت";
        if (minutes <= 0 || startMs <= 0) return;

        Prefs.Settings s = Prefs.settings(context);
        if (minutes == 30 && !s.pre30) return;
        if (minutes == 2 && !s.pre2) return;
        // Stale alarm (outage already started a while ago): stay silent.
        if (System.currentTimeMillis() > startMs + 60_000L) return;

        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Tehran"));
        cal.setTimeInMillis(startMs);
        String time = NightlyReceiver.faNum(String.format(Locale.US, "%02d:%02d",
                cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE)));
        String body = NightlyReceiver.faNum(String.valueOf(minutes))
                + " دقیقه تا خاموشی " + name + " (ساعت " + time + ")";
        int id = 100 + Math.abs((name + "|" + startMs + "|" + minutes).hashCode() % 100000);
        NightlyReceiver.notify(context, "⚡ خاموشی نزدیک است", body, id,
                NightlyReceiver.CHANNEL_ALERTS,
                android.app.NotificationManager.IMPORTANCE_HIGH);
    }
}
