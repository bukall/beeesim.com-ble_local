package com.beeesim.ble;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * In-app equivalent of tools/mirror.py: downloads the current https://beeesim.com/ble/ into a new
 * source version (files/versions/&lt;id&gt;). Existing versions are never touched, so the user can
 * always switch back.
 */
final class SiteSync {
    interface Listener {
        void progress(int files, String path);
        void done(boolean ok, String id, boolean existed, String message);
    }

    private static final String ORIGIN = "https://beeesim.com";
    private static final String BASE = "/ble/";
    private static final String UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36 BeeSIM-Sync";
    private static final String ASSET_EXT = "(?:js|mjs|css|json|webmanifest|png|jpe?g|gif|webp|svg|ico|woff2?|ttf|otf|eot|mp3|wav|ogg|mp4|webm|wasm|txt|xml)";
    private static final Pattern P_ATTR = Pattern.compile("(?:src|href)\\s*=\\s*[\"']([^\"'#]+)[\"']");
    private static final Pattern P_URL = Pattern.compile("url\\(\\s*[\"']?([^\"')]+?)[\"']?\\s*\\)");
    private static final Pattern P_STR = Pattern.compile("[\"'`]((?:https?:)?(?://[A-Za-z0-9.\\-]+)?(?:\\.{0,2}/)?[A-Za-z0-9_@\\-./%]+\\." + ASSET_EXT + ")(?:\\?[^\"'`]*)?[\"'`]");
    private static final Pattern P_STATIC = Pattern.compile("\\$toStaticUrl\\(\\s*[`\"']([^`\"']+)[`\"']");
    private static final Pattern P_WEBVER = Pattern.compile("BeeSIM Web v([\\d.]+)");
    private static final Pattern P_ENTRY = Pattern.compile("/ble/assets/index-([\\w-]+)\\.js");
    private static volatile boolean running;

    static boolean isRunning() { return running; }

    /** never "null": exception class + message + cause, in plain words where possible */
    static String describe(Throwable e) {
        StringBuilder b = new StringBuilder();
        Throwable t = e;
        for (int depth = 0; t != null && depth < 3; depth++, t = t.getCause()) {
            String m = t.getMessage();
            String hint = t instanceof java.net.UnknownHostException ? "无法解析域名，请检查网络"
                    : t instanceof java.net.SocketTimeoutException ? "连接超时"
                    : t instanceof javax.net.ssl.SSLException ? "HTTPS 连接失败"
                    : t instanceof java.io.EOFException ? "服务器返回的数据不完整"
                    : null;
            if (b.length() > 0) b.append(" ← ");
            b.append(hint != null ? hint : t.getClass().getSimpleName());
            if (m != null && !m.isEmpty() && !"null".equals(m)) b.append("：").append(m);
        }
        return b.length() == 0 ? "未知错误" : b.toString();
    }

    static void start(Context ctx, Listener l) {
        if (running) { l.done(false, null, false, "同步正在进行中"); return; }
        running = true;
        new Thread(() -> {
            try {
                new SiteSync(ctx, l).run();
            } catch (Throwable e) {
                android.util.Log.e("BeeSync", "sync failed", e);
                l.done(false, null, false, describe(e));
            } finally {
                running = false;
            }
        }, "site-sync").start();
    }

    private final Context ctx;
    private final Listener l;
    private final Set<String> seen = new HashSet<>();
    private final Set<String> external = new HashSet<>();
    private File root;     // tmp version root
    private int files;
    private long bytes;
    private String webVersion = "0.0.0", entry = "unknown";
    private final java.util.List<String> failed = new java.util.ArrayList<>();

    private SiteSync(Context c, Listener l) { ctx = c; this.l = l; }

