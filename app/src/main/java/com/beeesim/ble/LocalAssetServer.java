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
 * 从 APK / 应用存储中提供当前版本的源文件，使应用可以完全离线运行。
 *
 *   https://beeesim.com/ble/__core__/x        -> assets/core/x                 （桥接、插件宿主）
 *   https://beeesim.com/ble/__plugins__/id/x  -> 插件文件（先找版本内的，再找内置的）
 *   https://beeesim.com/ble/...               -> &lt;version&gt;/site/ble/...       （SPA 路由 -> index.html）
 *   https://beeesim.com/static/...            -> &lt;version&gt;/site/static/...    （如已镜像）
 *   https://&lt;other host&gt;/...                  -> &lt;version&gt;/site/ext/&lt;host&gt;/... （如已镜像）
 *
 * 返回 index.html 时会把核心脚本和已启用的插件注入到 &lt;head&gt;；原文件从不修改。
 * 其余请求（如 /fetch/... API 调用）都走网络。
 */
final class LocalAssetServer {
    static final String HOST = "beeesim.com";
    /**
     * 通过 window.__BEE_BOOT__ 交给页面的密钥，每次原生桥接调用都必须携带。
     * addJavascriptInterface 会把桥接暴露给所有 frame；跨源 iframe 既读不到父页面的变量，
     * 也无法 fetch index.html（我们自己的文件不带 CORS 头），因此无法调用进来。
     */
    private static final String TOKEN = newToken();
    private final Context ctx;
    private final VersionManager vm;
    private final PluginManager pm;
    /** 当前版本 + 其插件，作为一个不可变快照整体替换（请求是并行处理的） */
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

    /**
     * 文档序号：每次为主框架返回 index.html（= 一个新文档）时加 1，写进该文档拿到的令牌
     * （`<密钥>.<序号>`）。桥接调用因此自带“是哪个文档发出的”，不依赖 onPageStarted 到达的时机
     * （新内核在导航提交后才异步投递它，新文档最早的调用可能先到）。见 BleBridge.gate。
     */
    private static final java.util.concurrent.atomic.AtomicInteger DOC = new java.util.concurrent.atomic.AtomicInteger();

    /** 最近一次返回给主框架的文档序号 */
    static int lastDoc() { return DOC.get(); }

