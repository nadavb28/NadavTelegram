package org.telegram.messenger;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.media3.exoplayer.ExoPlayer;

import org.telegram.ui.Components.VideoPlayer;
import org.telegram.ui.LaunchActivity;

/**
 * NadavTelegram: background playback for PhotoViewer videos.
 *
 * MusicPlayerService cannot be reused here: it is hard-wired to
 * MediaController's playing audio/voice/round message (its notification and
 * pause actions all go through MediaController.getPlayingMessageObject()).
 * So this is a minimal mediaPlayback foreground service that only keeps the
 * process alive and shows a notification with pause/play + stop while the
 * existing ExoPlayer instance (owned by PhotoViewer, held here statically)
 * keeps playing audio with its surface detached.
 *
 * Started from PhotoViewer.onPause (while the app is still foreground, so
 * Android 12+ FGS-start restrictions do not apply); the surface is detached
 * in PhotoViewer.onStop. Stopped when PhotoViewer resumes, when the player
 * is released, when playback ends, or from the notification stop action.
 * Every entry point is defensive: any failure falls back to the stock
 * behaviour (video pauses in the background) instead of crashing.
 */
public class NadavBackgroundVideoService extends Service {

    private static final String ACTION_START = "org.telegram.nadav.bgvideo.start";
    private static final String ACTION_TOGGLE = "org.telegram.nadav.bgvideo.toggle";
    private static final String ACTION_STOP = "org.telegram.nadav.bgvideo.stop";
    private static final int ID_NOTIFICATION = 7101;

    private static volatile VideoPlayer player;
    private static volatile boolean active;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable endWatcher = new Runnable() {
        @Override
        public void run() {
            try {
                VideoPlayer p = player;
                if (p == null || p.getPlaybackState() == ExoPlayer.STATE_ENDED) {
                    stopPlaybackService();
                    return;
                }
            } catch (Throwable ignored) {
            }
            handler.postDelayed(this, 2000);
        }
    };

    /** Starts background playback for {@code videoPlayer}. Returns false on any failure. */
    public static boolean start(VideoPlayer videoPlayer) {
        try {
            if (videoPlayer == null || ApplicationLoader.applicationContext == null) {
                return false;
            }
            player = videoPlayer;
            active = true;
            Context context = ApplicationLoader.applicationContext;
            Intent intent = new Intent(context, NadavBackgroundVideoService.class).setAction(ACTION_START);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
            return true;
        } catch (Throwable e) {
            // e.g. ForegroundServiceStartNotAllowedException on Android 12+:
            // caller falls back to pausing, exactly like stock Telegram.
            player = null;
            active = false;
            FileLog.e(e);
            return false;
        }
    }

    public static boolean isActiveFor(VideoPlayer videoPlayer) {
        return active && videoPlayer != null && player == videoPlayer;
    }

    /** Stops the service/notification but leaves the player as-is (returning to foreground). */
    public static void stopServiceOnly() {
        try {
            active = false;
            player = null;
            if (ApplicationLoader.applicationContext != null) {
                ApplicationLoader.applicationContext.stopService(
                        new Intent(ApplicationLoader.applicationContext, NadavBackgroundVideoService.class));
            }
        } catch (Throwable ignored) {
        }
    }

    /** Stops the service if it is holding this player (player released / viewer closed). */
    public static void stopIf(VideoPlayer videoPlayer) {
        try {
            if (videoPlayer != null && player == videoPlayer) {
                stopServiceOnly();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            String action = intent != null ? intent.getAction() : null;
            if (ACTION_STOP.equals(action)) {
                try {
                    VideoPlayer p = player;
                    if (p != null) {
                        p.pause();
                    }
                } catch (Throwable ignored) {
                }
                stopPlaybackService();
                return START_NOT_STICKY;
            }
            if (ACTION_TOGGLE.equals(action)) {
                try {
                    VideoPlayer p = player;
                    if (p != null) {
                        if (p.isPlaying()) {
                            p.pause();
                        } else {
                            p.play();
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            if (player == null) {
                // Started without a player (process restart etc.): nothing to keep alive.
                stopSelf();
                return START_NOT_STICKY;
            }
            showForegroundNotification();
            handler.removeCallbacks(endWatcher);
            handler.postDelayed(endWatcher, 2000);
        } catch (Throwable e) {
            FileLog.e(e);
            try {
                stopSelf();
            } catch (Throwable ignored) {
            }
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        try {
            handler.removeCallbacks(endWatcher);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    private void stopPlaybackService() {
        try {
            handler.removeCallbacks(endWatcher);
            active = false;
            player = null;
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        try {
            stopSelf();
        } catch (Throwable ignored) {
        }
    }

    private void showForegroundNotification() {
        boolean playing = false;
        try {
            VideoPlayer p = player;
            playing = p != null && p.isPlaying();
        } catch (Throwable ignored) {
        }

        PendingIntent toggleIntent = PendingIntent.getService(this, 1,
                new Intent(this, NadavBackgroundVideoService.class).setAction(ACTION_TOGGLE),
                pendingFlags());
        PendingIntent stopIntent = PendingIntent.getService(this, 2,
                new Intent(this, NadavBackgroundVideoService.class).setAction(ACTION_STOP),
                pendingFlags());
        Intent openIntent = new Intent(this, LaunchActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, openIntent, pendingFlags());

        Notification.Builder builder = new Notification.Builder(this)
                .setSmallIcon(R.drawable.player)
                .setContentTitle("סרטון מתנגן ברקע")
                .setContentText(playing ? "האודיו ממשיך להתנגן" : "מושהה")
                .setContentIntent(contentIntent)
                .setOngoing(playing)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(playing ? R.drawable.ic_action_pause : R.drawable.ic_action_play,
                        playing ? "השהה" : "המשך", toggleIntent)
                .addAction(R.drawable.ic_action_pause, "עצור", stopIntent);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                NotificationsController.checkOtherNotificationsChannel();
                if (NotificationsController.OTHER_NOTIFICATIONS_CHANNEL != null) {
                    builder.setChannelId(NotificationsController.OTHER_NOTIFICATIONS_CHANNEL);
                }
            } catch (Throwable ignored) {
            }
        }
        Notification notification = builder.build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(ID_NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(ID_NOTIFICATION, notification);
        }
        // Refresh in place on toggle (startForeground again is also fine, but
        // notify avoids flicker on some OEMs).
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(ID_NOTIFICATION, notification);
            }
        } catch (Throwable ignored) {
        }
    }

    private static int pendingFlags() {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return flags;
    }
}
