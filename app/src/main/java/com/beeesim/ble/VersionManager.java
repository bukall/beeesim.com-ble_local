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
 * 网站“源码版本”。每个版本都是 https://beeesim.com/ble/ 的一份完整、
 * 未经改动的镜像：
 *   bundled    -> assets/versions/&lt;id&gt;/{version.json, site/..., plugins/...}
 *   downloaded -> files/versions/&lt;id&gt;/{version.json, site/..., plugins/...}
 * id 为 "&lt;webVersion&gt;-&lt;入口 chunk hash&gt;"，例如 2.3.6-DrmplIO0。
 */
final class VersionManager {
    static final class Version {
        String id, webVersion, entry, source, url;
        long syncedAt, bytes;
        int files;
        boolean bundled;
        File dir;            // 仅已下载版本
        String assetBase;    // 仅内置版本，例如 versions/2.3.6-x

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

    @android.annotation.SuppressLint("StaticFieldLeak")   // 只持有 APPLICATION context（见 get()）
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

    /** files/versions/<id>：已下载的网站副本。实际所在位置见 App.dataDir()。 */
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

    // 内置版本运行时永不变化：只读一次。已下载版本仅在其目录 / version.json
    // 变化时才重新读取（也能识别测试套件推送进来的版本）。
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
        // 最新的排在前面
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
            if (id.startsWith(".")) continue;   // 与已下载版本同一规则（跳过 .tmp-* 残留）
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
        // 默认：最新的内置版本
        for (Version v : all) if (v.bundled) return v;
        return all.isEmpty() ? null : all.get(0);
    }

    /**
     * APK 更新带来更新的内置网站版本后：如果用户固定了某个旧版本，
     * 就切换到新版本（继承插件配置），并告诉用户如何切回。
     * 返回要显示的提示，或 null。首次安装时只记录内置版本。
     */
    String adoptNewBundled() {
        Set<String> seen = prefs.getStringSet("bundled_seen", null);
        List<Version> all = list();
        Set<String> now = new HashSet<>();
        Version newest = null;
        for (Version v : all) if (v.bundled) { now.add(v.id); if (newest == null) newest = v; }   // list() 最新的排在前面
        prefs.edit().putStringSet("bundled_seen", now).apply();
        carryOverConfig();
        Version cur = active();
        boolean pinned = prefs.getString("active_version", null) != null;
        if (seen == null || newest == null || seen.contains(newest.id)) return null;
        if (cur == null || cur.id.equals(newest.id) || compareVersion(newest.webVersion, cur.webVersion) <= 0) return null;
        if (!pinned) return null;   // 未固定：本来就是最新版本
        PluginManager.get(ctx).inheritState(cur.id, newest.id);
        prefs.edit().putString("active_version", newest.id).apply();
        return I18n.t("已切换到 App 自带的新版网页 v" + newest.webVersion + "（原版本 v" + cur.webVersion + " 仍保留，可在设置 → 源码版本中切回）",
                "Switched to the newer built-in website v" + newest.webVersion + " (v" + cur.webVersion + " is kept: Settings → Source versions)");
    }

    /**
     * 实际运行的版本可能在用户没有选择的情况下发生变化：
     *  - 未固定（通常情况）：active() 跟随最新的内置版本，因此 APK 更新后
     *    会悄悄运行一个新的版本 id；
     *  - 固定的版本已不存在（被更新的 APK 移除）：active() 回退。
     * 插件配置按版本 id 存储，所以新 id 会从空配置开始——每个插件都是
     * 默认值，eSIM 直连插件悄悄变成关闭。因此把之前运行的版本的配置带过来
     * （inheritState 只填新版本尚没有的键；手动切换走 setActive，
     * 各版本保留自己的配置）。
     * 幂等且开销小；由 Application.onCreate 调用（任何入口，包括直接进入设置的快捷方式），
     * adoptNewBundled 也会再调用一次。
     */
    synchronized void carryOverConfig() {
        Version cur = active();
        if (cur == null) return;
        String pinnedId = prefs.getString("active_version", null);
        String last = prefs.getString("last_active", null);
        SharedPreferences.Editor e = prefs.edit();
        if (pinnedId != null && get(pinnedId) == null) {
            // 固定的版本已不存在：重新跟随最新版本，并沿用固定版本的配置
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
        // 明确的选择：该版本保留自己的配置（下次启动时不做配置继承）
        prefs.edit().putString("last_active", id).putString("active_version", id).putBoolean("dirty", true).apply();
    }

    /** 主页面此刻正在提供的版本（由 LocalAssetServer.reload 设置） */
    volatile String inUse;

    boolean delete(String id) {
        Version v = get(id);
        if (v == null || v.bundled) return false;
        Version a = active();
        if (a != null && a.id.equals(id)) return false;
        // 已在设置里切走，但主页面在重新加载前仍在运行它
        if (id.equals(inUse)) return false;
        boolean ok = deleteRecursive(v.dir);
        // list()/readDownloaded() 只在 index.html 仍存在时才列出已下载版本；
        // 如果部分删除恰好留下了 index.html（v.dir 下别处某个无关的被锁定文件
        // 没删掉），用户仍会看到这个版本，而它的插件配置却已被清空。
        // 所以只有当版本在用户看来确实已消失时才丢弃配置，而不是仅仅因为某次删除尝试失败。
        if (!new File(v.dir, "site/ble/index.html").isFile()) {
            PluginManager.get(ctx).dropVersionState(id);
        }
        if (!ok) android.util.Log.w("BeeVersions", "could not delete everything in " + v.dir);
        return ok;
    }

    /** 之后 f 已不存在时返回 true */
    static boolean deleteRecursive(File f) {
        if (f == null || !f.exists()) return true;
        File[] c = f.listFiles();
        if (c != null) for (File x : c) deleteRecursive(x);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
        return !f.exists();
    }

    /** rel 相对于版本根目录，例如 "site/ble/index.html" 或 "plugins/x/main.js" */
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

    /** 版本号某一段开头的数字（"6-beta1" 取 "6"，而不是把 "6"+"1" 拼起来） */
    private static int parseInt(String s) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\d+").matcher(s);
        if (!m.find()) return 0;
        try { return Integer.parseInt(m.group()); } catch (Exception e) { return 0; }
    }
}
