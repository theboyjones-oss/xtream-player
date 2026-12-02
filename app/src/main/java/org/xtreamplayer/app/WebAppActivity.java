package org.xtreamplayer.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONObject;

/**
 * The web versions of Spotify and YouTube inside PanGaze. Sign-ins and settings are kept between visits.
 * Keeps playing in the background (WebAppService), and Bluetooth / lock-screen / notification buttons
 * control the site: play/pause, next, previous.
 */
public class WebAppActivity extends Activity {

    static WebAppActivity current;
    private WebView web;
    private FrameLayout root;
    private View custom;                      // a video in full screen
    private WebChromeClient.CustomViewCallback customCb;
    private String app;
    private final Handler h = new Handler(Looper.getMainLooper());

    static String urlFor(String app, boolean tv) {
        if ("spotify".equals(app)) return "https://open.spotify.com/";
        return tv ? "https://www.youtube.com/" : "https://m.youtube.com/";
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        app = getIntent().getStringExtra("app");
        if (app == null) app = "youtube";
        boolean tv = getIntent().getBooleanExtra("tv", false);
        current = this;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        web = new WebView(this);
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setSupportMultipleWindows(false);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        ws.setBuiltInZoomControls(false);
        // Spotify's web player and YouTube on a TV want a computer browser; phones get YouTube's phone site.
        String ua = ws.getUserAgentString();
        String chrome = ua.replaceAll(".*Chrome/([0-9.]+).*", "$1");
        if (!chrome.matches("[0-9.]+")) chrome = "131.0.0.0";
        if ("spotify".equals(app) || tv)
            ws.setUserAgentString("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + chrome + " Safari/537.36");
        else
            ws.setUserAgentString(ua.replace("; wv)", ")").replace("Version/4.0 ", ""));
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        if (Build.VERSION.SDK_INT >= 26) web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                String s = r.getUrl().getScheme();
                // stay on the web version: ignore "open in the app" links (intent:, spotify:, vnd.youtube:)
                return !("http".equals(s) || "https".equals(s));
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest req) {
                // Spotify needs the protected-media (Widevine) permission to play anything
                for (String r : req.getResources())
                    if (!PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(r)) { req.deny(); return; }
                req.grant(req.getResources());
            }
            @Override
            public void onShowCustomView(View v, CustomViewCallback cb) {
                if (custom != null) { cb.onCustomViewHidden(); return; }
                custom = v; customCb = cb;
                root.addView(v, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                web.setVisibility(View.GONE);
                getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            }
            @Override
            public void onHideCustomView() { exitFullScreen(); }
        });

        if (b != null) web.restoreState(b);
        else web.loadUrl(urlFor(app, tv));
        WebAppService.start(this, "spotify".equals(app) ? "Spotify" : "YouTube");
        h.post(poll);
    }

    private void exitFullScreen() {
        if (custom == null) return;
        root.removeView(custom);
        custom = null;
        web.setVisibility(View.VISIBLE);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        if (customCb != null) customCb.onCustomViewHidden();
        customCb = null;
    }

    /** Every 2 seconds: is the site playing, and what's on? (for the notification and the earphone buttons) */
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

    /** Earphone, lock-screen and notification buttons. */
    void control(String cmd) {
        if (web == null) return;
        String js;
        if ("spotify".equals(app)) {
            String btn = "next".equals(cmd) ? "control-button-skip-forward" : "prev".equals(cmd) ? "control-button-skip-back" : "control-button-playpause";
            String want = "play".equals(cmd) ? "if(playing)return;" : "pause".equals(cmd) ? "if(!playing)return;" : "";
            js = "(function(){var m=[].slice.call(document.querySelectorAll('video,audio'));var playing=m.some(function(e){return !e.paused});"
                    + ("next".equals(cmd) || "prev".equals(cmd) ? "" : want)
                    + "var b=document.querySelector('[data-testid=\"" + btn + "\"]');if(b){b.click();return;}"
                    + "m.forEach(function(e){playing?e.pause():e.play()})})()";
        } else {
            if ("next".equals(cmd)) js = "(function(){var b=document.querySelector('.ytp-next-button');if(b)b.click();})()";
            else if ("prev".equals(cmd)) js = "(function(){var v=document.querySelector('video');if(v&&v.currentTime>5)v.currentTime=0;else history.back();})()";
            else js = "(function(){var v=document.querySelector('video');if(!v)return;"
                    + ("play".equals(cmd) ? "v.play()" : "pause".equals(cmd) ? "v.pause()" : "v.paused?v.play():v.pause()") + "})()";
        }
        web.evaluateJavascript(js, null);
        h.postDelayed(poll, 600);
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_BACK) {
            if (custom != null) { exitFullScreen(); return true; }
            if (web.canGoBack()) { web.goBack(); return true; }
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

    static void open(Activity from, String app, boolean tv) {
        if (current != null && current != from) current.finish();     // one site at a time
        Intent i = new Intent(from, WebAppActivity.class).putExtra("app", app).putExtra("tv", tv);
        from.startActivity(i);
    }
}
