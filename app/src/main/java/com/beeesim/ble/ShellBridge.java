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

import java.util.List;

/** JavaScript interface of the settings page (window.BeeShell). All methods return JSON strings. */
final class ShellBridge {
    private final SettingsActivity act;
    private final WebView web;
    private final VersionManager vm;
    private final PluginManager pm;
    private final SharedPreferences app;
    private final Handler main = new Handler(Looper.getMainLooper());

    ShellBridge(SettingsActivity a, WebView w) {
        act = a;
        web = w;
        vm = VersionManager.get(a);
        pm = PluginManager.get(a);
        app = a.getSharedPreferences("app", Context.MODE_PRIVATE);
    }

    private void emit(String type, JSONObject data) {
        main.post(() -> web.evaluateJavascript("window.shell&&shell.onEvent(" + JSONObject.quote(type) + "," + data + ")", null));
    }

    @JavascriptInterface
    public String state() {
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
            JSONObject prefs = new JSONObject();
            prefs.put("web_debug", app.getBoolean("web_debug", false));
            prefs.put("exit_confirm", app.getBoolean("exit_confirm", true));
            prefs.put("log_data", app.getBoolean("log_data", true));
            o.put("prefs", prefs);
        } catch (Exception e) {
            try { o.put("error", e.getMessage()); } catch (Exception ignored) { }
        }
        return o.toString();
    }

    @JavascriptInterface
    public String plugins(String vid) {
        VersionManager.Version v = vid == null || vid.isEmpty() ? vm.active() : vm.get(vid);
        JSONArray arr = new JSONArray();
        if (v != null) for (PluginManager.Plugin p : pm.list(v)) arr.put(pm.toJson(v, p));
        return arr.toString();
    }

    @JavascriptInterface
    public void setPluginEnabled(String vid, String pid, boolean on) {
        pm.setEnabled(vid, pid, on);
        act.applyTheme();
    }

    @JavascriptInterface
    public void setPluginSetting(String vid, String pid, String key, String json) {
        Object val;
        try { val = new JSONTokener(json).nextValue(); } catch (Exception e) { val = json; }
        pm.setSetting(vid, pid, key, val, true);
        act.applyTheme();
    }

    @JavascriptInterface
    public void resetPlugins(String vid) {
        pm.resetVersion(vid);
        act.applyTheme();
    }

    @JavascriptInterface
    public void activate(String vid) {
        if (vm.get(vid) == null) return;
        vm.setActive(vid);
        act.applyTheme();
    }

    @JavascriptInterface
    public boolean remove(String vid) { return vm.delete(vid); }

    @JavascriptInterface
    public void sync() {
        SiteSync.start(act, new SiteSync.Listener() {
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
                            .put("existed", existed).put("message", message));
                } catch (Exception ignored) { }
            }
        });
    }

    @JavascriptInterface
    public void clearCache() {
        main.post(() -> {
            web.clearCache(true);
            app.edit().putBoolean("dirty", true).apply();
            Toast.makeText(act, "网页缓存已清除", Toast.LENGTH_SHORT).show();
        });
    }

    @JavascriptInterface
    public void clearData() {
        main.post(() -> {
            WebStorage.getInstance().deleteAllData();
            CookieManager.getInstance().removeAllCookies(null);
            CookieManager.getInstance().flush();
            web.clearCache(true);
            app.edit().putBoolean("dirty", true).apply();
            Toast.makeText(act, "网页数据已清除（登录状态、蓝牙设置等已重置）", Toast.LENGTH_LONG).show();
        });
    }

    @JavascriptInterface
    public String bleLog() { return BleLog.dump(); }

    @JavascriptInterface
    public void bleLogClear() { BleLog.clear(); }

    @JavascriptInterface
    public void copy(String text) {
        main.post(() -> {
            ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("BeeSIM", text));
            Toast.makeText(act, "已复制", Toast.LENGTH_SHORT).show();
        });
    }

    @JavascriptInterface
    public void share(String text) {
        main.post(() -> {
            Intent i = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text);
            act.startActivity(Intent.createChooser(i, "分享日志"));
        });
    }

    @JavascriptInterface
    public void setPref(String key, boolean value) {
        if (!key.matches("web_debug|exit_confirm|log_data")) return;
        app.edit().putBoolean(key, value).putBoolean("dirty", true).apply();
        if ("log_data".equals(key)) BleBridge.logData = value;
        if ("web_debug".equals(key)) main.post(() -> WebView.setWebContentsDebuggingEnabled(value));
    }

    @JavascriptInterface
    public void toast(String msg) { main.post(() -> Toast.makeText(act, msg, Toast.LENGTH_SHORT).show()); }

    @JavascriptInterface
    public void openUrl(String url) {
        main.post(() -> {
            try { act.startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))); } catch (Exception ignored) { }
        });
    }

    @JavascriptInterface
    public void close() { main.post(act::finish); }

    /** keeps the compiler aware the list type is used */
    @SuppressWarnings("unused")
    private static int count(List<?> l) { return l == null ? 0 : l.size(); }
}
