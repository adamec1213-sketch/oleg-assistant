package com.oleg.assistant;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/** Local notifications: reminders, task due dates, daily digests and shopping reminders. */
public class NotificationHelper {
    public static final String PREFS = "oleg_schedule";
    public static final String KEY_JSON = "schedule_json";
    public static final String CH_REMINDERS = "oleg_reminders";
    public static final String CH_TASKS = "oleg_tasks";
    public static final String CH_ANSWERS = "oleg_answers";

    public static final String ACTION_SHOW = "com.oleg.assistant.action.SHOW_REMINDER";
    public static final String ACTION_DONE = "com.oleg.assistant.action.REMINDER_DONE";
    public static final String ACTION_SNOOZE = "com.oleg.assistant.action.REMINDER_SNOOZE";

    public static void ensureChannels(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel reminders = new NotificationChannel(CH_REMINDERS, "Напоминания", NotificationManager.IMPORTANCE_HIGH);
        reminders.setDescription("Напоминания и задачи в срок");
        reminders.enableVibration(true);
        reminders.setShowBadge(true);
        nm.createNotificationChannel(reminders);

        NotificationChannel tasks = new NotificationChannel(CH_TASKS, "Задачи и покупки", NotificationManager.IMPORTANCE_DEFAULT);
        tasks.setDescription("Дайджест задач и напоминание о покупках");
        nm.createNotificationChannel(tasks);

        NotificationChannel answers = new NotificationChannel(CH_ANSWERS, "Ответы Олега", NotificationManager.IMPORTANCE_LOW);
        answers.setDescription("Готовые ответы и документы");
        nm.createNotificationChannel(answers);
    }

