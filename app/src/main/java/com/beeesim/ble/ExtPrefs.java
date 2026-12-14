package com.beeesim.ble;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SharedPreferences replacement so app/plugin settings live under {@link App#dataDir}, same as the
 * synced website and the eSIM log, instead of Android's system-managed internal storage - the app
 * keeps no data outside the user-visible, no-permission-needed external app folder.
 * <p>
 * API-compatible subset: boolean/int/long/float/String/String-set values only (the only types this
 * app actually stores), backed by one JSON file per logical preferences name under
 * {@code dataDir()/prefs/<name>.json}. Writes are atomic (temp file + rename, same pattern as
 * SiteSync). Not a general SharedPreferences replacement: no listener support (this app never
 * registers one) and no multi-process safety (this app has a single process).
 * <p>
 * One-time legacy import: the first time a given name's JSON file does not exist yet, the real
 * platform SharedPreferences of the same name (used by every app version before this one) is read
 * and copied in, so upgrading users keep their active version choice, plugin settings, etc. instead
 * of silently losing them when the storage backend switches.
 */
final class ExtPrefs implements SharedPreferences {
    private static final Map<String, ExtPrefs> CACHE = new ConcurrentHashMap<>();

    static SharedPreferences get(Context c, String name) {
        ExtPrefs p = CACHE.get(name);
        if (p == null) {
            synchronized (ExtPrefs.class) {
                p = CACHE.get(name);
                if (p == null) {
                    p = new ExtPrefs(c.getApplicationContext(), name);
                    CACHE.put(name, p);
                }
            }
        }
        return p;
    }

    private final File file;
    private final Map<String, Object> data = new LinkedHashMap<>();

    private ExtPrefs(Context c, String name) {
        file = new File(new File(App.dataDir(c), "prefs"), name + ".json");
        // the same file may also exist under internal storage: written by a launch during which
        // external storage was unavailable (App.dataDir() falls back to getFilesDir() then)
        File fallback = new File(new File(c.getFilesDir(), "prefs"), name + ".json");
        boolean hasFallback = !fallback.equals(file) && fallback.isFile();
        boolean loaded = false;
        if (file.isFile()) loaded = load(file);
        if (hasFallback) {
            // merged key by key, the external file wins. Not "newest file wins": a launch without
            // external storage starts from an EMPTY internal file (it cannot read the real one), so
            // that file is newer but holds only defaults - letting it win would wipe the real config.
            Map<String, Object> real = new LinkedHashMap<>(data);
            if (load(fallback)) {
                for (Map.Entry<String, Object> en : real.entrySet()) data.put(en.getKey(), en.getValue());
                loaded = true;
            } else {
                data.clear();
                data.putAll(real);
            }
        }
        if (!loaded && !file.isFile()) importLegacy(c, name);
        // a file that exists but could not be parsed was moved aside by load(): writing now cannot
        // destroy anything. Leftovers in internal storage are removed only after a successful write.
        if (persist()) {
            if (hasFallback) {
                //noinspection ResultOfMethodCallIgnored
                fallback.delete();
                //noinspection ResultOfMethodCallIgnored
                fallback.getParentFile().delete();   // the internal prefs/ dir, only if now empty
            }
            if (!file.getPath().startsWith(c.getFilesDir().getPath())) dropLegacy(c, name);
        }
    }

    /** removes /data/data/<pkg>/shared_prefs/<name>.xml (the pre-ExtPrefs store) if it is still there */
    private static void dropLegacy(Context c, String name) {
        try { c.deleteSharedPreferences(name); }   // API 24 = minSdk
        catch (Exception e) { android.util.Log.w("BeePrefs", "could not delete legacy prefs " + name + ": " + e); }
    }

    /** one-time best-effort copy of the platform SharedPreferences this app used before ExtPrefs existed */
    private void importLegacy(Context c, String name) {
        try {
            SharedPreferences legacy = c.getSharedPreferences(name, Context.MODE_PRIVATE);
            for (Map.Entry<String, ?> e : legacy.getAll().entrySet()) {
                if ("migrated_ext_storage_v1".equals(e.getKey())) continue;   // obsolete flag of an older build
                Object v = e.getValue();
                if (v instanceof Set) data.put(e.getKey(), new LinkedHashSet<>((Set<?>) v));
                else if (v != null) data.put(e.getKey(), v);
            }
        } catch (Exception e) {
            android.util.Log.w("BeePrefs", "legacy import of " + name + " failed: " + e);
        }
    }

    /**
     * Reads a JSON file into {@link #data} (cleared first). An unreadable / corrupt file is renamed
     * to <name>.json.bad-<time> (kept for inspection) instead of being overwritten by the next write,
     * which would otherwise silently and permanently replace the user's config with defaults.
     */
    private synchronized boolean load(File from) {
        data.clear();
        try {
            JSONObject o = new JSONObject(readFile(from));
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                Object v = o.get(k);
                if (v instanceof JSONArray) {
                    JSONArray a = (JSONArray) v;
                    Set<String> set = new LinkedHashSet<>();
                    for (int i = 0; i < a.length(); i++) set.add(a.getString(i));
                    data.put(k, set);
                } else {
                    data.put(k, v);
                }
            }
            return true;
        } catch (Exception e) {
            data.clear();
            File bad = new File(from.getParentFile(), from.getName() + ".bad-" + System.currentTimeMillis());
            boolean kept = from.renameTo(bad);
            android.util.Log.e("BeePrefs", "could not read " + from + " (" + e + "), "
                    + (kept ? "kept as " + bad.getName() : "could not move it aside") + "; using defaults");
            BleLog.w("settings file " + from.getName() + " was unreadable and reset to defaults"
                    + (kept ? " (old copy kept as " + bad.getName() + ")" : ""));
            return false;
        }
    }

    private static String readFile(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** background writer for apply() (the platform's apply() does not write on the caller's thread either) */
    private static final java.util.concurrent.ExecutorService IO = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BeePrefs");
        t.setDaemon(true);
        return t;
    });
    private final Object writeLock = new Object();
    private boolean writeQueued;   // guarded by this

    /** apply(): one queued write covers any number of changes made before it runs */
    private void scheduleWrite() {
        synchronized (this) {
            if (writeQueued) return;
            writeQueued = true;
        }
        IO.execute(() -> {
            synchronized (ExtPrefs.this) { writeQueued = false; }
            persist();
        });
    }

    /**
     * Writes the current content. The snapshot is taken inside writeLock, so concurrent writers
     * (apply()'s background thread, commit() on the caller's thread) always land in snapshot order -
     * an older snapshot can never overwrite a newer one. Readers are only blocked for the copy.
     */
    private boolean persist() {
        synchronized (writeLock) {
            return writeSnapshot();
        }
    }

    private boolean writeSnapshot() {
        try {
            JSONObject o = new JSONObject();
            synchronized (this) {
                for (Map.Entry<String, Object> en : data.entrySet()) {
                    Object v = en.getValue();
                    if (v instanceof Set) {
                        JSONArray a = new JSONArray();
                        for (Object s : (Set<?>) v) a.put(s);
                        o.put(en.getKey(), a);
                    } else {
                        o.put(en.getKey(), v);
                    }
                }
            }
            File dir = file.getParentFile();
            if (dir != null) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
            try (OutputStream os = new FileOutputStream(tmp)) {
                os.write(o.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(file)) throw new IOException("rename failed");
            return true;
        } catch (Exception e) {
            android.util.Log.w("BeePrefs", "could not write " + file + ": " + e);
            return false;
        }
    }

    @Override public synchronized Map<String, ?> getAll() { return new LinkedHashMap<>(data); }

    @Override public synchronized String getString(String key, String def) {
        Object v = data.get(key);
        return v instanceof String ? (String) v : def;
    }

    @SuppressWarnings("unchecked")
    @Override public synchronized Set<String> getStringSet(String key, Set<String> def) {
        Object v = data.get(key);
        return v instanceof Set ? new LinkedHashSet<>((Set<String>) v) : def;
    }

    @Override public synchronized int getInt(String key, int def) {
        Object v = data.get(key);
        return v instanceof Number ? ((Number) v).intValue() : def;
    }

    @Override public synchronized long getLong(String key, long def) {
        Object v = data.get(key);
        return v instanceof Number ? ((Number) v).longValue() : def;
    }

    @Override public synchronized float getFloat(String key, float def) {
        Object v = data.get(key);
        return v instanceof Number ? ((Number) v).floatValue() : def;
    }

    @Override public synchronized boolean getBoolean(String key, boolean def) {
        Object v = data.get(key);
        return v instanceof Boolean ? (Boolean) v : def;
    }

    @Override public synchronized boolean contains(String key) { return data.containsKey(key); }

    @Override public Editor edit() { return new Ed(); }

    @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { /* unused by this app */ }

    @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { /* unused by this app */ }

    private final class Ed implements Editor {
        private final Map<String, Object> pending = new LinkedHashMap<>();
        private final Set<String> removed = new LinkedHashSet<>();
        private boolean clearAll;

        @Override public Editor putString(String key, String value) { pending.put(key, value); removed.remove(key); return this; }
        @Override public Editor putStringSet(String key, Set<String> values) { pending.put(key, values == null ? null : new LinkedHashSet<>(values)); removed.remove(key); return this; }
        @Override public Editor putInt(String key, int value) { pending.put(key, value); removed.remove(key); return this; }
        @Override public Editor putLong(String key, long value) { pending.put(key, value); removed.remove(key); return this; }
        @Override public Editor putFloat(String key, float value) { pending.put(key, value); removed.remove(key); return this; }
        @Override public Editor putBoolean(String key, boolean value) { pending.put(key, value); removed.remove(key); return this; }
        @Override public Editor remove(String key) { removed.add(key); pending.remove(key); return this; }
        @Override public Editor clear() { clearAll = true; return this; }

        /** synchronous like the platform's commit(): returns whether the file was really written */
        @Override public boolean commit() { merge(); return persist(); }

        /** in memory at once (visible to every reader), written to disk in the background */
        @Override public void apply() { merge(); scheduleWrite(); }

        private void merge() {
            synchronized (ExtPrefs.this) {
                if (clearAll) data.clear();
                for (String k : removed) data.remove(k);
                for (Map.Entry<String, Object> e : pending.entrySet()) {
                    if (e.getValue() == null) data.remove(e.getKey());
                    else data.put(e.getKey(), e.getValue());
                }
            }
        }
    }
}
