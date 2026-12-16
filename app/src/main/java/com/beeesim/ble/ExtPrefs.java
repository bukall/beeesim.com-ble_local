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
 * SharedPreferences 的替代实现：让 App/插件设置和已同步的网站、eSIM 日志一样存放在 {@link App#dataDir}
 * 下，而不是 Android 系统管理的内部存储——App 在用户可见、无需权限的外部专属目录之外不保存任何数据。
 * <p>
 * API 兼容的子集：只支持 boolean/int/long/float/String/String-set 值（本 App 实际存储的仅有这些类型），
 * 每个逻辑 preferences 名称对应一个 JSON 文件 {@code dataDir()/prefs/<name>.json}。写入是原子的
 * （临时文件 + 重命名，与 SiteSync 相同的做法）。不是通用的 SharedPreferences 替代品：不支持监听器
 * （本 App 从不注册），也不保证多进程安全（本 App 只有一个进程）。
 * <p>
 * 一次性旧数据导入：某个名称的 JSON 文件第一次还不存在时，会读取同名的真正平台 SharedPreferences
 * （本版本之前的每个 App 版本都用它）并复制进来，这样升级用户能保留当前版本选择、插件设置等，
 * 而不会在存储后端切换时悄无声息地丢失。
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
        // 同一个文件也可能存在于内部存储：由某次外部存储不可用时的启动写出
        // （那时 App.dataDir() 会回退到 getFilesDir()）
        File fallback = new File(new File(c.getFilesDir(), "prefs"), name + ".json");
        // 回退运行写出的内部副本；json 本身缺失（两次重命名之间被杀）时用它的 .bak
        File fallbackSrc = fallback.isFile() ? fallback : backupOf(fallback);
        boolean hasFallback = !fallback.equals(file) && fallbackSrc.isFile();
        boolean hadFile = file.isFile() || backupOf(file).isFile();   // 在 load() 把坏文件挪走之前记下
        boolean loaded = false;
        if (file.isFile()) loaded = load(file);
        if (!loaded) {
            // 缺失（在 writeSnapshot 的两次重命名之间被杀）或损坏（已被 load() 挪走）：上一个完好版本
            // 保存在 <name>.json.bak——最多旧一次修改，而不是回退到默认值
            File bak = backupOf(file);
            if (bak.isFile() && load(bak)) {
                loaded = true;
                BleLog.w("settings file " + file.getName() + " restored from its backup copy");
            }
        }
        if (hasFallback) {
            // 逐键合并，外部文件优先。不是“最新的文件优先”：没有外部存储的启动从一个空的内部文件开始
            // （它读不到真正的那份），所以该文件更新却只含默认值——让它优先会抹掉真实配置。
            Map<String, Object> real = new LinkedHashMap<>(data);
            // 内部 json 存在但已损坏（load() 会把它挪走）时，再试它的 .bak
            boolean ok = load(fallbackSrc)
                    || (fallbackSrc.equals(fallback) && backupOf(fallback).isFile() && load(backupOf(fallback)));
            if (ok) {
                for (Map.Entry<String, Object> en : real.entrySet()) data.put(en.getKey(), en.getValue());
                loaded = true;
            } else {
                data.clear();
                data.putAll(real);
            }
        }
        if (!loaded && hadFile)
            BleLog.w("settings file " + file.getName() + ": no readable copy left, using defaults");
        if (!loaded && !file.isFile()) importLegacy(c, name);
        // 存在但无法解析的文件已被 load() 挪走：此时写入不会破坏任何东西。
        // 内部存储里的残留只在写入成功后才删除。
        if (persist()) {
            if (!fallback.equals(file)) dropInternalCopies(fallback, file.getParentFile());
            if (!file.getPath().startsWith(c.getFilesDir().getPath())) dropLegacy(c, name);
        }
    }

    /**
     * 清掉回退运行留在内部存储的这份设置的全部副本，目录空了再删目录：json、.bak、.tmp 删除；
     * 损坏文件的留底 .bad-* 挪到外部 prefs/ 目录（keepDir）继续保留供人工检查，挪不动就留在原处。
     * 只删 json 会让 .bak 永远留在内部（违反“数据只在外部目录”），下一次回退运行还会读到这份陈旧的
     * .bak，再合并回外部时把外部已删除的键带回来。
     */
    private static void dropInternalCopies(File fallback, File keepDir) {
        File dir = fallback.getParentFile();
        File[] all = dir == null ? null : dir.listFiles();
        if (all == null) return;
        String base = fallback.getName();   // <名称>.json
        for (File f : all) {
            String n = f.getName();
            if (n.startsWith(base + ".bad-")) {
                if (keepDir != null) moveFile(f, new File(keepDir, n));
            } else if (n.equals(base) || n.startsWith(base + ".")) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
        //noinspection ResultOfMethodCallIgnored
        dir.delete();   // app、plugins 两份设置都清掉后目录才为空
    }

    /** 移动文件；跨存储卷时 rename 会失败，改为复制后删除。失败时源文件保持不动 */
    private static void moveFile(File from, File to) {
        if (from.renameTo(to)) return;
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            to.delete();
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        from.delete();
    }

    /** 如果 /data/data/<pkg>/shared_prefs/<name>.xml（ExtPrefs 之前的存储）还在，就删除它 */
    private static void dropLegacy(Context c, String name) {
        try { c.deleteSharedPreferences(name); }   // API 24 = minSdk
        catch (Exception e) { android.util.Log.w("BeePrefs", "could not delete legacy prefs " + name + ": " + e); }
    }

    /** 一次性、尽力而为地复制本 App 在有 ExtPrefs 之前使用的平台 SharedPreferences */
    private void importLegacy(Context c, String name) {
        try {
            SharedPreferences legacy = c.getSharedPreferences(name, Context.MODE_PRIVATE);
            for (Map.Entry<String, ?> e : legacy.getAll().entrySet()) {
                if ("migrated_ext_storage_v1".equals(e.getKey())) continue;   // 旧版本构建遗留的过时标记
                Object v = e.getValue();
                if (v instanceof Set) data.put(e.getKey(), new LinkedHashSet<>((Set<?>) v));
                else if (v != null) data.put(e.getKey(), v);
            }
        } catch (Exception e) {
            android.util.Log.w("BeePrefs", "legacy import of " + name + " failed: " + e);
        }
    }

    /**
     * 把 JSON 文件读入 {@link #data}（先清空）。不可读 / 损坏的文件会被重命名为
     * <name>.json.bad-<time>（保留以便检查），而不是被下一次写入覆盖——否则用户的配置会被
     * 悄无声息地永久替换为默认值。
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
                    + (kept ? "moved aside as " + bad.getName() : "could not move it aside"));
            BleLog.w("settings file " + from.getName() + " was unreadable"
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

    /** apply() 的后台写入线程（平台的 apply() 也不在调用者线程上写） */
    private static final java.util.concurrent.ExecutorService IO = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BeePrefs");
        t.setDaemon(true);
        return t;
    });
    private final Object writeLock = new Object();
    private boolean writeQueued;   // 由 this 保护

    static File backupOf(File f) { return new File(f.getParentFile(), f.getName() + ".bak"); }

    /**
     * 等待（有时限）直到目前为止发出的每个 apply() 都已落盘。在两个 activity 的 onPause() 中调用——
     * 与平台 SharedPreferences 等待其挂起的 apply() 写入（QueuedWork）的时机相同——这样 App 进入后台
     * 前刚改的设置，在进程随后被杀时也不会丢。写入只有几百字节：耗时仅几毫秒。
     */
    static void flushAll() {
        try { IO.submit(() -> { }).get(2, java.util.concurrent.TimeUnit.SECONDS); }   // 单线程：在所有已排队的写入之后执行
        catch (Exception e) { android.util.Log.w("BeePrefs", "flush: " + e); }
    }

    /** apply()：一次排队的写入涵盖它执行之前做出的任意多次修改 */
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
     * 写出当前内容。快照在 writeLock 内获取，所以并发的写入方（apply() 的后台线程、调用者线程上的
     * commit()）总是按快照顺序落盘——旧快照永远不会覆盖新快照。读取方只在复制期间被阻塞。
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
            // 当前文件先变成备份（重命名是原子替换），然后新文件取而代之：
            // 任何时刻 <name>.json 或 <name>.json.bak 至少有一个是完整文件。
            // 某些文件系统上 renameTo 不能覆盖已有文件：先删掉旧备份再试（旧备份本来就只留一份）。
            if (file.isFile()) {
                File bak = backupOf(file);
                if (!file.renameTo(bak)) {
                    //noinspection ResultOfMethodCallIgnored
                    bak.delete();
                    if (!file.renameTo(bak)) throw new IOException("backup rename failed");
                }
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

    @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { /* 本 App 未使用 */ }

    @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { /* 本 App 未使用 */ }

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

        /** 与平台的 commit() 一样是同步的：返回文件是否真的写入成功 */
        @Override public boolean commit() { merge(); return persist(); }

        /** 立即写入内存（对所有读取方可见），在后台写入磁盘 */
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
