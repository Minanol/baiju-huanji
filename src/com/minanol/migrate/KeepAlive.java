package com.minanol.migrate;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.PowerManager;

/** 前台服务保活、常驻进度通知、传输期间的 CPU WakeLock。 */
public class KeepAlive {
    public static final String CH_ID = "migrate";
    public static final int NOTIF_ID = 1001;

    static volatile String lastTitle = "白驹换机";
    static volatile String lastText = "正在后台保持连接…";

    private static PowerManager.WakeLock wake;

    public static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm.getNotificationChannel(CH_ID) == null) {
                    NotificationChannel ch = new NotificationChannel(CH_ID, "迁移进度", NotificationManager.IMPORTANCE_LOW);
                    ch.setShowBadge(false);
                    ch.enableLights(false);
                    ch.enableVibration(false);
                    ch.setSound(null, null);
                    nm.createNotificationChannel(ch);
                }
            } catch (Exception ignored) {
            }
        }
    }

    public static Notification build(Context c, String title, String text) {
        ensureChannel(c);
        Intent i = new Intent(c, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(c, 0, i, flags);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(c, CH_ID);
        else b = new Notification.Builder(c);
        b.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_PROGRESS);
        return b.build();
    }

    public static void start(Context c, String title, String text) {
        lastTitle = title;
        lastText = text;
        ensureChannel(c);
        Intent i = new Intent(c, MigrateService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Exception ignored) {
        }
        update(c, title, text);
    }

    public static void update(Context c, String title, String text) {
        lastTitle = title;
        lastText = text;
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID, build(c, title, text));
        } catch (Exception ignored) {
        }
    }

    public static void stop(Context c) {
        releaseWake();
        try {
            c.stopService(new Intent(c, MigrateService.class));
        } catch (Exception ignored) {
        }
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            nm.cancel(NOTIF_ID);
        } catch (Exception ignored) {
        }
    }

    public static synchronized void acquireWake(Context c) {
        try {
            if (wake == null) {
                PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
                wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Huanji:migrate");
                wake.setReferenceCounted(false);
            }
            wake.acquire(12 * 3600 * 1000L);
        } catch (Exception ignored) {
        }
    }

    public static synchronized void releaseWake() {
        try {
            if (wake != null && wake.isHeld()) wake.release();
        } catch (Exception ignored) {
        }
    }
}
