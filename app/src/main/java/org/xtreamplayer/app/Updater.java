package org.xtreamplayer.app;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * "Install update": downloads the newest PanGaze.apk from GitHub into the app's cache, then opens
 * Android's installer for it. The first time, Android asks to allow PanGaze to install apps; the
 * install carries on when the person comes back from that screen.
 */
final class Updater {
    static final String FILE = "PanGaze-update.apk";
    private static volatile boolean busy, waitingForPermission;

    private Updater() { }

    static File file(android.content.Context c) { return new File(c.getCacheDir(), FILE); }

    static void start(Activity a, String url) {
        if (busy) return;
        busy = true;
        new Thread(() -> {
            File out = file(a), tmp = new File(a.getCacheDir(), FILE + ".part");
            try {
                HttpURLConnection c = open(url);
                long total = c.getContentLengthLong(), got = 0;
                int last = -1;
                try (InputStream in = c.getInputStream(); FileOutputStream f = new FileOutputStream(tmp)) {
                    byte[] b = new byte[64 * 1024];
                    for (int n; (n = in.read(b)) > 0; ) {
                        f.write(b, 0, n);
                        got += n;
                        int p = total > 0 ? (int) (got * 100 / total) : -2;
                        if (p != last && (p - last >= 5 || p == 100)) { last = p; progress(p); }
                    }
                }
                if (got < 1_000_000) throw new Exception("download too small");
                if (!tmp.renameTo(out)) throw new Exception("could not save the download");
                a.runOnUiThread(() -> install(a));
            } catch (Exception e) {
                tmp.delete();
                progress(-1);
            } finally {
                busy = false;
            }
        }).start();
    }

    /** GitHub sends release downloads through a redirect to another host: follow it by hand. */
    private static HttpURLConnection open(String url) throws Exception {
        for (int hops = 0; hops < 6; hops++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20_000);
            c.setReadTimeout(60_000);
            c.setRequestProperty("User-Agent", "PanGaze-updater");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                url = new URL(new URL(url), c.getHeaderField("Location")).toString();
                c.disconnect();
                continue;
            }
            if (code != 200) throw new Exception("HTTP " + code);
            return c;
        }
        throw new Exception("too many redirects");
    }

    private static void progress(int p) { MainActivity.js("window.xpUpdProg && xpUpdProg(" + p + ")"); }

    static void install(Activity a) {
        File f = file(a);
        if (!f.isFile()) return;
        if (Build.VERSION.SDK_INT >= 26 && !a.getPackageManager().canRequestPackageInstalls()) {
            waitingForPermission = true;
            progress(-3);                                   // page: "Allow PanGaze to install updates, then come back"
            try {
                a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName())));
                return;
            } catch (ActivityNotFoundException ignored) {
                waitingForPermission = false;               // some TVs have no such screen: let the installer ask instead
            }
        }
        Intent i = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(RecFileProvider.uriFor(f), "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            a.startActivity(i);
            progress(101);                                  // installer is open
        } catch (Exception e) {
            progress(-1);
        }
    }

    /** Back from "Install unknown apps": carry on if it's now allowed. */
    static void onResume(Activity a) {
        if (!waitingForPermission) return;
        waitingForPermission = false;
        if (Build.VERSION.SDK_INT < 26 || a.getPackageManager().canRequestPackageInstalls()) install(a);
        else progress(-4);                                  // still not allowed
    }
}
