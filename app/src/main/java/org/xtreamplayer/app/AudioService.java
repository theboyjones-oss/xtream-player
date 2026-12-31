package org.xtreamplayer.app;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.ForwardingPlayer;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.session.LibraryResult;
import androidx.media3.session.MediaLibraryService;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.session.SessionError;
import androidx.media3.session.MediaSession;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;

import java.util.ArrayList;
import java.util.List;

import org.json.JSONObject;

/**
 * Radio and podcasts, played by the app itself rather than the web page, so they:
 *  - keep playing with the screen off or the app in the background (foreground service + wake/Wi-Fi lock),
 *  - answer Bluetooth earphone / headset buttons, the lock screen and the notification
 *    (play/pause; next/previous = next/previous station, or skip ahead/back in a podcast),
 *  - pause for phone calls and when the earphones are unplugged or disconnected.
 * The page drives it through /native/audio and hears back through window.xpAudio(state).
 *
 * Android Auto (and other car / watch media screens) browse it too: radio favourites, recent stations,
 * TV channels as sound only, and podcasts (CarLibrary). Only sound is ever played here (video is switched
 * off), so it's safe while driving; Android Auto itself never shows video from media apps.
 */
@OptIn(markerClass = UnstableApi.class)
public class AudioService extends MediaLibraryService {

    static AudioService inst;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private ExoPlayer exo;
    private MediaLibrarySession session;
    private String url = "";
    private JSONObject meta = new JSONObject();
    private boolean ended;
    private String error;
    private int retries;            // live radio: reconnect by itself after a dropped connection
    private long playingSince;

