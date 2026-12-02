package org.xtreamplayer.app;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.app.AlertDialog;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.widget.Toast;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONObject;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Locale;

/**
 * Spotify's web player (and, through YouTubeActivity, YouTube) inside PanGaze.
 *
 * Sized for the device it runs on: the page is told the screen's real width (its own phone layout on a phone,
 * the full layout on a tablet or TV) instead of a shrunk-down computer page, and it re-fits when the screen
 * turns. It looks to Spotify like Chrome for Android, which Spotify supports. Sign-ins are kept between visits.
 * Keeps playing in the background (WebAppService); earphone, lock-screen and notification buttons control it.
 */
public class WebAppActivity extends Activity {

    static final String URL = "https://open.spotify.com/";
    static final String YT_URL = "https://m.youtube.com/";
    static WebAppActivity current;
    private View custom;                      // a video in full screen
    private WebChromeClient.CustomViewCallback customCb;

    /** Which site this screen shows; YouTubeActivity says "youtube". */
    String site() { return "spotify"; }
    boolean yt() { return "youtube".equals(site()); }
    String siteName() { return yt() ? "YouTube" : "Spotify"; }
    /** YouTube: its phone site on a phone, its full site on a tablet or TV (both laid out at the screen's real width). */
    String home() { return yt() ? (big() ? "https://www.youtube.com/?app=desktop" : "https://m.youtube.com/?app=m") : URL; }
    boolean big() {
        Configuration c = getResources().getConfiguration();
        return c.smallestScreenWidthDp >= 600 || (c.uiMode & Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION;
    }
    private WebView web;
    private FrameLayout root;                 // the site (and its loading cover)
    private FrameLayout outer;                // bar + site; a full-screen video goes on top of everything
    private LinearLayout col;
    private LinearLayout bar;                 // "‹ PanGaze" … site name … "✕"
    private LinearLayout cover;               // "Loading Spotify…" / "Couldn't load Spotify"
    private TextView coverText;
    private ProgressBar spinner;
    private Button retry;
    private boolean failed;
    private final Handler h = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (current != null && current != this) current.finishAndRemoveTask();   // one of Spotify / YouTube at a time
        current = this;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        outer = new FrameLayout(this);
        outer.setBackgroundColor(Color.BLACK);
        outer.setFitsSystemWindows(true);          // stays clear of the status and navigation bars
        col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        outer.addView(col, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        buildBar();
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        col.addView(root, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        buildCover();
        setContentView(outer);

        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setSupportMultipleWindows(false);
        // the page's own "width=device-width" decides the layout: the real screen width, no shrinking or zooming
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(false);
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        ws.setTextZoom(100);
        ws.setUserAgentString(userAgent(ws.getUserAgentString()));
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        if (Build.VERSION.SDK_INT >= 26) web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);

        if (yt()) startAdBlock();
        signinJs = asset("signin.js");
        web.addJavascriptInterface(new VaultBridge(), "PGVault");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return yt() && isAd(r.getUrl()) ? EMPTY() : null;
            }
            @Override
            public void onPageStarted(WebView v, String url, android.graphics.Bitmap icon) {
                if (yt() && adJs != null && !docStart) v.evaluateJavascript(adJs, null);   // older WebView: as early as it can
            }
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                String s = r.getUrl().getScheme();
                // stay on the web version: ignore "open the app" links (intent:, spotify:, vnd.youtube:)
                return !("http".equals(s) || "https".equals(s));
            }
            @Override
            public void onPageFinished(WebView v, String url) {
                if (signinJs != null) v.evaluateJavascript(signinJs, null);
                if (pendingFill != null) { JSONObject c = pendingFill; pendingFill = null; h.postDelayed(() -> fill(c), 900); }
                if (!failed) h.postDelayed(() -> { if (!failed) showCover(null); }, 400); }
            @Override
            public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (r.isForMainFrame()) { failed = true; showCover("Couldn't load " + siteName() + ". Check the internet connection and try again."); }
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest req) {
                // Spotify needs protected-media (Widevine) to play music; nothing else is allowed
                for (String r : req.getResources())
                    if (!PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(r)) { req.deny(); return; }
                req.grant(req.getResources());
            }
            @Override
            public void onProgressChanged(WebView v, int p) { if (p >= 100 && !failed) showCover(null); }
            // a video's full-screen button: fills the screen (landscape on a phone)
            @Override
            public void onShowCustomView(View v, CustomViewCallback cb) {
                if (custom != null) { cb.onCustomViewHidden(); return; }
                custom = v; customCb = cb;
                outer.setFitsSystemWindows(false);
                outer.addView(v, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                col.setVisibility(View.GONE);
                getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
                if (getResources().getConfiguration().smallestScreenWidthDp < 600)
                    setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            }
            @Override
            public void onHideCustomView() { exitFullScreen(); }
        });

        if (b != null) { web.restoreState(b); showCover(null); }
        else load();
        WebAppService.start(this, siteName());
        h.postDelayed(poll, 2000);
    }

    /** Chrome for Android (which Spotify supports) rather than "an app's web view" (which it may refuse).
     *  Phones say "Mobile" and get Spotify's phone layout; tablets and TVs don't, and get the full layout at their own size. */
    private String userAgent(String ua) {
        String chrome = ua.replaceAll(".*Chrome/([0-9.]+).*", "$1");
        if (!chrome.matches("[0-9.]+")) chrome = "131.0.0.0";
        boolean big = big();
        return "Mozilla/5.0 (Linux; Android " + Build.VERSION.RELEASE + "; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + chrome
                + (big ? " Safari/537.36" : " Mobile Safari/537.36");
    }

    /* ---------- saved sign-ins (this device only: see Vault) ---------- */
    private String signinJs;
    private JSONObject pendingFill;          // details to type in once the sign-in page has loaded
    private boolean asking;

    private String asset(String name) {
        try (InputStream in = getAssets().open(name)) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        } catch (Exception e) { return null; }
    }

    /** "spotify.com" from "accounts.spotify.com": details are only ever typed into the site they were saved on. */
    private static String domain(String url) {
        try {
            String h = android.net.Uri.parse(url).getHost();
            if (h == null) return "";
            String[] p = h.toLowerCase(Locale.ROOT).split("\\.");
            return p.length < 2 ? h : p[p.length - 2] + "." + p[p.length - 1];
        } catch (Exception e) { return ""; }
    }

    /** What the page can call: only "here are details the person just signed in with". It can't read anything back. */
    private final class VaultBridge {
        @JavascriptInterface
        public void offer(String user, String pass) {
            if (user == null || pass == null || user.isEmpty() || pass.isEmpty() || user.length() > 200 || pass.length() > 200) return;
            runOnUiThread(() -> offerSave(user, pass));
        }
    }

    /** After a sign-in: if it worked (the password box has gone), offer to save the details on this device. */
    private void offerSave(String user, String pass) {
        if (web == null || asking || !Vault.enabled(this)) return;
        final String url = web.getUrl() == null ? home() : web.getUrl();
        JSONObject had = Vault.get(this, site());
        if (had != null && user.equals(had.optString("user")) && pass.equals(had.optString("pass"))) return;
        asking = true;
        h.postDelayed(() -> {
            if (web == null) { asking = false; return; }
            web.evaluateJavascript("[].slice.call(document.querySelectorAll('input[type=password]')).some(function(i){return i.offsetParent!==null&&i.value})", r -> {
                if ("true".equals(r) && domain(String.valueOf(web.getUrl())).equals(domain(url))) { asking = false; return; }   // still on the sign-in page: it didn't work
                new AlertDialog.Builder(this)
                        .setTitle(had == null ? "Save your " + siteName() + " sign-in?" : "Update your saved " + siteName() + " sign-in?")
                        .setMessage("PanGaze can keep " + user + " and the password on this device only: encrypted, never in the cloud and never synced. "
                                + "Next time, press 🔑 at the top to sign in.")
                        .setPositiveButton("Save", (d, w) -> {
                            boolean ok = Vault.save(this, site(), user, pass, url);
                            Toast.makeText(this, ok ? "Saved on this device" : "Couldn't save it", Toast.LENGTH_SHORT).show();
                        })
                        .setNegativeButton("Not now", null)
                        .setOnDismissListener(d -> asking = false)
                        .show();
            });
        }, 2500);
    }

    /** 🔑: types in the saved details (going to the sign-in page first if needed) and presses Log in. */
    private void signIn() {
        if (!Vault.enabled(this)) { Toast.makeText(this, "Saved sign-ins are turned off in PanGaze Settings", Toast.LENGTH_LONG).show(); return; }
        JSONObject c = Vault.get(this, site());
        if (c == null) { Toast.makeText(this, "No saved sign-in yet. Sign in once and PanGaze will offer to save it.", Toast.LENGTH_LONG).show(); return; }
        web.evaluateJavascript("!!document.querySelector('input[type=password],input[type=email],input[autocomplete=username],input#login-username')", r -> {
            String here = String.valueOf(web.getUrl());
            if ("true".equals(r) && domain(here).equals(domain(c.optString("url")))) fill(c);
            else { pendingFill = c; web.loadUrl(c.optString("url", home())); }
        });
    }

    private void fill(JSONObject c) {
        if (web == null || !domain(String.valueOf(web.getUrl())).equals(domain(c.optString("url")))) return;   // only on the site it was saved for
        String js = "(function(c){function vis(e){return e&&e.offsetParent!==null}"
                + "function setv(i,v){var d=Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value');d.set.call(i,v);"
                + "i.dispatchEvent(new Event('input',{bubbles:true}));i.dispatchEvent(new Event('change',{bubbles:true}))}"
                + "function userField(){return [].slice.call(document.querySelectorAll('input')).filter(function(i){var t=(i.type||'text').toLowerCase();"
                + "return vis(i)&&(t==='email'||t==='text'||t==='tel')&&/user|email|login|identifier|account|phone/i.test([i.name,i.id,i.autocomplete,i.getAttribute('aria-label'),i.placeholder].join(' '))})[0]}"
                + "function btns(){return [].slice.call(document.querySelectorAll('button,[role=button],input[type=submit]')).filter(vis)}"
                + "function submit(){var b=btns().filter(function(b){return b.id==='login-button'||/^(log ?in|sign ?in|continue|next)$/i.test(((b.textContent||b.value||'')+'').trim())})[0]"
                + "||btns().filter(function(b){return b.type==='submit'})[0];if(b)b.click()}"
                + "var end=Date.now()+20000,did={};"
                + "function step(){var p=[].slice.call(document.querySelectorAll('input[type=password]')).filter(vis)[0],u=userField();"
                + "if(p&&!did.p){if(u&&u.value!==c.u)setv(u,c.u);setv(p,c.p);did.p=1;setTimeout(submit,350);return}"
                + "if(!p&&u&&!did.u){setv(u,c.u);did.u=1;setTimeout(submit,350)}"
                + "if(did.u&&!p&&!did.w){var w=btns().filter(function(b){return /password/i.test(b.textContent||'')&&!/forgot|reset/i.test(b.textContent||'')})[0];if(w){did.w=1;w.click()}}"
                + "if(Date.now()<end)setTimeout(step,500)}step()})("
                + "{u:" + JSONObject.quote(c.optString("user")) + ",p:" + JSONObject.quote(c.optString("pass")) + "})";
        web.evaluateJavascript(js, null);
    }

    /* ---------- YouTube ad blocker ---------- */
    private String adJs;
    private boolean docStart;
    // advert and advert-tracking addresses; the videos themselves come from elsewhere (googlevideo.com) and aren't touched
    private static final String[] AD_HOSTS = { "doubleclick.net", "googlesyndication.com", "googleadservices.com",
            "imasdk.googleapis.com", "pagead2.googlesyndication.com", "adservice.google.com", "ade.googlesyndication.com" };
    private static final String[] AD_PATHS = { "/pagead/", "/api/stats/ads", "/ptracking", "/get_midroll_", "/youtubei/v1/log_event?alt=json&key=ad",
            "/pcs/activeview", "/ad_data_", "/api/stats/atr", "/generate_204?ad" };

    private static WebResourceResponse EMPTY() {
        return new WebResourceResponse("text/plain", "utf-8", 204, "No Content", new java.util.HashMap<>(), new ByteArrayInputStream(new byte[0]));
    }

    private static boolean isAd(android.net.Uri u) {
        String h = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
        for (String a : AD_HOSTS) if (h.equals(a) || h.endsWith("." + a)) return true;
        if (!(h.endsWith("youtube.com") || h.endsWith("google.com"))) return false;
        String p = (u.getEncodedPath() == null ? "" : u.getEncodedPath()) + (u.getEncodedQuery() == null ? "" : "?" + u.getEncodedQuery());
        for (String a : AD_PATHS) if (p.startsWith(a) || p.contains(a)) return true;
        return false;
    }

    /** Adds the ad blocker (assets/ytadblock.js) to every YouTube page, before YouTube's own code runs. */
    private void startAdBlock() {
        try (InputStream in = getAssets().open("ytadblock.js")) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            adJs = bo.toString("UTF-8");
        } catch (Exception e) { return; }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                HashSet<String> rules = new HashSet<>();
                rules.add("https://*.youtube.com");
                rules.add("https://youtube.com");
                WebViewCompat.addDocumentStartJavaScript(web, adJs, rules);
                docStart = true;
            } catch (Exception ignored) { }
        }
    }

    private void load() { failed = false; showCover(""); web.loadUrl(home()); }

    private void exitFullScreen() {
        if (custom == null) return;
        outer.removeView(custom);
        custom = null;
        col.setVisibility(View.VISIBLE);
        outer.setFitsSystemWindows(true);
        outer.requestApplyInsets();
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        if (customCb != null) customCb.onCustomViewHidden();
        customCb = null;
    }

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    /** A slim bar above the site (never over it, so the site keeps its full layout):
     *  "‹ PanGaze" goes back to PanGaze with the music still playing; "✕" closes the site. */
    private void buildBar() {
        bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xFF0E1116);
        bar.setPadding(dp(6), 0, dp(6), 0);
        Button back = barButton("‹  PanGaze", 0xFF3B82F6, Color.WHITE);
        back.setContentDescription("Back to PanGaze");
        back.setOnClickListener(v -> toPanGaze());
        bar.addView(back, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)));
        TextView name = new TextView(this);
        name.setText(siteName());
        name.setTextColor(0xFF9CA3AF);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        name.setGravity(Gravity.CENTER);
        bar.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button keyBtn = barButton("🔑", 0xFF1F2937, 0xFFE5E7EB);
        keyBtn.setContentDescription("Sign in with your saved details");
        keyBtn.setOnClickListener(v -> signIn());
        bar.addView(keyBtn, new LinearLayout.LayoutParams(dp(48), dp(34)));
        View gap = new View(this);
        bar.addView(gap, new LinearLayout.LayoutParams(dp(8), 1));
        Button close = barButton("✕", 0xFF1F2937, 0xFFE5E7EB);
        close.setContentDescription("Close " + siteName());
        close.setOnClickListener(v -> { WebAppService.stop(this); finishAndRemoveTask(); toPanGaze(); });
        bar.addView(close, new LinearLayout.LayoutParams(dp(44), dp(34)));
        col.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)));
    }

    private Button barButton(String text, int bgColor, int fg) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setMinWidth(0); b.setMinHeight(0); b.setMinimumWidth(0); b.setMinimumHeight(0);
        b.setPadding(dp(14), 0, dp(14), 0);
        android.graphics.drawable.StateListDrawable st = new android.graphics.drawable.StateListDrawable();
        GradientDrawable on = new GradientDrawable(); on.setColor(bgColor); on.setCornerRadius(dp(17)); on.setStroke(dp(2), Color.WHITE);
        GradientDrawable off = new GradientDrawable(); off.setColor(bgColor); off.setCornerRadius(dp(17));
        st.addState(new int[]{android.R.attr.state_focused}, on);      // TV remote: a white ring shows which is picked
        st.addState(new int[]{android.R.attr.state_pressed}, on);
        st.addState(new int[]{}, off);
        b.setBackground(st);
        b.setFocusable(true);
        return b;
    }

    /** Back to PanGaze; the site stays open (and keeps playing) behind it. */
    private void toPanGaze() {
        startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void buildCover() {
        cover = new LinearLayout(this);
        cover.setOrientation(LinearLayout.VERTICAL);
        cover.setGravity(Gravity.CENTER);
        cover.setBackgroundColor(Color.BLACK);
        cover.setClickable(true);
        spinner = new ProgressBar(this);
        cover.addView(spinner, new LinearLayout.LayoutParams(dp(44), dp(44)));
        coverText = new TextView(this);
        coverText.setTextColor(0xFFE5E7EB);
        coverText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        coverText.setGravity(Gravity.CENTER);
        coverText.setPadding(dp(24), dp(16), dp(24), dp(16));
        cover.addView(coverText);
        retry = new Button(this);
        retry.setText("Try again");
        retry.setAllCaps(false);
        retry.setTextColor(Color.BLACK);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(yt() ? 0xFFF1F1F1 : 0xFF1ED760); bg.setCornerRadius(dp(24));
        retry.setBackground(bg);
        retry.setPadding(dp(28), 0, dp(28), 0);
        retry.setOnClickListener(v -> load());
        cover.addView(retry, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)));
        root.addView(cover, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** null = hide; "" = loading; text = a problem, with "Try again". */
    private void showCover(String msg) {
        if (msg == null) { cover.setVisibility(View.GONE); web.requestFocus(); return; }
        cover.setVisibility(View.VISIBLE);
        boolean err = !msg.isEmpty();
        spinner.setVisibility(err ? View.GONE : View.VISIBLE);
        coverText.setText(err ? msg : "Loading " + siteName() + "…");
        retry.setVisibility(err ? View.VISIBLE : View.GONE);
        if (err) retry.requestFocus();
    }

    /** Every 2 seconds: is it playing, and what's on? (for the notification and the earphone buttons) */
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (web == null) return;
            web.evaluateJavascript("(function(){var m=[].slice.call(document.querySelectorAll('video,audio'));"
                    + "return JSON.stringify({p:m.some(function(e){return !e.paused&&!e.ended&&e.readyState>2}),t:document.title||''})})()", v -> {
                try {
                    JSONObject o = new JSONObject(new JSONObject("{\"v\":" + v + "}").getString("v"));
                    WebAppService.update(o.optString("t"), o.optBoolean("p"));
                } catch (Exception ignored) { }
            });
            h.postDelayed(this, 2000);
        }
    };

    /** Earphone, lock-screen and notification buttons: press Spotify's own buttons. */
    void control(String cmd) {
        if (web == null) return;
        if (yt()) {
            String js;
            if ("next".equals(cmd)) js = "(function(){var b=document.querySelector('.ytp-next-button,[aria-label^=\"Next\"]');if(b)b.click();})()";
            else if ("prev".equals(cmd)) js = "(function(){var v=document.querySelector('video');if(v&&v.currentTime>5)v.currentTime=0;else history.back();})()";
            else js = "(function(){var v=document.querySelector('video');if(!v)return;"
                    + ("play".equals(cmd) ? "v.play()" : "pause".equals(cmd) ? "v.pause()" : "v.paused?v.play():v.pause()") + "})()";
            web.evaluateJavascript(js, null);
            h.removeCallbacks(poll);
            h.postDelayed(poll, 700);
            return;
        }
        String btn = "next".equals(cmd) ? "control-button-skip-forward" : "prev".equals(cmd) ? "control-button-skip-back" : "control-button-playpause";
        String guard = "play".equals(cmd) ? "if(playing)return;" : "pause".equals(cmd) ? "if(!playing)return;" : "";
        String js = "(function(){var m=[].slice.call(document.querySelectorAll('video,audio'));var playing=m.some(function(e){return !e.paused});"
                + guard
                + "var all=[].slice.call(document.querySelectorAll('[data-testid=\"" + btn + "\"]'));"
                + "var b=all.filter(function(x){return x.offsetParent!==null})[0]||all[0];if(b){b.click();return;}"
                + ("next".equals(cmd) || "prev".equals(cmd) ? "" : "m.forEach(function(e){playing?e.pause():e.play()})")
                + "})()";
        web.evaluateJavascript(js, null);
        h.removeCallbacks(poll);
        h.postDelayed(poll, 700);
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_BACK) {
            if (custom != null) { exitFullScreen(); return true; }
            if (web != null && web.canGoBack() && cover.getVisibility() != View.VISIBLE) { web.goBack(); return true; }
            // back to PanGaze; Spotify stays open (and keeps playing) until closed from its notification
            toPanGaze();
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (web != null) web.saveState(out);
    }

    // No web.onPause() here: the music carries on while you use other apps or the screen is off.

    @Override
    protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        if (current == this) { current = null; WebAppService.stop(this); }
        CookieManager.getInstance().flush();
        if (web != null) { web.loadUrl("about:blank"); web.destroy(); web = null; }
        super.onDestroy();
    }

    /** Spotify / YouTube run as their own task, so going back to PanGaze doesn't close them; tapping the tile again brings it back. */
    static void open(Activity from, String site) {
        Class<?> c = "youtube".equals(site) ? YouTubeActivity.class : WebAppActivity.class;
        from.startActivity(new Intent(from, c).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }
}
