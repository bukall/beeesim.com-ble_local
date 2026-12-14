package com.beeesim.ble;

import android.app.Application;
import android.content.Context;
import java.io.File;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.webkit.WebView;

/**
 * Process-wide settings, applied once before ANY activity starts: the app can be cold-started
 * directly into SettingsActivity (launcher shortcut), not only through MainActivity.
 */
public final class App extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        migrateToExternalDataDirOnce(this);   // before anything reads/writes versions or logs
        init(this);
        // before ANY activity reads plugin config (also a cold start straight into Settings)
        try { VersionManager.get(this).carryOverConfig(); } catch (Exception e) { android.util.Log.w("BeeVersions", "carry-over: " + e); }
    }

    static boolean debuggable(Context c) {
        return (c.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    /**
     * Android 13+: the splash window of the NEXT cold start (main screen or a shortcut straight into
     * Settings) uses the current brightness, so light users see no black and dark users no white
     * frame. The system persists it; only called when it really changes.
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
     * Root folder for all of this app's own data (versions, logs, ...):
     * /storage/emulated/0/Android/data/<package>/files - no root needed to browse it, and the app
     * needs no storage permission to read/write it (it is private-but-visible app-external storage,
     * same directory getExternalFilesDir() always returns). Falls back to the internal data dir
     * (still correct, just not user-browsable) on the rare device/moment where external storage is
     * unavailable (e.g. removable SD ejected) - getExternalFilesDir() returns null then.
     */
    static File dataDir(Context c) {
        // cached once per process: dataDir() is read from several places in one sync/boot run
        // (versionsDir(), BleLog.init(), prefs files...). Re-querying getExternalFilesDir() on every
        // call could return a different answer if external storage flips availability mid-run,
        // silently splitting one run's data across two roots. A toggle between runs is still picked
        // up normally since this cache does not survive process death.
        if (cachedDataDir != null) return cachedDataDir;
        File ext = c.getExternalFilesDir(null);
        File d = ext != null ? ext : c.getFilesDir();
        return cachedDataDir = d;
    }
    private static volatile File cachedDataDir;

    private static final String[] MIGRATED_SUBDIRS = {"versions", "logs"};

    /**
     * Upgrade step: earlier builds kept downloaded website versions and the eSIM log under internal
     * storage (getFilesDir()), and a launch during which external storage was unavailable falls back
     * there too (see dataDir()). Moves whatever is still there to the external app folder.
     * No "already migrated" flag (a flag would itself have to live in internal storage): the old
     * directories ARE the state - each one is deleted after a complete copy, so a later start finds
     * nothing to do, and a copy that failed midway is simply resumed on the next cold start.
     */
    private static void migrateToExternalDataDirOnce(Context c) {
        File ext = c.getExternalFilesDir(null);
        if (ext == null) return;   // external storage unavailable right now: try again next cold start
        for (String name : MIGRATED_SUBDIRS) {
            File from = new File(c.getFilesDir(), name);
            File to = new File(ext, name);
            if (!from.isDirectory()) continue;   // nothing (left) to move
            try {
                copyMerge(from, to);
                VersionManager.deleteRecursive(from);
            } catch (Exception e) {
                android.util.Log.w("BeeVersions", "migrating " + name + " to external storage failed (retried next start): " + e);
            }
        }
    }

    /**
     * Resumable merge of src into dst: recurses into directories (a partial dst subtree is completed,
     * not skipped), copies a missing file via temp file + rename, keeps an existing dst file (always
     * complete, possibly newer) and appends *.log files. Safe to re-run after any interruption.
     */
    private static void copyMerge(File src, File dst) throws java.io.IOException {
        if (src.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            dst.mkdirs();
            File[] kids = src.listFiles();
            if (kids != null) for (File k : kids) copyMerge(k, new File(dst, k.getName()));
            return;
        }
        if (src.getName().endsWith(".log")) {
            // append-only log (logs/esim.log): the external copy may already hold newer lines, so the
            // internal lines are appended to it instead of replacing it (and not skipped either: they
            // may be lines written while external storage was unavailable)
            if (dst.isFile()) { copyBytes(src, dst, true); return; }
        } else if (dst.isFile()) {
            // copies are written to a temp file and renamed, so an existing dst is always complete;
            // it may also be NEWER than the internal leftover (e.g. version.json rewritten after a
            // repair): never overwrite it. ("same size = already copied" was wrong for changed files.)
            return;
        }
        File tmp = new File(dst.getParentFile(), dst.getName() + ".migrating");
        copyBytes(src, tmp, false);
        if (!tmp.renameTo(dst)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new java.io.IOException("could not finalize " + dst);
        }
    }

    private static void copyBytes(File src, File dst, boolean append) throws java.io.IOException {
        try (java.io.InputStream in = new java.io.FileInputStream(src);
             java.io.OutputStream os = new java.io.FileOutputStream(dst, append)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
    }

    /** also called after Settings changed a pref (MainActivity.onResume) */
    static void init(Context c) {
        boolean debug = debuggable(c);
        SharedPreferences prefs = ExtPrefs.get(c, "app");
        BleLog.mirror = debug;   // logcat mirror of the Bluetooth log: debug builds only
        BleLog.init(dataDir(c));   // saved eSIM direct-download log
        // raw APDU data can contain EID / ICCID: recorded by default only in debug builds
        BleBridge.logData = prefs.getBoolean("log_data", debug);
        if (debug || prefs.getBoolean("web_debug", false)) WebView.setWebContentsDebuggingEnabled(true);   // chrome://inspect
    }
}
