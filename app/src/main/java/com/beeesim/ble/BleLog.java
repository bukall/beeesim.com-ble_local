package com.beeesim.ble;

import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * 设置 → 蓝牙日志 中显示的蓝牙日志：
 *  - 所有内容都进内存环形缓冲区（最近 800 行），进程结束即丢失；
 *  - 经 eSIM 通道写入的行（{@link #esimI} / {@link #esimW} / {@link #esimE}，由 Es9Direct 和
 *    es9-direct 插件使用）还会追加到 logs/esim.log，因此能在应用重启后保留，也不会在下载期间被
 *    数百行 BLE 数据挤掉。这些行从不包含请求/响应载荷（见 Es9Direct）。
 *  - 是否持久化由“通道”决定，绝不看文本：其他任何恰好含有 {@link #ESIM} 标记的行（页面消息、BLE
 *    设备名……）既不会被持久化，也不会带着该标记显示（标记在 {@link #add} 中被中和），因此无法伪造
 *    eSIM 日志条目。
 * 仅在 debug 构建中镜像到 logcat（tag BeeBLE）（{@link #mirror}）。
 */
final class BleLog {
    static final String ESIM = "[eSIM直连]";
    private static final int MAX = 800;
    private static final long PERSIST_MAX = 256 * 1024;   // 超出后裁剪为较新的一半
    private static final ArrayDeque<String> lines = new ArrayDeque<>();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT);
    private static final SimpleDateFormat DAY = new SimpleDateFormat("MM-dd", Locale.ROOT);
    private static volatile File persistFile;
    /** 文件 I/O 不在调用方线程上执行（页面日志在主线程到达），也不在环形缓冲区的锁内执行 */
    private static final java.util.concurrent.ExecutorService IO = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BeeEsimLog");
        t.setDaemon(true);
        return t;
    });
    private static final Object FILE = new Object();

    static synchronized void i(String msg) { add("I", msg, false); }
    static synchronized void w(String msg) { add("W", msg, false); }
    static synchronized void e(String msg) { add("E", msg, false); }
    /** eSIM 直连下载的日志行：同时保存到 logs/esim.log（msg 应以 {@link #ESIM} 开头） */
    static synchronized void esimI(String msg) { add("I", msg, true); }
    static synchronized void esimW(String msg) { add("W", msg, true); }
    static synchronized void esimE(String msg) { add("E", msg, true); }

    /** 镜像到 logcat：仅 debug 构建（release 构建把日志留在应用内，在设置页显示） */
    static volatile boolean mirror = false;

    /** App.init：eSIM 日志行的存放位置（App.dataDir() 下的 logs/，通常是外部专属目录，不参与备份/迁移） */
    static synchronized void init(File filesDir) {
        File d = new File(filesDir, "logs");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        persistFile = new File(d, "esim.log");
    }

    private static void add(String lvl, String msg, boolean esim) {
        // 一条记录 = 一行：设备名/页面消息不能另起一行伪造记录
        String m = msg == null ? "" : msg.replace("\r", "\\r").replace("\n", "\\n");
        if (!esim) m = m.replace(ESIM, "[esim?]");   // 不可信文本不能冒充 eSIM 记录
        Date now = new Date();
        String line = FMT.format(now) + " " + lvl + " " + m;
        lines.addLast(line);
        while (lines.size() > MAX) lines.removeFirst();
        if (esim) {
            final String saved = DAY.format(now) + "_" + line;   // 第一个字段保持为一个 token（日志页格式）
            IO.execute(() -> persist(saved));
        }
        if (!mirror) return;
        if ("E".equals(lvl)) Log.e("BeeBLE", m);
        else if ("W".equals(lvl)) Log.w("BeeBLE", m);
        else Log.i("BeeBLE", m);
    }

    private static void persist(String line) {
        if (persistFile == null) return;
        synchronized (FILE) {
        try {
            try (FileOutputStream os = new FileOutputStream(persistFile, true)) {
                os.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            }
            if (persistFile.length() > PERSIST_MAX) trim();
        } catch (IOException e) {
            Log.w("BeeBLE", "esim log not saved: " + e.getMessage());
        }
        }
    }

    /** 保留较新的一半（在行首处截断） */
    private static void trim() throws IOException {
        byte[] keep;
        try (RandomAccessFile f = new RandomAccessFile(persistFile, "r")) {
            long from = f.length() / 2;
            f.seek(from);
            int c;
            while ((c = f.read()) >= 0 && c != '\n') from++;
            from++;
            keep = new byte[(int) Math.max(0, f.length() - from)];
            f.seek(Math.min(from, f.length()));
            f.readFully(keep);
        }
        try (FileOutputStream os = new FileOutputStream(persistFile, false)) { os.write(keep); }
    }

    static synchronized String dump() {
        StringBuilder b = new StringBuilder();
        for (String l : lines) b.append(l).append('\n');
        return b.toString();
    }

    /** 已保存 eSIM 日志的大小（日志页只在它变化时才重新读取） */
    static long esimSize() {
        File f = persistFile;
        return f == null ? 0 : f.length();
    }

    /** 已保存的 eSIM 直连下载日志行（最早的在前），没有则为 "" */
    static String dumpEsim() {
        synchronized (FILE) { return readEsim(); }
    }

    private static String readEsim() {
        if (persistFile == null || !persistFile.isFile()) return "";
        try (RandomAccessFile f = new RandomAccessFile(persistFile, "r")) {
            byte[] b = new byte[(int) f.length()];
            f.readFully(b);
            return new String(b, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    static synchronized void clear() { lines.clear(); }

    /** 排在待写入任务之后执行，所以刚记下的一行也会被删除 */
    static void clearEsim() {
        IO.execute(() -> {
            synchronized (FILE) {
                if (persistFile != null) //noinspection ResultOfMethodCallIgnored
                    persistFile.delete();
            }
        });
    }

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    static String hex(byte[] d, int max) {
        if (d == null) return "";
        StringBuilder b = new StringBuilder(Math.min(d.length, max) * 2 + 1);
        int n = Math.min(d.length, max);
        for (int i = 0; i < n; i++) {
            int v = d[i] & 0xff;
            b.append(HEX[v >>> 4]).append(HEX[v & 0x0f]);
        }
        if (d.length > max) b.append("…");
        return b.toString();
    }
}
