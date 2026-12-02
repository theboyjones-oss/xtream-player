package org.xtreamplayer.app;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What Android Auto (and other car / watch / Assistant media browsers) can see in PanGaze:
 *   Radio favourites · Recent stations · TV channels (sound only) · Podcasts → episodes.
 * The page sends a copy of these lists whenever they change (MainActivity "carlib"); it's kept in the
 * app's no-backup folder because TV channel addresses contain the provider login.
 */
final class CarLibrary {
    static final String ROOT = "root";
    private static JSONObject lib;
    private static final Map<String, List<MediaItem>> episodes = new HashMap<>();

    private static File file(Context c) { return new File(c.getNoBackupFilesDir(), "carlib.json"); }

    static synchronized void save(Context c, JSONObject l) {
        lib = l;
        episodes.clear();
        try (FileOutputStream o = new FileOutputStream(file(c))) { o.write(l.toString().getBytes(StandardCharsets.UTF_8)); } catch (Exception ignored) { }
    }

    private static synchronized JSONObject lib(Context c) {
        if (lib != null) return lib;
        try (FileInputStream in = new FileInputStream(file(c))) {
            byte[] b = new byte[(int) file(c).length()];
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            lib = new JSONObject(new String(b, 0, n, StandardCharsets.UTF_8));
        } catch (Exception e) { lib = new JSONObject(); }
        return lib;
    }

    static MediaItem folder(String id, String title, int type) {
        return new MediaItem.Builder().setMediaId(id).setMediaMetadata(new MediaMetadata.Builder()
                .setTitle(title).setIsBrowsable(true).setIsPlayable(false).setMediaType(type).build()).build();
    }

    static List<MediaItem> top(Context c) {
        JSONObject l = lib(c);
        List<MediaItem> out = new ArrayList<>();
        if (l.optJSONArray("radio") != null && l.optJSONArray("radio").length() > 0)
            out.add(folder("radio", "Radio favourites", MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS));
        if (l.optJSONArray("recent") != null && l.optJSONArray("recent").length() > 0)
            out.add(folder("recent", "Recent stations", MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS));
        if (l.optJSONArray("tv") != null && l.optJSONArray("tv").length() > 0)
            out.add(folder("tv", "TV channels (sound only)", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED));
        if (l.optJSONArray("pods") != null && l.optJSONArray("pods").length() > 0)
            out.add(folder("pods", "Podcasts", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS));
        return out;
    }

    /** One playable thing. The extras say which list it came from (for next / previous) and what the page needs. */
    private static MediaItem playable(String list, String id, JSONObject o, boolean pod) {
        MediaMetadata.Builder md = new MediaMetadata.Builder()
                .setTitle(o.optString("name", "PanGaze"))
                .setArtist(o.optString("sub", ""))
                .setIsBrowsable(false).setIsPlayable(true)
                .setMediaType(pod ? MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE : "tv".equals(list) ? MediaMetadata.MEDIA_TYPE_TV_CHANNEL : MediaMetadata.MEDIA_TYPE_RADIO_STATION);
        String art = o.optString("art", "");
        if (art.startsWith("http")) md.setArtworkUri(Uri.parse(art));
        Bundle x = new Bundle();
        x.putString("pgList", list);
        JSONObject meta = new JSONObject();
        try {
            meta.put("title", o.optString("name")).put("artist", o.optString("sub")).put("art", art).put("pod", pod).put("hls", o.optBoolean("hls"));
            if (o.has("st")) meta.put("st", o.opt("st"));
        } catch (Exception ignored) { }
        x.putString("pgMeta", meta.toString());
        md.setExtras(x);
        String u = o.optString("url");
        MediaItem.Builder b = new MediaItem.Builder().setMediaId(id).setMediaMetadata(md.build());
        if (!u.isEmpty()) b.setUri(u);
        if (o.optBoolean("hls") || u.contains(".m3u8")) b.setMimeType("application/x-mpegURL");
        return b.build();
    }

