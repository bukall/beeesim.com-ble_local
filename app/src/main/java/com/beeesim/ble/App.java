package com.beeesim.ble;

import android.app.Application;
import android.content.Context;
import java.io.File;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.webkit.WebView;

/**
 * 进程级设置，在任何 Activity 启动之前应用一次：应用可能被直接冷启动进 SettingsActivity
 * （桌面快捷方式），而不只是经由 MainActivity。
 */
public final class App extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        migrateToExternalDataDirOnce(this);   // 必须在任何读写 versions 或日志的操作之前
        init(this);
        // 必须在任何 Activity 读取插件配置之前（冷启动直接进入设置页也一样）
        try { VersionManager.get(this).carryOverConfig(); } catch (Exception e) { android.util.Log.w("BeeVersions", "carry-over: " + e); }
    }

    static boolean debuggable(Context c) {
        return (c.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    /**
     * Android 13+：下一次冷启动（主界面，或经快捷方式直接进入设置页）的启动画面窗口使用当前的明暗，
     * 这样浅色用户不会看到黑屏，深色用户不会看到白色闪帧。由系统持久保存；只在真正变化时才调用。
     */
    static void rememberSplash(android.app.Activity a, String theme) {
        if (android.os.Build.VERSION.SDK_INT < 33) return;
        boolean light = "light".equals(theme);
        SharedPreferences p = ExtPrefs.get(a, "app");
        if (p.contains("splash_light") && p.getBoolean("splash_light", false) == light) return;
        try {
            a.getSplashScreen().setSplashScreenTheme(light ? R.style.AppTheme_Light : R.style.AppTheme);
            p.edit().putBoolean("splash_light", light).apply();
        } catch (Exception ignored) { }
    }

    /**
     * 本应用自有全部数据（versions、日志……）的根目录：
     * /storage/emulated/0/Android/data/<package>/files —— 无需 root 即可浏览，应用读写它也不需要
     * 存储权限（这是私有但可见的外部专属目录，即 getExternalFilesDir() 一贯返回的目录）。在少数
     * 外部存储不可用的设备/时刻（例如可移除 SD 卡被弹出），getExternalFilesDir() 会返回 null，
     * 此时回退到内部数据目录（仍然正确，只是用户无法浏览）。
     */
    static File dataDir(Context c) {
        // 每个进程只缓存一次：一次同步/启动过程中会从多处读取 dataDir()
        // （versionsDir()、BleLog.init()、prefs 文件……）。若每次调用都重新查询 getExternalFilesDir()，
        // 外部存储在运行中途切换可用状态时可能得到不同结果，悄悄把同一次运行的数据分散到两个根目录。
        // 两次运行之间的切换仍会被正常识别，因为该缓存不会在进程结束后保留。
        if (cachedDataDir != null) return cachedDataDir;
        File ext = c.getExternalFilesDir(null);
        File d = ext != null ? ext : c.getFilesDir();
        return cachedDataDir = d;
    }
    private static volatile File cachedDataDir;

    private static final String[] MIGRATED_SUBDIRS = {"versions", "logs"};

    /**
     * 升级步骤：早期版本把已下载的网站版本和 eSIM 日志放在内部存储（getFilesDir()）下，而外部存储
     * 不可用时的启动也会回退到那里（见 dataDir()）。把那里仍存在的内容移到外部专属目录。
     * 不设“已迁移”标志（标志本身也得存放在内部存储里）：旧目录本身就是状态——每个目录在完整复制
     * 后即被删除，所以之后启动时无事可做；中途失败的复制会在下次冷启动时直接续做。
     */
    private static void migrateToExternalDataDirOnce(Context c) {
        File ext = c.getExternalFilesDir(null);
        if (ext == null) return;   // 外部存储暂时不可用：下次冷启动再试
        for (String name : MIGRATED_SUBDIRS) {
            File from = new File(c.getFilesDir(), name);
            File to = new File(ext, name);
            if (!from.isDirectory()) continue;   // 没有（剩余）要移动的内容
            try {
                copyMerge(from, to);
                // 合并时文件已逐个删除：只剩下空的目录树
                VersionManager.deleteRecursive(from);
            } catch (Exception e) {
                android.util.Log.w("BeeVersions", "migrating " + name + " to external storage failed (retried next start): " + e);
            }
        }
    }

    /**
     * 把 src 可续做地合并进 dst：递归进入目录（不完整的 dst 子树会被补全，而不是跳过），缺失的文件
     * 通过临时文件 + 重命名复制，每个源文件一合并完就删除——因此任何中断后的重跑都不会把同一文件合并两次。
     * 已存在的 dst 保留（本版本只会把完整的临时文件重命名到位，且 dst 可能更新，例如重写过的
     * version.json）——除非它是 src 的严格前缀：那是旧版本截断的副本（756e00c 直接写 dst，没用临时文件），
     * 会被替换。
     * *.log 文件只追加：除非 dst 的任意位置已包含 src 的全部字节，否则把它们追加进去（写临时文件后整体替换）。
     */
    private static void copyMerge(File src, File dst) throws java.io.IOException {
        if (src.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            dst.mkdirs();
            File[] kids = src.listFiles();
            if (kids != null) for (File k : kids) copyMerge(k, new File(dst, k.getName()));
            return;
        }
        boolean truncatedCopy = dst.isFile() && dst.length() < src.length() && isPrefix(dst, src);
        if (dst.isFile() && !truncatedCopy) {
            if (src.getName().endsWith(".log") && !containsBytes(dst, src)) {
                // 外部日志可能有更新的行：把内部的行追加进去（外部存储不可用期间写入的行）。
                // 只要这段字节已经出现在外部文件任意位置（开头、结尾或中间——上次追加成功但删内部源
                // 失败、之后外部又写了新行），就不再重复追加。追加先写临时文件再整体替换，
                // 中断也不会在 dst 尾部留下半截内容（否则下次重跑会把整段再追加一遍）。
                appendAtomically(src, dst);
            } else {
                syncFile(dst);   // 删内部源之前确保目标数据已落盘（掉电时不至于两边都不完整）
            }
            deleteSource(src);
            return;
        }
        File tmp = new File(dst.getParentFile(), dst.getName() + ".migrating");
        copyBytes(src, tmp, false);
        if (!tmp.renameTo(dst)) {
            // 并非所有文件系统上 renameTo 都会替换已存在的文件（截断副本的情况）
            //noinspection ResultOfMethodCallIgnored
            dst.delete();
            if (!tmp.renameTo(dst)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new java.io.IOException("could not finalize " + dst);
            }
        }
        syncFile(dst);
        deleteSource(src);
    }

    private static void deleteSource(File src) throws java.io.IOException {
        if (!src.delete() && src.exists()) throw new java.io.IOException("could not remove migrated " + src);
    }

    /** 若 `part` 的字节恰好等于 `whole` 的前 part.length() 个字节则为 true */
    private static boolean isPrefix(File part, File whole) throws java.io.IOException {
        return regionEquals(whole, 0, part);
    }

    /** 若 `part` 的字节出现在 `big` 的任意位置（含开头/结尾）则为 true（KMP，流式读取） */
    private static boolean containsBytes(File big, File part) throws java.io.IOException {
        long plen = part.length();
        if (plen == 0) return true;
        if (plen > big.length() || plen > Integer.MAX_VALUE) return false;
        byte[] pat = new byte[(int) plen];
        try (java.io.InputStream p = new java.io.FileInputStream(part)) {
            int off = 0;
            while (off < pat.length) {
                int n = p.read(pat, off, pat.length - off);
                if (n < 0) return false;
                off += n;
            }
        }
        int[] lps = new int[pat.length];
        for (int i = 1, j = 0; i < pat.length; ) {
            if (pat[i] == pat[j]) lps[i++] = ++j;
            else if (j > 0) j = lps[j - 1];
            else lps[i++] = 0;
        }
        try (java.io.InputStream b = new java.io.FileInputStream(big)) {
            byte[] buf = new byte[16384];
            int n, j = 0;
            while ((n = b.read(buf)) > 0) {
                for (int i = 0; i < n; i++) {
                    byte c = buf[i];
                    while (j > 0 && c != pat[j]) j = lps[j - 1];
                    if (c == pat[j]) j++;
                    if (j == pat.length) return true;
                }
            }
        }
        return false;
    }

    private static boolean regionEquals(File big, long at, File part) throws java.io.IOException {
        if (at < 0 || at + part.length() > big.length()) return false;
        try (java.io.RandomAccessFile b = new java.io.RandomAccessFile(big, "r");
             java.io.InputStream p = new java.io.FileInputStream(part)) {
            b.seek(at);
            byte[] x = new byte[16384], y = new byte[16384];
            int n;
            while ((n = p.read(y)) > 0) {
                b.readFully(x, 0, n);
                for (int i = 0; i < n; i++) if (x[i] != y[i]) return false;
            }
            return true;
        }
    }

    private static void copyBytes(File src, File dst, boolean append) throws java.io.IOException {
        try (java.io.InputStream in = new java.io.FileInputStream(src);
             java.io.FileOutputStream os = new java.io.FileOutputStream(dst, append)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            os.flush();
            os.getFD().sync();   // 删内部源文件之前先确保目标数据已落盘
        }
    }

    /** 确保文件数据已落盘（fsync）；失败则抛出，让迁移在下次冷启动重试而不是提前删掉内部源 */
    private static void syncFile(File f) throws java.io.IOException {
        try (java.io.FileOutputStream os = new java.io.FileOutputStream(f, true)) {
            os.getFD().sync();
        }
    }

    /** 把 src 追加到 dst 的副本，再整体替换 dst（中断时 dst 保持原样） */
    private static void appendAtomically(File src, File dst) throws java.io.IOException {
        File tmp = new File(dst.getParentFile(), dst.getName() + ".migrating");
        copyBytes(dst, tmp, false);
        copyBytes(src, tmp, true);   // 含 flush + fsync
        if (!tmp.renameTo(dst)) {
            // 某些文件系统上 renameTo 不能覆盖已有文件：先把旧文件改名保留，失败再还原
            File bak = new File(dst.getParentFile(), dst.getName() + ".old");
            //noinspection ResultOfMethodCallIgnored
            bak.delete();
            if (!dst.renameTo(bak)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new java.io.IOException("could not finalize " + dst);
            }
            if (!tmp.renameTo(dst)) {
                //noinspection ResultOfMethodCallIgnored
                bak.renameTo(dst);
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new java.io.IOException("could not finalize " + dst);
            }
            //noinspection ResultOfMethodCallIgnored
            bak.delete();
        }
        syncFile(dst);
    }

    /** 设置页修改了某项偏好后也会调用（MainActivity.onResume） */
    static void init(Context c) {
        boolean debug = debuggable(c);
        SharedPreferences prefs = ExtPrefs.get(c, "app");
        BleLog.mirror = debug;   // 蓝牙日志镜像到 logcat：仅 debug 构建
        BleLog.init(dataDir(c));   // 保存的 eSIM 直连下载日志
        // 原始 APDU 数据可能包含 EID / ICCID：默认只在 debug 构建中记录
        BleBridge.logData = prefs.getBoolean("log_data", debug);
        if (debug || prefs.getBoolean("web_debug", false)) WebView.setWebContentsDebuggingEnabled(true);   // chrome://inspect
    }
}
