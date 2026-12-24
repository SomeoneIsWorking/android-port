package io.github.someoneisworking.android;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/** Non-exported dataSync service used only by AndroidImportNotification. */
public final class AndroidImportService extends Service {
    static final String NOTIFICATION_ID = "android-port.import.notificationId";
    static final String NOTIFICATION = "android-port.import.notification";

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        int notificationId = intent.getIntExtra(NOTIFICATION_ID, 0);
        Notification notification;
        if (Build.VERSION.SDK_INT >= 33) {
            notification = intent.getParcelableExtra(NOTIFICATION, Notification.class);
        } else {
            notification = intent.getParcelableExtra(NOTIFICATION);
        }
        if (notificationId <= 0 || notification == null) {
            throw new IllegalArgumentException("foreground import notification is missing");
        }
        // Promotion failures must propagate: a plain notification does not satisfy Android's
        // foreground-service contract and hiding the failure leaves a pending process kill.
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(notificationId, notification);
        }
        return START_NOT_STICKY;
    }

    /**
     * Android 15 ends a dataSync service after six hours a day and kills an app whose service stays.
     * No @Override: the method is new in API 35, and titles compile against older ones.
     */
    public void onTimeout(int startId, int foregroundServiceType) {
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
