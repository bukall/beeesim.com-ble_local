package com.beeesim.ble;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;


/** 设置页的 JavaScript 接口（window.BeeShell）。所有方法都返回 JSON 字符串。 */
final class ShellBridge {
    private final SettingsActivity act;
    private final WebView web;
    private final VersionManager vm;
    private final PluginManager pm;
    private final SharedPreferences app;
    private final Handler main = new Handler(Looper.getMainLooper());

    /** 为本页面接收同步（可能已在运行）的事件 */
    private final SiteSync.Listener syncListener = new SiteSync.Listener() {
        long last;
        @Override public void progress(int files, String path) {
            long now = System.currentTimeMillis();
            if (now - last < 120) return;
            last = now;
            try { emit("sync", new JSONObject().put("files", files).put("path", path)); } catch (Exception ignored) { }
        }
        @Override public void done(boolean ok, String id, boolean existed, String message) {
            try {
                emit("syncDone", new JSONObject().put("ok", ok).put("id", id == null ? JSONObject.NULL : id)
                        .put("existed", existed).put("message", message).put("seq", SiteSync.resultSeq()));
            } catch (Exception ignored) { }
        }
    };

    ShellBridge(SettingsActivity a, WebView w) {
        act = a;
        web = w;
        vm = VersionManager.get(a);
        pm = PluginManager.get(a);
        app = ExtPrefs.get(a, "app");
        SiteSync.attach(syncListener);
    }

    /** 由 SettingsActivity.onDestroy 调用：不再向这个（已销毁的）页面发送同步事件 */
    void detach() { SiteSync.detach(syncListener); }

    private void emit(String type, JSONObject data) {
        main.post(() -> {
            if (act.isFinishing() || act.isDestroyed()) return;   // 页面已不在
            web.evaluateJavascript("window.shell&&shell.onEvent(" + JSONObject.quote(type) + "," + data + ")", null);
        });
    }

    @JavascriptInterface
    public String state() {
        if (!act.isTrustedPage()) return "null";
        JSONObject o = new JSONObject();
        try {
            JSONObject a = new JSONObject();
            PackageInfo pi = act.getPackageManager().getPackageInfo(act.getPackageName(), 0);
            a.put("versionName", pi.versionName);
            a.put("versionCode", Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode);
            a.put("package", act.getPackageName());
            a.put("android", Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")");
            a.put("model", Build.MANUFACTURER + " " + Build.MODEL);
            String wv = "";
            if (Build.VERSION.SDK_INT >= 26) {
                @android.annotation.SuppressLint("WebViewApiAvailability")   // 本应用不用 AndroidX；已由 SDK >= 26 判断保护
                PackageInfo w = WebView.getCurrentWebViewPackage();
                if (w != null) wv = w.packageName + " " + w.versionName;
            }
            a.put("webview", wv);
            o.put("app", a);
            o.put("theme", pm.theme());
            VersionManager.Version act0 = vm.active();
            o.put("activeId", act0 == null ? JSONObject.NULL : act0.id);
            JSONArray arr = new JSONArray();
            for (VersionManager.Version v : vm.list()) {
                JSONObject j = v.toJson();
                j.put("active", act0 != null && act0.id.equals(v.id));
                arr.put(j);
            }
            o.put("versions", arr);
            o.put("syncing", SiteSync.isRunning());
            JSONObject prog = SiteSync.progress();
            o.put("syncProgress", prog == null ? JSONObject.NULL : prog);
            JSONObject prefs = new JSONObject();
            prefs.put("web_debug", app.getBoolean("web_debug", false));
            prefs.put("exit_confirm", app.getBoolean("exit_confirm", true));
            prefs.put("log_data", app.getBoolean("log_data", BleLog.mirror));
            o.put("prefs", prefs);
        } catch (Exception e) {
            try { o.put("error", e.getMessage()); } catch (Exception ignored) { }
        }
        return o.toString();
    }

    @JavascriptInterface
    public String plugins(String vid) {
        if (!act.isTrustedPage()) return "null";
        VersionManager.Version v = vid == null || vid.isEmpty() ? vm.active() : vm.get(vid);
        JSONArray arr = new JSONArray();
        if (v != null) for (PluginManager.Plugin p : pm.list(v)) arr.put(pm.toJson(v, p));
        return arr.toString();
    }

    @JavascriptInterface
    public void setPluginEnabled(String vid, String pid, boolean on) {
        if (!act.isTrustedPage()) return;
        if (!pm.setEnabled(vid, pid, on)) {
            main.post(() -> Toast.makeText(act, I18n.t("设置保存失败", "Could not save the setting"), Toast.LENGTH_SHORT).show());
        }
        act.applyTheme();
    }

    @JavascriptInterface
    public void setPluginSetting(String vid, String pid, String key, String json) {
        if (!act.isTrustedPage()) return;
        Object val;
        try { val = new JSONTokener(json).nextValue(); } catch (Exception e) { val = json; }
        if (!pm.setSetting(vid, pid, key, val, true)) {
            main.post(() -> Toast.makeText(act, I18n.t("设置保存失败", "Could not save the setting"), Toast.LENGTH_SHORT).show());
        }
        act.applyTheme();
    }

