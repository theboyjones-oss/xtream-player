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
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONObject;

/**
 * Spotify's web player inside PanGaze.
 *
 * Sized for the device it runs on: the page is told the screen's real width (its own phone layout on a phone,
 * the full layout on a tablet or TV) instead of a shrunk-down computer page, and it re-fits when the screen
 * turns. It looks to Spotify like Chrome for Android, which Spotify supports. Sign-ins are kept between visits.
 * Keeps playing in the background (WebAppService); earphone, lock-screen and notification buttons control it.
 */
public class WebAppActivity extends Activity {

    static final String URL = "https://open.spotify.com/";
    static WebAppActivity current;
    private WebView web;
    private FrameLayout root;
    private LinearLayout cover;               // "Loading Spotify…" / "Couldn't load Spotify"
    private TextView coverText;
    private ProgressBar spinner;
    private Button retry;
    private boolean failed;
    private final Handler h = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        current = this;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.setFitsSystemWindows(true);           // stays clear of the status and navigation bars
        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        buildCover();
        setContentView(root);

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

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                String s = r.getUrl().getScheme();
                // stay in the web player: ignore "open the Spotify app" links (intent:, spotify:)
                return !("http".equals(s) || "https".equals(s));
            }
            @Override
            public void onPageFinished(WebView v, String url) { if (!failed) h.postDelayed(() -> { if (!failed) showCover(null); }, 400); }
            @Override
            public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (r.isForMainFrame()) { failed = true; showCover("Couldn't load Spotify. Check the internet connection and try again."); }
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
        });

        if (b != null) { web.restoreState(b); showCover(null); }
        else load();
        WebAppService.start(this, "Spotify");
        h.postDelayed(poll, 2000);
    }

    /** Chrome for Android (which Spotify supports) rather than "an app's web view" (which it may refuse).
     *  Phones say "Mobile" and get Spotify's phone layout; tablets and TVs don't, and get the full layout at their own size. */
    private String userAgent(String ua) {
        String chrome = ua.replaceAll(".*Chrome/([0-9.]+).*", "$1");
        if (!chrome.matches("[0-9.]+")) chrome = "131.0.0.0";
        Configuration c = getResources().getConfiguration();
        boolean big = c.smallestScreenWidthDp >= 600 || (c.uiMode & Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION;
        return "Mozilla/5.0 (Linux; Android " + Build.VERSION.RELEASE + "; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + chrome
                + (big ? " Safari/537.36" : " Mobile Safari/537.36");
    }

    private void load() { failed = false; showCover(""); web.loadUrl(URL); }

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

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
        bg.setColor(0xFF1ED760); bg.setCornerRadius(dp(24));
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
        coverText.setText(err ? msg : "Loading Spotify…");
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
            if (web != null && web.canGoBack() && cover.getVisibility() != View.VISIBLE) { web.goBack(); return true; }
            // back to PanGaze; Spotify stays open (and keeps playing) until closed from its notification
            if (!moveTaskToBack(true)) finish();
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

    /** Spotify runs as its own task, so going back to PanGaze doesn't close it; tapping the tile again brings it back. */
    static void open(Activity from) {
        from.startActivity(new Intent(from, WebAppActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }
}
