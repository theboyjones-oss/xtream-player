package org.xtreamplayer.app;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Saved sign-ins (Spotify, YouTube …), kept on this device only.
 *  - Encrypted with a key held in Android's hardware-backed key store: the key can't leave the device.
 *  - Stored in the app's "no backup" folder: never copied to Google's cloud backup or to another device,
 *    and never part of PanGaze's sync between devices.
 *  - The web pages can't read it: PanGaze types the details in only when you press the 🔑 button.
 */
final class Vault {
    private static final String ALIAS = "pangaze_vault";
    private static JSONObject data;

    private static File file(Context c) { return new File(c.getNoBackupFilesDir(), "signins.json"); }

    private static synchronized JSONObject load(Context c) {
        if (data != null) return data;
        try (FileInputStream in = new FileInputStream(file(c))) {
            byte[] b = new byte[(int) file(c).length()];
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            data = new JSONObject(new String(b, 0, n, StandardCharsets.UTF_8));
        } catch (Exception e) {
            data = new JSONObject();
        }
        if (data.optJSONObject("items") == null) try { data.put("items", new JSONObject()); } catch (Exception ignored) { }
        return data;
    }

    private static synchronized void store(Context c) {
        try (FileOutputStream out = new FileOutputStream(file(c))) {
            out.write(load(c).toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) { }
    }

    static boolean enabled(Context c) { return load(c).optBoolean("on", true); }

    static synchronized void setEnabled(Context c, boolean on) {
        try { load(c).put("on", on); } catch (Exception ignored) { }
        store(c);
    }

    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) return ((KeyStore.SecretKeyEntry) ks.getEntry(ALIAS, null)).getSecretKey();
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        return kg.generateKey();
    }

    private static String seal(String plain) throws Exception {
        Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
        ci.init(Cipher.ENCRYPT_MODE, key());
        byte[] iv = ci.getIV(), ct = ci.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        byte[] all = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, all, 0, iv.length);
        System.arraycopy(ct, 0, all, iv.length, ct.length);
        return Base64.encodeToString(all, Base64.NO_WRAP);
    }

    private static String open(String sealed) throws Exception {
        byte[] all = Base64.decode(sealed, Base64.NO_WRAP);
        Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
        ci.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, all, 0, 12));
        return new String(ci.doFinal(all, 12, all.length - 12), StandardCharsets.UTF_8);
    }

    /** {user, pass, url} for a site ("spotify", "youtube"), or null. */
    static synchronized JSONObject get(Context c, String site) {
        JSONObject it = load(c).optJSONObject("items").optJSONObject(site);
        if (it == null) return null;
        try { return new JSONObject(open(it.optString("enc"))); } catch (Exception e) { return null; }
    }

    static synchronized boolean save(Context c, String site, String user, String pass, String url) {
        try {
            JSONObject secret = new JSONObject().put("user", user).put("pass", pass).put("url", url);
            load(c).optJSONObject("items").put(site, new JSONObject().put("enc", seal(secret.toString())).put("t", System.currentTimeMillis()));
            store(c);
            return true;
        } catch (Exception e) { return false; }
    }

    static synchronized void delete(Context c, String site) {
        if (site == null || site.isEmpty()) { try { load(c).put("items", new JSONObject()); } catch (Exception ignored) { } }
        else load(c).optJSONObject("items").remove(site);
        store(c);
    }

    /** For Settings: which sites have a saved sign-in, and the user name (never the password). */
    static synchronized JSONArray list(Context c) {
        JSONArray out = new JSONArray();
        JSONObject items = load(c).optJSONObject("items");
        java.util.Iterator<String> k = items.keys();
        while (k.hasNext()) {
            String site = k.next();
            JSONObject s = get(c, site);
            try { out.put(new JSONObject().put("site", site).put("user", s == null ? "(can't be read)" : s.optString("user")).put("t", items.optJSONObject(site).optLong("t"))); }
            catch (Exception ignored) { }
        }
        return out;
    }
}
