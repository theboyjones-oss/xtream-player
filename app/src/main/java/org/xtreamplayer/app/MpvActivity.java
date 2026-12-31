package org.xtreamplayer.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Iterator;

import dev.jdtech.mpv.MPVLib;

/**
 * Second native player, built on mpv (libmpv + FFmpeg). It plays almost any container, codec,
 * subtitle style or HDR format. Onesie opens it when ExoPlayer can't play something, or for
 * everything when Settings → Player engine says so. Reports back to the page exactly like
 * PlayerActivity (progress, stop, next, zap, error).
 */
public class MpvActivity extends Activity implements SurfaceHolder.Callback {

    /** True once libmpv's native code loaded on this device. */
    static boolean available(Context c) {
        try { Class.forName("dev.jdtech.mpv.MPVLib"); return true; } catch (Throwable t) { return false; }
    }

    private MPVLib mpv;
    private SurfaceView surface;
    private LinearLayout controls, topBar;
    private TextView titleView, subView, timeView, osdView;
    private SeekBar seek;
    private Button playBtn, skipBtn, nextBtn;
    private JSONObject item;
    private String key = "", pendingUrl;
    private boolean live, reported, nextShown, surfaceReady, userSeeking, introDone, introAuto, loaded;
    private long introS = -1, introE = -1;
    private int retries;
    private volatile double pos, dur;
    private float matchedFps = 0;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable hideControls = () -> showControls(false);

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        surface = new SurfaceView(this);
        surface.getHolder().addCallback(this);
        root.addView(surface, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // title at the top, shown with the controls
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.VERTICAL);
        topBar.setPadding(dp(32), dp(22), dp(32), dp(30));
        topBar.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xCC000000, 0x00000000}));
        titleView = text(22, Color.WHITE, true);
        subView = text(15, 0xFFCBD5E1, false);
        topBar.addView(titleView);
        topBar.addView(subView);
        root.addView(topBar, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // controls at the bottom: progress, time, buttons
        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(32), dp(36), dp(32), dp(24));
        controls.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, new int[]{0xE6000000, 0x00000000}));
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        seek = new SeekBar(this);
        seek.setFocusable(false);
        seek.setMax(1000);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) { if (fromUser && dur > 0) timeView.setText(fmt(p / 1000.0 * dur) + " / " + fmt(dur)); }
            @Override public void onStartTrackingTouch(SeekBar s) { userSeeking = true; h.removeCallbacks(hideControls); }
            @Override public void onStopTrackingTouch(SeekBar s) {
                userSeeking = false;
                if (mpv != null && dur > 0) mpv.command(new String[]{"seek", String.valueOf(s.getProgress() / 1000.0 * dur), "absolute"});
                h.postDelayed(hideControls, 4000);
            }
        });
        timeView = text(14, 0xFFCBD5E1, false);
        timeView.setPadding(dp(12), 0, 0, 0);
        bar.addView(seek, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(timeView);
        controls.addView(bar);
        LinearLayout btns = new LinearLayout(this);
        btns.setGravity(Gravity.CENTER_HORIZONTAL);
        btns.setPadding(0, dp(10), 0, 0);
        Button back10 = pill("⏪ 10s", false);
        back10.setOnClickListener(v -> seekBy(-10));
        playBtn = pill("⏸ Pause", false);
        playBtn.setOnClickListener(v -> togglePause());
        Button fwd30 = pill("30s ⏩", false);
        fwd30.setOnClickListener(v -> seekBy(30));
        Button audio = pill("🔊 Audio", false);
        audio.setOnClickListener(v -> trackMenu("audio"));
        Button subs = pill("Subtitles", false);
        subs.setOnClickListener(v -> trackMenu("sub"));
        btns.addView(back10); btns.addView(playBtn); btns.addView(fwd30); btns.addView(audio); btns.addView(subs);
        controls.addView(btns);
        root.addView(controls, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        // short messages (track names, "Buffering…")
        osdView = text(16, Color.WHITE, true);
        GradientDrawable ob = new GradientDrawable();
        ob.setColor(0xCC0B0F17);
        ob.setCornerRadius(dp(10));
        osdView.setBackground(ob);
        osdView.setPadding(dp(16), dp(8), dp(16), dp(8));
        osdView.setVisibility(View.GONE);
        FrameLayout.LayoutParams ol = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        ol.setMargins(0, dp(28), dp(32), 0);
        root.addView(osdView, ol);

        // skip intro / next episode
        skipBtn = pill("Skip intro ⏭", true);
        skipBtn.setOnClickListener(v -> skipIntro());
        nextBtn = pill("Next episode ▶", true);
        nextBtn.setOnClickListener(v -> finishWith("next"));
        LinearLayout extra = new LinearLayout(this);
        extra.addView(skipBtn);
        extra.addView(nextBtn);
        FrameLayout.LayoutParams el = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END);
        el.setMargins(0, 0, dp(40), dp(140));
        root.addView(extra, el);
        setContentView(root);

        surface.setOnClickListener(v -> showControls(controls.getVisibility() != View.VISIBLE));
        if (!startMpv()) {
            Toast.makeText(this, "MPV couldn't start on this device", Toast.LENGTH_LONG).show();
            finishWith("error:MPV_INIT");
            return;
        }
        load(getIntent());
        h.postDelayed(tick, 1000);
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        report("switch");
        load(i);
    }

    // ---------- mpv ----------

    /** "gpu" (pictures drawn by mpv, so subtitles show) or "mediacodec_embed" (the TV chip shows the picture itself:
     *  HDR stays HDR and it's the smoothest, but mpv can't draw subtitles on top). Settings → Picture. */
    private String vout = "gpu";

    private boolean startMpv() {
        try {
            mpv = MPVLib.create(this);
            if (mpv == null) return false;
            JSONObject first = null;
            try { first = new JSONObject(getIntent().getStringExtra("item")); } catch (Exception ignored) { }
            boolean live = first != null && first.optBoolean("live");
            boolean direct = first != null && first.optBoolean("direct");
            String pass = first == null ? "" : first.optString("passthrough", "");
            vout = direct ? "mediacodec_embed" : "gpu";
            mpv.requestLogMessages("warn");          // verbose logs would include provider addresses
            opt("profile", "fast");                   // light on TV GPUs
            opt("vo", vout);
            opt("gpu-context", "android");
            opt("opengl-es", "yes");
            // hardware decoding (software when the chip can't); "direct" hands the frames straight to the screen
            opt("hwdec", direct ? "mediacodec" : "mediacodec-copy");
            opt("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1");
            opt("ao", "audiotrack,opensles");
            // Dolby / DTS / TrueHD / Atmos sent untouched to a soundbar or amplifier (Settings → Surround sound)
            if (!pass.isEmpty()) opt("audio-spdif", pass);
            opt("tls-verify", "no");
            opt("cache", "yes");
            // films and Debrid files: a long read-ahead so big 4K files don't stutter; live TV: a short one
            opt("demuxer-max-bytes", live ? "64MiB" : "192MiB");
            opt("demuxer-max-back-bytes", live ? "32MiB" : "64MiB");
            if (!live) { opt("cache-secs", "300"); opt("demuxer-readahead-secs", "60"); }
            opt("video-sync", "audio");
            // awkward streams: reconnect when a connection drops, RTSP over TCP, look further into odd files before giving up
            opt("stream-lavf-o", "reconnect=1,reconnect_streamed=1,reconnect_delay_max=5");
            opt("rtsp-transport", "tcp");
            opt("demuxer-lavf-probesize", "10000000");
            opt("demuxer-lavf-analyzeduration", "5");
            opt("hls-bitrate", "max");
            opt("input-default-bindings", "no");
            opt("force-window", "no");
            opt("keep-open", "no");
            opt("idle", "yes");
            opt("network-timeout", "30");
            opt("sub-scale-with-window", "yes");
            mpv.init();
            mpv.addObserver(new MPVLib.EventObserver() {
                @Override public void event(int id) { h.post(() -> onEvent(id)); }
                @Override public void eventEndFile(int reason, int error) { h.post(() -> onEndFile(reason, error)); }
                @Override public void eventProperty(String p) { }
                @Override public void eventProperty(String p, long v) { }
                @Override public void eventProperty(String p, double v) {
                    if ("time-pos".equals(p)) pos = v; else if ("duration".equals(p)) dur = v;
                }
                @Override public void eventProperty(String p, boolean v) {
                    if ("pause".equals(p)) h.post(() -> playBtn.setText(v ? "▶ Play" : "⏸ Pause"));
                    else if ("paused-for-cache".equals(p)) h.post(() -> osd(v ? "Buffering…" : null));
                }
                @Override public void eventProperty(String p, String v) { }
            });
            mpv.observeProperty("time-pos", 5);
            mpv.observeProperty("duration", 5);
            mpv.observeProperty("pause", 3);
            mpv.observeProperty("paused-for-cache", 3);
            return true;
        } catch (Throwable t) {
            mpv = null;
            return false;
        }
    }

    private void opt(String k, String v) { if (mpv != null) mpv.setOptionString(k, v); }

    private void load(Intent i) {
        try { item = new JSONObject(i.getStringExtra("item")); } catch (Exception e) { finish(); return; }
        key = item.optString("key", "");
        live = item.optBoolean("live", false);
        reported = false; nextShown = false; introDone = false; loaded = false; retries = 0; pos = 0; dur = 0;
        titleView.setText(item.optString("title", ""));
        subView.setText(item.optString("sub", "") + (item.optBoolean("fromExo") ? "  ·  MPV player" : ""));
        JSONObject intro = item.optJSONObject("intro");
        introS = intro == null ? -1 : intro.optLong("s", -1);
        introE = intro == null ? -1 : intro.optLong("e", -1);
        introAuto = intro != null && intro.optBoolean("auto", false);
        skipBtn.setVisibility(View.GONE);
        nextBtn.setVisibility(View.GONE);
        nextBtn.setText(item.optString("next", "").isEmpty() ? "Next episode ▶" : "Next: " + item.optString("next") + " ▶");
        seek.setVisibility(live ? View.GONE : View.VISIBLE);

        // headers and language
        StringBuilder hdr = new StringBuilder();
        JSONObject hj = item.optJSONObject("headers");
        if (hj != null) for (Iterator<String> it = hj.keys(); it.hasNext(); ) {
            String k = it.next();
            if (hdr.length() > 0) hdr.append(',');
            hdr.append(k).append(": ").append(hj.optString(k).replace(",", "\\,"));
        }
        mpv.setPropertyString("http-header-fields", hdr.toString());
        mpv.setPropertyString("user-agent", item.optString("ua", MainActivity.PROVIDER_UA));
        String lang = item.optString("lang", "en");
        mpv.setPropertyString("alang", lang + ",eng,en");
        mpv.setPropertyString("slang", lang + ",eng,en");
        mpv.setPropertyString("sid", item.optBoolean("subsOn", false) ? "auto" : "no");
        long start = live ? 0 : item.optLong("start", 0);
        mpv.setPropertyString("start", start > 0 ? String.valueOf(start) : "none");

        String url = item.optString("url");
        if (!item.optString("recId").isEmpty()) {
            java.io.File f = Recorder.get(this).fileFor(item.optString("recId"));
            if (f != null) url = f.getAbsolutePath();
        }
        if (!item.optString("dlId").isEmpty()) {
            try { java.io.File f = NativeExtras.fileFor(this, Long.parseLong(item.optString("dlId"))); if (f != null) url = f.getAbsolutePath(); } catch (Exception ignored) { }
        }
        if (surfaceReady) play(url); else pendingUrl = url;
        showControls(true);
    }

    private void play(String url) {
        mpv.command(new String[]{"loadfile", url, "replace"});
    }

    private void onEvent(int id) {
        if (id == 8) {                 // file loaded
            loaded = true; retries = 0;
            addSubtitles();
            h.postDelayed(this::matchFrameRate, 1500);
        }
    }

    private void addSubtitles() {
        JSONArray subs = item.optJSONArray("subs");
        if (subs == null) return;
        for (int k = 0; k < subs.length() && k < 12; k++) {
            JSONObject s = subs.optJSONObject(k);
            if (s == null || s.optString("url").isEmpty()) continue;
            mpv.command(new String[]{"sub-add", s.optString("url"), s.optBoolean("on", false) ? "select" : "auto",
                    s.optString("label", s.optString("lang", "Subtitles")), s.optString("lang", "und")});
        }
    }

    private void onEndFile(int reason, int error) {
        if (isFinishing()) return;
        if (reason == 0) {             // reached the end
            finishWith(live ? "ended" : (item.optString("next", "").isEmpty() ? "ended" : "next"));
        } else if (reason == 4) {      // error
            if (live && retries < 30) {
                if (retries == 0) PlayerActivity.log("info", "MPV", "Stream dropped (error " + error + "): reconnecting");
                retries++;
                osd("Reconnecting…");
                h.postDelayed(() -> { if (mpv != null && !isFinishing()) play(item.optString("url")); }, Math.min(5000, 800L * retries));
            } else if (!live && loaded && retries < 2) {
                retries++;
                double at = pos;
                h.postDelayed(() -> { if (mpv != null) { mpv.setPropertyString("start", String.valueOf((long) at)); play(item.optString("url")); } }, 1200);
            } else {
                Toast.makeText(this, "MPV can't play this either (error " + error + ")", Toast.LENGTH_LONG).show();
                PlayerActivity.log("error", "MPV", "Couldn't play (error " + error + ")");
                finishWith("error:MPV_" + error);
            }
        }
    }

    // ---------- surface ----------

    @Override public void surfaceCreated(SurfaceHolder holder) {
        if (mpv == null) return;
        mpv.attachSurface(holder.getSurface());
        mpv.setOptionString("force-window", "yes");
        surfaceReady = true;
        if (pendingUrl != null) { play(pendingUrl); pendingUrl = null; }
        else mpv.setPropertyString("vo", vout);
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int hgt) {
        if (mpv != null) mpv.setPropertyString("android-surface-size", w + "x" + hgt);
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        if (mpv == null) return;
        mpv.setPropertyString("vo", "null");
        mpv.setOptionString("force-window", "no");
        mpv.detachSurface();
    }

    // ---------- controls ----------

    private void togglePause() { if (mpv != null) mpv.command(new String[]{"cycle", "pause"}); showControls(true); }

    private void seekBy(int s) {
        if (mpv == null || live) return;
        mpv.command(new String[]{"seek", String.valueOf(s), "relative"});
        showControls(true);
    }

    /** Pick a soundtrack or subtitle from a list (language, title, sound format, channels). */
    private void trackMenu(String type) {
        if (mpv == null) return;
        Integer count = mpv.getPropertyInt("track-list/count");
        java.util.List<String> ids = new java.util.ArrayList<>(), names = new java.util.ArrayList<>();
        int sel = -1;
        if ("sub".equals(type)) { ids.add("no"); names.add("Off"); }
        for (int i = 0; count != null && i < count; i++) {
            String b = "track-list/" + i + "/";
            if (!type.equals(mpv.getPropertyString(b + "type"))) continue;
            Integer id = mpv.getPropertyInt(b + "id");
            if (id == null) continue;
            String lang = mpv.getPropertyString(b + "lang"), title = mpv.getPropertyString(b + "title"), codec = mpv.getPropertyString(b + "codec");
            Integer ch = mpv.getPropertyInt(b + "demux-channel-count");
            StringBuilder s = new StringBuilder();
            String ln = lang == null ? null : new java.util.Locale(lang).getDisplayLanguage(java.util.Locale.UK);
            if (title != null && !title.isEmpty()) { s.append(title); if (ln != null && !title.toLowerCase(java.util.Locale.ROOT).contains(ln.toLowerCase(java.util.Locale.ROOT))) s.append(" (").append(ln).append(")"); }
            else s.append(ln != null ? ln : ("audio".equals(type) ? "Soundtrack " : "Subtitles ") + id);
            if (codec != null) s.append(" · ").append(codecName(codec));
            if (ch != null && ch > 0) s.append(ch == 6 ? " 5.1" : ch == 8 ? " 7.1" : ch == 2 ? " stereo" : " " + ch + "ch");
            ids.add(String.valueOf(id)); names.add(s.toString());
            Boolean on = mpv.getPropertyBoolean(b + "selected");
            if (on != null && on) sel = ids.size() - 1;
        }
        if ("sub".equals(type) && sel < 0) sel = 0;
        if (ids.size() <= ("sub".equals(type) ? 1 : 0)) { osd("audio".equals(type) ? "Only one soundtrack" : "No subtitles in this video"); return; }
        h.removeCallbacks(hideControls);
        String prop = "audio".equals(type) ? "aid" : "sid";
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("audio".equals(type) ? "Soundtrack" : "Subtitles")
                .setSingleChoiceItems(names.toArray(new String[0]), sel, (d, k) -> { mpv.setPropertyString(prop, ids.get(k)); d.dismiss(); })
                .setOnDismissListener(d -> showControls(true))
                .show();
    }

    private static String codecName(String c) {
        switch (c) {
            case "eac3": return "Dolby Digital Plus";
            case "ac3": return "Dolby Digital";
            case "truehd": return "Dolby TrueHD";
            case "dts": return "DTS";
            case "aac": return "AAC";
            case "opus": return "Opus";
            case "flac": return "FLAC";
            case "mp3": return "MP3";
            case "subrip": return "SRT";
            case "ass": return "styled (ASS)";
            case "hdmv_pgs_subtitle": return "PGS";
            default: return c.toUpperCase(java.util.Locale.ROOT);
        }
    }

    private void cycle(String prop, String label) {
        if (mpv == null) return;
        mpv.command(new String[]{"cycle", prop});
        h.postDelayed(() -> {
            String kind = "aid".equals(prop) ? "audio" : "sub";
            String id = mpv.getPropertyString(prop);
            if (id == null || "no".equals(id)) { osd(label + ": off"); return; }
            String lang = mpv.getPropertyString("current-tracks/" + kind + "/lang");
            String title = mpv.getPropertyString("current-tracks/" + kind + "/title");
            String codec = mpv.getPropertyString("current-tracks/" + kind + "/codec");
            StringBuilder s = new StringBuilder(label).append(": ");
            s.append(lang != null ? lang : "track " + id);
            if (title != null && !title.isEmpty()) s.append(" · ").append(title);
            else if (codec != null) s.append(" · ").append(codec.toUpperCase(java.util.Locale.ROOT));
            osd(s.toString());
        }, 250);
        showControls(true);
    }

    private void osd(String msg) {
        h.removeCallbacks(osdHide);
        if (msg == null) { osdView.setVisibility(View.GONE); return; }
        osdView.setText(msg);
        osdView.setVisibility(View.VISIBLE);
        if (!msg.endsWith("…")) h.postDelayed(osdHide, 2500);
    }
    private final Runnable osdHide = () -> osdView.setVisibility(View.GONE);

    private void showControls(boolean on) {
        h.removeCallbacks(hideControls);
        controls.setVisibility(on ? View.VISIBLE : View.GONE);
        topBar.setVisibility(on ? View.VISIBLE : View.GONE);
        if (on) {
            if (getCurrentFocus() == null || !(getCurrentFocus() instanceof Button)) playBtn.requestFocus();
            h.postDelayed(hideControls, 4000);
        } else surface.requestFocus();
    }

    private void skipIntro() {
        if (mpv != null && introE > 0) mpv.command(new String[]{"seek", String.valueOf(introE), "absolute"});
        skipBtn.setVisibility(View.GONE);
    }

    private final Runnable tick = new Runnable() {
        int n = 0;
        @Override public void run() {
            if (mpv != null) {
                if (!userSeeking && dur > 0) { seek.setProgress((int) (pos / dur * 1000)); }
                timeView.setText(live ? "LIVE" : fmt(pos) + (dur > 0 ? " / " + fmt(dur) : ""));
                boolean inIntro = introS >= 0 && introE > introS && pos >= introS && pos < introE - 1;
                if (inIntro && introAuto && !introDone) { introDone = true; skipIntro(); }
                else if (inIntro && skipBtn.getVisibility() != View.VISIBLE) { skipBtn.setVisibility(View.VISIBLE); skipBtn.requestFocus(); }
                else if (!inIntro && skipBtn.getVisibility() == View.VISIBLE) skipBtn.setVisibility(View.GONE);
                if (!live && !item.optString("next", "").isEmpty() && dur > 0 && dur - pos < 40 && !nextShown) {
                    nextShown = true; nextBtn.setVisibility(View.VISIBLE); nextBtn.requestFocus();
                }
                if (++n % 15 == 0) progress();
            }
            h.postDelayed(this, 1000);
        }
    };

    /** Switch the TV to the video's frame rate (24p films look smoother), if the display supports it. */
    private void matchFrameRate() {
        if (mpv == null || !item.optBoolean("matchFps", true) || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        Double fps = mpv.getPropertyDouble("container-fps");
        if (fps == null || fps <= 0 || Math.abs(fps - matchedFps) < 0.01) return;
        matchedFps = fps.floatValue();
        Display d = getWindowManager().getDefaultDisplay();
        Display.Mode cur = d.getMode(), best = null;
        for (Display.Mode m : d.getSupportedModes()) {
            if (m.getPhysicalWidth() != cur.getPhysicalWidth() || m.getPhysicalHeight() != cur.getPhysicalHeight()) continue;
            float r = m.getRefreshRate();
            for (int mult = 1; mult <= 3; mult++)
                if (Math.abs(r - matchedFps * mult) < 0.05f && (best == null || r < best.getRefreshRate())) best = m;
        }
        if (best != null && best.getModeId() != cur.getModeId()) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredDisplayModeId = best.getModeId();
            getWindow().setAttributes(lp);
        }
    }

    // ---------- reporting to the page ----------

    private void progress() {
        if (mpv == null || live) return;
        MainActivity.js("window.xpNative && xpNative('progress'," + JSONObject.quote(key) + "," + (long) pos + "," + (long) Math.max(0, dur) + ")");
    }

    private void report(String how) {
        if (reported) return;
        reported = true;
        MainActivity.js("window.xpNative && xpNative(" + JSONObject.quote(how) + "," + JSONObject.quote(key) + "," + (long) pos + "," + (long) Math.max(0, dur) + ")");
    }

    private void finishWith(String how) { report(how); finish(); }

    // ---------- keys ----------

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        boolean shown = controls.getVisibility() == View.VISIBLE;
        boolean extras = skipBtn.getVisibility() == View.VISIBLE || nextBtn.getVisibility() == View.VISIBLE;
        if (k == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || k == KeyEvent.KEYCODE_MEDIA_PLAY || k == KeyEvent.KEYCODE_MEDIA_PAUSE) {
            if (down) togglePause();
            return true;
        }
        if (k == KeyEvent.KEYCODE_MEDIA_REWIND) { if (down) seekBy(-10); return true; }
        if (k == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) { if (down) seekBy(30); return true; }
        if (k == KeyEvent.KEYCODE_BACK) {
            if (!down) return true;
            if (shown) { showControls(false); return true; }
            finishWith("stop");
            return true;
        }
        if (down && !shown && !extras) {
            if (live && (k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_CHANNEL_UP)) { report("zap:1"); reported = false; return true; }
            if (live && (k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_CHANNEL_DOWN)) { report("zap:-1"); reported = false; return true; }
            if (!live && k == KeyEvent.KEYCODE_DPAD_LEFT) { seekBy(-10); return true; }
            if (!live && k == KeyEvent.KEYCODE_DPAD_RIGHT) { seekBy(30); return true; }
            if (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER) { showControls(true); return true; }
            if (k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_MENU) { showControls(true); return true; }
        }
        if (shown && down) { h.removeCallbacks(hideControls); h.postDelayed(hideControls, 4000); }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getAction() == MotionEvent.ACTION_UP) showControls(controls.getVisibility() != View.VISIBLE);
        return true;
    }

    @Override
    public void onBackPressed() { finishWith("stop"); }

    @Override
    protected void onResume() { super.onResume(); NativeExtras.top = this; }

    @Override
    protected void onStop() {
        super.onStop();
        if (mpv != null) mpv.setPropertyBoolean("pause", true);
        if (isFinishing()) report("stop");
        else progress();
    }

    @Override
    protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        report("stop");
        if (mpv != null) {
            try { mpv.destroy(); } catch (Throwable ignored) { }
            mpv = null;
        }
        super.onDestroy();
    }

    // ---------- small helpers ----------

    private TextView text(int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setTextColor(color);
        t.setTextSize(sp);
        if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        return t;
    }

    private Button pill(String label, boolean hidden) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(hidden ? 0xE63B82F6 : 0x33FFFFFF);
        bg.setCornerRadius(dp(10));
        b.setBackground(bg);
        b.setPadding(dp(20), dp(10), dp(20), dp(10));
        if (hidden) b.setVisibility(View.GONE);
        b.setFocusable(true);
        b.setOnFocusChangeListener((v, f) -> {
            v.setScaleX(f ? 1.08f : 1f); v.setScaleY(f ? 1.08f : 1f);
            if (!hidden) ((GradientDrawable) v.getBackground()).setColor(f ? 0xE63B82F6 : 0x33FFFFFF);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(8), 0, dp(8), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private static String fmt(double s) {
        long t = (long) Math.max(0, s), hh = t / 3600, mm = t % 3600 / 60, ss = t % 60;
        return hh > 0 ? String.format(java.util.Locale.UK, "%d:%02d:%02d", hh, mm, ss) : String.format(java.util.Locale.UK, "%d:%02d", mm, ss);
    }

}
