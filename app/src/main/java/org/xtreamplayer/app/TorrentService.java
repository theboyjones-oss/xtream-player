package org.xtreamplayer.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.libtorrent4j.AddTorrentParams;
import org.libtorrent4j.AlertListener;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.Priority;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.TorrentStatus;
import org.libtorrent4j.alerts.AddTorrentAlert;
import org.libtorrent4j.alerts.Alert;
import org.libtorrent4j.alerts.AlertType;
import org.libtorrent4j.alerts.MetadataReceivedAlert;
import org.libtorrent4j.alerts.TorrentFinishedAlert;
import org.libtorrent4j.swig.session_handle;
import org.libtorrent4j.swig.torrent_flags_t;

import java.io.File;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Downloads audiobook torrents (magnet links or .torrent files) into Onesie's Audiobooks folder.
 * Only audio files, pictures and text are downloaded; anything else in a torrent is skipped.
 * Runs as a foreground service while something is downloading, then stops itself.
 */
public class TorrentService extends Service {
    static final String CH = "torrents";
    static final int NID = 4301;
    static final Pattern KEEP = Pattern.compile("(?i).*\\.(mp3|m4a|m4b|aac|ogg|oga|opus|flac|wav|wma|mka|jpe?g|png|webp|txt|nfo|pdf|cue)$");

    private static SessionManager sm;
    private static final Map<String, TorrentHandle> handles = new ConcurrentHashMap<>();
    private static Context app;
    private final Handler h = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wake;

    static File dir(Context c) {
        File base = c.getExternalFilesDir(null);
        if (base == null) base = c.getFilesDir();
        File d = new File(base, "Audiobooks");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("torrents", Context.MODE_PRIVATE); }

    private static JSONArray saved(Context c) {
        try { return new JSONArray(prefs(c).getString("list", "[]")); } catch (Exception e) { return new JSONArray(); }
    }

    private static void save(Context c, JSONArray a) { prefs(c).edit().putString("list", a.toString()).apply(); }

    private static JSONObject entry(Context c, String id) {
        JSONArray a = saved(c);
        for (int i = 0; i < a.length(); i++) if (id.equals(a.optJSONObject(i).optString("id"))) return a.optJSONObject(i);
        return null;
    }

