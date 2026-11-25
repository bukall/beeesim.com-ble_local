package com.beeesim.ble;

import android.content.Context;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Serves the ACTIVE source version from the APK / app storage so the app works fully offline.
 *
 *   https://beeesim.com/ble/__core__/x        -> assets/core/x                 (bridge, plugin host)
 *   https://beeesim.com/ble/__plugins__/id/x  -> plugin file (version-local first, then built-in)
 *   https://beeesim.com/ble/...               -> &lt;version&gt;/site/ble/...       (SPA routes -> index.html)
 *   https://beeesim.com/static/...            -> &lt;version&gt;/site/static/...    (if mirrored)
 *   https://&lt;other host&gt;/...                  -> &lt;version&gt;/site/ext/&lt;host&gt;/... (if mirrored)
 *
 * index.html is served with the core scripts and the enabled plugins injected into &lt;head&gt;;
 * the original file is never changed. Everything else (e.g. /fetch/... API calls) goes to the network.
 */
final class LocalAssetServer {
    static final String HOST = "beeesim.com";
    private final Context ctx;
    private final VersionManager vm;
    private final PluginManager pm;
    private VersionManager.Version version;
    private List<PluginManager.Plugin> plugins;

    LocalAssetServer(Context c) {
        ctx = c;
        vm = VersionManager.get(c);
        pm = PluginManager.get(c);
        reload();
    }

    synchronized void reload() {
        version = vm.active();
        plugins = pm.list(version);
    }

    synchronized VersionManager.Version version() { return version; }

    static boolean isAppHost(String host) {
        if (host == null) return false;
        host = host.toLowerCase(Locale.ROOT);
        return host.equals(HOST) || host.equals("www." + HOST);
    }

