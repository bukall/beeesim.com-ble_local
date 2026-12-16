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
 * tools/mirror.py 的应用内等价实现：把当前的 https://beeesim.com/ble/ 下载为一个新的
 * 源版本（files/versions/&lt;id&gt;）。不会删除或替换已有版本，因此用户随时可以切换回去；
 * 只有已下载版本在同一版本再次同步时会被补全缺失文件、原地刷新 index.html，并重写
 * version.json 里的文件数 / 大小统计（见 run()、rewriteVersionStats()）。
 */
final class SiteSync {
    interface Listener {
        void progress(int files, String path);
        void done(boolean ok, String id, boolean existed, String message);
    }

    private static final String ORIGIN = "https://beeesim.com";
    private static final String BASE = "/ble/";
    private static final String UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36 BeeSIM-Sync";
    private static final String ASSET_EXT = SiteRefs.ASSET_EXT;   // 引用解析在 SiteRefs 中
    private static final Pattern P_STATIC = Pattern.compile("\\$toStaticUrl\\(\\s*[`\"']([^`\"']+)[`\"']");
    private static final Pattern P_WEBVER = Pattern.compile("BeeSIM Web v([\\d.]+)");
    private static final Pattern P_ENTRY = Pattern.compile("/ble/assets/index-([\\w-]+)\\.js");
    private static volatile boolean running;
    // 发起同步的设置页可能在同步过程中被关闭又重新打开：事件发给当前已挂接的那个页面，
    // 最新进度保留给新打开的页面，没人接收到的结果会一直保留，直到下一个页面取走。
    private static Listener sink;
    private static int progFiles;
    private static String progPath;
    private static JSONObject pendingResult;
    private static int resultSeq;   // 每个结果带一个编号：页面对每个结果只显示一次
    private static int generation;

    static boolean isRunning() { return running; }

    static synchronized void attach(Listener l) { sink = l; }

    /** 最新结果的编号（随 syncDone 事件一起发送） */
    static synchronized int resultSeq() { return resultSeq; }

    static synchronized void detach(Listener l) { if (sink == l) sink = null; }

    /** 正在运行的同步的 {files, path}，没有则为 null */
    static synchronized JSONObject progress() {
        if (!running) return null;
        try { return new JSONObject().put("files", progFiles).put("path", progPath == null ? "" : progPath); }
        catch (Exception e) { return null; }
    }