    /** Runs a page command on the main thread (starting the service first if needed). */
    static void command(Context c, JSONObject in) {
        MAIN.post(() -> {
            String cmd = in.optString("cmd");
            if (inst == null) {
                if (cmd.equals("stop") || cmd.equals("pause") || cmd.equals("state")) { if (cmd.equals("state")) MainActivity.js("window.xpAudio && xpAudio({active:false})"); return; }
                try { c.startService(new Intent(c, AudioService.class)); } catch (Exception e) { MainActivity.js("window.xpAudio && xpAudio({error:'start'})"); return; }
                MAIN.postDelayed(() -> { if (inst != null) inst.run(in); }, 60);
                return;
            }
            inst.run(in);
        });
    }

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setUserAgent("Onesie/1.0 (Android)")
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15000).setReadTimeoutMs(30000);
        exo = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(new DefaultDataSource.Factory(this, http)))
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build();
        // sound only: TV channels played here (Android Auto) never decode their pictures
        exo.setTrackSelectionParameters(exo.getTrackSelectionParameters().buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build());
        exo.addListener(new Player.Listener() {
            @Override public void onIsPlayingChanged(boolean p) { if (p) playingSince = System.currentTimeMillis(); report(); }
            @Override public void onPlaybackStateChanged(int s) {
                if (s == Player.STATE_ENDED) { if (reconnect()) return; ended = true; }
                report();
            }
            @Override public void onPlayerError(PlaybackException e) {
                if (reconnect()) return;
                error = e.getErrorCodeName(); report(); error = null;
            }
            // something chosen in the car (or the next/previous station there): keep our own record in step
            @Override public void onMediaItemTransition(MediaItem item, int reason) {
                if (item == null || item.localConfiguration == null) return;
                String u = item.localConfiguration.uri.toString();
                if (u.equals(url)) return;
                url = u; ended = false; retries = 0; playingSince = 0;
                try {
                    String m = item.mediaMetadata.extras == null ? null : item.mediaMetadata.extras.getString("pgMeta");
                    meta = m == null ? new JSONObject() : new JSONObject(m);
                } catch (Exception ex) { meta = new JSONObject(); }
                MAIN.removeCallbacks(idleStop);
                report();
            }
        });
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        session = new MediaLibrarySession.Builder(this, new Skipper(exo), new Library())
                .setSessionActivity(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .build();
        // Hand the session to the service now. Without this (no media controller ever connects) the service
        // never goes into the foreground, and Android stops it a minute or two after the app is in the background.
        addSession(session);
        MAIN.post(tick);
    }

    /** Earphone / notification next & previous: the page decides (next station, or skip in a podcast). */
    private final class Skipper extends ForwardingPlayer {
        Skipper(Player p) { super(p); }
        // play after a pause (earphones, lock screen, notification): live radio rejoins "now"
        @Override public void play() { resume(); }
        @Override public void setPlayWhenReady(boolean b) { if (b) resume(); else super.setPlayWhenReady(false); }
        @Override public Player.Commands getAvailableCommands() {
            return super.getAvailableCommands().buildUpon()
                    .add(COMMAND_SEEK_TO_NEXT).add(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(COMMAND_SEEK_TO_PREVIOUS).add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM).build();
        }
        @Override public boolean isCommandAvailable(int c) {
            return c == COMMAND_SEEK_TO_NEXT || c == COMMAND_SEEK_TO_NEXT_MEDIA_ITEM || c == COMMAND_SEEK_TO_PREVIOUS
                    || c == COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM || super.isCommandAvailable(c);
        }
        @Override public boolean hasNextMediaItem() { return true; }
        @Override public boolean hasPreviousMediaItem() { return true; }
        @Override public void seekToNext() { skip(1); }
        @Override public void seekToNextMediaItem() { skip(1); }
        @Override public void seekToPrevious() { skip(-1); }
        @Override public void seekToPreviousMediaItem() { skip(-1); }
        private void skip(int d) {
            // started from the car: next / previous in that list; otherwise the page decides
            MediaItem next = CarLibrary.step(AudioService.this, exo.getCurrentMediaItem(), d);
            if (next != null) { exo.setMediaItem(next); exo.prepare(); exo.play(); return; }
            MainActivity.js("window.xpAudioSkip && xpAudioSkip(" + d + ")");
        }
    }

    private void run(JSONObject in) {
        switch (in.optString("cmd")) {
            case "play": {
                String u = in.optString("url");
                MAIN.removeCallbacks(idleStop);
                if (!u.isEmpty() && !u.equals(url)) {
                    url = u; ended = false; retries = 0; playingSince = 0;
                    meta = in.optJSONObject("meta") == null ? new JSONObject() : in.optJSONObject("meta");
                    MediaMetadata.Builder md = new MediaMetadata.Builder()
                            .setTitle(meta.optString("title", "Onesie"))
                            .setArtist(meta.optString("artist", ""))
                            .setAlbumTitle(meta.optString("album", "Onesie"));
                    String art = meta.optString("art", "");
                    if (art.startsWith("http")) md.setArtworkUri(Uri.parse(art));
                    MediaItem.Builder mi = new MediaItem.Builder().setUri(u).setMediaMetadata(md.build());
                    if (meta.optBoolean("hls") || u.contains(".m3u8")) mi.setMimeType("application/x-mpegURL");
                    exo.setMediaItem(mi.build(), (long) (in.optDouble("pos", 0) * 1000));
                    exo.prepare();
                    exo.play();
                } else resume();
                break;
            }
            case "pause": exo.pause(); break;
            case "seek": exo.seekTo(Math.max(0, (long) (in.optDouble("t", 0) * 1000))); report(); break;
            case "volume": exo.setVolume((float) Math.max(0, Math.min(1, in.optDouble("v", 1)))); break;
            case "stop": stopAll(); return;
            case "state": break;
        }
        report();
    }

    /** Play again after a pause. A podcast carries on where it was; live radio starts again from "now"
     *  (reconnecting, so you hear what's on the station rather than what was playing when you paused). */
    private void resume() {
        if (exo == null) return;
        if (exo.isPlaying()) return;
        if (!meta.optBoolean("pod") && !url.isEmpty()) {
            exo.stop();
            exo.seekToDefaultPosition();
            exo.prepare();
        } else if (exo.getPlaybackState() == Player.STATE_IDLE || exo.getPlaybackState() == Player.STATE_ENDED) {
            exo.prepare();
        }
        exo.play();
    }

    /** A radio stream that was playing dropped (Wi-Fi blip, the station's server): join it again. */
    private boolean reconnect() {
        if (url.isEmpty() || meta.optBoolean("pod") || !exo.getPlayWhenReady()) return false;
        if (System.currentTimeMillis() - playingSince > 60000) retries = 0;
        if (playingSince == 0 || retries >= 6) return false;     // never played, or keeps failing: tell the page
        retries++;
        final String u = url;
        MAIN.postDelayed(() -> {
            if (exo == null || !u.equals(url)) return;
            exo.seekToDefaultPosition(); exo.prepare(); exo.play();
        }, 1500L * retries);
        return true;
    }

    private void stopAll() {
        url = ""; meta = new JSONObject(); retries = 0; playingSince = 0;
        exo.stop(); exo.clearMediaItems();
        report();
        MAIN.removeCallbacks(idleStop);
        MAIN.postDelayed(idleStop, 30000);
    }

    /** Nothing to play for a while: let the service (and its notification) go. */
    private final Runnable idleStop = () -> { if (url.isEmpty()) stopSelf(); };

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (exo != null && exo.isPlaying()) report();
            MAIN.postDelayed(this, 1000);
        }
    };

    private void report() {
        try {
            JSONObject s = new JSONObject()
                    .put("active", !url.isEmpty())
                    .put("url", url)
                    .put("playing", exo.isPlaying())
                    .put("want", exo.getPlayWhenReady())
                    .put("buffering", exo.getPlaybackState() == Player.STATE_BUFFERING)
                    .put("pos", exo.getCurrentPosition() / 1000.0)
                    .put("dur", exo.getDuration() == C.TIME_UNSET ? 0 : exo.getDuration() / 1000.0)
                    .put("ended", ended)
                    .put("st", meta.opt("st"));
            if (error != null) s.put("error", error);
            MainActivity.js("window.xpAudio && xpAudio(" + s + ")");
        } catch (Exception ignored) { }
    }

    @Override
    public MediaLibrarySession onGetSession(MediaSession.ControllerInfo controller) { return session; }

    /** What the car's screen can browse and play. */
    private final class Library implements MediaLibrarySession.Callback {
        @Override
        public ListenableFuture<LibraryResult<MediaItem>> onGetLibraryRoot(MediaLibrarySession s, MediaSession.ControllerInfo b, LibraryParams params) {
            return Futures.immediateFuture(LibraryResult.ofItem(CarLibrary.folder(CarLibrary.ROOT, "Onesie", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED), params));
        }
        @Override
        public ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> onGetChildren(MediaLibrarySession s, MediaSession.ControllerInfo b,
                                                                                    String parentId, int page, int pageSize, LibraryParams params) {
            SettableFuture<LibraryResult<ImmutableList<MediaItem>>> f = SettableFuture.create();
            new Thread(() -> {      // podcast episodes come from the internet: not on the main thread
                List<MediaItem> all = CarLibrary.children(AudioService.this, parentId);
                int from = Math.max(0, page) * Math.max(1, pageSize), to = Math.min(all.size(), from + Math.max(1, pageSize));
                f.set(LibraryResult.ofItemList(from >= all.size() ? ImmutableList.of() : ImmutableList.copyOf(all.subList(from, to)), params));
            }).start();
            return f;
        }
        @Override
        public ListenableFuture<LibraryResult<MediaItem>> onGetItem(MediaLibrarySession s, MediaSession.ControllerInfo b, String mediaId) {
            SettableFuture<LibraryResult<MediaItem>> f = SettableFuture.create();
            new Thread(() -> {
                MediaItem m = CarLibrary.find(AudioService.this, mediaId);
                f.set(m == null ? LibraryResult.ofError(SessionError.ERROR_BAD_VALUE) : LibraryResult.ofItem(m, null));
            }).start();
            return f;
        }
        /** The car asks to play items by name only: fill in their addresses. */
        @Override
        public ListenableFuture<List<MediaItem>> onAddMediaItems(MediaSession s, MediaSession.ControllerInfo c, List<MediaItem> items) {
            SettableFuture<List<MediaItem>> f = SettableFuture.create();
            new Thread(() -> {
                List<MediaItem> out = new ArrayList<>();
                for (MediaItem m : items) {
                    if (m.localConfiguration != null) { out.add(m); continue; }
                    MediaItem full = CarLibrary.find(AudioService.this, m.mediaId);
                    if (full != null) out.add(full);
                }
                f.set(out);
            }).start();
            return f;
        }
    }

    /** Swiped away from recent apps: keep playing if something is playing, otherwise finish. */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (exo == null || !exo.getPlayWhenReady() || exo.getMediaItemCount() == 0) stopSelf();
    }

    @Override
    public void onDestroy() {
        MAIN.removeCallbacks(tick);
        MAIN.removeCallbacks(idleStop);
        boolean wasActive = !url.isEmpty();
        if (session != null) { session.release(); session = null; }
        if (exo != null) { exo.release(); exo = null; }
        if (inst == this) inst = null;
        if (wasActive) MainActivity.js("window.xpAudio && xpAudio({active:false})");
        super.onDestroy();
    }
}
