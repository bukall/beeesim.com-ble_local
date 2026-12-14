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
 * Bluetooth log shown in Settings → 蓝牙日志:
 *  - an in-memory ring buffer (last 800 lines) of everything, lost when the process ends;
 *  - lines written through the eSIM channel ({@link #esimI} / {@link #esimW} / {@link #esimE}, used by
 *    Es9Direct and the es9-direct plugin) are ALSO appended to logs/esim.log, so they survive an app
 *    restart and are not pushed out by hundreds of BLE data lines during a download. They never contain
 *    request/response payloads (see Es9Direct).
 *  - persisting is decided by the CHANNEL, never by the text: any other line (page messages, BLE
 *    device names...) that happens to contain the {@link #ESIM} tag is neither persisted nor shown
 *    with it (the tag is neutralised in {@link #add}), so it cannot fake an eSIM log entry.
 * Mirrored to logcat (tag BeeBLE) in debug builds only ({@link #mirror}).
 */
final class BleLog {
    static final String ESIM = "[eSIM直连]";
    private static final int MAX = 800;
    private static final long PERSIST_MAX = 256 * 1024;   // trimmed to the newer half when exceeded
    private static final ArrayDeque<String> lines = new ArrayDeque<>();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT);
    private static final SimpleDateFormat DAY = new SimpleDateFormat("MM-dd", Locale.ROOT);
    private static volatile File persistFile;
    /** file I/O off the caller's thread (page logs arrive on the main thread) and outside the ring-buffer lock */
    private static final java.util.concurrent.ExecutorService IO = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BeeEsimLog");
        t.setDaemon(true);
        return t;
    });
    private static final Object FILE = new Object();

    static synchronized void i(String msg) { add("I", msg, false); }
    static synchronized void w(String msg) { add("W", msg, false); }
    static synchronized void e(String msg) { add("E", msg, false); }
    /** eSIM direct-download lines: also saved to logs/esim.log (msg should start with {@link #ESIM}) */
    static synchronized void esimI(String msg) { add("I", msg, true); }
    static synchronized void esimW(String msg) { add("W", msg, true); }
    static synchronized void esimE(String msg) { add("E", msg, true); }

    /** logcat mirror: debug builds only (release builds keep the log in the app, shown in Settings) */
    static volatile boolean mirror = false;

    /** App.init: where the eSIM lines are kept (private app storage, excluded from backup / transfer) */
    static synchronized void init(File filesDir) {
        File d = new File(filesDir, "logs");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        persistFile = new File(d, "esim.log");
    }

    private static void add(String lvl, String msg, boolean esim) {
        // one entry = one line: device names / page messages must not be able to start a fake line
        String m = msg == null ? "" : msg.replace("\r", "\\r").replace("\n", "\\n");
        if (!esim) m = m.replace(ESIM, "[esim?]");   // untrusted text cannot pose as an eSIM entry
        Date now = new Date();
        String line = FMT.format(now) + " " + lvl + " " + m;
        lines.addLast(line);
        while (lines.size() > MAX) lines.removeFirst();
        if (esim) {
            final String saved = DAY.format(now) + "_" + line;   // first field stays one token (log page format)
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

    /** keeps the newer half (cut at a line start) */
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

    /** size of the saved eSIM log (the log page only re-reads it when this changed) */
    static long esimSize() {
        File f = persistFile;
        return f == null ? 0 : f.length();
    }

    /** the saved eSIM direct-download lines (oldest first), "" if none */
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

    /** queued behind pending writes, so a line logged just before is removed too */
    static void clearEsim() {
        IO.execute(() -> {
            synchronized (FILE) {
                if (persistFile != null) //noinspection ResultOfMethodCallIgnored
                    persistFile.delete();
            }
        });
    }

    static String hex(byte[] d, int max) {
        if (d == null) return "";
        StringBuilder b = new StringBuilder();
        int n = Math.min(d.length, max);
        for (int i = 0; i < n; i++) b.append(String.format(Locale.ROOT, "%02X", d[i]));
        if (d.length > max) b.append("…");
        return b.toString();
    }
}
