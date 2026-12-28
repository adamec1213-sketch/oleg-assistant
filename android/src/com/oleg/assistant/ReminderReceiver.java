package com.oleg.assistant;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Shows local notifications and handles the "Готово" / "Отложить" actions. */
public class ReminderReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        String action = intent.getAction();
        String kind = intent.getStringExtra("kind");
        int id = intent.getIntExtra("id", 0);
        if (kind == null) kind = "digest";
        NotificationHelper.ensureChannels(ctx);
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);

        if (NotificationHelper.ACTION_DONE.equals(action)) {
            NotificationHelper.markDoneLocally(ctx, kind, id);
            NotificationHelper.postDone(ctx, kind, id);
            if (nm != null) nm.cancel(notificationId(kind, id));
            NotificationHelper.rescheduleFromPrefs(ctx);
            return;
        }
        if (NotificationHelper.ACTION_SNOOZE.equals(action)) {
            int minutes = intent.getIntExtra("minutes", 10);
            long at = System.currentTimeMillis() + minutes * 60_000L;
            NotificationHelper.scheduleAlarmAt(ctx, kind, id, at);
            if (nm != null) nm.cancel(notificationId(kind, id));
            return;
        }

        String title;
        String text;
        boolean canAct = false;
        if ("reminder".equals(kind)) {
            JSONObject item = NotificationHelper.findItem(ctx, kind, id);
            if (item == null || item.optInt("done", 0) == 1) return;
            title = "Напоминание";
            text = item.optString("text", "");
            canAct = true;
        } else if ("task".equals(kind)) {
            JSONObject item = NotificationHelper.findItem(ctx, kind, id);
            if (item == null || item.optInt("done", 0) == 1) return;
            title = "Задача";
            text = item.optString("title", "");
            canAct = true;
        } else if ("shopping".equals(kind)) {
            title = "Купить по списку";
            text = shoppingText(ctx);
            if (text.isEmpty()) return;
            NotificationHelper.scheduleAlarmAt(ctx, "shopping", 0, System.currentTimeMillis() + 20 * 3600_000L);
        } else {
            title = "Задачи на сегодня";
            text = digestText(ctx);
            if (text.isEmpty()) return;
            NotificationHelper.scheduleAlarmAt(ctx, "digest", 0, System.currentTimeMillis() + 20 * 3600_000L);
        }

        Intent open = new Intent(ctx, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent content = PendingIntent.getActivity(ctx, notificationId(kind, id), open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            b = new Notification.Builder(ctx, canAct ? NotificationHelper.CH_REMINDERS : NotificationHelper.CH_TASKS);
        } else {
            @SuppressWarnings("deprecation")
            Notification.Builder old = new Notification.Builder(ctx);
            b = old;
        }
        b.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(content)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setDefaults(canAct ? Notification.DEFAULT_ALL : Notification.DEFAULT_SOUND);

        if (canAct) {
            Intent done = new Intent(ctx, ReminderReceiver.class);
            done.setAction(NotificationHelper.ACTION_DONE);
            done.putExtra("kind", kind);
            done.putExtra("id", id);
            PendingIntent piDone = PendingIntent.getBroadcast(ctx, 500000 + id, done,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            b.addAction(new Notification.Action.Builder(null, "Готово", piDone).build());

            Intent s10 = new Intent(ctx, ReminderReceiver.class);
            s10.setAction(NotificationHelper.ACTION_SNOOZE);
            s10.putExtra("kind", kind);
            s10.putExtra("id", id);
            s10.putExtra("minutes", 10);
            PendingIntent pi10 = PendingIntent.getBroadcast(ctx, 600000 + id, s10,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            b.addAction(new Notification.Action.Builder(null, "+10 мин", pi10).build());

            Intent s60 = new Intent(ctx, ReminderReceiver.class);
            s60.setAction(NotificationHelper.ACTION_SNOOZE);
            s60.putExtra("kind", kind);
            s60.putExtra("id", id);
            s60.putExtra("minutes", 60);
            PendingIntent pi60 = PendingIntent.getBroadcast(ctx, 700000 + id, s60,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            b.addAction(new Notification.Action.Builder(null, "+1 час", pi60).build());
        }

        Notification n = b.build();
        if (nm != null) nm.notify(notificationId(kind, id), n);
    }

    private static int notificationId(String kind, int id) {
        if ("reminder".equals(kind)) return 10000 + id;
        if ("task".equals(kind)) return 20000 + id;
        if ("shopping".equals(kind)) return 30002;
        return 30001;
    }

    private static String digestText(Context ctx) {
        String raw = NotificationHelper.json(ctx);
        if (raw == null || raw.isEmpty()) return "";
        List<String> items = new ArrayList<>();
        try {
            JSONArray tasks = new JSONObject(raw).optJSONArray("tasks");
            if (tasks != null) {
                for (int i = 0; i < tasks.length() && items.size() < 5; i++) {
                    JSONObject t = tasks.optJSONObject(i);
                    if (t != null && t.optInt("done", 0) == 0) items.add("• " + t.optString("title", ""));
                }
            }
        } catch (Exception ignored) { }
        if (items.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String s : items) sb.append(s).append('\n');
        return sb.toString().trim();
    }

    private static String shoppingText(Context ctx) {
        String raw = NotificationHelper.json(ctx);
        if (raw == null || raw.isEmpty()) return "";
        List<String> items = new ArrayList<>();
        try {
            JSONArray arr = new JSONObject(raw).optJSONArray("shopping");
            if (arr != null) {
                for (int i = 0; i < arr.length() && items.size() < 8; i++) {
                    JSONObject s = arr.optJSONObject(i);
                    if (s != null && s.optInt("done", 0) == 0) items.add(s.optString("text", ""));
                }
            }
        } catch (Exception ignored) { }
        if (items.isEmpty()) return "";
        return "Не куплено: " + String.join(", ", items);
    }
}
