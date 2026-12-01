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
    private static final String ASSET_EXT = SiteRefs.ASSET_EXT;   // reference parsing lives in SiteRefs
    private static final Pattern P_STATIC = Pattern.compile("\\$toStaticUrl\\(\\s*[`\"']([^`\"']+)[`\"']");
    private static final Pattern P_WEBVER = Pattern.compile("BeeSIM Web v([\\d.]+)");
    private static final Pattern P_ENTRY = Pattern.compile("/ble/assets/index-([\\w-]+)\\.js");
    private static volatile boolean running;
    // The settings screen that started a sync may be closed and reopened while it runs: events go to
    // whichever screen is attached now, the latest progress is kept for a newly opened screen, and a
    // result that nobody received is kept until the next screen picks it up.
    private static Listener sink;
    private static int progFiles;
    private static String progPath;
    private static JSONObject pendingResult;
    private static int resultSeq;   // each result carries a number: a page shows every result once
    private static int generation;

    static boolean isRunning() { return running; }

    static synchronized void attach(Listener l) { sink = l; }

    /** number of the latest result (sent along with the syncDone event) */
    static synchronized int resultSeq() { return resultSeq; }

    static synchronized void detach(Listener l) { if (sink == l) sink = null; }

    /** {files, path} of the running sync, or null */
    static synchronized JSONObject progress() {
        if (!running) return null;
        try { return new JSONObject().put("files", progFiles).put("path", progPath == null ? "" : progPath); }
        catch (Exception e) { return null; }
    }

    /** result of the last sync not yet shown by a settings page (returned once, then cleared) */
    static synchronized JSONObject takeResult() {
        JSONObject r = pendingResult;
        pendingResult = null;
        return r;
    }

    private static final Listener DISPATCH = new Listener() {
        @Override public void progress(int files, String path) {
            Listener s;
            synchronized (SiteSync.class) { progFiles = files; progPath = path; s = sink; }
            if (s != null) s.progress(files, path);
        }
        @Override public void done(boolean ok, String id, boolean existed, String message) {
            Listener s;
            synchronized (SiteSync.class) {
                running = false;          // before notifying: the UI re-reads state() right away
                s = sink;
                // always kept until a settings page confirms it showed it (takeResult): the attached
                // page may be finishing or not loaded yet, and the event would be lost
                try {
                    pendingResult = new JSONObject().put("ok", ok).put("id", id == null ? JSONObject.NULL : id)
                            .put("existed", existed).put("message", message).put("seq", ++resultSeq);
                } catch (Exception ignored) { }
            }
            if (s != null) s.done(ok, id, existed, message);
        }
    };

    /** never "null": exception class + message + cause, in plain words where possible */
    static String describe(Throwable e) {
        StringBuilder b = new StringBuilder();
        Throwable t = e;
        for (int depth = 0; t != null && depth < 3; depth++, t = t.getCause()) {
            String m = t.getMessage();
            String hint = t instanceof java.net.UnknownHostException ? I18n.t("无法解析域名，请检查网络", "Cannot resolve the host, check the network")
                    : t instanceof java.net.SocketTimeoutException ? I18n.t("连接超时", "Connection timed out")
                    : t instanceof javax.net.ssl.SSLException ? I18n.t("HTTPS 连接失败", "HTTPS connection failed")
                    : t instanceof java.io.EOFException ? I18n.t("服务器返回的数据不完整", "Incomplete data from the server")
                    : null;
            if (b.length() > 0) b.append(" ← ");
            b.append(hint != null ? hint : t.getClass().getSimpleName());
            if (m != null && !m.isEmpty() && !"null".equals(m)) b.append(I18n.t("：", ": ")).append(m);
        }
        return b.length() == 0 ? I18n.t("未知错误", "Unknown error") : b.toString();
    }

    /** starts a sync; events go to the attached listener. Returns false if one is already running. */
    static boolean start(Context ctx) {
        final int gen;
        synchronized (SiteSync.class) {
            if (running) return false;
            running = true;
            progFiles = 0;
            progPath = null;
            pendingResult = null;
            gen = ++generation;
        }
        final Context app = ctx.getApplicationContext();
        // the result of one sync is reported exactly once (an exception after done() is only logged)
        final boolean[] reported = {false};
        final Listener once = new Listener() {
            @Override public void progress(int files, String path) { if (!reported[0]) DISPATCH.progress(files, path); }
            @Override public void done(boolean ok, String id, boolean existed, String message) {
                if (reported[0]) return;
                reported[0] = true;
                DISPATCH.done(ok, id, existed, message);
            }
        };
        new Thread(() -> {
            try {
                new SiteSync(app, once).run();
            } catch (Throwable e) {
                android.util.Log.e("BeeSync", "sync failed", e);
                once.done(false, null, false, describe(e));
            } finally {
                // safety net only (done() already cleared it); never clear the flag of a newer sync
                synchronized (SiteSync.class) { if (gen == generation) running = false; }
            }
        }, "site-sync").start();
        return true;
    }

    private final Context ctx;
    private final Listener l;
    private final Set<String> seen = new HashSet<>();
    private final Set<String> external = new HashSet<>();
    private File root;     // tmp version root
    private int files;
    private long bytes;
    private String entry = null;
    // every distinct "BeeSIM Web vX" found; the highest one is the version (same rule as tools/mirror.py)
    private final Set<String> webVersions = new HashSet<>();
    private final java.util.List<String> failedExternal = new java.util.ArrayList<>();
    private final java.util.List<String> failed = new java.util.ArrayList<>();
    private final Set<String> ok = new HashSet<>();
    // see SiteRefs: paths that are really loaded (strong) and the two spellings of ambiguous ones
    private final Set<String> strong = new HashSet<>();
    private final java.util.Map<String, String> alt = new java.util.HashMap<>();

    private SiteSync(Context c, Listener l) { ctx = c; this.l = l; }

    private void run() throws Exception {
        VersionManager vm = VersionManager.get(ctx);
        // half-finished downloads of an earlier sync that was killed with the app (only one sync runs)
        File[] old = vm.versionsDir().listFiles();
        if (old != null) for (File f : old) if (f.getName().startsWith(".tmp-")) VersionManager.deleteRecursive(f);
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
                    if (path.equals(BASE)) throw new IOException(I18n.t("无法下载首页", "Cannot download the start page"));
                    // 404 / SPA fallback page: counted as missing (same rule as tools/mirror.py), so a
                    // missing script or style aborts the sync below instead of saving a broken version
                    failed.add(path);
                    continue;
                }
                ok.add(path);
                String rel = path.endsWith("/") ? path + "index.html" : path;
                // Uri.decode (not URLDecoder): '+' is a literal plus in a URL path, not a space
                save("site" + android.net.Uri.decode(rel), body);
                l.progress(files, path);
                String lower = rel.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".html") || lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".css") || lower.endsWith(".json")) {
                    String text = new String(body, StandardCharsets.UTF_8);
                    if (rel.equals(BASE + "index.html")) {
                        Matcher m = P_ENTRY.matcher(text);
                        if (m.find()) entry = m.group(1);
                        if (entry == null) throw new IOException(I18n.t("无法识别网页入口文件（index-*.js），网站结构可能已变化", "Entry script (index-*.js) not found, the website layout may have changed"));
                        // the entry hash identifies the build: a bundled copy of it means nothing to do
                        // (no need to download everything first)
                        for (VersionManager.Version v : vm.list()) {
                            if (v.bundled && entry.equals(v.entry)) {
                                VersionManager.deleteRecursive(root);
                                l.done(true, v.id, true, I18n.t("网页没有变化，已是最新版本 v", "Website unchanged, already up to date: v") + v.webVersion);
                                return;
                            }
                        }
                    }
                    Matcher wv = P_WEBVER.matcher(text);
                    while (wv.find()) webVersions.add(wv.group(1));
                    Matcher sm = P_STATIC.matcher(text);
                    while (sm.find()) {
                        String sp = sm.group(1);
                        staticPaths.add("/static" + (sp.startsWith("/") ? sp : "/" + sp));
                    }
                    SiteRefs.Refs r = SiteRefs.parse(text, rel);
                    external.addAll(r.external);
                    alt.putAll(r.alt);
                    for (java.util.Map.Entry<String, Boolean> e : r.paths.entrySet()) {
                        if (e.getValue()) strong.add(e.getKey());
                        if (!seen.contains(e.getKey())) q.add(e.getKey());
                    }
                }
            }
            String webVersion = null;
            for (String w : webVersions) if (VersionManager.compareVersion(w, webVersion) > 0) webVersion = w;
            // no "BeeSIM Web vX" string found anywhere: the site layout changed in a way we don't
            // recognize. Saving a "0.0.0" version would silently disable every plugin with a minWeb
            // requirement (PluginManager.isCompatible) instead of making the problem visible.
            if (webVersion == null) throw new IOException(I18n.t("无法识别网页版本号，网站结构可能已变化", "Could not detect the website version number, the site layout may have changed"));
            for (String sp : staticPaths) {
                if (!seen.add(sp)) continue;
                try {
                    byte[] b = fetchRetry(ORIGIN + sp);
                    if (b != null) { save("site" + android.net.Uri.decode(sp), b); l.progress(files, sp); }
                    else failed.add(sp);
                } catch (PathEscapeException e) { throw e; }   // same hard-abort as the main crawl loop, not a soft "missing file"
                catch (IOException e) { failed.add(sp); }
            }
            for (String u : external) {
                try {
                    URI uri = URI.create(u);
                    String p = uri.getPath();
                    if (uri.getHost() == null || p == null || p.isEmpty() || p.endsWith("/")) continue;   // not a file
                    byte[] b = fetchRetry(u);
                    // LocalAssetServer looks this up by Uri.getHost().toLowerCase() (see its "site/ext/"
                    // branch) - saving with the host's original casing here would silently 404 offline
                    // for any mixed-/upper-case host, even though the file really was downloaded.
                    String host = uri.getHost().toLowerCase(Locale.ROOT);
                    if (b != null) { save("site/ext/" + host + p, b); l.progress(files, u); }
                    else failedExternal.add(u);
                } catch (PathEscapeException e) { throw e; }   // same hard-abort as the main crawl loop
                catch (Exception e) {
                    android.util.Log.w("BeeSync", "external " + u + ": " + e);
                    failedExternal.add(u);
                }
            }
            // third-party files (icon font) are not critical, but the user must know they are missing
            String extNote = failedExternal.isEmpty() ? "" : I18n.t("；另有 " + failedExternal.size() + " 个第三方资源下载失败，离线时部分图标可能缺失", "; " + failedExternal.size() + " third-party file(s) failed, some icons may be missing offline");
            if (!new File(root, "site/ble/index.html").isFile()) throw new IOException(I18n.t("首页缺失", "Start page missing"));
            // a missing script/style that the site really loads would break the offline copy
            String f = SiteRefs.critical(failed, strong, alt, ok);
            if (f != null) {
                    throw new IOException(I18n.t("下载不完整（" + failed.size() + " 个文件失败，例如 " + f + "），请检查网络后重试", "Incomplete download (" + failed.size() + " file(s) failed, e.g. " + f + "), check the network and retry"));
            }

            String id = webVersion + "-" + entry;
            VersionManager.Version existing = vm.get(id);
            if (existing == null) for (VersionManager.Version v : vm.list()) if (entry.equals(v.entry)) existing = v;
            if (existing != null) {
                // a downloaded copy of the same version may be incomplete (e.g. saved by an older app
                // build): fill in the files it is missing instead of reporting "up to date" forever
                int repaired = 0;
                if (!existing.bundled) {
                    try {
                        // index.html is never content-hashed in its filename (unlike Vite's JS/CSS
                        // assets, where any content change gets a new name and so is naturally
                        // re-downloaded by repair() below); repair() also only ever ADDS missing
                        // files, so a change to index.html alone that leaves the entry script
                        // reference untouched (meta tags, title, favicon link...) would otherwise be
                        // kept stale on disk forever behind an "already up to date" message. It was
                        // already fully re-fetched into `root` above, so just refresh it unconditionally.
                        File freshIndex = new File(root, "site/ble/index.html");
                        File targetIndex = new File(existing.dir, "site/ble/index.html");
                        if (!filesEqual(freshIndex, targetIndex)) {
                            File tmp = new File(targetIndex.getParentFile(), "index.html.tmp");
                            copyFileContents(freshIndex, tmp);
                            if (!tmp.renameTo(targetIndex)) { tmp.delete(); throw new IOException("could not refresh index.html for " + existing.id); }
                            repaired++;
                        }
                        repaired += repair(root, existing.dir, root);
                    } catch (IOException e) {
                        // repair() only ever ADDS files that were missing (existing good files are
                        // skipped via target.exists()), so a failure midway never corrupts what was
                        // already there - the version stays usable, just still missing some files.
                        // Surface that instead of silently reporting success.
                        android.util.Log.w("BeeSync", "repair of " + existing.id + " failed partway: " + e);
                        VersionManager.deleteRecursive(root);
                        l.done(false, existing.id, true, I18n.t("修复该版本缺失文件时失败：" + describe(e), "Failed to restore missing files of this version: " + describe(e)));
                        return;
                    }
                    // version.json's files/bytes must reflect what is actually on disk now, or the
                    // settings page keeps showing a stale count forever.
                    if (repaired > 0) rewriteVersionStats(existing);
                }
                VersionManager.deleteRecursive(root);
                l.done(true, existing.id, true, (repaired > 0
                        ? I18n.t("网页没有变化，已补全该版本缺失的 " + repaired + " 个文件（v" + webVersion + "）", "Website unchanged, restored " + repaired + " missing file(s) of v" + webVersion)
                        : I18n.t("网页没有变化，已是最新版本 v", "Website unchanged, already up to date: v") + webVersion) + extNote);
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
            // a same-named leftover that is not a usable version (no index.html, e.g. a half-deleted one)
            // would make renameTo fail forever: remove it first
            if (dst.exists() && vm.get(id) == null) VersionManager.deleteRecursive(dst);
            if (!root.renameTo(dst)) throw new IOException(I18n.t("无法保存版本", "Cannot save the version"));
            VersionManager.Version cur = vm.active();
            PluginManager.get(ctx).inheritState(cur == null ? null : cur.id, id);
            l.done(true, id, false, I18n.t("已下载新版本 v" + webVersion + "（" + files + " 个文件）", "Downloaded new version v" + webVersion + " (" + files + " files)") + extNote);
        } catch (Exception e) {
            VersionManager.deleteRecursive(root);
            throw e;
        }
    }

    /** recomputes files/bytes from what is actually on disk and rewrites downloaded/<id>/version.json */
    private static void rewriteVersionStats(VersionManager.Version v) {
        try {
            long[] counts = countFilesAndBytes(new File(v.dir, "site"));
            JSONObject vj = v.toJson();
            vj.put("files", counts[0]);
            vj.put("bytes", counts[1]);
            File target = new File(v.dir, "version.json");
            File tmp = new File(v.dir, "version.json.tmp");
            try (FileOutputStream os = new FileOutputStream(tmp)) {
                os.write(vj.toString(1).getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(target)) throw new IOException("could not finalize version.json for " + v.id);
        } catch (Exception e) {
            android.util.Log.w("BeeSync", "could not refresh version.json stats for " + v.id + ": " + e);
        }
    }

    private static long[] countFilesAndBytes(File dir) {
        File[] list = dir.listFiles();
        long files = 0, bytes = 0;
        if (list != null) for (File f : list) {
            if (f.isDirectory()) { long[] sub = countFilesAndBytes(f); files += sub[0]; bytes += sub[1]; }
            else { files++; bytes += f.length(); }
        }
        return new long[]{files, bytes};
    }

    /** byte-for-byte comparison of two small files (index.html only - never the whole site) */
    private static boolean filesEqual(File a, File b) throws IOException {
        if (!a.isFile() || !b.isFile() || a.length() != b.length()) return false;
        try (InputStream ia = new java.io.FileInputStream(a); InputStream ib = new java.io.FileInputStream(b)) {
            byte[] bufA = new byte[8192], bufB = new byte[8192];
            int n;
            while ((n = ia.read(bufA)) > 0) {
                int read = 0;
                while (read < n) { int r = ib.read(bufB, read, n - read); if (r < 0) return false; read += r; }
                if (!java.util.Arrays.equals(java.util.Arrays.copyOf(bufA, n), java.util.Arrays.copyOf(bufB, n))) return false;
            }
            return true;
        }
    }

    private static void copyFileContents(File src, File dst) throws IOException {
        try (InputStream in = new java.io.FileInputStream(src); FileOutputStream os = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
    }

    /** copies files that exist under src but not under dst (dst/version.json is left untouched) */
    private static int repair(File src, File dst, File srcRoot) throws IOException {
        int n = 0;
        File[] list = src.listFiles();
        if (list == null || dst == null) return 0;
        for (File f : list) {
            File target = new File(dst, f.getName());
            if (f.isDirectory()) { n += repair(f, target, srcRoot); continue; }
            if (target.exists() || (src.equals(srcRoot) && f.getName().equals("version.json"))) continue;
            //noinspection ResultOfMethodCallIgnored
            target.getParentFile().mkdirs();
            // write to a sibling temp file and rename into place: a direct write that fails midway
            // (disk full, I/O error) would otherwise leave a truncated file at `target`, and the
            // `target.exists()` check above would then skip it forever on every future repair.
            File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
            try (InputStream in = new java.io.FileInputStream(f); FileOutputStream os = new FileOutputStream(tmp)) {
                byte[] buf = new byte[16384];
                int r;
                while ((r = in.read(buf)) > 0) os.write(buf, 0, r);
            }
            if (!tmp.renameTo(target)) { tmp.delete(); throw new IOException("could not finalize " + target); }
            n++;
        }
        return n;
    }

    /** save() path-traversal guard tripped: a loud, whole-sync-aborting condition, never just "this one file failed" */
    private static final class PathEscapeException extends IOException { PathEscapeException(String m) { super(m); } }

    private void save(String rel, byte[] data) throws IOException {
        File f = new File(root, rel);
        // real containment check (normalize + prefix match), not a naive ".." substring search: a
        // substring check would both miss a path that escapes without ever containing the literal
        // ".." text and wrongly reject a legitimate file name that merely contains ".." (e.g. "a..b.js").
        // Same rule as tools/mirror.py's local_path() (os.path.commonpath check).
        String rootCanon = root.getCanonicalPath();
        String fCanon = f.getCanonicalPath();
        if (!fCanon.equals(rootCanon) && !fCanon.startsWith(rootCanon + File.separator))
            throw new PathEscapeException("refusing to save outside the mirror root: " + rel);   // aborts the sync loudly instead of silently dropping a file
        //noinspection ResultOfMethodCallIgnored
        f.getParentFile().mkdirs();
        try (FileOutputStream os = new FileOutputStream(f)) { os.write(data); }
        files++;
        bytes += data.length;
    }

    private static byte[] fetchRetry(String url) throws IOException {
        IOException last = null;
        for (int i = 0; i < 4; i++) {
            try { return fetch(url); } catch (IOException e) {
                last = e;
                if (i == 3) break;   // no pointless sleep after the last attempt
                try { Thread.sleep(600L * (i + 1)); } catch (InterruptedException ignored) { }
            }
        }
        throw last;
    }

    /** returns null for 404/410 and the SPA html fallback; other HTTP errors throw (and are retried) */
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
        if (code == 404 || code == 410) { c.disconnect(); return null; }
        if (code != 200) { c.disconnect(); throw new IOException("HTTP " + code + " " + url); }
        String ct = c.getContentType() == null ? "" : c.getContentType();
        // Integrity: the server publishes no checksums, and Vite's file-name hash cannot be recomputed
        // from the bytes (it is derived from the bundle graph). What CAN be checked: the transfer is
        // complete (Content-Length of the wire bytes) and, for gzip, the CRC32 + size trailer, which
        // GZIPInputStream verifies at the end of the stream. Authenticity comes from HTTPS.
        final long expected = c.getContentLengthLong();
        final long[] wire = {0};
        InputStream raw = new java.io.FilterInputStream(c.getInputStream()) {
            @Override public int read() throws IOException { int b = super.read(); if (b >= 0) wire[0]++; return b; }
            @Override public int read(byte[] b, int off, int len) throws IOException { int n = super.read(b, off, len); if (n > 0) wire[0] += n; return n; }
        };
        InputStream in = "gzip".equalsIgnoreCase(c.getContentEncoding()) ? new GZIPInputStream(raw) : raw;
        byte[] data;
        try (InputStream s = in; ByteArrayOutputStream b = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = s.read(buf)) > 0) b.write(buf, 0, n);
            data = b.toByteArray();
            if (in != raw) while (raw.read(buf) > 0) { }   // bytes after the gzip trailer still count as wire bytes
        } finally {
            c.disconnect();
        }
        if (expected >= 0 && wire[0] != expected)   // truncated transfer -> retried by fetchRetry
            throw new IOException("incomplete response (" + wire[0] + "/" + expected + " bytes) " + url);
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
        // a 200 with an empty body is never a legitimate asset (same rule tools/mirror.py already
        // applies): treat it as missing, not as a successfully saved empty file.
        if (data.length == 0) return null;
        return data;
    }
}