    /** 尚未被设置页显示过的上一次同步结果（只返回一次，随后清空） */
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
                running = false;          // 在通知之前置位：UI 会立即重新读取 state()
                s = sink;
                // 始终保留，直到设置页确认已显示（takeResult）：已挂接的页面可能正在关闭
                // 或尚未加载完，事件可能会丢失
                try {
                    pendingResult = new JSONObject().put("ok", ok).put("id", id == null ? JSONObject.NULL : id)
                            .put("existed", existed).put("message", message).put("seq", ++resultSeq);
                } catch (Exception ignored) { }
            }
            if (s != null) s.done(ok, id, existed, message);
        }
    };

    /** 绝不返回 "null"：异常类 + 消息 + 原因，尽可能用通俗的说法 */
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

    /** 启动同步；事件发给已挂接的监听器。若已有同步在运行则返回 false。 */
    static boolean start(Context ctx) {
        final int gen;
        synchronized (SiteSync.class) {
            if (running) return false;
            running = true;
            progFiles = 0;
            progPath = null;
            // 不在这里清 pendingResult：上一次尚未被设置页取走的结果要保留到新结果产生（done() 会覆盖它）
            gen = ++generation;
        }
        final Context app = ctx.getApplicationContext();
        // 一次同步的结果只报告一次（done() 之后的异常只记日志）
        final boolean[] reported = {false};
        final Listener once = new Listener() {
            @Override public void progress(int files, String path) { if (!reported[0]) DISPATCH.progress(files, path); }
            @Override public void done(boolean ok, String id, boolean existed, String message) {
                if (reported[0]) return;
                reported[0] = true;
                DISPATCH.done(ok, id, existed, message);
            }
        };
        Thread th = new Thread(() -> {
            try {
                new SiteSync(app, once).run();
            } catch (Throwable e) {
                android.util.Log.e("BeeSync", "sync failed", e);
                once.done(false, null, false, describe(e));
            } finally {
                // 仅作兜底（done() 已清除该标志）；绝不清除更新一次同步的标志
                synchronized (SiteSync.class) { if (gen == generation) running = false; }
            }
        }, "site-sync");
        try {
            th.start();
        } catch (Throwable e) {
            // 线程起不来（OOM 等）：不能把 running 留在 true（否则之后所有同步都被拒绝到进程重启），
            // 也不让异常穿过桥接进 JS——按一次失败的同步结果报告
            android.util.Log.e("BeeSync", "cannot start sync thread", e);
            once.done(false, null, false, describe(e));
            return true;
        }
        return true;
    }

    private final Context ctx;
    private final Listener l;
    private final Set<String> seen = new HashSet<>();
    private final Set<String> external = new HashSet<>();
    private File root;     // 临时版本根目录
    private int files;
    private long bytes;
    private String entry = null;
    /** 当某个内置版本有相同入口但 index.html 不同时设置：线上 index.html 的 CRC 标签 */
    private String bundledIndexChanged = null;
    // 找到的每个不同的 "BeeSIM Web vX"；最高的那个即为版本号（与 tools/mirror.py 规则相同）
    private final Set<String> webVersions = new HashSet<>();
    private final java.util.List<String> failedExternal = new java.util.ArrayList<>();
    private final java.util.List<String> failed = new java.util.ArrayList<>();
    private final Set<String> ok = new HashSet<>();
    // 见 SiteRefs：真正会被加载的路径（strong），以及有歧义路径的两种写法
    private final Set<String> strong = new HashSet<>();
    private final java.util.Map<String, String> alt = new java.util.HashMap<>();

    private SiteSync(Context c, Listener l) { ctx = c; this.l = l; }

    private void run() throws Exception {
        VersionManager vm = VersionManager.get(ctx);
        // 之前随应用一起被杀掉的同步留下的半成品下载（同一时间只有一个同步在运行）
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
                    // 404 / SPA 回退页：计为缺失（与 tools/mirror.py 规则相同），这样缺失的
                    // 脚本或样式会让下面的同步中止，而不是保存一个残缺的版本
                    failed.add(path);
                    continue;
                }
                ok.add(path);
                String rel = path.endsWith("/") ? path + "index.html" : path;
                // 用 Uri.decode（而非 URLDecoder）：URL 路径中的 '+' 就是加号，不是空格
                save("site" + android.net.Uri.decode(rel), body);
                l.progress(files, path);
                String lower = rel.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".html") || lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".css") || lower.endsWith(".json")) {
                    String text = new String(body, StandardCharsets.UTF_8);
                    if (rel.equals(BASE + "index.html")) {
                        Matcher m = P_ENTRY.matcher(text);
                        if (m.find()) entry = m.group(1);
                        if (entry == null) throw new IOException(I18n.t("无法识别网页入口文件（index-*.js），网站结构可能已变化", "Entry script (index-*.js) not found, the website layout may have changed"));
                        // 入口 hash 标识一次构建：已有它的内置副本就无需做任何事
                        // （不必先把所有文件下载一遍）——除非 index.html 本身变了
                        // （同一入口脚本下的 meta / title / favicon / CSS 链接）。内置副本
                        // 无法原地更新（它在 APK 里），所以此时同步会继续进行，
                        // 并保存一个独立的已下载版本（id 带 index 后缀，见下文）。
                        for (VersionManager.Version v : vm.list()) {
                            if (v.bundled && entry.equals(v.entry)) {
                                if (sameAsVersionFile(vm, v, "site" + BASE + "index.html", body)) {
                                    VersionManager.deleteRecursive(root);
                                    l.done(true, v.id, true, I18n.t("网页没有变化，已是最新版本 v", "Website unchanged, already up to date: v") + v.webVersion);
                                    return;
                                }
                                bundledIndexChanged = indexTag(body);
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
            // 哪里都没找到 "BeeSIM Web vX" 字符串：网站结构以我们无法识别的方式变了。
            // 保存一个 "0.0.0" 版本会悄悄禁用所有带 minWeb 要求的插件
            // （PluginManager.isCompatible），而不是让问题暴露出来。
            if (webVersion == null) throw new IOException(I18n.t("无法识别网页版本号，网站结构可能已变化", "Could not detect the website version number, the site layout may have changed"));
            for (String sp : staticPaths) {
                if (!seen.add(sp)) continue;
                try {
                    byte[] b = fetchRetry(ORIGIN + sp);
                    if (b != null) { save("site" + android.net.Uri.decode(sp), b); l.progress(files, sp); }
                    else failed.add(sp);
                } catch (AbortSync e) { throw e; }   // 路径逃逸 / 总大小超限：与主抓取循环一样中止，而不是当作普通的“缺失文件”
                catch (IOException e) { failed.add(sp); }
            }
            for (String u : external) {
                try {
                    URI uri = URI.create(u);
                    String p = uri.getPath();
                    if (uri.getHost() == null || p == null || p.isEmpty() || p.endsWith("/")) continue;   // 不是文件
                    byte[] b = fetchRetry(u);
                    // LocalAssetServer 按 Uri.getHost().toLowerCase() 查找（见其 "site/ext/"
                    // 分支）——这里若按主机名原始大小写保存，任何含大写的主机名在离线时都会悄悄 404，
                    // 即使文件确实已下载。
                    String host = uri.getHost().toLowerCase(Locale.ROOT);
                    if (b != null) { save("site/ext/" + host + p, b); l.progress(files, u); }
                    else failedExternal.add(u);
                } catch (AbortSync e) { throw e; }   // 与主抓取循环相同的强制中止（被拒绝的第三方 URL 是 PolicyException：直接跳过）
                catch (Exception e) {
                    android.util.Log.w("BeeSync", "external " + u + ": " + e);
                    failedExternal.add(u);
                }
            }
            // 第三方文件（图标字体）不是关键文件，但必须让用户知道它们缺失了
            String extNote = failedExternal.isEmpty() ? "" : I18n.t("；另有 " + failedExternal.size() + " 个第三方资源下载失败，离线时部分图标可能缺失", "; " + failedExternal.size() + " third-party file(s) failed, some icons may be missing offline");
            if (!new File(root, "site/ble/index.html").isFile()) throw new IOException(I18n.t("首页缺失", "Start page missing"));
            // 网站真正会加载的脚本/样式若缺失，会使离线副本无法正常使用
            String f = SiteRefs.critical(failed, strong, alt, ok);
            if (f != null) {
                    throw new IOException(I18n.t("下载不完整（" + failed.size() + " 个文件失败，例如 " + f + "），请检查网络后重试", "Incomplete download (" + failed.size() + " file(s) failed, e.g. " + f + "), check the network and retry"));
            }

            String id = webVersion + "-" + entry + (bundledIndexChanged == null ? "" : "-i" + bundledIndexChanged);
            VersionManager.Version existing = vm.get(id);
            // 只复用 id 完全相同的已下载版本。同入口但版本号/首页标签不同的旧副本是另一个版本
            // （保留给用户切回）：把新内容写进旧版本却留着旧的 version.json，会让版本列表和
            // 插件兼容判断（PluginManager.isCompatible 读 webVersion）一直停在旧版本号。
            if (existing != null && existing.bundled) existing = null;
            if (existing != null) {
                // 同一版本的已下载副本可能不完整（例如由旧版应用保存）或内容已变（同路径的
                // 非 hash 资源：静态图片、字体、favicon、manifest、首页）：按内容逐文件同步，
                // 而不是永远报告“已是最新”
                int repaired = 0;
                String statsNote = "";
                if (!existing.bundled) {
                    try {
                        repaired = repair(root, existing.dir, root);
                    } catch (IOException e) {
                        // repair() 每个文件先写临时文件再改名，中途失败不会损坏已有内容——
                        // 该版本仍可用，只是还没更新完。要把这一点报告出来，而不是悄悄报告成功。
                        android.util.Log.w("BeeSync", "repair of " + existing.id + " failed partway: " + e);
                        VersionManager.deleteRecursive(root);
                        l.done(false, existing.id, true, I18n.t("更新该版本文件时失败：" + describe(e), "Failed to update files of this version: " + describe(e)));
                        return;
                    }
                    // version.json 的 files/bytes 必须反映磁盘上当前的实际情况，否则
                    // 设置页会一直显示过时的数字。
                    if (repaired > 0 && !rewriteVersionStats(existing))
                        statsNote = I18n.t("；版本统计（文件数/大小）未能刷新，设置页显示的数字可能不准", "; the version's file count/size could not be refreshed and may be shown wrong");
                }
                VersionManager.deleteRecursive(root);
                l.done(true, existing.id, true, (repaired > 0
                        ? I18n.t("网页没有变化，已补全或更新该版本的 " + repaired + " 个文件（v" + webVersion + "）", "Website unchanged, restored or updated " + repaired + " file(s) of v" + webVersion)
                        : I18n.t("网页没有变化，已是最新版本 v", "Website unchanged, already up to date: v") + webVersion) + statsNote + extNote);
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
            // 同名但不是可用版本的残留目录（没有 index.html，例如删了一半的）
            // 会让 renameTo 永远失败：先把它删掉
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

    /** 按磁盘上的实际内容重新计算 files/bytes 并重写 versions/<id>/version.json；false = 未刷新 */
    private static boolean rewriteVersionStats(VersionManager.Version v) {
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
            return true;
        } catch (Exception e) {
            android.util.Log.w("BeeSync", "could not refresh version.json stats for " + v.id + ": " + e);
            return false;
        }
    }

    static long[] countFilesAndBytes(File dir) {
        File[] list = dir.listFiles();
        long files = 0, bytes = 0;
        if (list != null) for (File f : list) {
            if (f.isDirectory()) { long[] sub = countFilesAndBytes(f); files += sub[0]; bytes += sub[1]; }
            else if (!f.getName().endsWith(".tmp") && !f.getName().endsWith(".old")) {
                // 同步失败/改名回退留下的临时文件不计入版本统计
                files++; bytes += f.length();
            }
        }
        return new long[]{files, bytes};
    }

    /** 若版本 v 的文件 `rel`（内置版本：在 APK 中）内容与这些字节完全相同则返回 true */
    private static boolean sameAsVersionFile(VersionManager vm, VersionManager.Version v, String rel, byte[] data) {
        try (InputStream in = vm.open(v, rel)) {
            return java.util.Arrays.equals(readCapped(in, rel), data);
        } catch (IOException e) {
            return false;   // 读不到 = 无法证明“未变化”：下载
        }
    }

    /** index.html 的简短内容标签，用于把已下载副本与同一入口的内置版本区分开 */
    private static String indexTag(byte[] index) {
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(index);
        return String.format(Locale.ROOT, "%08x", crc.getValue());
    }

    /** 逐字节比较两个小文件（仅用于 index.html——绝不用于整个网站） */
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

    /** 把 src 下的文件同步到 dst：缺失的补上，内容不同的覆盖（dst/version.json 保持不动） */
    static int repair(File src, File dst, File srcRoot) throws IOException {
        int n = 0;
        File[] list = src.listFiles();
        if (list == null || dst == null) return 0;
        // 清掉以前同步失败/改名回退留下的临时文件（不计入版本统计，也不留在版本目录里）
        File[] leftovers = dst.listFiles();
        if (leftovers != null) for (File x : leftovers) {
            if (x.isFile() && (x.getName().endsWith(".tmp") || x.getName().endsWith(".old"))) {
                //noinspection ResultOfMethodCallIgnored
                x.delete();
            }
        }
        for (File f : list) {
            File target = new File(dst, f.getName());
            if (f.isDirectory()) { n += repair(f, target, srcRoot); continue; }
            if (src.equals(srcRoot) && f.getName().equals("version.json")) continue;
            if (target.isFile() && filesEqual(f, target)) continue;
            //noinspection ResultOfMethodCallIgnored
            target.getParentFile().mkdirs();
            // 先写入同目录的临时文件再重命名到位：直接写入若中途失败
            // （磁盘已满、I/O 错误），会在 `target` 处留下截断的文件，而内容比较
            // 可能在以后每次修复时把它当成“相同长度”或半截文件跳过。
            File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
            try (InputStream in = new java.io.FileInputStream(f); FileOutputStream os = new FileOutputStream(tmp)) {
                byte[] buf = new byte[16384];
                int r;
                while ((r = in.read(buf)) > 0) os.write(buf, 0, r);
            }
            if (!tmp.renameTo(target)) {
                // 某些文件系统上 renameTo 不能覆盖已有文件：先把旧文件改名保留，新文件就位后再删；
                // 若第二次改名仍失败则还原旧文件，不能先删原文件导致数据丢失
                File old = new File(target.getParentFile(), target.getName() + ".old");
                //noinspection ResultOfMethodCallIgnored
                old.delete();
                if (!target.renameTo(old)) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    throw new IOException("could not replace " + target);
                }
                if (!tmp.renameTo(target)) {
                    boolean restored = old.renameTo(target);
                    if (!restored) android.util.Log.e("BeeSync", "could not restore " + target + " from " + old);
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    throw new IOException("could not finalize " + target + (restored ? "" : " (original kept as " + old.getName() + ")"));
                }
                //noinspection ResultOfMethodCallIgnored
                old.delete();
            }
            n++;
        }
        return n;
    }

    /** 明确地中止整个同步（绝不会被下载循环降级为“这一个文件失败”） */
    private static class AbortSync extends IOException { AbortSync(String m) { super(m); } }
    /** save() 的路径穿越防护被触发 */
    private static final class PathEscapeException extends AbortSync { PathEscapeException(String m) { super(m); } }
    /** 被策略拒绝的下载（跨站重定向、非公网目标、过大）：该文件失败，不重试 */
    private static final class PolicyException extends IOException { PolicyException(String m) { super(m); } }

    /** 单个解码后文件的上限；真实网站最大的文件远小于 2 MB */
    static final int MAX_FILE_BYTES = 32 << 20;
    /** 整个下载的上限；正常同步只有几 MB */
    static final long MAX_TOTAL_BYTES = 256L << 20;
    private static final int MAX_REDIRECTS = 3;

    private void save(String rel, byte[] data) throws IOException {
        if (bytes + data.length > MAX_TOTAL_BYTES)
            throw new AbortSync(I18n.t("下载内容超过 " + (MAX_TOTAL_BYTES >> 20) + " MB 上限，已中止", "Download exceeds the " + (MAX_TOTAL_BYTES >> 20) + " MB limit, aborted"));
        File f = new File(root, rel);
        // 真正的包含检查（规范化 + 前缀匹配），而不是简单的 ".." 子串搜索：
        // 子串检查既会漏掉不含字面 ".." 却仍然逃逸的路径，
        // 又会误拒仅仅包含 ".." 的合法文件名（例如 "a..b.js"）。
        // 与 tools/mirror.py 的 local_path()（os.path.commonpath 检查）规则相同。
        String rootCanon = root.getCanonicalPath();
        String fCanon = f.getCanonicalPath();
        if (!fCanon.equals(rootCanon) && !fCanon.startsWith(rootCanon + File.separator))
            throw new PathEscapeException("refusing to save outside the mirror root: " + rel);   // 明确地中止同步，而不是悄悄丢掉一个文件
        //noinspection ResultOfMethodCallIgnored
        f.getParentFile().mkdirs();
        try (FileOutputStream os = new FileOutputStream(f)) { os.write(data); }
        files++;
        bytes += data.length;
    }

    private static byte[] fetchRetry(String url) throws IOException {
        IOException last = null;
        for (int i = 0; i < 4; i++) {
            try { return fetch(url); }
            catch (PolicyException e) { throw e; }   // 拒绝不会因重试而改变
            catch (IOException e) {
                last = e;
                if (i == 3) break;   // 最后一次尝试后不做无意义的等待
                try { Thread.sleep(600L * (i + 1)); } catch (InterruptedException ignored) { }
            }
        }
        throw last;
    }

    private static boolean isOwnHost(String h) { return h.equals("beeesim.com") || h.equals("www.beeesim.com"); }

    /** 重定向是否同站：同一主机，或在我们自己主机的两种写法之间 */
    static boolean sameSite(String a, String b) { return a.equals(b) || (isOwnHost(a) && isOwnHost(b)); }

    /**
     * 只允许 https，且第三方主机必须只解析到公网地址（同步以应用自身的网络权限运行，
     * 不在页面的 CORS 沙箱内：网站文件里出现的 URL 不能让应用去访问局域网 / localhost
     * 上的 HTTPS 服务）。地址规则与 eSIM 直连下载（Es9Direct.isPublicAddress）相同。
     * 在连接前检查；DNS 结果在真正连接前仍可能改变（rebinding）——此时响应也只会作为
     * 惰性文件保存在 site/ext/ 下，绝不会以应用权限执行。
     */
    static void checkTarget(URL u) throws IOException {
        if (!"https".equalsIgnoreCase(u.getProtocol())) throw new PolicyException("not https: " + u);
        String h = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
        if (h.isEmpty()) throw new PolicyException("no host: " + u);
        if (isOwnHost(h)) return;
        for (java.net.InetAddress a : java.net.InetAddress.getAllByName(h))
            if (!Es9Direct.isPublicAddress(a)) throw new PolicyException(h + " resolves to non-public " + a.getHostAddress() + ", refused");
    }

    /** 最多读取 MAX_FILE_BYTES 个解码后的字节 */
    static byte[] readCapped(InputStream s, String url) throws IOException {
        try (ByteArrayOutputStream b = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = s.read(buf)) > 0) {
                if (b.size() + n > MAX_FILE_BYTES) throw new PolicyException("larger than " + (MAX_FILE_BYTES >> 20) + " MB: " + url);
                b.write(buf, 0, n);
            }
            return b.toByteArray();
        }
    }

    /** 404/410 以及 SPA html 回退页返回 null；其他 HTTP 错误抛出异常（并会重试） */
    private static byte[] fetch(String url) throws IOException {
        URL u = new URL(url);
        checkTarget(u);
        final String startHost = u.getHost().toLowerCase(Locale.ROOT);
        HttpURLConnection c = null;
        try {
            int code;
            for (int hop = 0; ; hop++) {
                c = (HttpURLConnection) u.openConnection();
                c.setInstanceFollowRedirects(false);   // 在下面手动跟随，仅限同站（重定向不能把
                                                       // 其他主机的内容放到这个文件的路径下）
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Accept", "*/*");
                // 必需：服务器上大多数文件只存了 gzip 版本，不带此请求头会返回 404
                c.setRequestProperty("Accept-Encoding", "gzip");
                c.setRequestProperty("Referer", ORIGIN + BASE);
                c.setRequestProperty("Connection", "close");
                c.setUseCaches(false);
                code = c.getResponseCode();
                if (code != 301 && code != 302 && code != 303 && code != 307 && code != 308) break;
                String loc = c.getHeaderField("Location");
                c.disconnect();
                c = null;
                if (loc == null || hop >= MAX_REDIRECTS) throw new PolicyException("redirect without target / too many redirects: " + url);
                URL next = new URL(u, loc);
                String nh = next.getHost() == null ? "" : next.getHost().toLowerCase(Locale.ROOT);
                if (!sameSite(startHost, nh)) throw new PolicyException("redirect to another host refused: " + url + " -> " + next);
                checkTarget(next);
                u = next;
            }
            if (code == 404 || code == 410) return null;
            if (code != 200) throw new IOException("HTTP " + code + " " + url);
            String ct = c.getContentType() == null ? "" : c.getContentType();
            // 完整性：服务器不发布校验和，而 Vite 文件名里的 hash 无法由字节内容重新算出
            // （它由打包依赖图得出）。能检查的是：传输是否完整（按线上传输字节的
            // Content-Length），以及 gzip 的 CRC32 + 长度尾部，由 GZIPInputStream
            // 在流末尾校验。真实性由 HTTPS 保证。
            final long expected = c.getContentLengthLong();
            if (expected > MAX_FILE_BYTES) throw new PolicyException("larger than " + (MAX_FILE_BYTES >> 20) + " MB: " + url);
            final long[] wire = {0};
            InputStream raw = new java.io.FilterInputStream(c.getInputStream()) {
                @Override public int read() throws IOException { int b = super.read(); if (b >= 0) wire[0]++; return b; }
                @Override public int read(byte[] b, int off, int len) throws IOException { int n = super.read(b, off, len); if (n > 0) wire[0] += n; return n; }
            };
            InputStream in = "gzip".equalsIgnoreCase(c.getContentEncoding()) ? new GZIPInputStream(raw) : raw;
            byte[] data;
            try (InputStream s = in) {
                data = readCapped(s, url);   // 解码后大小上限：也能挡住 gzip 炸弹
                byte[] buf = new byte[16384];
                if (in != raw) while (raw.read(buf) > 0) { }   // gzip 尾部之后的字节也计入传输字节
            }
            if (expected >= 0 && wire[0] != expected)   // 传输被截断 -> 由 fetchRetry 重试
                throw new IOException("incomplete response (" + wire[0] + "/" + expected + " bytes) " + url);
            if (data.length > 2 && (data[0] & 0xff) == 0x1f && (data[1] & 0xff) == 0x8b) {
                try (InputStream s = new GZIPInputStream(new java.io.ByteArrayInputStream(data))) {
                    data = readCapped(s, url);
                }
            }
            boolean wantHtml = url.endsWith("/") || url.endsWith(".html");
            if (!wantHtml && ct.contains("text/html")) return null;   // SPA 回退页
            // 响应体为空的 200 绝不是合法资源（与 tools/mirror.py 已采用的规则相同）：
            // 视为缺失，而不是当作成功保存的空文件。
            if (data.length == 0) return null;
            return data;
        } finally {
            // 任何异常路径（getResponseCode / getInputStream / GZIPInputStream 抛错）都要断开连接，
            // 否则 fetchRetry 重试和重定向会累积未关闭的连接
            if (c != null) {
                try { c.disconnect(); } catch (Exception ignored) { }
            }
        }
    }
}
