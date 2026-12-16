package com.beeesim.ble;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 插件在运行时注入镜像页面；网站文件从不修改。
 *
 * 来源（id 相同时后者覆盖前者）：
 *   1. assets/plugins/&lt;id&gt;/plugin.json              内置，所有版本共用
 *   2. &lt;version&gt;/plugins/&lt;id&gt;/plugin.json             随某个源版本附带 / 仅用于该源版本
 *
 * 启用状态和设置按源版本分别存储（"&lt;versionId&gt;|&lt;pluginId&gt;|..."），
 * 因此切换版本也会切换整套插件配置。
 */
final class PluginManager {
    static final class Plugin {
        String id, name, description, version, author, runAt, origin;
        boolean defaultEnabled, compatible, required;
        int order;
        JSONObject manifest;
        JSONArray settingsSchema;
        final List<String> js = new ArrayList<>(), css = new ArrayList<>();
        String assetBase;     // 内置
        String versionBase;   // 版本自带，相对于版本根目录
    }

    @android.annotation.SuppressLint("StaticFieldLeak")   // 只持有 APPLICATION context（见 get()）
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
        // id 必须与目录名一致：文件从 /__plugins__/<id>/ = <dir>/ 提供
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
        // JSON null 条目必须跳过，而不是变成字面路径 "null"（optString()
        // 会把 JSONObject.NULL 这样转成字符串）——那会注入一个 404 的 src="null"/href="null"
        if (js != null) for (int i = 0; i < js.length(); i++) if (!js.isNull(i)) p.js.add(js.optString(i));
        if (css != null) for (int i = 0; i < css.length(); i++) if (!css.isNull(i)) p.css.add(css.optString(i));
        p.compatible = isCompatible(m.optJSONObject("compat"), v);
        return p;
    }

    /** compat：{"minWeb":"2.0.0","maxWeb":"2.9.9","versions":["2.3.6-DrmplIO0"]}——均为可选 */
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

    // 内置清单是 APK 的一部分：只解析一次（[base, manifest] 对）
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

    // 版本自带插件清单：按版本 id 缓存；任一 plugin.json 的文件时间戳变化时才重新读盘解析
    // （只看目录 mtime/条目数会漏掉“原地改写 plugin.json”的情况）
    private final java.util.Map<String, Object[]> versionManifests = new java.util.HashMap<>();

    private synchronized List<Object[]> versionManifests(VersionManager.Version v) {
        if (v == null) return new ArrayList<>();
        List<String> ids = vm.children(v, "plugins");
        StringBuilder stampBuf = new StringBuilder();
        for (String id : ids) {
            long mt = -1, len = -1;
            if (v.dir != null) {
                File mf = new File(new File(new File(v.dir, "plugins"), id), "plugin.json");
                if (mf.isFile()) { mt = mf.lastModified(); len = mf.length(); }
            }
            stampBuf.append(id).append('@').append(mt).append('#').append(len).append(';');
        }
        String stamp = stampBuf.toString();
        Object[] c = versionManifests.get(v.id);
        if (c != null && stamp.equals(c[0])) {
            @SuppressWarnings("unchecked")
            List<Object[]> hit = (List<Object[]>) c[1];
            return hit;
        }
        List<Object[]> l = new ArrayList<>();
        for (String id : ids) {
            String base = "plugins/" + id;
            if (!vm.exists(v, base + "/plugin.json")) continue;
            try {
                l.add(new Object[]{base, new JSONObject(VersionManager.readString(vm.open(v, base + "/plugin.json")))});
            } catch (Exception e) { android.util.Log.w("BeePlugins", "bad manifest " + v.id + "/" + base + "/plugin.json: " + e); }
        }
        versionManifests.put(v.id, new Object[]{stamp, l});
        return l;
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
        for (Object[] bm : versionManifests(v)) {
            String base = (String) bm[0];
            Plugin p = parse((JSONObject) bm[1], v, base.substring(base.lastIndexOf('/') + 1));
            p.versionBase = base;
            p.origin = "version";
            map.put(p.id, p);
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

    boolean setEnabled(String vid, String pid, boolean on) {
        boolean ok = sp.edit().putBoolean(key(vid, pid, "enabled"), on).commit();
        if (ok) markDirty();
        return ok;
    }

    JSONObject settings(VersionManager.Version v, Plugin p) {
        JSONObject out = new JSONObject();
        if (v == null) return out;   // 与 isEnabled()/theme() 相同的防护：没有版本 -> 只返回默认值，绝不 NPE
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

    /**
     * synchronized：页面（JavaBridge 线程）和设置页可能写同一个插件。
     * 用 commit() 同步落盘并返回是否成功：调用方（尤其是 es9-direct 把宽松 TLS 恢复为 strict）
     * 需要知道设置真的写进去了，而不是只改在内存里。
     */
    synchronized boolean setSetting(String vid, String pid, String k, Object value, boolean dirty) {
        try {
            String stored = sp.getString(key(vid, pid, "settings"), null);
            JSONObject o = stored == null ? new JSONObject() : new JSONObject(stored);
            o.put(k, value == null ? JSONObject.NULL : value);
            if (!sp.edit().putString(key(vid, pid, "settings"), o.toString()).commit()) return false;
            if (dirty) markDirty();
            return true;
        } catch (Exception e) {
            android.util.Log.w("BeePlugins", "could not save setting " + vid + "|" + pid + "|" + k + ": " + e);
            return false;
        }
    }

    /** 新下载的版本以当前版本配置的副本作为初始配置 */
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

    /** 实际生效的 UI 主题："oled" | "dark" | "light"——由当前版本的 dark-mode 插件决定 */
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
