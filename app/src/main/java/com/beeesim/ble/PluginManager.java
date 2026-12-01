package com.beeesim.ble;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Plugins are injected into the mirrored page at runtime; the website files are never modified.
 *
 * Sources (later overrides earlier when the id is the same):
 *   1. assets/plugins/&lt;id&gt;/plugin.json              built-in, shared by all versions
 *   2. &lt;version&gt;/plugins/&lt;id&gt;/plugin.json             shipped with / only for one source version
 *
 * Enabled state and settings are stored PER SOURCE VERSION ("&lt;versionId&gt;|&lt;pluginId&gt;|..."),
 * so switching versions also switches the whole plugin configuration.
 */
final class PluginManager {
    static final class Plugin {
        String id, name, description, version, author, runAt, origin;
        boolean defaultEnabled, compatible, required;
        int order;
        JSONObject manifest;
        JSONArray settingsSchema;
        final List<String> js = new ArrayList<>(), css = new ArrayList<>();
        String assetBase;     // builtin
        String versionBase;   // version-local, relative to version root
    }

    @android.annotation.SuppressLint("StaticFieldLeak")   // holds the APPLICATION context only (see get())
    private static PluginManager inst;
    private final VersionManager vm;
    private final Context ctx;
    private final SharedPreferences sp;

    static synchronized PluginManager get(Context c) {
        if (inst == null) inst = new PluginManager(c.getApplicationContext());
        return inst;
    }

    private PluginManager(Context c) {
        ctx = c;
        vm = VersionManager.get(c);
        sp = ExtPrefs.get(c, "plugins");
    }

    private Plugin parse(JSONObject m, VersionManager.Version v, String dirName) {
        Plugin p = new Plugin();
        p.manifest = m;
        // the id must match the directory: files are served from /__plugins__/<id>/ = <dir>/
        p.id = dirName;
        if (!m.optString("id", dirName).equals(dirName))
            android.util.Log.w("BeePlugins", "plugin.json id '" + m.optString("id") + "' != directory '" + dirName + "', using the directory");
        p.name = m.optString("name", p.id);
        p.description = m.optString("description", "");
        p.version = m.optString("version", "1.0.0");
        p.author = m.optString("author", "");
        p.runAt = m.optString("run_at", "document_start");
        p.defaultEnabled = m.optBoolean("default_enabled", true);
        p.required = m.optBoolean("required", false);
        p.order = m.optInt("order", 100);
        p.settingsSchema = m.optJSONArray("settings");
        if (p.settingsSchema == null) p.settingsSchema = new JSONArray();
        JSONArray js = m.optJSONArray("js"), css = m.optJSONArray("css");
        // a JSON null entry must be skipped, not turned into the literal path "null" (optString()
        // stringifies JSONObject.NULL that way) - that would inject a 404'ing src="null"/href="null"
        if (js != null) for (int i = 0; i < js.length(); i++) if (!js.isNull(i)) p.js.add(js.optString(i));
        if (css != null) for (int i = 0; i < css.length(); i++) if (!css.isNull(i)) p.css.add(css.optString(i));
        p.compatible = isCompatible(m.optJSONObject("compat"), v);
        return p;
    }

    /** compat: {"minWeb":"2.0.0","maxWeb":"2.9.9","versions":["2.3.6-DrmplIO0"]} – all optional */
    static boolean isCompatible(JSONObject c, VersionManager.Version v) {
        if (c == null || v == null) return true;
        String min = c.optString("minWeb", ""), max = c.optString("maxWeb", "");
        if (!min.isEmpty() && VersionManager.compareVersion(v.webVersion, min) < 0) return false;
        if (!max.isEmpty() && VersionManager.compareVersion(v.webVersion, max) > 0) return false;
        JSONArray ids = c.optJSONArray("versions");
        if (ids != null && ids.length() > 0) {
            for (int i = 0; i < ids.length(); i++) {
                String s = ids.optString(i);
                if (s.equals("*") || s.equals(v.id)) return true;
            }
            return false;
        }
        return true;
    }

    // built-in manifests are part of the APK: parsed once ([base, manifest] pairs)
    private List<Object[]> builtinManifests;

    private synchronized List<Object[]> builtinManifests() {
        if (builtinManifests == null) {
            List<Object[]> l = new ArrayList<>();
            for (String id : vm.assetChildren("plugins")) {
                String base = "plugins/" + id;
                if (!vm.assetExists(base + "/plugin.json")) continue;
                try { l.add(new Object[]{base, new JSONObject(VersionManager.readString(ctx.getAssets().open(base + "/plugin.json")))}); }
                catch (Exception e) { android.util.Log.w("BeePlugins", "bad manifest " + base + "/plugin.json: " + e); }
            }
            builtinManifests = l;
        }
        return builtinManifests;
    }