    private void run() throws Exception {
        VersionManager vm = VersionManager.get(ctx);
        root = new File(vm.versionsDir(), ".tmp-" + System.currentTimeMillis());
        try {
            ArrayDeque<String> q = new ArrayDeque<>();
            q.add(BASE);
            q.add(BASE + "favicon@32x32.jpg");
            q.add(BASE + "favicon@48x48.jpg");
            Set<String> staticPaths = new HashSet<>();
            while (!q.isEmpty()) {
                String path = q.poll();
                if (!seen.add(path)) continue;
                if (!path.startsWith(BASE) && !path.startsWith("/static/") && !path.matches(".*\\." + ASSET_EXT + "$")) continue;
                byte[] body;
                try { body = fetchRetry(ORIGIN + path); } catch (IOException e) {
                    if (path.equals(BASE)) throw e;
                    android.util.Log.w("BeeSync", "failed " + path + ": " + e);
                    failed.add(path);
                    continue;
                }
                if (body == null) {
                    if (path.equals(BASE)) throw new IOException("无法下载首页");
                    continue;
                }
                String rel = path.endsWith("/") ? path + "index.html" : path;
                save("site" + URLDecoder.decode(rel, "UTF-8"), body);
                l.progress(files, path);
                String lower = rel.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".html") || lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".css") || lower.endsWith(".json")) {
                    String text = new String(body, StandardCharsets.UTF_8);
                    if (rel.equals(BASE + "index.html")) {
                        Matcher m = P_ENTRY.matcher(text);
                        if (m.find()) entry = m.group(1);
                    }
                    Matcher wv = P_WEBVER.matcher(text);
                    if (wv.find()) webVersion = wv.group(1);
                    Matcher sm = P_STATIC.matcher(text);
                    while (sm.find()) staticPaths.add("/static" + sm.group(1));
                    for (String p : refs(text, rel)) if (p != null && !p.isEmpty() && !seen.contains(p)) q.add(p);
                }
            }
            for (String sp : staticPaths) {
                if (!seen.add(sp)) continue;
                try {
                    byte[] b = fetchRetry(ORIGIN + sp);
                    if (b != null) { save("site" + sp, b); l.progress(files, sp); }
                } catch (IOException e) { failed.add(sp); }
            }
            for (String u : external) {
                try {
                    URI uri = URI.create(u);
                    byte[] b = fetchRetry(u);
                    if (b != null) { save("site/ext/" + uri.getHost() + uri.getPath(), b); l.progress(files, u); }
                } catch (Exception ignored) { }
            }
            if (!new File(root, "site/ble/index.html").isFile()) throw new IOException("首页缺失");
            for (String f : failed) {
                // a missing script/style would break the offline copy -> do not keep an incomplete version
                if (f.startsWith("/ble/assets/") && (f.endsWith(".js") || f.endsWith(".css")))
                    throw new IOException("下载不完整（" + failed.size() + " 个文件失败，例如 " + f + "），请检查网络后重试");
            }

            String id = webVersion + "-" + entry;
            VersionManager.Version existing = vm.get(id);
            if (existing != null) {
                VersionManager.deleteRecursive(root);
                l.done(true, id, true, "网页没有变化，已是最新版本 v" + webVersion);
                return;
            }
            JSONObject vj = new JSONObject();
            vj.put("id", id);
            vj.put("webVersion", webVersion);
            vj.put("entry", entry);
            vj.put("source", "downloaded");
            vj.put("syncedAt", System.currentTimeMillis());
            vj.put("files", files);
            vj.put("bytes", bytes);
            vj.put("url", ORIGIN + BASE);
            try (FileOutputStream os = new FileOutputStream(new File(root, "version.json"))) {
                os.write(vj.toString(1).getBytes(StandardCharsets.UTF_8));
            }
            File dst = new File(vm.versionsDir(), id);
            if (!root.renameTo(dst)) throw new IOException("无法保存版本");
            VersionManager.Version cur = vm.active();
            PluginManager.get(ctx).inheritState(cur == null ? null : cur.id, id);
            l.done(true, id, false, "已下载新版本 v" + webVersion + "（" + files + " 个文件）");
        } catch (Exception e) {
            VersionManager.deleteRecursive(root);
            throw e;
        }
    }

    private void save(String rel, byte[] data) throws IOException {
        if (rel.contains("..")) return;
        File f = new File(root, rel);
        //noinspection ResultOfMethodCallIgnored
        f.getParentFile().mkdirs();
        try (FileOutputStream os = new FileOutputStream(f)) { os.write(data); }
        files++;
        bytes += data.length;
    }

    private Set<String> refs(String text, String curPath) {
        Set<String> raw = new HashSet<>(), out = new HashSet<>();
        for (Pattern p : new Pattern[]{P_ATTR, P_URL, P_STR}) {
            Matcher m = p.matcher(text);
            while (m.find()) raw.add(m.group(1).trim());
        }
        String curDir = curPath.substring(0, curPath.lastIndexOf('/') + 1);
        for (String u : raw) {
            if (u.isEmpty() || u.contains("${") || u.startsWith("data:") || u.startsWith("blob:")
                    || u.startsWith("javascript:") || u.startsWith("mailto:") || u.startsWith("#")) continue;
            try {
                if (u.startsWith("//")) u = "https:" + u;
                if (u.startsWith("http")) {
                    URI x = URI.create(u);
                    String h = x.getHost() == null ? "" : x.getHost();
                    if (h.equals("beeesim.com") || h.equals("www.beeesim.com")) out.add(x.getPath());
                    else external.add(u);
                    continue;
                }
                if (u.startsWith("/")) { out.add(u); continue; }
                out.add(URI.create(ORIGIN + curDir).resolve(u).getPath());
                if (!u.startsWith(".")) out.add(BASE + u);
            } catch (Exception ignored) { }
        }
        out.remove(null);
        out.remove("");
        return out;
    }

    private static byte[] fetchRetry(String url) throws IOException {
        IOException last = null;
        for (int i = 0; i < 4; i++) {
            try { return fetch(url); } catch (IOException e) {
                last = e;
                try { Thread.sleep(600L * (i + 1)); } catch (InterruptedException ignored) { }
            }
        }
        throw last;
    }

    /** returns null for 404 / html fallback */
    private static byte[] fetch(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "*/*");
        // REQUIRED: the server stores most files gzip-only and answers 404 without this header
        c.setRequestProperty("Accept-Encoding", "gzip");
        c.setRequestProperty("Referer", ORIGIN + BASE);
        c.setRequestProperty("Connection", "close");
        c.setUseCaches(false);
        int code = c.getResponseCode();
        if (code != 200) { c.disconnect(); return null; }
        String ct = c.getContentType() == null ? "" : c.getContentType();
        InputStream in = c.getInputStream();
        if ("gzip".equalsIgnoreCase(c.getContentEncoding())) in = new GZIPInputStream(in);
        byte[] data;
        try (InputStream s = in; ByteArrayOutputStream b = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = s.read(buf)) > 0) b.write(buf, 0, n);
            data = b.toByteArray();
        } finally {
            c.disconnect();
        }
        if (data.length > 2 && (data[0] & 0xff) == 0x1f && (data[1] & 0xff) == 0x8b) {
            try (InputStream s = new GZIPInputStream(new java.io.ByteArrayInputStream(data)); ByteArrayOutputStream b = new ByteArrayOutputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = s.read(buf)) > 0) b.write(buf, 0, n);
                data = b.toByteArray();
            }
        }
        boolean wantHtml = url.endsWith("/") || url.endsWith(".html");
        if (!wantHtml && ct.contains("text/html")) return null;   // SPA fallback page
        return data;
    }
}
