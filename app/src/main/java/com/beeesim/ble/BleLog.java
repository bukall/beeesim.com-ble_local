package com.beeesim.ble;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** Ring buffer of Bluetooth events, shown in Settings → 蓝牙日志 and mirrored to logcat (tag BeeBLE). */
final class BleLog {
    private static final int MAX = 800;
    private static final ArrayDeque<String> lines = new ArrayDeque<>();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT);

    static synchronized void i(String msg) { add("I", msg); }
    static synchronized void w(String msg) { add("W", msg); }
    static synchronized void e(String msg) { add("E", msg); }

    private static void add(String lvl, String msg) {
        String line = FMT.format(new Date()) + " " + lvl + " " + msg;
        lines.addLast(line);
        while (lines.size() > MAX) lines.removeFirst();
        if ("E".equals(lvl)) Log.e("BeeBLE", msg);
        else if ("W".equals(lvl)) Log.w("BeeBLE", msg);
        else Log.i("BeeBLE", msg);
    }

    static synchronized String dump() {
        StringBuilder b = new StringBuilder();
        for (String l : lines) b.append(l).append('\n');
        return b.toString();
    }

    static synchronized void clear() { lines.clear(); }

    static String hex(byte[] d, int max) {
        if (d == null) return "";
        StringBuilder b = new StringBuilder();
        int n = Math.min(d.length, max);
        for (int i = 0; i < n; i++) b.append(String.format(Locale.ROOT, "%02X", d[i]));
        if (d.length > max) b.append("…");
        return b.toString();
    }
}
