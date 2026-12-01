package com.beeesim.ble;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Website "source versions". Each version is a complete, untouched mirror of
 * https://beeesim.com/ble/ :
 *   bundled    -> assets/versions/&lt;id&gt;/{version.json, site/..., plugins/...}
 *   downloaded -> files/versions/&lt;id&gt;/{version.json, site/..., plugins/...}
 * The id is "&lt;webVersion&gt;-&lt;entry chunk hash&gt;", e.g. 2.3.6-DrmplIO0.
 */
final class VersionManager {
    static final class Version {
        String id, webVersion, entry, source, url;
        long syncedAt, bytes;
        int files;
        boolean bundled;
        File dir;            // downloaded only
        String assetBase;    // bundled only, e.g. versions/2.3.6-x

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("webVersion", webVersion);
                o.put("entry", entry);
                o.put("source", bundled ? "bundled" : "downloaded");
                o.put("syncedAt", syncedAt);
                o.put("files", files);
                o.put("bytes", bytes);
                o.put("url", url);
            } catch (Exception ignored) { }
            return o;
        }
    }

    @android.annotation.SuppressLint("StaticFieldLeak")   // holds the APPLICATION context only (see get())
    private static VersionManager inst;
    private final Context ctx;
    private final AssetManager am;
    private final SharedPreferences prefs;
    private final Set<String> assetFiles = new HashSet<>();

    static synchronized VersionManager get(Context c) {
        if (inst == null) inst = new VersionManager(c.getApplicationContext());
        return inst;
    }

    private VersionManager(Context c) {
        ctx = c;
        am = c.getAssets();
        prefs = ExtPrefs.get(c, "app");
        scanAssets("versions");
        scanAssets("plugins");
        scanAssets("core");
        scanAssets("shell");
    }

    private void scanAssets(String dir) {
        try {
            String[] l = am.list(dir);
            if (l == null || l.length == 0) {
                assetFiles.add(dir);
                return;
            }
            for (String n : l) scanAssets(dir + "/" + n);
        } catch (IOException ignored) { }
    }

    boolean assetExists(String path) { return assetFiles.contains(path); }

    List<String> assetChildren(String dir) {
        List<String> out = new ArrayList<>();
        try {
            String[] l = am.list(dir);
            if (l != null) Collections.addAll(out, l);
        } catch (IOException ignored) { }
        return out;
    }

    /** files/versions/<id>: downloaded website copies. See App.dataDir() for where this lives. */
    File versionsDir() {
        File d = new File(App.dataDir(ctx), "versions");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    static String readString(InputStream in) throws IOException {
        try (InputStream s = in; ByteArrayOutputStream b = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = s.read(buf)) > 0) b.write(buf, 0, n);
            return b.toString(StandardCharsets.UTF_8.name());
        }
    }

    private Version parse(JSONObject o, String fallbackId) {
        Version v = new Version();
        v.id = o.optString("id", fallbackId);
        v.webVersion = o.optString("webVersion", "?");
        v.entry = o.optString("entry", "");
        v.source = o.optString("source", "");
        v.url = o.optString("url", "https://beeesim.com/ble/");
        v.syncedAt = o.optLong("syncedAt", 0);
        v.files = o.optInt("files", 0);
        v.bytes = o.optLong("bytes", 0);
        return v;
    }

    // Bundled versions never change at runtime: read once. Downloaded ones are re-read only when their
    // directory / version.json changed (also picks up versions pushed by the test suite).
    private List<Version> bundledCache;
    private final java.util.Map<String, Object[]> downloadedCache = new java.util.HashMap<>();

    synchronized List<Version> list() {
        if (bundledCache == null) bundledCache = listBundled();
        List<Version> out = new ArrayList<>(bundledCache);
        java.util.Set<String> present = new HashSet<>();
        File[] dirs = versionsDir().listFiles();
        if (dirs != null) {
            for (File d : dirs) {
                if (!d.isDirectory() || d.getName().startsWith(".")) continue;
                File vj = new File(d, "version.json"), idx = new File(d, "site/ble/index.html");
                String stamp = d.lastModified() + "|" + vj.lastModified() + "|" + idx.isFile();
                present.add(d.getName());
                Object[] c = downloadedCache.get(d.getName());
                Version v;
                if (c != null && stamp.equals(c[0])) v = (Version) c[1];
                else {
                    v = readDownloaded(d);
                    downloadedCache.put(d.getName(), new Object[]{stamp, v});
                }
                if (v == null) continue;
                boolean dup = false;
                for (Version b : out) if (b.id.equals(v.id)) dup = true;
                if (!dup) out.add(v);
            }
        }
        downloadedCache.keySet().retainAll(present);
        // newest first
        out.sort((a, b) -> {
            int c = compareVersion(b.webVersion, a.webVersion);
            return c != 0 ? c : Long.compare(b.syncedAt, a.syncedAt);
        });
        return out;
    }

    private Version readDownloaded(File d) {
        if (!new File(d, "site/ble/index.html").isFile()) return null;
        try {
            File vj = new File(d, "version.json");
            JSONObject o = vj.isFile() ? new JSONObject(readString(new FileInputStream(vj))) : new JSONObject();
            Version v = parse(o, d.getName());
            v.id = d.getName();
            v.bundled = false;
            v.dir = d;
            return v;
        } catch (Exception e) {
            return null;
        }
    }

    private List<Version> listBundled() {
        List<Version> out = new ArrayList<>();
        for (String id : assetChildren("versions")) {
            if (id.startsWith(".")) continue;   // same rule as downloaded versions (.tmp-* leftovers)
            String base = "versions/" + id;
            if (!assetExists(base + "/site/ble/index.html")) continue;
            try {
                JSONObject o = assetExists(base + "/version.json")
                        ? new JSONObject(readString(am.open(base + "/version.json"))) : new JSONObject();
                Version v = parse(o, id);
                v.id = id;
                v.bundled = true;
                v.assetBase = base;
                out.add(v);
            } catch (Exception ignored) { }
        }
        return out;
    }

    Version get(String id) {
        if (id == null) return null;
        for (Version v : list()) if (v.id.equals(id)) return v;
        return null;
    }

    Version active() {
        List<Version> all = list();
        String id = prefs.getString("active_version", null);
        for (Version v : all) if (v.id.equals(id)) return v;
        // default: newest bundled version
        for (Version v : all) if (v.bundled) return v;
        return all.isEmpty() ? null : all.get(0);
    }

    /**
     * After an APK update with a NEWER bundled website version: if the user had pinned an older
     * version, switch to the new one (plugin config is inherited) and tell them how to go back.
     * Returns the message to show, or null. First install only records the bundled versions.
     */
    String adoptNewBundled() {
        Set<String> seen = prefs.getStringSet("bundled_seen", null);
        List<Version> all = list();
        Set<String> now = new HashSet<>();
        Version newest = null;
        for (Version v : all) if (v.bundled) { now.add(v.id); if (newest == null) newest = v; }   // list() is newest first
        prefs.edit().putStringSet("bundled_seen", now).apply();
        carryOverConfig();
        Version cur = active();
        boolean pinned = prefs.getString("active_version", null) != null;
        if (seen == null || newest == null || seen.contains(newest.id)) return null;
        if (cur == null || cur.id.equals(newest.id) || compareVersion(newest.webVersion, cur.webVersion) <= 0) return null;
        if (!pinned) return null;   // not pinned: already the newest
        PluginManager.get(ctx).inheritState(cur.id, newest.id);
        prefs.edit().putString("active_version", newest.id).apply();
        return I18n.t("已切换到 App 自带的新版网页 v" + newest.webVersion + "（原版本 v" + cur.webVersion + " 仍保留，可在设置 → 源码版本中切回）",
                "Switched to the newer built-in website v" + newest.webVersion + " (v" + cur.webVersion + " is kept: Settings → Source versions)");
    }

    /**
     * The version that runs can change WITHOUT the user choosing it:
     *  - not pinned (the usual case): active() follows the newest bundled version, so an APK update
     *    silently runs a NEW version id;
     *  - pinned to a version that no longer exists (removed from a newer APK): active() falls back.
     * Plugin config is stored per version id, so the new id would start empty - every plugin at its
     * default, the eSIM direct plugin quietly OFF. Carry the config over from the version that ran
     * before (inheritState only fills keys the new version does not have yet; a manual switch goes
     * through setActive and keeps each version's own config).
     * Idempotent and cheap; called from Application.onCreate (any entry point, also a shortcut straight
     * into Settings) and again by adoptNewBundled.
     */
    synchronized void carryOverConfig() {
        Version cur = active();
        if (cur == null) return;
        String pinnedId = prefs.getString("active_version", null);
        String last = prefs.getString("last_active", null);
        SharedPreferences.Editor e = prefs.edit();
        if (pinnedId != null && get(pinnedId) == null) {
            // the pinned version is gone: follow the newest again, with the pinned version's config
            if (last == null) last = pinnedId;
            e.remove("active_version");
            android.util.Log.i("BeeVersions", "pinned version " + pinnedId + " no longer exists, following " + cur.id);
        }
        if (last != null && !last.equals(cur.id)) {
            PluginManager.get(ctx).inheritState(last, cur.id);
            android.util.Log.i("BeeVersions", "plugin config carried over " + last + " -> " + cur.id);
        }
        if (!cur.id.equals(last)) e.putString("last_active", cur.id);
        e.apply();
    }

    void setActive(String id) {
        // an explicit choice: this version keeps its own config (no carry-over on the next start)
        prefs.edit().putString("last_active", id).putString("active_version", id).putBoolean("dirty", true).apply();
    }

    /** version the main page is serving right now (set by LocalAssetServer.reload) */
    volatile String inUse;

    boolean delete(String id) {
        Version v = get(id);
        if (v == null || v.bundled) return false;
        Version a = active();
        if (a != null && a.id.equals(id)) return false;
        // switched away in Settings but the main page still runs it until it reloads
        if (id.equals(inUse)) return false;
        boolean ok = deleteRecursive(v.dir);
        // list()/readDownloaded() only ever surfaces a downloaded version while its index.html still
        // exists; a partial delete that happens to leave index.html behind (some unrelated locked
        // file elsewhere under v.dir failed to delete) would otherwise still show the version to the
        // user with its plugin config already wiped. Only drop the config once the version is really
        // gone from the user's point of view, not merely because SOME delete attempt failed.
        if (!new File(v.dir, "site/ble/index.html").isFile()) {
            PluginManager.get(ctx).dropVersionState(id);
        }
        if (!ok) android.util.Log.w("BeeVersions", "could not delete everything in " + v.dir);
        return ok;
    }

    /** true when f no longer exists afterwards */
    static boolean deleteRecursive(File f) {
        if (f == null || !f.exists()) return true;
        File[] c = f.listFiles();
        if (c != null) for (File x : c) deleteRecursive(x);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
        return !f.exists();
    }

    /** rel is relative to the version root, e.g. "site/ble/index.html" or "plugins/x/main.js" */
    boolean exists(Version v, String rel) {
        if (v == null || rel.contains("..")) return false;
        if (v.bundled) return assetExists(v.assetBase + "/" + rel);
        return new File(v.dir, rel).isFile();
    }

    InputStream open(Version v, String rel) throws IOException {
        if (!exists(v, rel)) throw new IOException("not found: " + rel);
        if (v.bundled) return am.open(v.assetBase + "/" + rel);
        return new FileInputStream(new File(v.dir, rel));
    }

    List<String> children(Version v, String rel) {
        if (v.bundled) return assetChildren(v.assetBase + "/" + rel);
        List<String> out = new ArrayList<>();
        File[] l = new File(v.dir, rel).listFiles();
        if (l != null) for (File f : l) out.add(f.getName());
        return out;
    }

    static int compareVersion(String a, String b) {
        String[] x = (a == null ? "" : a).split("\\."), y = (b == null ? "" : b).split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? parseInt(x[i]) : 0, q = i < y.length ? parseInt(y[i]) : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }

    /** leading digits of a version segment ("6" of "6-beta1", not "6"+"1" concatenated) */
    private static int parseInt(String s) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\d+").matcher(s);
        if (!m.find()) return 0;
        try { return Integer.parseInt(m.group()); } catch (Exception e) { return 0; }
    }
}