    /** 最近返回过首页的主框架 URL（去掉 #片段）→ 文档序号；只留最近 16 个，同一 URL 记最新的那次 */
    private static final java.util.Map<String, Integer> SERVED = new java.util.LinkedHashMap<String, Integer>() {
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, Integer> e) { return size() > 16; }
    };

    static String pageKey(String url) {
        if (url == null) return "";
        int h = url.indexOf('#');
        return h < 0 ? url : url.substring(0, h);
    }

    /** 主框架请求开始时调用：这个 URL 这次不一定还返回首页（404、读取失败、非 GET），旧记录不能再用 */
    static void forgetServed(String url) {
        synchronized (SERVED) { SERVED.remove(pageKey(url)); }
    }

    static void rememberServed(String url, int doc) {
        synchronized (SERVED) {
            String k = pageKey(url);
            SERVED.remove(k);   // 重新放到最后：保留的是最近的
            SERVED.put(k, doc);
        }
    }

    /**
     * 为主框架首页分配新序号并登记 URL，两步在同一把锁内完成：否则 onPageStarted 可能恰好在“序号已 +1、
     * 还没登记”的瞬间读到 -1 和最新序号，把下限提到比正在加载的新文档还高（见 pageStartTarget）。
     */
    static int newDocFor(String url) {
        synchronized (SERVED) {
            int doc = DOC.incrementAndGet();
            rememberServed(url, doc);
            return doc;
        }
    }

    /**
     * onPageStarted(url) 时应有的下限（见 DocGate.pageStartTarget），在与 newDocFor 同一把锁内读取
     * “url 的序号”和“最新序号”，两者总是一致的快照。
     */
    static int pageStartTarget(String url) {
        synchronized (SERVED) {
            return DocGate.pageStartTarget(servedDoc(url), DOC.get());
        }
    }

    /** url 最近一次返回首页时的文档序号；不是返回过首页的页面（404、图片、错误页、外站）返回 -1 */
    static int servedDoc(String url) {
        synchronized (SERVED) {
            Integer d = SERVED.get(pageKey(url));
            return d == null ? -1 : d;
        }
    }

    static String tokenFor(int doc) { return TOKEN + "." + doc; }

    /** 校验页面令牌（密钥部分常量时间比较）；返回令牌里的文档序号，令牌无效时返回 -1 */
    static int tokenDoc(String t) {
        if (t == null) return -1;
        int dot = t.lastIndexOf('.');
        if (dot < 0) return -1;
        String key = t.substring(0, dot);
        if (!java.security.MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8), TOKEN.getBytes(StandardCharsets.UTF_8))) return -1;
        try {
            int d = Integer.parseInt(t.substring(dot + 1));
            return d >= 0 ? d : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static boolean isAppHost(String host) {
        if (host == null) return false;
        host = host.toLowerCase(Locale.ROOT);
        return host.equals(HOST) || host.equals("www." + HOST);
    }

    WebResourceResponse handle(WebResourceRequest req) {
        final State s = state;          // 每个请求使用一份一致的快照，无需全局锁
        final VersionManager.Version version = s.version;
        final List<PluginManager.Plugin> plugins = s.plugins;
        // 同一 URL 之前返回过首页、这次返回的却不是首页时，onPageStarted 会查到旧序号而不作废旧文档：
        // 凡是主框架请求，先删掉该 URL 的记录，只有 serveIndex 真的返回首页才重新登记（见 BleBridge.pageStarted）
        if (req.isForMainFrame() && req.getUrl() != null) forgetServed(req.getUrl().toString());
        if (!"GET".equalsIgnoreCase(req.getMethod()) || version == null) return null;
        Uri u = req.getUrl();
        String scheme = u.getScheme();
        // 只有 https 源会离线提供（并被桥接信任）；http 交给网络，
        // 而网络那边本来就拒绝明文流量
        if (!"https".equalsIgnoreCase(scheme)) return null;
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
        String path = u.getPath() == null || u.getPath().isEmpty() ? "/" : u.getPath();
        if (isAppHost(host)) {
            // 我们自己 host 下的任何请求都绝不能悄悄落到真实网络
            // （见下方注释）：这里读取失败返回 404，而不是 null。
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
                    if (rel.equals("/ble/index.html")) return serveIndex(version, plugins, req.isForMainFrame(), u.toString());
                    if (vm.exists(version, "site" + rel)) return response(rel, vm.open(version, "site" + rel), false);
                    String last = rel.substring(rel.lastIndexOf('/') + 1);
                    if (!last.contains(".")) return serveIndex(version, plugins, req.isForMainFrame(), u.toString());   // vue-router history 路由
                    // /ble/ 下的一切都只属于这个版本（构建产物、图片、
                    // favicon）：绝不从网络混入其他版本的文件（离线时
                    // 反正也会失败）-> 直接明确返回 404。网站的 API 是 /fetch/...，不在 /ble/ 下。
                    android.util.Log.w("BeeSIM", "missing in version " + version.id + ": " + rel);
                    return notFound();
                }
                // /static/（beeesim.com 的共享图片，在线数据也会引用，例如无法镜像的
                // 运营商 logo）与版本无关：已镜像的文件离线提供，
                // 其余的仍可从网络获取。
                if (path.startsWith("/static/") && vm.exists(version, "site" + path))
                    return response(path, vm.open(version, "site" + path), false);
                return null;
            } catch (IOException e) {
                return notFound();
            }
        }
        try {
            // 第三方文件（来自 at.alicdn.com 的图标字体等）是跨源加载的：保持 CORS 开放
            String ext = "site/ext/" + host + path;
            if (vm.exists(version, ext)) return response(path, vm.open(version, ext), true);
        } catch (IOException ignored) { }   // 不是我们自己的 host：按设计落到真实网络
        return null;
    }

    private static PluginManager.Plugin findPlugin(List<PluginManager.Plugin> plugins, String id) {
        for (PluginManager.Plugin p : plugins) if (p.id.equals(id)) return p;
        return null;
    }

    /** 交给页面的启动信息（window.__BEE_BOOT__） */
    private JSONObject boot(VersionManager.Version version, List<PluginManager.Plugin> plugins, String token) throws Exception {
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
        b.put("theme", pm.theme(version));   // 取正在提供的版本，而不是设置里选中的版本
        b.put("token", token);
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
     * 对 JSON 文本做无害化处理，使其可以直接粘贴进内联 &lt;script&gt; 块：防止
     * "</script"/"<!--" 提前跳出标签，并转义两个 JS 行终止符
     * （U+2028/2029，旧引擎不允许它们出现在字符串字面量中）。这只是纵深防御——如今写进这段 JSON 的
     * 每个值都来自本应用自己的代码或被镜像网站自身的文件（设备型号字符串、版本元数据），
     * 没有任何一项受页面控制。
     */
    private static String escapeForInlineScript(String json) {
        return json.replace("</", "<\\/").replace("<!--", "<\\!--").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
    }

    private WebResourceResponse serveIndex(VersionManager.Version version, List<PluginManager.Plugin> plugins,
                                           boolean mainFrame, String pageUrl) throws IOException {
        String html = VersionManager.readString(vm.open(version, "site/ble/index.html"));
        String token;
        if (mainFrame) {
            int doc = newDocFor(pageUrl);   // onPageStarted(url) 据此知道提交的是哪个文档（BleBridge.pageStarted）
            token = tokenFor(doc);
        } else {
            // 子框架（正常不会出现）不给有效令牌：它的调用一律静默丢弃，也不会把下限抬到主框架尚未提交的文档
            token = "";
        }
        StringBuilder inj = new StringBuilder("\n");
        try {
            inj.append("    <script>window.__BEE_BOOT__=")
                    .append(escapeForInlineScript(boot(version, plugins, token).toString()))
                    .append(";</script>\n");
        } catch (Exception e) {
            inj.append("    <script>window.__BEE_BOOT__={plugins:[],token:\"").append(token).append("\"};</script>\n");
        }
        inj.append("    <script src=\"/ble/__core__/bridge.js\"></script>\n");
        inj.append("    <script src=\"/ble/__core__/webbluetooth.js\"></script>\n");
        StringBuilder late = new StringBuilder();
        for (PluginManager.Plugin p : plugins) {
            if (!pm.isEnabled(version, p)) continue;
            if (!SAFE_NAME.matcher(p.id).matches()) continue;   // id/文件名会写进 HTML 属性
            String base = "/ble/__plugins__/" + p.id + "/";
            boolean end = "document_end".equals(p.runAt);
            StringBuilder t = end ? late : inj;
            for (String c : p.css) {
                if (!SAFE_PATH.matcher(c).matches()) continue;
                t.append("    <link rel=\"stylesheet\" data-bee-plugin=\"").append(p.id).append("\" href=\"").append(base).append(c).append("\">\n");
            }
            for (String j : p.js) {
                if (!SAFE_PATH.matcher(j).matches()) continue;
                // document_end = 在网站自己的（deferred、type=module）脚本运行之后，即
                // 应用已挂载：deferred 的 module 会按顺序在网站的 module 脚本之后运行
                t.append("    <script data-bee-plugin=\"").append(p.id).append("\"")
                        .append(end ? " type=\"module\"" : "").append(" src=\"").append(base).append(j).append("\"></script>\n");
            }
        }
        // <head> 可能带属性（<head lang=...>）：不管它长什么样，都紧接在该标签之后插入
        java.util.regex.Matcher hm = HEAD.matcher(html);
        if (hm.find()) html = html.substring(0, hm.end()) + inj + html.substring(hm.end());
        else {
            // 没有 <head>：插在 doctype 之后，绝不能在它之前（否则页面会切到 quirks 模式）
            java.util.regex.Matcher dm = DOCTYPE.matcher(html);
            int at = dm.find() ? dm.end() : 0;
            html = html.substring(0, at) + inj + html.substring(at);
        }
        if (late.length() > 0) {
            // 最后一个不在 <script> 内容里的 </body>（内联脚本的字符串里可能出现 "</body>" 字面量，
            // 插到那里会破坏脚本甚至被 </script> 提前截断）。匹配本身大小写不敏感，
            // 不用 toLowerCase()+indexOf：少数 locale（如土耳其语的无点 i）会改变字符串长度导致下标偏移。
            int b = lastBodyClose(html);
            html = b >= 0 ? html.substring(0, b) + late + html.substring(b) : html + late;
        }
        WebResourceResponse r = response("index.html", new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)), false);
        // 每个文档的令牌都不同：首页不能被缓存，也不进往返缓存（bfcache 恢复的页面会带着旧序号，
        // 之后的原生调用都会被当成旧页面拒绝；bridge.js 另有 pageshow 兜底重载）
        r.getResponseHeaders().put("Cache-Control", "no-store");
        return r;
    }

    /** 最后一个不在 <script>…</script> 区间内的 </body> 位置；没有则返回 -1 */
    static int lastBodyClose(String html) {
        java.util.List<int[]> scripts = new java.util.ArrayList<>();
        java.util.regex.Matcher sm = SCRIPT.matcher(html);
        while (sm.find()) scripts.add(new int[]{sm.start(), sm.end()});
        java.util.regex.Matcher bm = BODY_END.matcher(html);
        int found = -1;
        while (bm.find()) {
            int at = bm.start();
            boolean inScript = false;
            for (int[] r : scripts) if (at >= r[0] && at < r[1]) { inScript = true; break; }
            if (!inScript) found = at;
        }
        return found;
    }

    private static final java.util.regex.Pattern SCRIPT = java.util.regex.Pattern.compile("<script\\b[^>]*>[\\s\\S]*?</script\\s*>", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern BODY_END = java.util.regex.Pattern.compile("</body>", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern HEAD = java.util.regex.Pattern.compile("<head(\\s[^>]*)?>", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern DOCTYPE = java.util.regex.Pattern.compile("^\\s*<!doctype[^>]*>", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern SAFE_NAME = java.util.regex.Pattern.compile("[A-Za-z0-9._-]+");
    private static final java.util.regex.Pattern SAFE_PATH = java.util.regex.Pattern.compile("[A-Za-z0-9._/-]+");

    static WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                new HashMap<>(), new ByteArrayInputStream(new byte[0]));
    }

    /** cors：添加 Access-Control-Allow-Origin:*（仅用于镜像的第三方文件，我们自己的文件从不添加） */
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