    /** The items in a folder. Podcast episodes are fetched from the feed (call off the main thread). */
    static List<MediaItem> children(Context c, String parent) {
        JSONObject l = lib(c);
        List<MediaItem> out = new ArrayList<>();
        if (ROOT.equals(parent)) return top(c);
        if ("radio".equals(parent) || "recent".equals(parent) || "tv".equals(parent)) {
            JSONArray a = l.optJSONArray(parent);
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o != null && !o.optString("url").isEmpty()) out.add(playable(parent, parent + ":" + i, o, false));
            }
            return out;
        }
        if ("pods".equals(parent)) {
            JSONArray a = l.optJSONArray("pods");
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                MediaMetadata.Builder md = new MediaMetadata.Builder().setTitle(o.optString("name", "Podcast"))
                        .setIsBrowsable(true).setIsPlayable(false).setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST);
                if (o.optString("img").startsWith("http")) md.setArtworkUri(Uri.parse(o.optString("img")));
                out.add(new MediaItem.Builder().setMediaId("pod:" + i).setMediaMetadata(md.build()).build());
            }
            return out;
        }
        if (parent.startsWith("pod:")) return podEpisodes(c, parent);
        return out;
    }

    private static List<MediaItem> podEpisodes(Context c, String parent) {
        synchronized (episodes) { if (episodes.containsKey(parent)) return episodes.get(parent); }
        List<MediaItem> out = new ArrayList<>();
        JSONArray a = lib(c).optJSONArray("pods");
        int i; try { i = Integer.parseInt(parent.substring(4)); } catch (Exception e) { return out; }
        JSONObject pod = a == null ? null : a.optJSONObject(i);
        if (pod == null) return out;
        try {
            HttpURLConnection h = (HttpURLConnection) new URL(pod.optString("feedUrl")).openConnection();
            h.setConnectTimeout(10000); h.setReadTimeout(15000);
            h.setRequestProperty("User-Agent", "PanGaze/1.0 (Android)");
            h.setInstanceFollowRedirects(true);
            try (InputStream in = h.getInputStream()) {
                XmlPullParser x = android.util.Xml.newPullParser();
                x.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
                x.setInput(in, null);
                JSONObject ep = null;
                for (int ev = x.getEventType(); ev != XmlPullParser.END_DOCUMENT && out.size() < 40; ev = x.next()) {
                    if (ev == XmlPullParser.START_TAG) {
                        String n = x.getName();
                        if ("item".equals(n)) ep = new JSONObject();
                        else if (ep != null && "title".equals(n)) ep.put("name", x.nextText().trim());
                        else if (ep != null && "enclosure".equals(n)) ep.put("url", x.getAttributeValue(null, "url"));
                        else if (ep != null && "itunes:image".equals(n)) ep.put("art", x.getAttributeValue(null, "href"));
                    } else if (ev == XmlPullParser.END_TAG && "item".equals(x.getName()) && ep != null) {
                        if (!ep.optString("url").isEmpty()) {
                            ep.put("sub", pod.optString("name"));
                            if (ep.optString("art").isEmpty()) ep.put("art", pod.optString("img"));
                            out.add(playable(parent, "ep:" + i + ":" + out.size(), ep, true));
                        }
                        ep = null;
                    }
                }
            }
        } catch (Exception ignored) { }
        synchronized (episodes) { episodes.put(parent, out); }
        return out;
    }

    /** "radio:3" → the full item (with its address), for when the car asks to play it. */
    static MediaItem find(Context c, String id) {
        if (id == null) return null;
        String parent = id.startsWith("ep:") ? "pod:" + id.split(":")[1] : id.contains(":") ? id.substring(0, id.indexOf(':')) : null;
        if (parent == null) return null;
        for (MediaItem m : children(c, parent)) if (id.equals(m.mediaId)) return m;
        return null;
    }

    /** Next / previous in the list an item came from (wraps round). */
    static MediaItem step(Context c, MediaItem cur, int d) {
        if (cur == null || cur.mediaMetadata.extras == null) return null;
        String list = cur.mediaMetadata.extras.getString("pgList");
        if (list == null) return null;
        List<MediaItem> all = children(c, list);
        if (all.isEmpty()) return null;
        int i = 0;
        for (int k = 0; k < all.size(); k++) if (all.get(k).mediaId.equals(cur.mediaId)) { i = k; break; }
        return all.get(((i + d) % all.size() + all.size()) % all.size());
    }
}
