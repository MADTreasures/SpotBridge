package org.spotbridge;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Keeps the process alive and the device awake while music plays, and shows the
 * notification with the playback controls.
 */
public class PlayerService extends Service {
    static final String ACTION_TOGGLE = "org.spotbridge.TOGGLE";
    static final String ACTION_NEXT = "org.spotbridge.NEXT";
    static final String ACTION_PREV = "org.spotbridge.PREV";
    static final String ACTION_QUIT = "org.spotbridge.QUIT";

    private static final int NOTIFICATION_ID = 1;

    private Core core;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private String shown = "";

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            // Headphones were pulled out: do not blast the room.
            if (core != null && core.isPlaying()) {
                core.command(Native.PAUSE, 0);
            }
        }
    };

    static void start(Context context) {
        Intent intent = new Intent(context, PlayerService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                Api26.startForegroundService(context, intent);
            } else {
                context.startService(intent);
            }
        } catch (Throwable t) {
            Core.get(context).addLog("W Dienst: " + t);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        core = Core.get(this);

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "spotbridge:playback");
        wakeLock.setReferenceCounted(false);
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wifi != null) {
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "spotbridge:playback");
            wifiLock.setReferenceCounted(false);
        }

        registerReceiver(noisyReceiver, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));

        shown = "";
        startForeground(NOTIFICATION_ID, buildNotification());
        core.serviceListener = new Runnable() {
            @Override
            public void run() {
                update();
            }
        };
        core.start();
        update();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_TOGGLE.equals(action)) {
            core.command(Native.PLAY_PAUSE, 0);
        } else if (ACTION_NEXT.equals(action)) {
            core.command(Native.NEXT, 0);
        } else if (ACTION_PREV.equals(action)) {
            core.command(Native.PREV, 0);
        } else if (ACTION_QUIT.equals(action)) {
            quit();
        }
        return START_STICKY;
    }

    void quit() {
        core.quit();
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        core.serviceListener = null;
        try {
            unregisterReceiver(noisyReceiver);
        } catch (Throwable ignored) {
        }
        releaseLocks();
        super.onDestroy();
    }

    private void releaseLocks() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        if (wifiLock != null && wifiLock.isHeld()) {
            wifiLock.release();
        }
    }

    /** Follows the playback state: locks only while music plays, notification text. */
    private void update() {
        boolean busy = core.isPlaying() || "loading".equals(core.playState);
        if (busy) {
            if (!wakeLock.isHeld()) {
                wakeLock.acquire();
            }
            if (wifiLock != null && !wifiLock.isHeld()) {
                wifiLock.acquire();
            }
        } else {
            releaseLocks();
        }

        String key = core.trackName + "|" + core.trackArtists + "|" + core.isPlaying() + "|" + core.phase;
        if (!key.equals(shown)) {
            shown = key;
            try {
                startForeground(NOTIFICATION_ID, buildNotification());
            } catch (Throwable t) {
                core.addLog("W Benachrichtigung: " + t);
            }
        }
    }

    private PendingIntent servicePending(String action, int requestCode) {
        Intent intent = new Intent(this, PlayerService.class).setAction(action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? 0x04000000 : 0);
        return PendingIntent.getService(this, requestCode, intent, flags);
    }

    @SuppressWarnings("deprecation")
    private Notification buildNotification() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? Api26.builder(this) : new Notification.Builder(this);

        String title = core.hasTrack() ? core.trackName : "SpotBridge";
        String text;
        if (core.hasTrack()) {
            text = core.trackArtists;
        } else if ("connected".equals(core.phase)) {
            text = "Bereit";
        } else if ("login".equals(core.phase)) {
            text = "Nicht angemeldet";
        } else {
            text = "Verbinde …";
        }

        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? 0x04000000 : 0);
        b.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setWhen(0)
                .setContentIntent(PendingIntent.getActivity(this, 0, open, flags));

        if (Build.VERSION.SDK_INT >= 16) {
            if (core.hasTrack()) {
                b.addAction(android.R.drawable.ic_media_previous, "Zurück", servicePending(ACTION_PREV, 1));
                b.addAction(core.isPlaying() ? android.R.drawable.ic_media_pause
                        : android.R.drawable.ic_media_play, core.isPlaying() ? "Pause" : "Play",
                        servicePending(ACTION_TOGGLE, 2));
                b.addAction(android.R.drawable.ic_media_next, "Weiter", servicePending(ACTION_NEXT, 3));
            } else {
                b.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Beenden",
                        servicePending(ACTION_QUIT, 4));
            }
            return b.build();
        }
        return b.getNotification();
    }
}