    private static void update(Context c, String id, String key, Object v) {
        JSONArray a = saved(c);
        try {
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (id.equals(o.optString("id"))) { o.put(key, v); break; }
            }
        } catch (Exception ignored) { }
        save(c, a);
    }

    // ---------- session ----------

    private static synchronized void session(Context c) {
        if (sm != null) return;
        app = c.getApplicationContext();
        sm = new SessionManager();
        sm.addListener(new AlertListener() {
            @Override public int[] types() {
                return new int[]{AlertType.ADD_TORRENT.swig(), AlertType.METADATA_RECEIVED.swig(), AlertType.TORRENT_FINISHED.swig()};
            }
            @Override public void alert(Alert<?> a) {
                try {
                    if (a instanceof AddTorrentAlert) {
                        TorrentHandle th = ((AddTorrentAlert) a).handle();
                        if (!th.isValid()) return;
                        String id = th.infoHash().toHex();
                        handles.put(id, th);
                        if (th.torrentFile() != null) onlyAudio(th);
                        JSONObject e = entry(app, id);
                        if (e != null && (e.optBoolean("paused") || e.optBoolean("done"))) th.pause(); else th.resume();
                    } else if (a instanceof MetadataReceivedAlert) {
                        TorrentHandle th = ((MetadataReceivedAlert) a).handle();
                        onlyAudio(th);
                        update(app, th.infoHash().toHex(), "name", th.getName());
                    } else if (a instanceof TorrentFinishedAlert) {
                        TorrentHandle th = ((TorrentFinishedAlert) a).handle();
                        String id = th.infoHash().toHex();
                        JSONObject e = entry(app, id);
                        if (e != null && !e.optBoolean("done")) {
                            update(app, id, "done", true);
                            th.pause();                       // finished: stop using data and battery
                            Books.forget();
                            MainActivity.js("window.xpTorrentDone && xpTorrentDone(" + JSONObject.quote(th.getName()) + ")");
                        }
                    }
                } catch (Exception ignored) { }
            }
        });
        sm.start();
        JSONArray a = saved(c);
        for (int i = 0; i < a.length(); i++) addToSession(c, a.optJSONObject(i));
    }

    /** Skip everything that isn't audio, a picture or text (no videos, programs or other surprises). */
    private static void onlyAudio(TorrentHandle th) {
        TorrentInfo ti = th.torrentFile();
        if (ti == null) return;
        FileStorage fs = ti.files();
        int n = fs.numFiles();
        Priority[] p = new Priority[n];
        // the same recording in several formats (Internet Archive torrents): keep just the best one of each
        Map<String, Integer> best = new java.util.HashMap<>();
        for (int i = 0; i < n; i++) {
            String f = fs.filePath(i);
            if (!Books.AUDIO.matcher(f).matches()) continue;
            String key = f.toLowerCase(java.util.Locale.ROOT).replaceAll("\\.[a-z0-9]+$", "").replaceAll("_(64kb|128kb|vbr|32kb|16kb)$", "");
            Integer cur = best.get(key);
            if (cur == null || rank(f) < rank(fs.filePath(cur))) best.put(key, i);
        }
        Set<Integer> keepAudio = new HashSet<>(best.values());
        for (int i = 0; i < n; i++) {
            String f = fs.fileName(i), lf = f.toLowerCase(java.util.Locale.ROOT);
            boolean ok;
            if (Books.AUDIO.matcher(f).matches()) ok = keepAudio.contains(i);
            else ok = KEEP.matcher(f).matches() && !lf.contains("_spectrogram") && !lf.endsWith("_thumb.jpg") && !lf.startsWith("__ia_");
            p[i] = ok ? Priority.DEFAULT : Priority.IGNORE;
        }
        th.prioritizeFiles(p);
    }

    /** Lower is better: small, widely playable MP3s first. */
    private static int rank(String f) {
        String l = f.toLowerCase(java.util.Locale.ROOT);
        if (l.endsWith("_64kb.mp3")) return 0;
        if (l.endsWith(".mp3") && !l.endsWith("_vbr.mp3")) return 1;
        if (l.endsWith(".m4b")) return 2;
        if (l.endsWith(".m4a")) return 3;
        if (l.endsWith("_vbr.mp3")) return 4;
        if (l.endsWith(".opus") || l.endsWith(".ogg")) return 5;
        return 6;
    }

    private static void addToSession(Context c, JSONObject e) {
        try {
            File d = dir(c);
            if (!e.optString("b64").isEmpty()) {
                TorrentInfo ti = new TorrentInfo(Base64.decode(e.optString("b64"), Base64.DEFAULT));
                sm.download(ti, d, null, null, null, new torrent_flags_t());
            } else if (!e.optString("magnet").isEmpty()) {
                sm.download(e.optString("magnet"), d, new torrent_flags_t());
            }
        } catch (Exception ignored) { }
    }

    // ---------- called by the page (through MainActivity) ----------

    /** Add a magnet link or .torrent bytes; returns the torrent's id (info hash). */
    static synchronized String add(Context c, String magnet, byte[] torrent) throws Exception {
        JSONObject e = new JSONObject().put("added", System.currentTimeMillis());
        if (torrent != null) {
            TorrentInfo ti = new TorrentInfo(torrent);
            e.put("id", ti.infoHash().toHex()).put("name", ti.name()).put("b64", Base64.encodeToString(torrent, Base64.NO_WRAP));
        } else {
            if (magnet == null || !magnet.startsWith("magnet:")) throw new IllegalArgumentException("That isn't a magnet link");
            AddTorrentParams p = AddTorrentParams.parseMagnetUri(magnet);
            String name = p.getName();
            e.put("id", p.getInfoHashes().getBest().toHex()).put("name", name == null || name.isEmpty() ? "Getting details…" : name).put("magnet", magnet);
        }
        String id = e.getString("id");
        if (entry(c, id) == null) {
            JSONArray a = saved(c);
            a.put(e);
            save(c, a);
        } else {
            update(c, id, "paused", false);
            update(c, id, "done", false);
        }
        session(c);
        TorrentHandle th = handles.get(id);
        if (th != null && th.isValid()) th.resume(); else addToSession(c, entry(c, id));
        start(c);
        return id;
    }

    static JSONArray list(Context c) {
        JSONArray out = new JSONArray(), a = saved(c);
        boolean any = false;
        for (int i = 0; i < a.length(); i++) {
            JSONObject e = a.optJSONObject(i);
            try {
                JSONObject o = new JSONObject().put("id", e.optString("id")).put("name", e.optString("name"))
                        .put("done", e.optBoolean("done")).put("paused", e.optBoolean("paused"));
                TorrentHandle th = handles.get(e.optString("id"));
                if (th != null && th.isValid()) {
                    TorrentStatus s = th.status();
                    o.put("name", th.getName() == null || th.getName().isEmpty() ? e.optString("name") : th.getName())
                            .put("progress", e.optBoolean("done") ? 1.0 : s.progress())
                            .put("down", s.downloadRate()).put("peers", s.numPeers())
                            .put("size", s.totalWanted()).put("have", s.totalWantedDone())
                            .put("state", state(s.state()));
                } else o.put("progress", e.optBoolean("done") ? 1.0 : 0).put("state", "waiting");
                out.put(o);
            } catch (Exception ignored) { }
        }
        return out;
    }

    private static String state(TorrentStatus.State s) {
        switch (s) {
            case DOWNLOADING_METADATA: return "Getting details";
            case CHECKING_FILES: case CHECKING_RESUME_DATA: return "Checking";
            case DOWNLOADING: return "Downloading";
            case FINISHED: case SEEDING: return "Finished";
            default: return "Waiting";
        }
    }

    static void pause(Context c, String id, boolean pause) {
        update(c, id, "paused", pause);
        session(c);
        TorrentHandle th = handles.get(id);
        if (th != null && th.isValid()) { if (pause) th.pause(); else th.resume(); }
        if (!pause) start(c);
    }

    static void remove(Context c, String id, boolean deleteFiles) {
        JSONArray a = saved(c), keep = new JSONArray();
        for (int i = 0; i < a.length(); i++) if (!id.equals(a.optJSONObject(i).optString("id"))) keep.put(a.optJSONObject(i));
        save(c, keep);
        TorrentHandle th = handles.remove(id);
        if (sm != null && th != null && th.isValid()) {
            if (deleteFiles) sm.remove(th, session_handle.delete_files); else sm.remove(th);
        }
        Books.forget();
    }

    /** Top-level names of downloads that aren't finished: the audiobook list leaves these out. */
    static Set<String> busy(Context c) {
        Set<String> s = new HashSet<>();
        JSONArray a = saved(c);
        for (int i = 0; i < a.length(); i++) {
            JSONObject e = a.optJSONObject(i);
            if (e.optBoolean("done")) continue;
            TorrentHandle th = handles.get(e.optString("id"));
            String n = th != null && th.isValid() && th.getName() != null ? th.getName() : e.optString("name");
            if (n != null && !n.isEmpty()) s.add(n);
        }
        return s;
    }

    /** Called when the app opens: carry on with unfinished downloads. */
    static void resumeAll(Context c) {
        JSONArray a = saved(c);
        for (int i = 0; i < a.length(); i++) {
            JSONObject e = a.optJSONObject(i);
            if (!e.optBoolean("done") && !e.optBoolean("paused")) { session(c); start(c); return; }
        }
    }

    private static boolean active(Context c) {
        JSONArray a = saved(c);
        for (int i = 0; i < a.length(); i++) {
            JSONObject e = a.optJSONObject(i);
            if (!e.optBoolean("done") && !e.optBoolean("paused")) return true;
        }
        return false;
    }

    private static void start(Context c) {
        Intent i = new Intent(c, TorrentService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (Exception ignored) { }
    }

    // ---------- the service: a notification while downloading ----------

    @SuppressWarnings("deprecation")
    private Notification note(String text, int pct) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return b.setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("Onesie · downloading audiobooks")
                .setContentText(text).setOngoing(true).setOnlyAlertOnce(true)
                .setProgress(100, Math.max(0, Math.min(100, pct)), pct < 0)
                .setContentIntent(PendingIntent.getActivity(this, 1, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(CH, "Audiobook downloads", NotificationManager.IMPORTANCE_LOW));
        }
        Notification n = note("Starting…", -1);
        if (Build.VERSION.SDK_INT >= 34) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(NID, n);
        if (wake == null) {
            wake = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Onesie:torrents");
            wake.setReferenceCounted(false);
            wake.acquire(6 * 60 * 60 * 1000L);
        }
        session(this);
        h.removeCallbacksAndMessages(null);
        h.post(tick);
        return START_STICKY;
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!active(TorrentService.this)) { stopSelf(); return; }
            long size = 0, have = 0, rate = 0;
            int n = 0;
            for (Map.Entry<String, TorrentHandle> e : handles.entrySet()) {
                JSONObject en = entry(TorrentService.this, e.getKey());
                if (en == null || en.optBoolean("done") || en.optBoolean("paused") || !e.getValue().isValid()) continue;
                TorrentStatus s = e.getValue().status();
                size += s.totalWanted(); have += s.totalWantedDone(); rate += s.downloadRate(); n++;
            }
            int pct = size > 0 ? (int) (have * 100 / size) : -1;
            String text = n == 0 ? "Getting ready…" : (n == 1 ? "1 audiobook" : n + " audiobooks") + (pct >= 0 ? " · " + pct + "%" : "") + " · " + (rate / 1024) + " KB/s";
            try { getSystemService(NotificationManager.class).notify(NID, note(text, pct)); } catch (Exception ignored) { }
            h.postDelayed(this, 2000);
        }
    };

    @Override
    public void onDestroy() {
        h.removeCallbacksAndMessages(null);
        if (wake != null && wake.isHeld()) wake.release();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
