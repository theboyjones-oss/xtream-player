package org.xtreamplayer.app;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Audiobooks stored on this device: folders the person picked (Storage Access Framework), and,
 * if they asked, audiobook folders found on the device's own storage. Each folder with audio
 * files is a book; its files are the parts, in natural order. CD1 / Disc 2 folders join their parent.
 */
final class Books {
    private Books() { }

    static final Pattern AUDIO = Pattern.compile("(?i).*\\.(mp3|m4a|m4b|aac|ogg|oga|opus|flac|wav|wma|mka)$");
    static final Pattern IMG = Pattern.compile("(?i).*\\.(jpe?g|png|webp)$");
    static final Pattern DISC = Pattern.compile("(?i)^(cd|disc|disk|part|vol(ume)?)[\\s._-]*\\d+$");

    private static JSONObject cache;
    private static long cacheAt;
    /** URIs the page may ask for pictures of (covers from the last scan only). */
    static final Set<String> allowed = Collections.synchronizedSet(new HashSet<>());

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("books", Context.MODE_PRIVATE); }

    private static final class Part { final String name, uri; Part(String n, String u) { name = n; uri = u; } }
    private static final class Group {
        String title, author, cover;
        final List<Part> parts = new ArrayList<>();
    }

    static synchronized JSONObject scan(Context ctx, boolean rescan) throws Exception {
        if (!rescan && cache != null && System.currentTimeMillis() - cacheAt < 120_000) return cache;
        ContentResolver cr = ctx.getContentResolver();
        Map<String, Group> groups = new LinkedHashMap<>();
        JSONArray roots = new JSONArray();
        for (UriPermission p : cr.getPersistedUriPermissions()) {
            if (!p.isReadPermission()) continue;
            Uri tree = p.getUri();
            try {
                String rootId = DocumentsContract.getTreeDocumentId(tree);
                String rootName = nameOf(cr, DocumentsContract.buildDocumentUriUsingTree(tree, rootId));
                roots.put(new JSONObject().put("id", tree.toString()).put("name", rootName == null ? "Folder" : rootName));
                walk(cr, tree, rootId, "", null, null, null, 0, true, groups);
            } catch (Exception ignored) { }
        }
        // audiobooks Onesie downloaded (leaving out ones still downloading)
        try {
            File dl = TorrentService.dir(ctx);
            Set<String> busy = TorrentService.busy(ctx);
            File[] top = dl.listFiles();
            if (top != null && top.length > 0) {
                for (File f : top) if (!busy.contains(f.getName())) walkFile(f, f.getName(), null, null, null, 1, groups, true);
            }
        } catch (Exception ignored) { }
        if (prefs(ctx).getBoolean("device", false) && hasAudioPermission(ctx)) {
            roots.put(new JSONObject().put("id", "device").put("name", "Found on this device"));
            try { deviceScan(ctx, groups); } catch (Exception ignored) { }
        }
        JSONArray books = new JSONArray();
        allowed.clear();
        List<Map.Entry<String, Group>> all = new ArrayList<>(groups.entrySet());
        all.sort((a, b) -> natCompare(sortKey(a.getValue()), sortKey(b.getValue())));
        for (Map.Entry<String, Group> e : all) {
            Group g = e.getValue();
            if (g.parts.isEmpty()) continue;
            g.parts.sort((a, b) -> natCompare(a.name, b.name));
            JSONArray files = new JSONArray();
            for (Part pt : g.parts) files.put(new JSONObject().put("name", pt.name).put("url", pt.uri));
            String cover = g.cover != null ? g.cover : "art:" + g.parts.get(0).uri;
            allowed.add(cover);
            books.put(new JSONObject().put("id", hash(e.getKey())).put("title", g.title).put("author", g.author == null ? "" : g.author)
                    .put("cover", cover).put("files", files));
        }
        JSONObject out = new JSONObject().put("ok", true).put("books", books).put("roots", roots);
        cache = out; cacheAt = System.currentTimeMillis();
        return out;
    }

    static synchronized void forget() { cache = null; }

    private static String sortKey(Group g) { return (g.author == null || g.author.isEmpty() ? g.title : g.author) + " " + g.title; }

    /** One folder of a picked tree. home = the book this folder's files belong to (CD folders join their parent). */
    private static void walk(ContentResolver cr, Uri tree, String docId, String name, String parentName, String home, String prefix,
                             int depth, boolean isRoot, Map<String, Group> groups) {
        if (depth > 6 || groups.size() > 3000) return;
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        List<String[]> dirs = new ArrayList<>(), audio = new ArrayList<>(), imgs = new ArrayList<>();
        try (Cursor c = cr.query(kids, new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
            while (c != null && c.moveToNext()) {
                String id = c.getString(0), n = c.getString(1), mime = c.getString(2);
                if (n == null || n.startsWith(".")) continue;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) dirs.add(new String[]{id, n});
                else if (AUDIO.matcher(n).matches()) audio.add(new String[]{id, n});
                else if (IMG.matcher(n).matches()) imgs.add(new String[]{id, n});
            }
        } catch (Exception e) { return; }
        String key = home != null ? home : tree + "|" + docId;
        if (!audio.isEmpty()) {
            boolean eachOwn = isRoot || allM4b(audio);
            for (String[] a : audio) {
                String uri = DocumentsContract.buildDocumentUriUsingTree(tree, a[0]).toString();
                if (eachOwn) {
                    Group g = new Group();
                    setNames(g, stripExt(a[1]), isRoot ? null : name);
                    g.parts.add(new Part(a[1], uri));
                    groups.put(tree + "|" + a[0], g);
                } else {
                    Group g = groups.get(key);
                    if (g == null) { g = new Group(); setNames(g, name, parentName); groups.put(key, g); }
                    g.parts.add(new Part(prefix != null ? prefix + "/" + a[1] : a[1], uri));
                }
            }
        }
        if (!imgs.isEmpty() && !isRoot) {
            Group g = groups.get(key);
            if (g != null && g.cover == null) {
                imgs.sort((x, y) -> Boolean.compare(!x[1].toLowerCase(java.util.Locale.ROOT).matches("^(cover|folder|front).*"), !y[1].toLowerCase(java.util.Locale.ROOT).matches("^(cover|folder|front).*")));
                g.cover = DocumentsContract.buildDocumentUriUsingTree(tree, imgs.get(0)[0]).toString();
            }
        }
        for (String[] d : dirs) {
            boolean disc = !isRoot && DISC.matcher(d[1]).matches();
            walk(cr, tree, d[0], disc ? name : d[1], disc ? parentName : (isRoot ? null : name), disc ? key : null, disc ? d[1] : null,
                    depth + 1, false, groups);
        }
    }

    /** The same rules for Onesie's own downloads folder (plain files). top = a download straight in the folder. */
    private static void walkFile(File f, String name, String parentName, String home, String prefix, int depth, Map<String, Group> groups, boolean top) {
        if (depth > 7 || groups.size() > 3000 || f.getName().startsWith(".")) return;
        if (f.isFile()) {
            if (top && AUDIO.matcher(f.getName()).matches()) {
                Group g = new Group();
                setNames(g, stripExt(f.getName()), null);
                g.parts.add(new Part(f.getName(), Uri.fromFile(f).toString()));
                groups.put("dl|" + f.getAbsolutePath(), g);
            }
            return;
        }
        File[] kids = f.listFiles();
        if (kids == null) return;
        List<File> dirs = new ArrayList<>(), audio = new ArrayList<>(), imgs = new ArrayList<>();
        for (File k : kids) {
            if (k.getName().startsWith(".")) continue;
            if (k.isDirectory()) dirs.add(k);
            else if (AUDIO.matcher(k.getName()).matches()) audio.add(k);
            else if (IMG.matcher(k.getName()).matches()) imgs.add(k);
        }
        String key = home != null ? home : "dl|" + f.getAbsolutePath();
        boolean eachOwn = audio.size() > 1;
        for (File a : audio) if (!a.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".m4b")) { eachOwn = false; break; }
        for (File a : audio) {
            String uri = Uri.fromFile(a).toString();
            if (eachOwn) {
                Group g = new Group();
                setNames(g, stripExt(a.getName()), name);
                g.parts.add(new Part(a.getName(), uri));
                groups.put("dl|" + a.getAbsolutePath(), g);
            } else {
                Group g = groups.get(key);
                if (g == null) { g = new Group(); setNames(g, name, parentName); groups.put(key, g); }
                g.parts.add(new Part(prefix != null ? prefix + "/" + a.getName() : a.getName(), uri));
            }
        }
        if (!imgs.isEmpty()) {
            Group g = groups.get(key);
            if (g != null && g.cover == null) {
                imgs.sort((x, y) -> Boolean.compare(!x.getName().toLowerCase(java.util.Locale.ROOT).matches("^(cover|folder|front).*"), !y.getName().toLowerCase(java.util.Locale.ROOT).matches("^(cover|folder|front).*")));
                g.cover = Uri.fromFile(imgs.get(0)).toString();
            }
        }
        for (File d : dirs) {
            boolean disc = DISC.matcher(d.getName()).matches();
            walkFile(d, disc ? name : d.getName(), disc ? parentName : name, disc ? key : null, disc ? d.getName() : null, depth + 1, groups, false);
        }
    }

    private static boolean allM4b(List<String[]> audio) {
        if (audio.size() < 2) return false;
        for (String[] a : audio) if (!a[1].toLowerCase(java.util.Locale.ROOT).endsWith(".m4b")) return false;
        return true;
    }

    private static void setNames(Group g, String title, String parent) {
        title = title.replace('_', ' ').trim();
        int dash = title.indexOf(" - ");
        if (dash > 0) { g.author = title.substring(0, dash).trim(); g.title = title.substring(dash + 3).trim(); }
        else {
            g.title = title;
            g.author = parent != null && !parent.toLowerCase(java.util.Locale.ROOT).contains("audiobook") ? parent.replace('_', ' ') : "";
        }
    }

    private static String stripExt(String n) { int i = n.lastIndexOf('.'); return i > 0 ? n.substring(0, i) : n; }

    private static String nameOf(ContentResolver cr, Uri doc) {
        try (Cursor c = cr.query(doc, new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) { }
        return null;
    }

    // ---------- audiobook folders on the device's own storage (and USB drives) ----------

    static String audioPermission() {
        return Build.VERSION.SDK_INT >= 33 ? android.Manifest.permission.READ_MEDIA_AUDIO : android.Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    static boolean hasAudioPermission(Context c) {
        return c.checkSelfPermission(audioPermission()) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    @SuppressWarnings("deprecation")
    private static void deviceScan(Context ctx, Map<String, Group> groups) {
        ContentResolver cr = ctx.getContentResolver();
        Set<String> vols = Build.VERSION.SDK_INT >= 29 ? MediaStore.getExternalVolumeNames(ctx) : Collections.singleton("external");
        for (String vol : vols) {
            Uri base = Build.VERSION.SDK_INT >= 29 ? MediaStore.Audio.Media.getContentUri(vol) : MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
            String pathCol = Build.VERSION.SDK_INT >= 29 ? MediaStore.MediaColumns.RELATIVE_PATH : MediaStore.MediaColumns.DATA;
            try (Cursor c = cr.query(base, new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, pathCol}, null, null, null)) {
                while (c != null && c.moveToNext()) {
                    String n = c.getString(1), path = c.getString(2);
                    if (n == null || path == null) continue;
                    if (Build.VERSION.SDK_INT < 29) { int s = path.lastIndexOf('/'); path = s > 0 ? path.substring(0, s + 1) : ""; }
                    String lower = path.toLowerCase(java.util.Locale.ROOT);
                    boolean m4b = n.toLowerCase(java.util.Locale.ROOT).endsWith(".m4b");
                    if (!lower.contains("audiobook") && !m4b) continue;
                    String[] seg = path.replaceAll("/+$", "").split("/");
                    int last = seg.length - 1;
                    String folder = last >= 0 ? seg[last] : "";
                    if (last > 0 && DISC.matcher(folder).matches()) { last--; folder = seg[last]; }
                    String parent = last > 0 ? seg[last - 1] : null;
                    String uri = ContentUris.withAppendedId(base, c.getLong(0)).toString();
                    boolean own = m4b || folder.toLowerCase(java.util.Locale.ROOT).contains("audiobook") || folder.isEmpty();
                    String key = "ms|" + vol + "|" + (own ? path + n : String.join("/", java.util.Arrays.copyOf(seg, last + 1)));
                    Group g = groups.get(key);
                    if (g == null) {
                        g = new Group();
                        setNames(g, own ? stripExt(n) : folder, own ? (folder.toLowerCase(java.util.Locale.ROOT).contains("audiobook") ? null : folder) : parent);
                        groups.put(key, g);
                    }
                    g.parts.add(new Part(n, uri));
                }
            } catch (Exception ignored) { }
        }
    }

    // ---------- covers ----------

    /** Picture bytes for a cover: an image file, or the picture inside the first audio file ("art:"). */
    static byte[] cover(Context ctx, String u) {
        if (u == null || !allowed.contains(u)) return null;
        try {
            if (u.startsWith("art:")) {
                MediaMetadataRetriever r = new MediaMetadataRetriever();
                try { r.setDataSource(ctx, Uri.parse(u.substring(4))); return r.getEmbeddedPicture(); }
                finally { try { r.release(); } catch (Exception ignored) { } }
            }
            try (java.io.InputStream in = ctx.getContentResolver().openInputStream(Uri.parse(u))) {
                if (in == null) return null;
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0 && bo.size() < 8_000_000) bo.write(buf, 0, n);
                return bo.toByteArray();
            }
        } catch (Exception e) { return null; }
    }

    // ---------- helpers ----------

    static int natCompare(String a, String b) {
        int i = 0, j = 0, la = a.length(), lb = b.length();
        while (i < la && j < lb) {
            char ca = a.charAt(i), cb = b.charAt(j);
            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                int si = i, sj = j;
                while (i < la && Character.isDigit(a.charAt(i))) i++;
                while (j < lb && Character.isDigit(b.charAt(j))) j++;
                String na = a.substring(si, i).replaceFirst("^0+(?=.)", ""), nb = b.substring(sj, j).replaceFirst("^0+(?=.)", "");
                if (na.length() != nb.length()) return na.length() - nb.length();
                int c = na.compareTo(nb);
                if (c != 0) return c;
            } else {
                int c = Character.toLowerCase(ca) - Character.toLowerCase(cb);
                if (c != 0) return c;
                i++; j++;
            }
        }
        return (la - i) - (lb - j);
    }

    private static String hash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < 7; k++) sb.append(String.format("%02x", d[k]));
            return sb.toString();
        } catch (Exception e) { return Integer.toHexString(s.hashCode()); }
    }
}
