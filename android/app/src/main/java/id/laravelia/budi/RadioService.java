package id.laravelia.budi;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

import org.json.JSONObject;

/**
 * Radio diputar di HP (pilihan "HP ini" di tab Radio). ExoPlayer berjalan di layanan latar depan
 * (mediaPlayback) supaya tetap bersuara saat layar mati atau pindah aplikasi; notifikasi punya tombol Stop.
 */
public class RadioService extends Service {
    private static final String ACTION_PLAY = "id.laravelia.budi.radio.PLAY";
    private static final String ACTION_STOP = "id.laravelia.budi.radio.STOP";
    private static final String CHANNEL = "radio";
    private static final int NOTIF_ID = 4811;

    /** Keadaan untuk tab Radio, dibaca berkala lewat BudiAndroid.radioState(). */
    private static volatile String state = "idle";     // idle | loading | playing
    private static volatile String title = "";
    private static volatile String error = "";

    private final Handler main = new Handler(Looper.getMainLooper());
    private ExoPlayer player;

    static void play(Context ctx, String url, String name) {
        state = "loading";
        title = name;
        error = "";
        Intent i = new Intent(ctx, RadioService.class).setAction(ACTION_PLAY)
                .putExtra("url", url).putExtra("name", name);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    static void stop(Context ctx) {
        if ("idle".equals(state)) return;
        state = "idle";
        title = "";
        try {
            ctx.startService(new Intent(ctx, RadioService.class).setAction(ACTION_STOP));
        } catch (Exception ignored) {
            // layanan sudah berhenti
        }
    }

    /** {"state", "title", "error"}; pesan error hanya dikirim sekali. */
    static String stateJson() {
        try {
            JSONObject j = new JSONObject().put("state", state).put("title", title).put("error", error);
            error = "";
            return j.toString();
        } catch (Exception e) {
            return "{\"state\":\"idle\"}";
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_PLAY.equals(intent.getAction())) {
            String name = intent.getStringExtra("name");
            createChannel();
            Notification n = notification(name);
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(NOTIF_ID, n);
            start(intent.getStringExtra("url"), name);
        } else {
            shutdown();
        }
        return START_NOT_STICKY;
    }

    private void start(String url, String name) {
        if (player == null) {
            // Banyak stream radio dialihkan dari http ke https; bawaan ExoPlayer menolak pengalihan beda protokol
            DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                    .setAllowCrossProtocolRedirects(true)
                    .setUserAgent("LiliyaHome/1.0");
            player = new ExoPlayer.Builder(this)
                    .setMediaSourceFactory(new DefaultMediaSourceFactory(this)
                            .setDataSourceFactory(new DefaultDataSource.Factory(this, http)))
                    .build();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true);
            player.setHandleAudioBecomingNoisy(true);   // earphone dicabut -> berhenti, tidak bunyi di speaker HP
            player.setWakeMode(C.WAKE_MODE_NETWORK);
            player.addListener(new Player.Listener() {
                @Override
                public void onPlaybackStateChanged(int s) {
                    if (s == Player.STATE_READY) state = "playing";
                    else if (s == Player.STATE_BUFFERING) state = "loading";
                    else if (s == Player.STATE_ENDED) main.post(RadioService.this::shutdown);
                }

                @Override
                public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                    // Dijeda karena earphone dicabut / aplikasi lain mengambil audio: anggap selesai
                    if (!playWhenReady && reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                        main.post(RadioService.this::shutdown);
                    }
                }

                @Override
                public void onPlayerError(PlaybackException e) {
                    error = "Radio tidak bisa diputar di HP (" + e.getErrorCodeName() + ").";
                    main.post(RadioService.this::shutdown);
                }
            });
        }
        state = "loading";
        title = name;
        player.setMediaItem(MediaItem.fromUri(url));
        player.prepare();
        player.setPlayWhenReady(true);
    }

    private void shutdown() {
        state = "idle";
        title = "";
        if (player != null) {
            player.release();
            player = null;
        }
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (player != null) {
            player.release();
            player = null;
        }
        state = "idle";
        title = "";
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification notification(String name) {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, RadioService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(name)
                .setContentText("Radio · diputar di HP ini")
                .setContentIntent(pi)
                .setOngoing(true)
                .setShowWhen(false)
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                        "Stop", stop).build())
                .setStyle(new Notification.MediaStyle().setShowActionsInCompactView(0))
                .build();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Radio", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }
}
