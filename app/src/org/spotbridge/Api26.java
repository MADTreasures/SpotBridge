package org.spotbridge;

import android.annotation.TargetApi;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;

/** Calls that only exist on Android 8+; kept apart so old devices never load this class. */
@TargetApi(26)
final class Api26 {
    static final String CHANNEL = "playback";

    static Notification.Builder builder(Context context) {
        NotificationManager nm =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Wiedergabe",
                NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
        return new Notification.Builder(context, CHANNEL);
    }

    static void startForegroundService(Context context, Intent intent) {
        context.startForegroundService(intent);
    }

    private Api26() {
    }
}