    List<Plugin> list(VersionManager.Version v) {
        Map<String, Plugin> map = new LinkedHashMap<>();
        for (Object[] bm : builtinManifests()) {
            String base = (String) bm[0];
            Plugin p = parse((JSONObject) bm[1], v, base.substring(base.lastIndexOf('/') + 1));
            p.assetBase = (String) bm[0];
            p.origin = "builtin";
            map.put(p.id, p);
        }
        if (v != null) {
            for (String id : vm.children(v, "plugins")) {
                String base = "plugins/" + id;
                if (!vm.exists(v, base + "/plugin.json")) continue;
                try {
                    Plugin p = parse(new JSONObject(VersionManager.readString(vm.open(v, base + "/plugin.json"))), v, id);
                    p.versionBase = base;
                    p.origin = "version";
                    map.put(p.id, p);
                } catch (Exception e) { android.util.Log.w("BeePlugins", "bad manifest " + v.id + "/" + base + "/plugin.json: " + e); }
            }
        }
        List<Plugin> out = new ArrayList<>(map.values());
        out.sort((a, b) -> a.order != b.order ? Integer.compare(a.order, b.order) : a.id.compareTo(b.id));
        return out;
    }

    Plugin find(VersionManager.Version v, String id) {
        for (Plugin p : list(v)) if (p.id.equals(id)) return p;
        return null;
    }

    private static String key(String vid, String pid, String k) { return vid + "|" + pid + "|" + k; }

    boolean isEnabled(VersionManager.Version v, Plugin p) {
        if (!p.compatible) return false;
        if (p.required) return true;
        if (v == null) return p.defaultEnabled;
        return sp.getBoolean(key(v.id, p.id, "enabled"), p.defaultEnabled);
    }

    void setEnabled(String vid, String pid, boolean on) {
        sp.edit().putBoolean(key(vid, pid, "enabled"), on).apply();
        markDirty();
    }

    JSONObject settings(VersionManager.Version v, Plugin p) {
        JSONObject out = new JSONObject();
        if (v == null) return out;   // same guard as isEnabled()/theme(): no version -> defaults only, never NPE
        try {
            for (int i = 0; i < p.settingsSchema.length(); i++) {
                JSONObject s = p.settingsSchema.optJSONObject(i);
                if (s != null && s.has("key")) out.put(s.getString("key"), s.opt("default"));
            }
            String stored = sp.getString(key(v.id, p.id, "settings"), null);
            if (stored != null) {
                JSONObject o = new JSONObject(stored);
                Iterator<String> it = o.keys();
                while (it.hasNext()) { String k = it.next(); out.put(k, o.get(k)); }
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** synchronized: the page (JavaBridge thread) and the settings screen may write the same plugin */
    synchronized void setSetting(String vid, String pid, String k, Object value, boolean dirty) {
        try {
            String stored = sp.getString(key(vid, pid, "settings"), null);
            JSONObject o = stored == null ? new JSONObject() : new JSONObject(stored);
            o.put(k, value == null ? JSONObject.NULL : value);
            sp.edit().putString(key(vid, pid, "settings"), o.toString()).apply();
            if (dirty) markDirty();
        } catch (Exception ignored) { }
    }

    /** a freshly downloaded version starts with a copy of the current version's configuration */
    void inheritState(String fromVid, String toVid) {
        if (fromVid == null || toVid == null || fromVid.equals(toVid)) return;
        SharedPreferences.Editor e = sp.edit();
        String prefix = fromVid + "|";
        for (Map.Entry<String, ?> en : sp.getAll().entrySet()) {
            if (!en.getKey().startsWith(prefix)) continue;
            String nk = toVid + "|" + en.getKey().substring(prefix.length());
            if (sp.contains(nk)) continue;
            Object val = en.getValue();
            if (val instanceof Boolean) e.putBoolean(nk, (Boolean) val);
            else if (val instanceof String) e.putString(nk, (String) val);
        }
        e.apply();
    }

    void dropVersionState(String vid) {
        SharedPreferences.Editor e = sp.edit();
        for (String k : sp.getAll().keySet()) if (k.startsWith(vid + "|")) e.remove(k);
        e.apply();
    }

    void resetVersion(String vid) { dropVersionState(vid); markDirty(); }

    InputStream open(VersionManager.Version v, Plugin p, String file) throws IOException {
        if (file.contains("..")) throw new IOException("bad path");
        if (p.versionBase != null) return vm.open(v, p.versionBase + "/" + file);
        if (!vm.assetExists(p.assetBase + "/" + file)) throw new IOException("not found");
        return ctx.getAssets().open(p.assetBase + "/" + file);
    }

    private void markDirty() {
        ExtPrefs.get(ctx, "app").edit().putBoolean("dirty", true).apply();
    }

    JSONObject toJson(VersionManager.Version v, Plugin p) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", p.id);
            o.put("name", p.name);
            o.put("description", p.description);
            o.put("version", p.version);
            o.put("author", p.author);
            o.put("origin", p.origin);
            o.put("compatible", p.compatible);
            o.put("required", p.required);
            o.put("enabled", isEnabled(v, p));
            o.put("settingsSchema", p.settingsSchema);
            o.put("settings", settings(v, p));
        } catch (Exception ignored) { }
        return o;
    }

    /** effective UI theme: "oled" | "dark" | "light" – driven by the dark-mode plugin of the active version */
    String theme() { return theme(vm.active()); }

    String theme(VersionManager.Version v) {
        if (v == null) return "light";
        Plugin p = find(v, "dark-mode");
        if (p == null || !isEnabled(v, p)) return "light";
        JSONObject s = settings(v, p);
        String mode = s.optString("mode", "oled");
        if ("system".equals(mode)) {
            boolean night = (ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
            return night ? (s.optBoolean("system_oled", true) ? "oled" : "dark") : "light";
        }
        return mode.equals("dark") || mode.equals("light") ? mode : "oled";
    }
}