    @JavascriptInterface
    public void resetPlugins(String vid) {
        if (!act.isTrustedPage()) return;
        pm.resetVersion(vid);
        act.applyTheme();
    }

    @JavascriptInterface
    public boolean activate(String vid) {
        if (!act.isTrustedPage()) return false;
        if (vm.get(vid) == null) return false;   // 版本已不存在时，调用方不能报告成功
        vm.setActive(vid);
        act.applyTheme();
        return true;
    }

    @JavascriptInterface
    public boolean remove(String vid) {
        if (!act.isTrustedPage()) return false;
        return vm.delete(vid);
    }

    /** 已有同步在运行时返回 false（其事件仍会送到本页面） */
    @JavascriptInterface
    public boolean sync() {
        if (!act.isTrustedPage()) return false;
        SiteSync.attach(syncListener);
        return SiteSync.start(act);
    }

    /** 在没有打开设置页时完成的同步结果，JSON 格式（或 "null"），只返回一次 */
    @JavascriptInterface
    public String takeSyncResult() {
        if (!act.isTrustedPage()) return "null";
        JSONObject r = SiteSync.takeResult();
        return r == null ? "null" : r.toString();
    }

    @JavascriptInterface
    public void clearCache() {
        if (!act.isTrustedPage()) return;
        main.post(() -> {
            web.clearCache(true);
            // 这里清的是设置页“自己的” WebView；主页面在另一个 Activity/WebView 中，
            // 要到它下一次 onResume() 才会看到 "dirty"（见 MainActivity）
            app.edit().putBoolean("clear_main_webview_cache", true).apply();
            app.edit().putBoolean("dirty", true).apply();
            Toast.makeText(act, I18n.t("网页缓存已清除", "Web cache cleared"), Toast.LENGTH_SHORT).show();
        });
    }

    @JavascriptInterface
    public void clearData() {
        if (!act.isTrustedPage()) return;
        main.post(() -> {
            WebStorage.getInstance().deleteAllData();
            web.clearCache(true);
            app.edit().putBoolean("clear_main_webview_cache", true).apply();   // 见 MainActivity.onResume()
            BleLog.clearEsim();   // 已保存的 eSIM 直连下载日志（SM-DP+ 主机、时间）随网页数据一起清除
            CookieManager.getInstance().removeAllCookies(done -> {
                CookieManager.getInstance().flush();
                app.edit().putBoolean("dirty", true).apply();
                main.post(() -> Toast.makeText(act, I18n.t("网页数据已清除（登录状态、蓝牙设置、eSIM 直连日志等已重置）", "Web data cleared (login, Bluetooth settings, eSIM direct log… were reset)"), Toast.LENGTH_LONG).show());
            });
        });
    }

    @JavascriptInterface
    public String bleLog() {
        if (!act.isTrustedPage()) return "null";
        return BleLog.dump();
    }

    /** 已保存的 eSIM 直连下载日志（files/logs/esim.log，重启后仍保留） */
    @JavascriptInterface
    public String esimLog() {
        if (!act.isTrustedPage()) return "null";
        return BleLog.dumpEsim();
    }

    @JavascriptInterface
    public long esimLogSize() {
        if (!act.isTrustedPage()) return -1;
        return BleLog.esimSize();
    }

    @JavascriptInterface
    public void esimLogClear() {
        if (!act.isTrustedPage()) return;
        BleLog.clearEsim();
    }

    @JavascriptInterface
    public void bleLogClear() {
        if (!act.isTrustedPage()) return;
        BleLog.clear();
    }

    @JavascriptInterface
    public void copy(String text) {
        if (!act.isTrustedPage()) return;
        main.post(() -> {
            ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("BeeSIM", text));
            Toast.makeText(act, I18n.t("已复制", "Copied"), Toast.LENGTH_SHORT).show();
        });
    }

    @JavascriptInterface
    public void share(String text) {
        if (!act.isTrustedPage()) return;
        main.post(() -> {
            Intent i = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text);
            act.startActivity(Intent.createChooser(i, I18n.t("分享日志", "Share log")));
        });
    }

    @JavascriptInterface
    public void setPref(String key, boolean value) {
        if (!act.isTrustedPage()) return;
        if (!key.matches("web_debug|exit_confirm|log_data")) return;
        // 三项都实时生效（在下方生效 / 使用时读取）：不设 "dirty" -> 页面不重载，BLE 保持连接
        app.edit().putBoolean(key, value).apply();
        if ("log_data".equals(key)) BleBridge.logData = value;
        if ("web_debug".equals(key)) main.post(() -> WebView.setWebContentsDebuggingEnabled(value));
    }

    @JavascriptInterface
    public void toast(String msg) {
        if (!act.isTrustedPage()) return;
        main.post(() -> Toast.makeText(act, msg, Toast.LENGTH_SHORT).show());
    }

    @JavascriptInterface
    public void openUrl(String url) {
        if (!act.isTrustedPage()) return;
        main.post(() -> act.openExternal(android.net.Uri.parse(url)));
    }

    @JavascriptInterface
    public void close() {
        if (!act.isTrustedPage()) return;
        main.post(act::finish);
    }

}
