package com.minanol.migrate;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/** 前台服务：让传输在退到后台 / 切换应用后仍然继续运行，并在通知栏显示进度。 */
public class MigrateService extends Service {

    @Override
    public void onCreate() {
        super.onCreate();
        KeepAlive.ensureChannel(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = KeepAlive.build(this, KeepAlive.lastTitle, KeepAlive.lastText);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(KeepAlive.NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(KeepAlive.NOTIF_ID, n);
            }
        } catch (Exception e) {
            try {
                startForeground(KeepAlive.NOTIF_ID, n);
            } catch (Exception ignored) {
            }
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