    public static long parseTime(String s) {
        if (s == null) return 0L;
        s = s.trim();
        if (s.isEmpty()) return 0L;
        try { return Instant.parse(s).toEpochMilli(); } catch (Exception ignored) { }
        try { return OffsetDateTime.parse(s).toInstant().toEpochMilli(); } catch (Exception ignored) { }
        try { return LocalDateTime.parse(s).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(); } catch (Exception ignored) { }
        try { return LocalDate.parse(s).atTime(9, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(); } catch (Exception ignored) { }
        try { return LocalDateTime.parse(s, DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(); } catch (Exception ignored) { }
        try { return LocalDate.parse(s, DateTimeFormatter.ofPattern("dd.MM.yyyy")).atTime(9, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(); } catch (Exception ignored) { }
        return 0L;
    }

    public static String json(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_JSON, "");
    }

    public static void saveJson(Context ctx, String raw) {
        SharedPreferences.Editor e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        e.putString(KEY_JSON, raw == null ? "" : raw);
        e.apply();
    }

    /** Takes {backend, session_id, shopping:[], tasks:[], reminders:[]} from the app and (re)schedules alarms. */
    public static void syncSchedule(Context ctx, String raw) {
        ensureChannels(ctx);
        saveJson(ctx, raw);
        scheduleAll(ctx, raw);
    }

    public static void rescheduleFromPrefs(Context ctx) {
        ensureChannels(ctx);
        scheduleAll(ctx, json(ctx));
    }

    private static AlarmManager alarmManager(Context ctx) {
        return (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
    }

    private static PendingIntent pending(Context ctx, String kind, int id, int requestCode) {
        Intent i = new Intent(ctx, ReminderReceiver.class);
        i.setAction(ACTION_SHOW);
        i.putExtra("kind", kind);
        i.putExtra("id", id);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(ctx, requestCode, i, flags);
    }

    private static void setAlarm(Context ctx, long atMs, PendingIntent pi) {
        AlarmManager am = alarmManager(ctx);
        if (am == null) return;
        long when = Math.max(atMs, System.currentTimeMillis() + 1500L);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
            }
        } catch (Exception e) {
            try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi); } catch (Exception ignored) { }
        }
    }

    public static void scheduleAlarmAt(Context ctx, String kind, int id, long atMs) {
        int req = requestCode(kind, id);
        setAlarm(ctx, atMs, pending(ctx, kind, id, req));
    }

    public static int requestCode(String kind, int id) {
        if ("reminder".equals(kind)) return 100000 + id;
        if ("task".equals(kind)) return 200000 + id;
        if ("digest".equals(kind)) return 300001;
        if ("shopping".equals(kind)) return 300002;
        return 400000 + id;
    }

    private static void scheduleAll(Context ctx, String raw) {
        AlarmManager am = alarmManager(ctx);
        if (am == null || raw == null || raw.isEmpty()) return;
        List<Integer> old = new ArrayList<>();
        try {
            JSONObject o = new JSONObject(raw);
            JSONArray ids = o.optJSONArray("scheduled_codes");
            if (ids != null) for (int i = 0; i < ids.length(); i++) old.add(ids.optInt(i));
        } catch (Exception ignored) { }
        for (int code : old) {
            try {
                Intent i = new Intent(ctx, ReminderReceiver.class);
                PendingIntent pi = PendingIntent.getBroadcast(ctx, code, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                am.cancel(pi);
                if (code % 100000 == 0 && code >= 300001) {
                    // digest/shopping pending intent has explicit kind; cancel both variants below
                }
            } catch (Exception ignored) { }
        }
        // Cancel digest / shopping explicitly.
        cancelKind(ctx, "digest", 0, 300001);
        cancelKind(ctx, "shopping", 0, 300002);

        List<Integer> codes = new ArrayList<>();
        long now = System.currentTimeMillis();
        try {
            JSONObject o = new JSONObject(raw);
            JSONArray reminders = o.optJSONArray("reminders");
            if (reminders != null) {
                for (int i = 0; i < reminders.length(); i++) {
                    JSONObject r = reminders.optJSONObject(i);
                    if (r == null || r.optInt("done", 0) == 1) continue;
                    long at = parseTime(r.optString("remind_at"));
                    if (at > now - 60000L) {
                        int id = r.optInt("id");
                        scheduleAlarmAt(ctx, "reminder", id, at);
                        codes.add(requestCode("reminder", id));
                    }
                }
            }
            JSONArray tasks = o.optJSONArray("tasks");
            boolean hasTasks = false;
            if (tasks != null) {
                for (int i = 0; i < tasks.length(); i++) {
                    JSONObject t = tasks.optJSONObject(i);
                    if (t == null || t.optInt("done", 0) == 1) continue;
                    hasTasks = true;
                    long at = parseTime(t.optString("due_at"));
                    if (at > now - 60000L) {
                        int id = t.optInt("id");
                        // Notify 15 minutes before a scheduled task.
                        long notifyAt = Math.max(now + 1500L, at - 15 * 60_000L);
                        scheduleAlarmAt(ctx, "task", id, notifyAt);
                        codes.add(requestCode("task", id));
                    }
                }
            }
            JSONArray shopping = o.optJSONArray("shopping");
            boolean hasShopping = false;
            if (shopping != null) {
                for (int i = 0; i < shopping.length(); i++) {
                    JSONObject s = shopping.optJSONObject(i);
                    if (s != null && s.optInt("done", 0) == 0) hasShopping = true;
                }
            }
            if (hasTasks) {
                long at = nextDaily(9, 0);
                setAlarm(ctx, at, pending(ctx, "digest", 0, 300001));
                codes.add(300001);
            }
            if (hasShopping) {
                long at = nextDaily(18, 0);
                setAlarm(ctx, at, pending(ctx, "shopping", 0, 300002));
                codes.add(300002);
            }
        } catch (Exception ignored) { }

        try {
            JSONObject o = new JSONObject(raw);
            JSONArray arr = new JSONArray();
            for (int c : codes) arr.put(c);
            o.put("scheduled_codes", arr);
            saveJson(ctx, o.toString());
        } catch (Exception ignored) { }
    }

    private static void cancelKind(Context ctx, String kind, int id, int req) {
        try {
            AlarmManager am = alarmManager(ctx);
            if (am == null) return;
            Intent i = new Intent(ctx, ReminderReceiver.class);
            i.setAction(ACTION_SHOW);
            i.putExtra("kind", kind);
            i.putExtra("id", id);
            PendingIntent pi = PendingIntent.getBroadcast(ctx, req, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            am.cancel(pi);
        } catch (Exception ignored) { }
    }

    private static long nextDaily(int hour, int minute) {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, hour);
        c.set(Calendar.MINUTE, minute);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        if (c.getTimeInMillis() <= System.currentTimeMillis()) c.add(Calendar.DAY_OF_YEAR, 1);
        return c.getTimeInMillis();
    }

    public static JSONObject findItem(Context ctx, String kind, int id) {
        String raw = json(ctx);
        if (raw == null || raw.isEmpty()) return null;
        try {
            JSONObject o = new JSONObject(raw);
            String arrName = "reminder".equals(kind) ? "reminders" : ("task".equals(kind) ? "tasks" : ("shopping".equals(kind) ? "shopping" : ""));
            if (arrName.isEmpty()) return o;
            JSONArray arr = o.optJSONArray(arrName);
            if (arr == null) return null;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it != null && it.optInt("id") == id) return it;
            }
        } catch (Exception ignored) { }
        return null;
    }

    public static void markDoneLocally(Context ctx, String kind, int id) {
        String raw = json(ctx);
        if (raw == null || raw.isEmpty()) return;
        try {
            JSONObject o = new JSONObject(raw);
            String arrName = "reminder".equals(kind) ? "reminders" : "tasks";
            JSONArray arr = o.optJSONArray(arrName);
            if (arr == null) return;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it != null && it.optInt("id") == id) it.put("done", 1);
            }
            saveJson(ctx, o.toString());
        } catch (Exception ignored) { }
    }

    public static void postDone(Context ctx, String kind, int id) {
        final String raw = json(ctx);
        if (raw == null || raw.isEmpty()) return;
        String backend, sessionId;
        try {
            JSONObject o = new JSONObject(raw);
            backend = o.optString("backend", "");
            sessionId = o.optString("session_id", "");
        } catch (Exception e) { return; }
        if (backend.isEmpty()) return;
        final String url = backend.replaceAll("/+$", "") + "/v1/check";
        final String apiKind = "reminder".equals(kind) ? "reminders" : "tasks";
        final String sid = sessionId;
        new Thread(() -> {
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                c.setRequestMethod("POST");
                c.setConnectTimeout(5000);
                c.setReadTimeout(8000);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                JSONObject body = new JSONObject();
                body.put("kind", apiKind);
                body.put("id", id);
                body.put("done", true);
                body.put("session_id", sid);
                byte[] out = body.toString().getBytes("UTF-8");
                c.getOutputStream().write(out);
                c.getResponseCode();
                c.disconnect();
            } catch (Exception ignored) { }
        }).start();
    }
}
