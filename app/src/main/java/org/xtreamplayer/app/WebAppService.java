package org.xtreamplayer.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.IBinder;

/**
 * Keeps Spotify / YouTube (WebAppActivity) playing in the background, shows a notification with
 * play/pause/next/previous, and passes Bluetooth earphone and lock-screen buttons to the site.
 */
public class WebAppService extends Service {

    static final String CH = "webapp";
    static final int NID = 4301;
    private static WebAppService inst;
    private static String title = "PanGaze", site = "PanGaze";
    private static boolean playing;
    private MediaSession session;

    static void start(Context c, String name) {
        site = name; title = name; playing = false;
        try {
            Intent i = new Intent(c, WebAppService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (Exception ignored) { }
    }

    static void stop(Context c) {
        try { c.stopService(new Intent(c, WebAppService.class)); } catch (Exception ignored) { }
    }

    /** From the page check: what's on and whether it's playing. */
    static void update(String t, boolean p) {
        if (t == null || t.isEmpty()) t = site;
        if (t.equals(title) && p == playing) return;
        title = t; playing = p;
        if (inst != null) inst.refresh();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        if (Build.VERSION.SDK_INT >= 26)
            getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(CH, "Spotify / YouTube playing", NotificationManager.IMPORTANCE_LOW));
        session = new MediaSession(this, "PanGazeWeb");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { send("play"); }
            @Override public void onPause() { send("pause"); }
            @Override public void onSkipToNext() { send("next"); }
            @Override public void onSkipToPrevious() { send("prev"); }
            @Override public void onStop() { send("pause"); }
        });
        session.setActive(true);
    }

    private static void send(String cmd) {
        WebAppActivity a = WebAppActivity.current;
        if (a != null) a.runOnUiThread(() -> a.control(cmd));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getStringExtra("cmd");
        if ("close".equals(a)) {                     // "Close" in the notification: stop Spotify altogether
            WebAppActivity w = WebAppActivity.current;
            if (w != null) w.runOnUiThread(w::finishAndRemoveTask);
            stopForeground(true); stopSelf();
            return START_NOT_STICKY;
        }
        if (a != null) send(a);
        Notification n = build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else startForeground(NID, n);
        refreshSession();
        return START_NOT_STICKY;
    }

    private void refresh() {
        refreshSession();
        try { getSystemService(NotificationManager.class).notify(NID, build()); } catch (Exception ignored) { }
    }

    private void refreshSession() {
        long acts = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_STOP;
        session.setPlaybackState(new PlaybackState.Builder().setActions(acts)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f).build());
        session.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, site).build());
    }

    private PendingIntent act(String cmd, int rc) {
        Intent i = new Intent(this, WebAppService.class).putExtra("cmd", cmd);
        return PendingIntent.getService(this, rc, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private android.graphics.drawable.Icon ic(int res) { return android.graphics.drawable.Icon.createWithResource(this, res); }

    @SuppressWarnings("deprecation")
    private Notification build() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        Intent open = new Intent(this, "YouTube".equals(site) ? YouTubeActivity.class : WebAppActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        b.setSmallIcon(playing ? android.R.drawable.ic_media_play : android.R.drawable.ic_media_pause)
                .setContentTitle(title)
                .setContentText(site + " in PanGaze")
                .setOngoing(playing)
                .setContentIntent(PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .addAction(new Notification.Action.Builder(ic(android.R.drawable.ic_media_previous), "Previous", act("prev", 11)).build())
                .addAction(new Notification.Action.Builder(ic(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play), playing ? "Pause" : "Play", act(playing ? "pause" : "play", 12)).build())
                .addAction(new Notification.Action.Builder(ic(android.R.drawable.ic_media_next), "Next", act("next", 13)).build())
                .addAction(new Notification.Action.Builder(ic(android.R.drawable.ic_menu_close_clear_cancel), "Close", act("close", 14)).build())
                .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken()).setShowActionsInCompactView(0, 1, 2));
        return b.build();
    }

    @Override
    public void onDestroy() {
        if (inst == this) inst = null;
        if (session != null) { session.setActive(false); session.release(); }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
