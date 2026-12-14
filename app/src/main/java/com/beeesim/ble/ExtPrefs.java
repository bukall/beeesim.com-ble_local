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
        if (file.isFile() && (!hasFallback || file.lastModified() >= fallback.lastModified())) load(file);
        else if (hasFallback) load(fallback);   // newer than (or instead of) the external copy
        else importLegacy(c, name);
        // nothing may stay behind in internal storage - removed only once the current file is written
        if (persist()) {
            if (hasFallback) //noinspection ResultOfMethodCallIgnored
                fallback.delete();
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

    private synchronized void load(File from) {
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
        } catch (Exception e) {
            android.util.Log.w("BeePrefs", "could not read " + from + ": " + e);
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

    private synchronized boolean persist() {
        try {
            JSONObject o = new JSONObject();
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

        @Override public boolean commit() { apply(); return true; }

        @Override public void apply() {
            synchronized (ExtPrefs.this) {
                if (clearAll) data.clear();
                for (String k : removed) data.remove(k);
                for (Map.Entry<String, Object> e : pending.entrySet()) {
                    if (e.getValue() == null) data.remove(e.getKey());
                    else data.put(e.getKey(), e.getValue());
                }
                persist();
            }
        }
    }
}
