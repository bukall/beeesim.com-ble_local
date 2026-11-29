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
    /**
     * Secret handed to the page in window.__BEE_BOOT__ and required by every native bridge call.
     * addJavascriptInterface exposes the bridge to ALL frames; a cross-origin iframe cannot read the
     * parent's variables nor (no CORS header on our own files) fetch index.html, so it cannot call in.
     */
    private static final String TOKEN = newToken();
    private final Context ctx;
    private final VersionManager vm;
    private final PluginManager pm;
    /** active version + its plugins, swapped as one immutable snapshot (requests are served in parallel) */
    private static final class State {
        final VersionManager.Version version;
        final List<PluginManager.Plugin> plugins;
        State(VersionManager.Version v, List<PluginManager.Plugin> p) { version = v; plugins = p; }
    }
    private volatile State state;

    LocalAssetServer(Context c) {
        ctx = c;
        vm = VersionManager.get(c);
        pm = PluginManager.get(c);
        reload();
    }

    void reload() {
        VersionManager.Version v = vm.active();
        state = new State(v, pm.list(v));
        vm.inUse = v == null ? null : v.id;
    }

    VersionManager.Version version() { return state.version; }

    private static String newToken() {
        byte[] b = new byte[16];
        new java.security.SecureRandom().nextBytes(b);
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(Locale.ROOT, "%02x", x));
        return s.toString();
    }

    /** constant-time comparison with the page token */
    static boolean checkToken(String t) {
        return t != null && java.security.MessageDigest.isEqual(
                t.getBytes(StandardCharsets.UTF_8), TOKEN.getBytes(StandardCharsets.UTF_8));
    }

    static boolean isAppHost(String host) {
        if (host == null) return false;
        host = host.toLowerCase(Locale.ROOT);
        return host.equals(HOST) || host.equals("www." + HOST);
    }

    WebResourceResponse handle(WebResourceRequest req) {
        final State s = state;          // one consistent snapshot per request, no global lock
        final VersionManager.Version version = s.version;
        final List<PluginManager.Plugin> plugins = s.plugins;
        if (!"GET".equalsIgnoreCase(req.getMethod()) || version == null) return null;
        Uri u = req.getUrl();
        String scheme = u.getScheme();
        // only the https origin is served offline (and trusted by the bridge); http is left to the
        // network, where cleartext is refused anyway
        if (!"https".equalsIgnoreCase(scheme)) return null;
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
        String path = u.getPath() == null || u.getPath().isEmpty() ? "/" : u.getPath();
        if (isAppHost(host)) {
            // anything under our own host must never silently fall through to the real network
            // (see the comment below): a read failure here is a 404, not null.
            try {
                if (path.startsWith("/ble/__core__/")) {
                    String a = "core/" + path.substring("/ble/__core__/".length());
                    return vm.assetExists(a) ? response(a, ctx.getAssets().open(a), false) : notFound();
                }
                if (path.startsWith("/ble/__plugins__/")) {
                    String rest = path.substring("/ble/__plugins__/".length());
                    int i = rest.indexOf('/');
                    if (i <= 0) return notFound();
                    PluginManager.Plugin p = findPlugin(plugins, rest.substring(0, i));
                    if (p == null) return notFound();
                    try { return response(rest, pm.open(version, p, rest.substring(i + 1)), false); }
                    catch (IOException e) { return notFound(); }
                }
                if (path.equals("/ble") || path.startsWith("/ble/")) {
                    String rel = path.equals("/ble") ? "/ble/" : path;
                    if (rel.endsWith("/")) rel += "index.html";
                    if (rel.equals("/ble/index.html")) return serveIndex(version, plugins);
                    if (vm.exists(version, "site" + rel)) return response(rel, vm.open(version, "site" + rel), false);
                    String last = rel.substring(rel.lastIndexOf('/') + 1);
                    if (!last.contains(".")) return serveIndex(version, plugins);   // vue-router history route
                    // Everything under /ble/ belongs to exactly this version (build files, images,
                    // favicons): never mix in a file of another version from the network (offline it
                    // would fail anyway) -> a clear 404. The site's API is /fetch/..., not under /ble/.
                    android.util.Log.w("BeeSIM", "missing in version " + version.id + ": " + rel);
                    return notFound();
                }
                // /static/ (shared images of beeesim.com, also referenced by online data such as
                // operator logos that cannot be mirrored) is not version specific: mirrored files are
                // served offline, anything else may still come from the network.
                if (path.startsWith("/static/") && vm.exists(version, "site" + path))
                    return response(path, vm.open(version, "site" + path), false);
                return null;
            } catch (IOException e) {
                return notFound();
            }
        }
        try {
            // third-party files (icon font from at.alicdn.com...) are loaded cross-origin: keep CORS open
            String ext = "site/ext/" + host + path;
            if (vm.exists(version, ext)) return response(path, vm.open(version, ext), true);
        } catch (IOException ignored) { }   // not our own host: fall through to the real network, as designed
        return null;
    }

    private static PluginManager.Plugin findPlugin(List<PluginManager.Plugin> plugins, String id) {
        for (PluginManager.Plugin p : plugins) if (p.id.equals(id)) return p;
        return null;
    }

    /** boot info handed to the page (window.__BEE_BOOT__) */
    private JSONObject boot(VersionManager.Version version, List<PluginManager.Plugin> plugins) throws Exception {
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
        b.put("theme", pm.theme(version));   // the version being served, not the one chosen in Settings
        b.put("token", TOKEN);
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

    /**
     * Defuses JSON text so it is safe to paste straight into an inline &lt;script&gt; block: closes
     * "</script"/"<!--" from breaking out of the tag early, and escapes the two JS line terminators
     * (U+2028/2029) that older engines reject inside string literals. Defense in depth only - every
     * value that goes into this JSON today comes from either this app's own code or the mirrored
     * website's own files (device model string, version metadata), none of it page-controlled.
     */
    private static String escapeForInlineScript(String json) {
        return json.replace("</", "<\\/").replace("<!--", "<\\!--").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
    }

    private WebResourceResponse serveIndex(VersionManager.Version version, List<PluginManager.Plugin> plugins) throws IOException {
        String html = VersionManager.readString(vm.open(version, "site/ble/index.html"));
        StringBuilder inj = new StringBuilder("\n");
        try {
            inj.append("    <script>window.__BEE_BOOT__=")
                    .append(escapeForInlineScript(boot(version, plugins).toString()))
                    .append(";</script>\n");
        } catch (Exception e) {
            inj.append("    <script>window.__BEE_BOOT__={plugins:[],token:\"").append(TOKEN).append("\"};</script>\n");
        }
        inj.append("    <script src=\"/ble/__core__/bridge.js\"></script>\n");
        inj.append("    <script src=\"/ble/__core__/webbluetooth.js\"></script>\n");
        StringBuilder late = new StringBuilder();
        for (PluginManager.Plugin p : plugins) {
            if (!pm.isEnabled(version, p)) continue;
            if (!SAFE_NAME.matcher(p.id).matches()) continue;   // ids/file names go into HTML attributes
            String base = "/ble/__plugins__/" + p.id + "/";
            boolean end = "document_end".equals(p.runAt);
            StringBuilder t = end ? late : inj;
            for (String c : p.css) {
                if (!SAFE_PATH.matcher(c).matches()) continue;
                t.append("    <link rel=\"stylesheet\" data-bee-plugin=\"").append(p.id).append("\" href=\"").append(base).append(c).append("\">\n");
            }
            for (String j : p.js) {
                if (!SAFE_PATH.matcher(j).matches()) continue;
                // document_end = after the website's own (deferred, type=module) scripts have run, i.e.
                // the app is mounted: a deferred module runs after the site's module scripts, in order
                t.append("    <script data-bee-plugin=\"").append(p.id).append("\"")
                        .append(end ? " type=\"module\"" : "").append(" src=\"").append(base).append(j).append("\"></script>\n");
            }
        }
        // <head> may carry attributes (<head lang=...>): insert right after the tag, whatever it looks like
        java.util.regex.Matcher hm = HEAD.matcher(html);
        if (hm.find()) html = html.substring(0, hm.end()) + inj + html.substring(hm.end());
        else {
            // no <head>: after the doctype, never before it (that would switch the page to quirks mode)
            java.util.regex.Matcher dm = DOCTYPE.matcher(html);
            int at = dm.find() ? dm.end() : 0;
            html = html.substring(0, at) + inj + html.substring(at);
        }
        if (late.length() > 0) {
            // case-insensitive search on the original string, not toLowerCase()+indexOf: a few
            // locales (e.g. Turkish dotless i) change string length on case folding, which would
            // shift the index out from under the original (unfolded) string.
            java.util.regex.Matcher bm = java.util.regex.Pattern.compile("</body>", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(html);
            int b = -1;
            while (bm.find()) b = bm.start();   // last occurrence, same as lastIndexOf
            html = b >= 0 ? html.substring(0, b) + late + html.substring(b) : html + late;
        }
        return response("index.html", new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)), false);
    }

    private static final java.util.regex.Pattern HEAD = java.util.regex.Pattern.compile("<head(\\s[^>]*)?>", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern DOCTYPE = java.util.regex.Pattern.compile("^\\s*<!doctype[^>]*>", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern SAFE_NAME = java.util.regex.Pattern.compile("[A-Za-z0-9._-]+");
    private static final java.util.regex.Pattern SAFE_PATH = java.util.regex.Pattern.compile("[A-Za-z0-9._/-]+");

    static WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                new HashMap<>(), new ByteArrayInputStream(new byte[0]));
    }

    /** cors: add Access-Control-Allow-Origin:* (only for mirrored third-party files, never for our own) */
    static WebResourceResponse response(String name, InputStream in, boolean cors) {
        String mime = mime(name);
        Map<String, String> h = new HashMap<>();
        if (cors) h.put("Access-Control-Allow-Origin", "*");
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
