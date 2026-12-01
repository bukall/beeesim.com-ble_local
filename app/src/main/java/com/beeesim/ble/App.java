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
     * One-time upgrade step: earlier builds kept downloaded website versions and the eSIM log under
     * internal storage (getFilesDir()). Moves them to the external app folder (dataDir(), see above)
     * so existing installs keep their downloaded versions and log history instead of losing them.
     * Internal and external storage are normally different filesystems, so files are copied then the
     * old copy is deleted (not renamed). Guarded by a prefs flag: runs at most once per install, and
     * never again even if a copy partially failed (that is reported to logcat, not retried forever).
     */
    private static void migrateToExternalDataDirOnce(Context c) {
        // deliberately the REAL platform SharedPreferences, not ExtPrefs: this flag (and the
        // versions/logs copy it guards) must be checkable before anything decides where the
        // externalized "app" prefs file itself should live, so it cannot depend on dataDir()/ExtPrefs
        // having already run.
        SharedPreferences prefs = c.getSharedPreferences("app", Context.MODE_PRIVATE);
        if (prefs.getBoolean("migrated_ext_storage_v1", false)) return;
        File ext = c.getExternalFilesDir(null);
        if (ext == null) return;   // external storage unavailable right now: try again next cold start
        boolean ok = true;
        for (String name : MIGRATED_SUBDIRS) {
            File from = new File(c.getFilesDir(), name);
            File to = new File(ext, name);
            if (!from.isDirectory()) continue;   // nothing to move
            try {
                copyMerge(from, to);
                VersionManager.deleteRecursive(from);
            } catch (Exception e) {
                ok = false;
                android.util.Log.w("BeeVersions", "migrating " + name + " to external storage failed: " + e);
            }
        }
        if (ok) prefs.edit().putBoolean("migrated_ext_storage_v1", true).apply();
    }

    /**
     * Like copyRecursive, but resumable: a file already present at dst with the same size as src is
     * assumed to be a leftover of an earlier, interrupted migration and is left alone instead of
     * skipping the whole subtree (the old `to.exists()` check above used to treat ANY partial copy as
     * "already fully migrated", permanently stranding the rest of the internal original behind it).
     */
    private static void copyMerge(File src, File dst) throws java.io.IOException {
        if (src.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            dst.mkdirs();
            File[] kids = src.listFiles();
            if (kids != null) for (File k : kids) copyMerge(k, new File(dst, k.getName()));
        } else {
            if (dst.isFile() && dst.length() == src.length()) return;   // already copied
            try (java.io.InputStream in = new java.io.FileInputStream(src);
                 java.io.OutputStream os = new java.io.FileOutputStream(dst)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            }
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
