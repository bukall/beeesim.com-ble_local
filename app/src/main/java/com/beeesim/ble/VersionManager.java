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
        prefs = c.getSharedPreferences("app", Context.MODE_PRIVATE);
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

    File versionsDir() {
        File d = new File(ctx.getFilesDir(), "versions");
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

    synchronized List<Version> list() {
        List<Version> out = new ArrayList<>();
        for (String id : assetChildren("versions")) {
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
        File[] dirs = versionsDir().listFiles();
        if (dirs != null) {
            for (File d : dirs) {
                if (!d.isDirectory() || d.getName().startsWith(".")) continue;
                if (!new File(d, "site/ble/index.html").isFile()) continue;
                try {
                    File vj = new File(d, "version.json");
                    JSONObject o = vj.isFile() ? new JSONObject(readString(new FileInputStream(vj))) : new JSONObject();
                    Version v = parse(o, d.getName());
                    v.id = d.getName();
                    v.bundled = false;
                    v.dir = d;
                    boolean dup = false;
                    for (Version b : out) if (b.id.equals(v.id)) dup = true;
                    if (!dup) out.add(v);
                } catch (Exception ignored) { }
            }
        }
        // newest first
        out.sort((a, b) -> {
            int c = compareVersion(b.webVersion, a.webVersion);
            return c != 0 ? c : Long.compare(b.syncedAt, a.syncedAt);
        });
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

    void setActive(String id) {
        prefs.edit().putString("active_version", id).putBoolean("dirty", true).apply();
    }

    boolean delete(String id) {
        Version v = get(id);
        if (v == null || v.bundled) return false;
        Version a = active();
        if (a != null && a.id.equals(id)) return false;
        deleteRecursive(v.dir);
        PluginManager.get(ctx).dropVersionState(id);
        return true;
    }

    static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] c = f.listFiles();
        if (c != null) for (File x : c) deleteRecursive(x);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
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

    private static int parseInt(String s) {
        try { return Integer.parseInt(s.replaceAll("\\D", "")); } catch (Exception e) { return 0; }
    }
}