    synchronized WebResourceResponse handle(WebResourceRequest req) {
        if (!"GET".equalsIgnoreCase(req.getMethod()) || version == null) return null;
        Uri u = req.getUrl();
        String scheme = u.getScheme();
        if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) return null;
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
        String path = u.getPath() == null || u.getPath().isEmpty() ? "/" : u.getPath();
        try {
            if (isAppHost(host)) {
                if (path.startsWith("/ble/__core__/")) {
                    String a = "core/" + path.substring("/ble/__core__/".length());
                    return vm.assetExists(a) ? response(a, ctx.getAssets().open(a)) : notFound();
                }
                if (path.startsWith("/ble/__plugins__/")) {
                    String rest = path.substring("/ble/__plugins__/".length());
                    int i = rest.indexOf('/');
                    if (i <= 0) return notFound();
                    PluginManager.Plugin p = findPlugin(rest.substring(0, i));
                    if (p == null) return notFound();
                    try { return response(rest, pm.open(version, p, rest.substring(i + 1))); }
                    catch (IOException e) { return notFound(); }
                }
                if (path.equals("/ble") || path.startsWith("/ble/")) {
                    String rel = path.equals("/ble") ? "/ble/" : path;
                    if (rel.endsWith("/")) rel += "index.html";
                    if (rel.equals("/ble/index.html")) return serveIndex();
                    if (vm.exists(version, "site" + rel)) return response(rel, vm.open(version, "site" + rel));
                    String last = rel.substring(rel.lastIndexOf('/') + 1);
                    if (!last.contains(".")) return serveIndex();      // vue-router history route
                    return null;
                }
                if (path.startsWith("/static/") && vm.exists(version, "site" + path))
                    return response(path, vm.open(version, "site" + path));
                return null;
            }
            String ext = "site/ext/" + host + path;
            if (vm.exists(version, ext)) return response(path, vm.open(version, ext));
        } catch (IOException ignored) { }
        return null;
    }

    private PluginManager.Plugin findPlugin(String id) {
        for (PluginManager.Plugin p : plugins) if (p.id.equals(id)) return p;
        return null;
    }

    /** boot info handed to the page (window.__BEE_BOOT__) */
    private JSONObject boot() throws Exception {
        JSONObject b = new JSONObject();
        JSONObject app = new JSONObject();
        String vn = "1";
        long vc = 1;
        try {
            android.content.pm.PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            vn = pi.versionName;
            vc = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception ignored) { }
        app.put("versionName", vn);
        app.put("versionCode", vc);
        app.put("sdk", Build.VERSION.SDK_INT);
        app.put("model", Build.MODEL);
        b.put("app", app);
        b.put("site", version.toJson());
        b.put("systemDark", (ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES);
        b.put("theme", pm.theme());
        JSONArray arr = new JSONArray();
        for (PluginManager.Plugin p : plugins) {
            if (!pm.isEnabled(version, p)) continue;
            JSONObject o = new JSONObject();
            o.put("id", p.id);
            o.put("name", p.name);
            o.put("version", p.version);
            o.put("base", "/ble/__plugins__/" + p.id + "/");
            o.put("settings", pm.settings(version, p));
            arr.put(o);
        }
        b.put("plugins", arr);
        return b;
    }

    private WebResourceResponse serveIndex() throws IOException {
        String html = VersionManager.readString(vm.open(version, "site/ble/index.html"));
        StringBuilder inj = new StringBuilder("\n");
        try {
            inj.append("    <script>window.__BEE_BOOT__=")
                    .append(boot().toString().replace("</", "<\\/"))
                    .append(";</script>\n");
        } catch (Exception e) {
            inj.append("    <script>window.__BEE_BOOT__={plugins:[]};</script>\n");
        }
        inj.append("    <script src=\"/ble/__core__/bridge.js\"></script>\n");
        inj.append("    <script src=\"/ble/__core__/webbluetooth.js\"></script>\n");
        StringBuilder late = new StringBuilder();
        for (PluginManager.Plugin p : plugins) {
            if (!pm.isEnabled(version, p)) continue;
            String base = "/ble/__plugins__/" + p.id + "/";
            StringBuilder t = "document_end".equals(p.runAt) ? late : inj;
            for (String c : p.css)
                t.append("    <link rel=\"stylesheet\" data-bee-plugin=\"").append(p.id).append("\" href=\"").append(base).append(c).append("\">\n");
            for (String j : p.js)
                t.append("    <script data-bee-plugin=\"").append(p.id).append("\" src=\"").append(base).append(j).append("\"></script>\n");
        }
        String lower = html.toLowerCase(Locale.ROOT);
        int h = lower.indexOf("<head>");
        if (h >= 0) html = html.substring(0, h + 6) + inj + html.substring(h + 6);
        else html = inj + html;
        if (late.length() > 0) {
            int b = html.toLowerCase(Locale.ROOT).lastIndexOf("</body>");
            html = b >= 0 ? html.substring(0, b) + late + html.substring(b) : html + late;
        }
        return response("index.html", new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)));
    }

    private static WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                new HashMap<>(), new ByteArrayInputStream(new byte[0]));
    }

    static WebResourceResponse response(String name, InputStream in) {
        String mime = mime(name);
        Map<String, String> h = new HashMap<>();
        h.put("Access-Control-Allow-Origin", "*");
        h.put("Cache-Control", "no-cache");
        String enc = mime.startsWith("text/") || mime.endsWith("json") || mime.endsWith("javascript") ? "UTF-8" : null;
        return new WebResourceResponse(mime, enc, 200, "OK", h, in);
    }

    static String mime(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        String ext = n.substring(n.lastIndexOf('.') + 1);
        switch (ext) {
            case "html": case "htm": return "text/html";
            case "js": case "mjs": return "text/javascript";
            case "css": return "text/css";
            case "json": case "map": return "application/json";
            case "webmanifest": return "application/manifest+json";
            case "png": return "image/png";
            case "jpg": case "jpeg": return "image/jpeg";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "svg": return "image/svg+xml";
            case "ico": return "image/x-icon";
            case "woff": return "font/woff";
            case "woff2": return "font/woff2";
            case "ttf": return "font/ttf";
            case "otf": return "font/otf";
            case "wasm": return "application/wasm";
            case "txt": return "text/plain";
            case "xml": return "text/xml";
            default: return "application/octet-stream";
        }
    }
}
