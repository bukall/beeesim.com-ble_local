package com.beeesim.ble;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Web Bluetooth polyfill（assets/core/webbluetooth.js）与插件宿主（assets/core/bridge.js）背后的原生实现。
 * JS 调用 {@link #invoke(String, int, String, String)}；
 * 结果通过 window.__beeBLE._resolve/_reject/_event 回传。
 */
@SuppressLint("MissingPermission")
public final class BleBridge {
    private static final String TAG = "BeeBLE";
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final long OP_TIMEOUT_MS = 10_000;
    private static final long STALE_WAIT_MS = 8_000;   // 等待已超时操作迟到回复的最长时间
    private static final long CONNECT_TIMEOUT_MS = 20_000;

    private final MainActivity act;
    private final WebView web;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final BluetoothAdapter adapter;
    private final Map<String, Conn> conns = new HashMap<>();
    private final boolean zh = Locale.getDefault().getLanguage().startsWith("zh");
    static volatile boolean logData = false;   // 在 App.init 里按设置初始化
    /**
     * 页面代次隔离：每个调用带着发出它的文档序号（写在令牌里，见 LocalAssetServer.tokenFor），由 DocGate
     * 记着当前有效的最小序号（只升不降）。序号更小的调用（旧文档发出、还排在主线程或工作线程里的）在执行前
     * 一律 reject（AbortError），不产生任何副作用（保存文件、改设置、打开设置页……）。随机的调用 id 起点只能
     * 挡住旧调用的“结果”落到新页面，这里挡住的是它的“副作用”。
     * 下限在两个时刻提高，谁先到谁生效，清理旧文档的资源（选择框、扫描、GATT 连接、屏幕常亮）只做一次：
     * 1. 新文档报到：bridge.js 启动时第一个调用就是 hello，令牌有效的调用带来更大的序号时，说明更早的主框架
     *    文档都已不在（新内核在提交后才异步投递 onPageStarted，通常是这条先到）。
     * 2. pageStarted(url)：url 是返回过首页的文档 → 提到该文档的序号；否则（404、直接打开的图片、错误页、
     *    外站——这些页面不会报到）→ 提到比所有已返回序号都大，旧文档全部失效。
     * 新文档已经报到时 onPageStarted 不再清理，所以不会拆掉新页面刚建立的资源。旧内核在导航开始时就触发
     * onPageStarted：同一 URL 刷新时旧文档还在，等新文档报到时才清理。
     * 残留（已知、概率很低）：onPageStarted 送达之前，又有一次同一 URL 的主框架请求已经开始（它的旧记录随即
     * 被删掉，见 LocalAssetServer.forgetServed），而那次请求最终没有提交（首页已返回但导航被取消，或者根本
     * 没有返回首页）；或者先提交的是不会报到的页面。这时下限会高于正在显示的文档，它之后的调用报 AbortError，
     * 直到下一次导航。“序号 +1”与“登记 URL”、以及 onPageStarted 读取两者，都在同一把锁内完成，不会因读到
     * 两者之间的中间状态而误判。被拦下的调用都是 reject 而不是静默丢弃：万一误判也只是报错，不会永久挂起。
     */
    private final DocGate gate = new DocGate();

    /** 发出调用的文档（序号 doc）仍是当前页面时返回 true */
    private boolean samePage(int doc) { return gate.admits(doc) && !dead; }

    /** 旧页面的调用：记录并 reject（旧页面已不在，reject 无害；调用 id 起点随机，不会命中新页面） */
    private void dropStale(int id, String method) {
        Log.w(TAG, "dropped bridge call " + method + " of a previous page");
        reject(id, "AbortError", "page changed");
    }
    /** 页面调用的后台工作：保存文件单线程排队；插件设置单线程落盘；ES9 用 4 线程小池（见下） */
    private static final java.util.concurrent.ExecutorService SAVE_WORKER = worker("bee-save-file", 1);
    /** 插件设置的同步落盘（commit）放到工作线程，避免在主线程写磁盘卡 UI；顺序执行保持修改顺序 */
    private static final java.util.concurrent.ExecutorService SETTINGS_WORKER = worker("bee-settings", 1);
    /**
     * ES9+ 直连调用：一次下载的调用本来是顺序的，但一次挂死的连接（连接 20 s + 读 60 s）
     * 不能堵住之后所有调用（站点超时重试、或用户重新发起下载会被拖慢）。用一个小线程池，
     * 并发的调用各占一个线程；插件不处理取消，所以不追求真正的取消。
     */
    private static final java.util.concurrent.ExecutorService ES9_WORKER = worker("bee-es9", 4);

    private static java.util.concurrent.ExecutorService worker(String name, int threads) {
        java.util.concurrent.ThreadFactory tf = r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
        return threads <= 1
                ? java.util.concurrent.Executors.newSingleThreadExecutor(tf)
                : java.util.concurrent.Executors.newFixedThreadPool(threads, tf);
    }

    BleBridge(MainActivity act, WebView web) {
        this.act = act;
        this.web = web;
        BluetoothManager m = (BluetoothManager) act.getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = m == null ? null : m.getAdapter();
    }

    private String t(String zhText, String en) { return zh ? zhText : en; }

    /** 给页面的错误文本：绝不为 "null"（memory.md：消息必须说明出了什么错） */
    static String msg(Throwable e) {
        String m = e == null ? null : e.getMessage();
        return m == null || m.isEmpty() || "null".equals(m) ? (e == null ? "Unknown error" : e.getClass().getSimpleName()) : m;
    }

    // ======================================================================== JS 入口
    /** token：来自 window.__BEE_BOOT__ 的令牌（见 LocalAssetServer），证明调用来自我们的页面，并带有文档序号 */
    @JavascriptInterface
    public void invoke(final String token, final int id, final String method, final String argsJson) {
        final int doc = LocalAssetServer.tokenDoc(token);
        if (doc < 0) {
            // 令牌错误 = 不是我们的页面（外来框架）：静默丢弃。reject() 会在主框架里执行
            // window.__beeBLE._reject(id)（evaluateJavascript 总是作用于主框架），
            // 这会让外来框架把我们自己页面某个待完成调用的 id 搞失败。
            Log.w(TAG, "dropped bridge call " + method + " (bad token)");
            return;
        }
        if (!act.isTrustedPage()) {
            // 令牌正确但主框架暂时不受信任（页面切换竞态）：这是我们自己页面的调用，
            // 所以要回复它，而不是让它的 Promise 永远挂着
            Log.w(TAG, "rejected bridge call " + method + " (page not trusted right now)");
            reject(id, "NotSupportedError", "untrusted frame");
            return;
        }
        // 新文档的第一个调用（hello）：比它旧的文档都已不在，清理它们的资源（排在本调用之前执行，见 gate）
        if (gate.raise(doc)) main.post(() -> { if (!dead) dropPageResources(); });
        if (!samePage(doc)) { dropStale(id, method); return; }   // 旧文档的调用（见 gate）
        // 参数在投递调用的 JavaBridge 线程上解析：saveFile 的参数可能是整个文件的 base64，不能在主线程解析；
        // write 的 base64 数据也在这里解码，不在主线程做
        final JSONArray args;
        final byte[] writeData;
        try {
            args = new JSONArray(argsJson == null ? "[]" : argsJson);
            writeData = "write".equals(method) ? Base64.decode(args.getString(5), Base64.DEFAULT) : null;
        } catch (Throwable e) {
            reject(id, "TypeError", "invalid arguments for " + method);
            return;
        }
        main.post(() -> {
            if (!samePage(doc)) { dropStale(id, method); return; }   // 排队期间页面已切换（见 gate）
            try {
                dispatch(doc, id, method, args, writeData);
            } catch (Throwable e) {
                Log.e(TAG, "invoke " + method, e);
                reject(id, "NetworkError", msg(e));
            }
        });
    }

    private void dispatch(final int doc, int id, String m, JSONArray a, byte[] writeData) throws Exception {
        switch (m) {
            case "hello": resolve(id, "null"); break;   // bridge.js 启动时发出，只为让 invoke() 记下本文档序号
            case "availability": resolve(id, adapter != null ? "true" : "false"); break;
            case "requestDevice": requestDevice(doc, id, a.getJSONObject(0)); break;
            case "prepareScan": prepareScan(doc, id); break;
            case "startScan": startJsScan(doc, id, a.getJSONObject(0)); break;
            case "stopScan": if ("js".equals(scanOwner)) stopScanEngine("js"); resolve(id, "null"); break;
            case "pickDevice": pickDevice(id, a.getString(0), optStr(a, 1)); break;
            case "connect": connect(doc, id, a.getString(0)); break;
            case "disconnect": disconnect(a.getString(0)); resolve(id, "null"); break;
            case "getServices": getServices(id, a.getString(0)); break;
            case "getCharacteristics": getCharacteristics(id, a.getString(0), a.getString(1), a.getInt(2)); break;
            case "read": enqueueChar(id, a, Op.READ, null, null); break;
            case "write": enqueueChar(id, a, Op.WRITE, writeData, a.optString(6, "auto")); break;
            case "startNotify": enqueueChar(id, a, Op.NOTIFY_ON, null, null); break;
            case "stopNotify": enqueueChar(id, a, Op.NOTIFY_OFF, null, null); break;
            case "keepScreenOn": act.keepScreenOn(a.getBoolean(0)); resolve(id, "null"); break;
            case "copyText": {
                ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm == null) { reject(id, "NotSupportedError", "Clipboard service unavailable."); break; }
                cm.setPrimaryClip(ClipData.newPlainText("BeeSIM", a.getString(0)));
                resolve(id, "null");
                break;
            }
            case "readText": {
                ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                ClipData clip = cm == null ? null : cm.getPrimaryClip();   // 即使 hasPrimaryClip() 之后也可能为 null
                CharSequence s = clip != null && clip.getItemCount() > 0 ? clip.getItemAt(0).coerceToText(act) : "";
                resolve(id, JSONObject.quote(s == null ? "" : s.toString()));
                break;
            }
            case "saveFile": {
                // 解码 + 写入大文件不能阻塞主线程；只用一个工作线程，连续多次下载会排队，
                // 而不是各自开一个线程
                final String fn = a.getString(0), mt = a.getString(1), b64 = a.getString(2);
                SAVE_WORKER.execute(() -> {
                    if (!samePage(doc)) { dropStale(id, "saveFile"); return; }   // 排在其他保存之后、页面已切换：不写文件
                    try { resolve(id, JSONObject.quote(act.saveFile(fn, mt, b64))); }
                    catch (Throwable e) {
                        Log.e(TAG, "saveFile", e);   // 页面（bridge.js saveUrl）负责显示错误提示
                        reject(id, "NetworkError", msg(e));
                    }
                });
                break;
            }
            case "setThemeColor": act.setThemeColor(a.getString(0)); resolve(id, "null"); break;
            case "setSystemBars": act.setSystemBars(optStr(a, 0), optStr(a, 1)); resolve(id, "null"); break;
            case "openSettings": act.openSettings(); resolve(id, "null"); break;
            case "setPluginSetting": {
                // 持久化但不重新加载页面（插件会即时应用改动）
                VersionManager.Version v = act.currentVersion();
                if (v == null) {
                    // 当前没有生效的源版本（当前版本）：实际上什么都没保存，要明确说出来，而不是静默假装成功
                    // （否则页面会以为设置已生效）
                    reject(id, "InvalidStateError", "No active source version; setting was not saved.");
                    break;
                }
                final String vid = v.id;
                final String pid = a.getString(0), key = a.getString(1);
                final Object val = a.opt(2);
                // 只有改变实际主题的设置才需要刷新原生窗口颜色
                final boolean themeSetting = "dark-mode".equals(pid) && key.matches("mode|system_oled");
                // commit() 是同步落盘：不能放在主线程（页面切主题、改插件设置时主线程会被磁盘 I/O 卡住）。
                // 放到单线程工作线程，保持修改顺序；仍然等到真的写入成功才 resolve，
                // 这样 es9-direct 把宽松 TLS 恢复为 strict 时能确认设置已落盘。
                // 注意：设置是全局持久状态，不是页面资源——不能在 worker 里再按页面代次丢弃写入
                // （页面重载/Activity 重建/文档序号残留都会让写入被静默丢掉）；是否执行由 invoke 入口
                // 在主线程按页面代次决定过了。
                SETTINGS_WORKER.execute(() -> {
                    boolean ok;
                    try { ok = PluginManager.get(act).setSetting(vid, pid, key, val, false); }
                    catch (Throwable e) { Log.e(TAG, "setPluginSetting", e); ok = false; }
                    if (dead) return;   // Activity 已销毁：写入已完成，但不再向页面回包
                    if (!ok) {
                        // 设置没有真正落盘（磁盘满 / I/O 错误）：明确报错，不能让页面以为已保存
                        // （例如 es9-direct 在开始宽松 TLS 下载时把设置恢复为 strict）
                        reject(id, "InvalidStateError", "Could not save the setting.");
                        return;
                    }
                    if (themeSetting) act.onThemeMaybeChanged();
                    resolve(id, "null");
                });
                break;
            }
            case "es9": {
                // es9-direct 插件：一次直连 SM-DP+ 的 ES9+ 调用（参数：host, action, body, protocol, tls）
                VersionManager.Version v = act.currentVersion();
                PluginManager pmg = PluginManager.get(act);
                PluginManager.Plugin p = v == null ? null : pmg.find(v, "es9-direct");
                if (p == null || !pmg.isEnabled(v, p)) { reject(id, "NotAllowedError", "es9-direct plugin is disabled"); break; }
                final String host = a.getString(0), action = a.getString(1), body = a.getString(2), proto = optStr(a, 3);
                final boolean relaxed = "relaxed".equals(optStr(a, 4));
                ES9_WORKER.execute(() -> {
                    if (!samePage(doc)) { dropStale(id, "es9"); return; }   // 发起这次下载的页面已不在
                    try {
                        resolve(id, Es9Direct.call(act, host, action, body, proto, relaxed).toString());
                    } catch (Throwable e) {
                        // Es9Direct.call() 按文档不会抛异常，但若线程体完全不加保护，一旦这点不再成立
                        // （例如 OOM 或今后重构），页面的 Promise 就会永远挂起——与上面 saveFile
                        // 工作线程分支已采用的防御写法相同。
                        Log.e(TAG, "es9 " + action, e);
                        reject(id, "NetworkError", msg(e));
                    }
                });
                break;
            }
            case "toast": act.toast(a.getString(0)); resolve(id, "null"); break;
            // 普通页面日志：从不持久化，其中的 eSIM 标记由 BleLog 自己中和
            case "log": BleLog.i("[page] " + a.optString(0)); resolve(id, "null"); break;
            case "esimLog": {
                // es9-direct 插件自己的日志行（接管 / 拦截的请求）：随 eSIM 日志保存，
                // 仅在该插件开启时，并标记为来自页面
                VersionManager.Version v = act.currentVersion();
                PluginManager pmg = PluginManager.get(act);
                PluginManager.Plugin p = v == null ? null : pmg.find(v, "es9-direct");
                if (p == null || !pmg.isEnabled(v, p)) { reject(id, "NotAllowedError", "es9-direct plugin is disabled"); break; }
                BleLog.esimI(BleLog.ESIM + " (页面) " + a.optString(0).replace(BleLog.ESIM, "").trim());
                resolve(id, "null");
                break;
            }
            case "haptic": act.haptic(); resolve(id, "null"); break;
            default: reject(id, "NotSupportedError", "Unknown method " + m);
        }
    }

    /** 类似 optString，但 JS null / 缺失值返回 null（org.json 的 optString 会返回 "null"） */
    static String optStr(JSONArray a, int i) {
        return a.isNull(i) ? null : a.optString(i, null);
    }

    // ======================================================================== JS 回调
    private volatile boolean dead;   // 由 shutdown() 设置：WebView 已（或即将）被销毁

    private void js(String code) {
        if (dead) return;
        main.post(() -> {
            if (dead || act.isDestroyed()) return;
            web.evaluateJavascript("window.__beeBLE&&window.__beeBLE." + code, null);
        });
    }

    /** 最终关闭（Activity.onDestroy，以及主界面渲染进程丢失时）：之后不再向页面发送任何内容 */
    void shutdown() {
        dead = true;
        close();
    }
    void resolve(int id, String json) { js("_resolve(" + id + "," + json + ")"); }
    void reject(int id, String name, String msg) {
        js("_reject(" + id + "," + JSONObject.quote(name) + "," + JSONObject.quote(msg == null ? "" : msg) + ")");
    }
    void event(String type, JSONObject data) { js("_event(" + JSONObject.quote(type) + "," + data + ")"); }

    // ======================================================================== 权限 / 适配器
    private interface Ready { void go(); }

    /**
     * 权限、开蓝牙、定位都就绪后执行 r。中间可能弹系统授权框 / 开蓝牙对话框，用户点完时页面可能已经切换
     * （例如脚本触发了重新加载）：每个异步回调都先检查发起调用的文档（doc）还在，不在就 reject，
     * 不再给已离开的页面弹选择框、开始扫描（见 gate）。
     */
    private void ensureReady(int doc, int id, Ready r) {
        if (adapter == null) {
            reject(id, "NotFoundError", "Bluetooth adapter not available.");
            return;
        }
        act.ensureBlePermissions(granted -> {
            if (!samePage(doc)) { dropStale(id, "ensureReady"); return; }
            if (!granted) {
                BleLog.w("permission denied");
                reject(id, "NotFoundError", t("未授予蓝牙权限，User cancelled the requestDevice() chooser.",
                        "Bluetooth permission denied. User cancelled the requestDevice() chooser."));
                return;
            }
            act.ensureBluetoothEnabled(enabled -> {
                if (!samePage(doc)) { dropStale(id, "ensureReady"); return; }
                if (!enabled) {
                    BleLog.w("bluetooth disabled");
                    reject(id, "NotFoundError", t("蓝牙未开启，User cancelled the requestDevice() chooser.",
                            "Bluetooth is off. User cancelled the requestDevice() chooser."));
                    return;
                }
                if (!act.ensureLocationForScan()) {
                    reject(id, "NotFoundError", t("请开启定位服务后重试（Android 11 及以下扫描蓝牙需要）。cancel",
                            "Please enable Location services to scan (Android 11 and below). cancel"));
                    return;
                }
                r.go();
            });
        });
    }

    private void prepareScan(int doc, int id) { ensureReady(doc, id, () -> resolve(id, "true")); }

    // ======================================================================== 扫描引擎
    static final class Found {
        BluetoothDevice device; String name; int rssi; long seen;
        String label(boolean zh) {
            return (name == null || name.isEmpty() ? (zh ? "未知设备" : "Unknown device") : name);
        }
    }

    interface ScanSink { void found(Found f); void stopped(String reason); }

    private final Map<String, Found> scanned = new HashMap<>();
    private final ArrayDeque<Long> scanStarts = new ArrayDeque<>();   // 最近几次开始扫描的 elapsedRealtime
    private ScanCallback scanCb;
    private String scanOwner;
    private ScanSink scanSink;
    private final Runnable scanTimeout = () -> stopScanEngine(null);

    /** 一个 requestDevice() 过滤器，每次扫描解析一次（而不是每条广播都解析） */
    private static final class Filter {
        String name, namePrefix;
        final List<ParcelUuid> services = new ArrayList<>();
    }

    /** null = 接受所有设备；空列表不匹配任何设备 */
    private static List<Filter> parseFilters(JSONObject opts) {
        if (opts.optBoolean("acceptAllDevices")) return null;
        List<Filter> out = new ArrayList<>();
        JSONArray filters = opts.optJSONArray("filters");
        if (filters == null) return out;
        for (int i = 0; i < filters.length(); i++) {
            JSONObject f = filters.optJSONObject(i);
            if (f == null) continue;
            Filter x = new Filter();
            if (f.has("name")) x.name = f.optString("name");
            if (f.has("namePrefix")) x.namePrefix = f.optString("namePrefix");
            JSONArray svcs = f.optJSONArray("services");
            boolean bad = false;
            if (svcs != null) for (int k = 0; k < svcs.length(); k++) {
                try { x.services.add(ParcelUuid.fromString(svcs.optString(k))); } catch (Exception e) { bad = true; }
            }
            // 没有任何可用条件的过滤器不能变成“匹配所有设备”
            if (bad || (x.name == null && x.namePrefix == null && x.services.isEmpty())) continue;
            out.add(x);
        }
        return out;
    }

    private static boolean matches(List<Filter> filters, ScanResult r, String name) {
        if (filters == null) return true;
        ScanRecord rec = r.getScanRecord();
        List<ParcelUuid> uuids = rec != null ? rec.getServiceUuids() : null;
        for (Filter f : filters) {
            if (f.name != null && !f.name.equals(name)) continue;
            if (f.namePrefix != null && (name == null || !name.startsWith(f.namePrefix))) continue;
            boolean ok = true;
            for (ParcelUuid want : f.services) if (uuids == null || !uuids.contains(want)) { ok = false; break; }
            if (ok) return true;
        }
        return false;
    }

    /** 成功返回 null，否则返回错误信息 */
    private String startScanEngine(String owner, JSONObject opts, long durationMs, ScanSink sink) {
        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) return "Bluetooth LE scanner unavailable";
        final List<Filter> filters = parseFilters(opts);
        // 30 秒内第 5 次开始扫描后 Android 会静默地不返回任何结果：改为明确报错
        // （在停止正在进行的扫描之前检查——被拒绝的调用不能杀掉一个本来正常进行的扫描；
        // 调用方得到错误，其他一切不变）
        long now = android.os.SystemClock.elapsedRealtime();
        while (!scanStarts.isEmpty() && now - scanStarts.peekFirst() > 30_000) scanStarts.pollFirst();
        if (scanStarts.size() >= 5) {
            long secs = (30_000 - (now - scanStarts.peekFirst())) / 1000 + 1;
            return t("扫描过于频繁，请 " + secs + " 秒后再试", "Scanning too often, retry in " + secs + " s");
        }
        // 另一个所有者的扫描（原生对话框 vs 页面选择框）会收到“已被替换”的通知
        // （同一所有者重新扫描是静默的，这样页面选择框不会闪一下“已结束”）
        stopScanEngine(owner.equals(scanOwner) ? "restart" : "replaced");
        // 忘掉之前扫描到的设备（已连接的保留其 BluetoothDevice）
        scanned.keySet().retainAll(conns.keySet());
        scanOwner = owner;
        scanSink = sink;
        scanCb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) { onResult(r); }
            @Override public void onBatchScanResults(List<ScanResult> results) { for (ScanResult r : results) onResult(r); }
            @Override public void onScanFailed(int errorCode) {
                BleLog.e("scan failed " + errorCode);
                final ScanCallback me = this;
                main.post(() -> { if (scanCb == me) stopScanEngine("error " + errorCode); });
            }
            private void onResult(ScanResult r) {
                ScanRecord rec = r.getScanRecord();
                String name = rec != null ? rec.getDeviceName() : null;
                if (name == null) {
                    try { name = r.getDevice().getName(); } catch (SecurityException ignored) { }
                }
                if (!matches(filters, r, name)) return;
                final String fname = name;
                final ScanCallback me = this;
                main.post(() -> {
                    if (scanCb != me) return;   // 旧扫描迟到的结果
                    String addr = r.getDevice().getAddress();
                    Found f = scanned.get(addr);
                    boolean isNew = f == null;
                    if (isNew) { f = new Found(); scanned.put(addr, f); }
                    f.device = r.getDevice();
                    if (fname != null) f.name = fname;
                    long now = System.currentTimeMillis();
                    boolean throttle = !isNew && now - f.seen < 400 && Math.abs(f.rssi - r.getRssi()) < 4;
                    f.rssi = r.getRssi();
                    if (throttle) return;
                    f.seen = now;
                    if (isNew) BleLog.i("found " + f.name + " " + addr + " rssi " + f.rssi);
                    if (scanSink != null) scanSink.found(f);
                });
            }
        };
        ScanSettings settings = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        try {
            scanner.startScan(null, settings, scanCb);
            scanStarts.addLast(now);
        } catch (Exception e) {
            scanCb = null;
            scanOwner = null;
            scanSink = null;
            return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }
        BleLog.i("scan start (" + owner + ", " + durationMs / 1000 + "s) " + opts.optJSONArray("filters"));
        main.postDelayed(scanTimeout, durationMs);
        return null;
    }

    void stopScanEngine(String reason) {
        main.removeCallbacks(scanTimeout);
        if (scanCb == null) return;
        try {
            BluetoothLeScanner s = adapter.getBluetoothLeScanner();
            if (s != null) s.stopScan(scanCb);
        } catch (Exception ignored) { }
        scanCb = null;
        scanOwner = null;
        BleLog.i("scan stop (" + (reason == null ? "timeout" : reason) + ")");
        ScanSink s = scanSink;
        scanSink = null;
        if (s != null && !"restart".equals(reason)) s.stopped(reason == null ? "timeout" : reason);
    }

    // ---- 由页面驱动的扫描（ble-chooser 插件渲染界面）
    private void startJsScan(int doc, int id, JSONObject opts) {
        ensureReady(doc, id, () -> {
            long dur = Math.max(5, Math.min(120, opts.optInt("seconds", 20))) * 1000L;
            String err = startScanEngine("js", opts, dur, new ScanSink() {
                @Override public void found(Found f) {
                    try {
                        JSONObject o = new JSONObject();
                        o.put("id", f.device.getAddress());
                        o.put("name", f.name == null ? JSONObject.NULL : f.name);
                        o.put("rssi", f.rssi);
                        event("scan", o);
                    } catch (Exception ignored) { }
                }
                @Override public void stopped(String reason) {
                    try { event("scanstop", new JSONObject().put("reason", reason)); } catch (Exception ignored) { }
                }
            });
            if (err != null) reject(id, "NotFoundError", err);
            else resolve(id, "true");
        });
    }

    private void pickDevice(int id, String address, String name) throws Exception {
        stopScanEngine("picked");
        Found f = scanned.get(address);
        JSONObject r = new JSONObject();
        r.put("id", address);
        r.put("name", f != null && f.name != null ? f.name : (name == null ? JSONObject.NULL : name));
        BleLog.i("picked " + r.optString("name") + " " + address);
        resolve(id, r.toString());
    }

    // ---- 原生回退选择框（ble-chooser 插件被禁用时使用）
    private void requestDevice(int doc, int id, JSONObject opts) {
        ensureReady(doc, id, () -> showChooser(id, opts));
    }

    private void showChooser(int id, JSONObject opts) {
        final boolean dark = act.isDarkTheme();
        final int fg = dark ? 0xFFEDEDED : 0xFF1F2329, sub = dark ? 0xFF8E8E93 : 0xFF6A7282,
                accent = 0xFF409EFF, card = dark ? 0xFF161616 : 0xFFF4F6F9;
        final float dp = act.getResources().getDisplayMetrics().density;
        final List<Found> items = new ArrayList<>();
        final boolean[] done = {false};
        final boolean[] scanning = {false};

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * dp);
        box.setPadding(pad, (int) (8 * dp), pad, 0);
        LinearLayout statusRow = new LinearLayout(act);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        final ProgressBar spinner = new ProgressBar(act, null, android.R.attr.progressBarStyleSmall);
        final TextView status = new TextView(act);
        status.setTextColor(sub);
        status.setTextSize(13);
        status.setPadding((int) (8 * dp), 0, 0, 0);
        statusRow.addView(spinner);
        statusRow.addView(status);
        box.addView(statusRow);

        final BaseAdapter listAdapter = new BaseAdapter() {
            @Override public int getCount() { return items.size(); }
            @Override public Object getItem(int i) { return items.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View cv, ViewGroup parent) {
                // 行会被复用，只改文字，所以 RSSI 更新不会重建视图
                LinearLayout wrap = cv instanceof LinearLayout ? (LinearLayout) cv : null;
                TextView n, d;
                if (wrap == null) {
                    LinearLayout row = new LinearLayout(act);
                    row.setOrientation(LinearLayout.VERTICAL);
                    row.setPadding((int) (14 * dp), (int) (12 * dp), (int) (14 * dp), (int) (12 * dp));
                    android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
                    bg.setColor(card);
                    bg.setCornerRadius(14 * dp);
                    row.setBackground(bg);
                    n = new TextView(act);
                    n.setTextColor(fg);
                    n.setTextSize(16);
                    n.getPaint().setFakeBoldText(true);
                    d = new TextView(act);
                    d.setTextColor(sub);
                    d.setTextSize(12);
                    row.addView(n);
                    row.addView(d);
                    wrap = new LinearLayout(act);
                    wrap.setPadding(0, (int) (5 * dp), 0, (int) (5 * dp));
                    wrap.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    wrap.setTag(new TextView[]{n, d});
                } else {
                    TextView[] tv = (TextView[]) wrap.getTag();
                    n = tv[0];
                    d = tv[1];
                }
                Found f = items.get(i);
                n.setText(f.label(zh));
                d.setText(String.format(Locale.ROOT, "%s   %s  %d dBm", f.device.getAddress(), signal(f.rssi), f.rssi));
                return wrap;
            }
        };
        ListView list = new ListView(act);
        list.setDivider(null);
        list.setAdapter(listAdapter);
        box.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (300 * dp)));

        int theme = dark ? android.R.style.Theme_Material_Dialog_Alert : android.R.style.Theme_Material_Light_Dialog_Alert;
        if (chooser != null) chooser.dismiss();
        final AlertDialog dlg = new AlertDialog.Builder(act, theme)
                .setTitle(t("连接 BeeSIM", "Connect BeeSIM"))
                .setView(box)
                .setNegativeButton(t("取消", "Cancel"), null)
                .setNeutralButton(t("重新扫描", "Rescan"), null)
                .create();
        final Runnable[] startScan = new Runnable[1];
        final ScanSink sink = new ScanSink() {
            @Override public void found(Found f) {
                if (done[0]) return;
                // 按发现顺序，不按 RSSI 重新排序：信号变化时行不能跳动
                if (!items.contains(f)) items.add(f);
                listAdapter.notifyDataSetChanged();
                status.setText(String.format(Locale.ROOT, t("正在扫描… 已发现 %d", "Scanning… found %d"), items.size()));
            }
            @Override public void stopped(String reason) {
                scanning[0] = false;
                spinner.setVisibility(View.INVISIBLE);
                if (done[0]) return;
                status.setText(items.isEmpty()
                        ? t("未发现设备，请确认 BeeSIM 已开机并靠近手机", "No device found. Make sure BeeSIM is on and nearby.")
                        : t("扫描结束，请选择设备", "Scan finished, pick a device"));
            }
        };
        startScan[0] = () -> {
            if (scanning[0] || done[0]) return;
            items.clear();
            listAdapter.notifyDataSetChanged();
            spinner.setVisibility(View.VISIBLE);
            status.setText(t("正在扫描附近的蓝牙设备…", "Scanning for nearby devices…"));
            String err = startScanEngine("native", opts, 20_000, sink);
            if (err != null) { spinner.setVisibility(View.INVISIBLE); status.setText(String.format(t("无法开始扫描：%s", "Unable to scan: %s"), err)); return; }
            scanning[0] = true;
        };
        list.setOnItemClickListener((p, v, pos, rowId) -> {
            if (done[0] || pos >= items.size()) return;
            done[0] = true;
            stopScanEngine("picked");
            Found f = items.get(pos);
            dlg.dismiss();
            try {
                JSONObject r = new JSONObject();
                r.put("id", f.device.getAddress());
                r.put("name", f.name == null ? JSONObject.NULL : f.name);
                BleLog.i("picked " + f.name + " " + f.device.getAddress());
                resolve(id, r.toString());
            } catch (Exception e) {
                reject(id, "NotFoundError", msg(e));
            }
        });
        dlg.setOnDismissListener(d -> {
            if (chooser == dlg) chooser = null;
            if (done[0]) return;
            done[0] = true;
            stopScanEngine("cancel");
            reject(id, "NotFoundError", "User cancelled the requestDevice() chooser.");
        });
        dlg.setOnShowListener(d -> {
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(accent);
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(sub);
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> { stopScanEngine("rescan"); startScan[0].run(); });
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> dlg.dismiss());
        });
        chooser = dlg;
        dlg.show();
        startScan[0].run();
    }

    private AlertDialog chooser;   // 当前显示的原生回退选择框（页面切换时关闭）

    private static String signal(int rssi) {
        return rssi >= -60 ? "▂▄▆█" : rssi >= -70 ? "▂▄▆" : rssi >= -82 ? "▂▄" : "▂";
    }

    // ======================================================================== GATT 连接
    private final class Op {
        static final int READ = 1, WRITE = 2, NOTIFY_ON = 3, NOTIFY_OFF = 4;
        int jsId, type;
        BluetoothGattCharacteristic ch;
        byte[] data;
        int writeType;
        Runnable timeout;
        int remaining = 1;   // 写入可能被拆成多个包
    }

    private final class Conn extends BluetoothGattCallback {
        final String address;
        BluetoothGatt gatt;
        boolean ready, connecting, mtuDone;
        int retries;
        int mtu = 23;
        final List<Integer> connectIds = new ArrayList<>();
        final ArrayDeque<Op> queue = new ArrayDeque<>();
        Op current;
        Runnable connectTimeout;
        Runnable retryTask;      // 待执行的 133 重试，由 disconnect()/close() 取消
        Runnable mtuTask;        // 本次尝试的 MTU 回退计时器
        Op stale;                // 已超时的操作：它迟到的回调不能完成下一个操作
        final Runnable nextTask = this::next;   // 单一实例，以便能再次移除
        /** 超时后 STALE_WAIT_MS 触发，即使队列里没有其他操作（链路状态不能等到下一个操作才判定） */
        final Runnable staleTask = () -> { if (stale != null) gattStuck(); };

        Conn(String a) { address = a; }

        void cancelTimers() {
            main.removeCallbacks(connectTimeout);
            main.removeCallbacks(retryTask);
            main.removeCallbacks(mtuTask);
            main.removeCallbacks(nextTask);
            main.removeCallbacks(staleTask);
            retryTask = null;
            mtuTask = null;
        }

        void start() {
            retryTask = null;
            main.removeCallbacks(mtuTask);
            mtuTask = null;
            connecting = true;
            mtuDone = false;
            mtu = 23;          // 复用的 Conn 不能沿用上一次连接的 MTU
            stale = null;
            Found sf = scanned.get(address);
            BluetoothDevice d;
            try { d = sf != null ? sf.device : adapter.getRemoteDevice(address); }
            catch (Exception e) { failConnect("Invalid device id."); return; }
            BleLog.i("connect " + address + (retries > 0 ? " (retry " + retries + ")" : ""));
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    gatt = d.connectGatt(act, false, this, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, main);
                } else {
                    gatt = d.connectGatt(act, false, this, BluetoothDevice.TRANSPORT_LE);
                }
            } catch (Exception e) {
                gatt = null;
                failConnect("Connection failed: " + msg(e));
                return;
            }
            if (gatt == null) { failConnect("Connection failed to start."); return; }
            connectTimeout = () -> failConnect("Connection attempt timed out.");
            main.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS);
        }

        void failConnect(String msg) {
            BleLog.e("connect failed: " + msg);
            cancelTimers();
            connecting = false;
            ready = false;
            closeGatt();
            // 这个 Conn 已彻底放弃：移除它，免得永远留在 `conns` 里
            // （占内存，而且会让上面的 scanned.keySet().retainAll(conns.keySet()) 一直保留它）
            conns.remove(address);
            for (int id : connectIds) reject(id, "NetworkError", msg);
            connectIds.clear();
        }

        void closeGatt() {
            cancelTimers();
            stale = null;   // 已关闭连接的迟到回复没有意义
            if (gatt != null) {
                try { gatt.disconnect(); } catch (Exception ignored) { }
                try { gatt.close(); } catch (Exception ignored) { }
                gatt = null;
            }
            failAllOps("GATT Server is disconnected.");
        }

        void failAllOps(String msg) {
            if (current != null) {
                main.removeCallbacks(current.timeout);
                reject(current.jsId, "NetworkError", msg);
                current = null;
            }
            for (Op o : queue) reject(o.jsId, "NetworkError", msg);
            queue.clear();
        }

        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            main.post(() -> {
                if (g != gatt) return;
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);   // minSdk 24
                    // 先协商大 MTU（Android 上的 Chrome 也这样做），再发现服务
                    boolean asked = g.requestMtu(517);
                    main.removeCallbacks(mtuTask);
                    mtuTask = this::afterMtu;
                    main.postDelayed(mtuTask, asked ? 1500 : 200);
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    boolean wasReady = ready;
                    if (connecting && status == 133 && retries < 1) {   // 经典的 Android GATT_ERROR，重试一次
                        retries++;
                        cancelTimers();
                        try { g.close(); } catch (Exception ignored) { }
                        gatt = null;
                        retryTask = this::start;
                        main.postDelayed(retryTask, 400);
                        return;
                    }
                    if (connecting) {
                        failConnect("Connection failed for unknown reason. (status " + status + ")");
                    } else {
                        ready = false;
                        closeGatt();
                        conns.remove(address);
                    }
                    BleLog.w("disconnected status " + status);
                    if (wasReady) {
                        try { event("disconnected", new JSONObject().put("device", address)); } catch (Exception ignored) { }
                    }
                }
            });
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int newMtu, int status) {
            main.post(() -> {
                if (g != gatt) return;   // 已关闭 / 上一次连接的回调
                if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu;
                BleLog.i("MTU " + newMtu + " status " + status);
                afterMtu();
            });
        }

        void afterMtu() {
            if (mtuDone || gatt == null || !connecting) return;
            main.removeCallbacks(mtuTask);
            mtuTask = null;
            mtuDone = true;
            if (!gatt.discoverServices()) failConnect("Service discovery failed to start.");
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            main.post(() -> {
                if (g != gatt || !connecting) return;
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    failConnect("Service discovery failed (status " + status + ")");
                    return;
                }
                main.removeCallbacks(connectTimeout);
                connecting = false;
                ready = true;
                StringBuilder sb = new StringBuilder();
                for (BluetoothGattService s : g.getServices()) sb.append(' ').append(s.getUuid().toString(), 4, 8);
                BleLog.i("connected, services:" + sb);
                retries = 0;
                for (int id : connectIds) resolve(id, "null");
                connectIds.clear();
            });
        }

        // ---- 特征操作
        void enqueue(Op op) { queue.add(op); next(); }

        /** 若此回调是已超时操作的迟到回复则返回 true（此时它被消费掉） */
        boolean consumeStale(BluetoothGattCharacteristic c) {
            if (current != null || stale == null || stale.ch != c) return false;
            BleLog.w("late callback of timed-out op " + stale.type + " ignored");
            stale = null;
            main.removeCallbacks(staleTask);
            next();
            return true;
        }

        /**
         * 已超时的操作一直没收到回调：在收到之前 Android 会让 GATT 客户端保持“忙碌”，
         * 所以后续每个操作反正都会失败。断开连接，由页面重新连接（走它正常的
         * gattserverdisconnected 处理）——总比半死不活的链路好。
         */
        void gattStuck() {
            BleLog.e("GATT stuck: no answer to a timed-out operation within " + STALE_WAIT_MS / 1000 + " s, disconnecting");
            stale = null;
            boolean wasReady = ready;
            ready = false;
            closeGatt();
            conns.remove(address);
            if (wasReady) {
                try { event("disconnected", new JSONObject().put("device", address)); } catch (Exception ignored) { }
            }
        }

        void next() {
            if (current != null || queue.isEmpty()) return;
            // 超时后，在被放弃的操作回复之前不启动新操作：新操作永远不会收到旧操作的迟到回调
            // （不存在可能漏掉的时间窗口）。
            if (stale != null) return;   // 由 consumeStale() 继续，或由 staleTask 判定链路卡死
            if (gatt == null || !ready) { failAllOps("GATT Server is disconnected."); return; }
            current = queue.poll();
            final Op op = current;
            op.timeout = () -> {
                if (current == op) {
                    current = null;
                    reject(op.jsId, "NetworkError", "GATT operation timed out.");
                    BleLog.w("op " + op.type + " timed out");
                    // 协议栈仍可能完成被放弃的请求：它迟到的回调会被吞掉
                    // （consumeStale），之后队列才继续；见 next() / gattStuck()。
                    stale = op;
                    main.removeCallbacks(staleTask);
                    main.postDelayed(staleTask, STALE_WAIT_MS);
                }
            };
            main.postDelayed(op.timeout, OP_TIMEOUT_MS);
            boolean started;
            try {
                started = run(op);
            } catch (Exception e) {
                started = false;
            }
            if (!started) finish(op, false, null, "GATT operation failed to start.");
        }

        boolean run(Op op) {
            switch (op.type) {
                case Op.READ:
                    return gatt.readCharacteristic(op.ch);
                case Op.WRITE:
                    return writePacket(op);
                case Op.NOTIFY_ON:
                case Op.NOTIFY_OFF: {
                    boolean on = op.type == Op.NOTIFY_ON;
                    if (!gatt.setCharacteristicNotification(op.ch, on)) return false;
                    BluetoothGattDescriptor d = op.ch.getDescriptor(CCCD);
                    if (d == null) {   // 没有 CCCD：无需再写
                        main.post(() -> finish(op, true, null, null));
                        return true;
                    }
                    byte[] v = !on ? BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                            : (op.ch.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                            ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
                    if (Build.VERSION.SDK_INT >= 33) {
                        return gatt.writeDescriptor(d, v) == BluetoothStatusCodes.SUCCESS;
                    }
                    d.setValue(v);
                    return gatt.writeDescriptor(d);
                }
            }
            return false;
        }

        /** 写一个包；超过 MTU-3 的数据不论写入类型都会拆分 */
        boolean writePacket(Op op) {
            byte[] chunk = op.data;
            int max = Math.max(20, mtu - 3);
            // ATT_MTU-3 的数据上限在 GATT 层对两种写入类型都适用，而不只是“无响应写”——
            // 下面 onCharacteristicWrite() 中 remaining > 0 的续写逻辑已经不分 writeType 地
            // 通用驱动这个循环，所以只差在这里也为 WRITE_TYPE_DEFAULT（writeValueWithResponse()）分片。
            if (op.data.length > max) {
                chunk = java.util.Arrays.copyOfRange(op.data, 0, max);
                op.data = java.util.Arrays.copyOfRange(op.data, max, op.data.length);
                op.remaining = 1;
            } else {
                op.remaining = 0;
            }
            if (Build.VERSION.SDK_INT >= 33) {
                return gatt.writeCharacteristic(op.ch, chunk, op.writeType) == BluetoothStatusCodes.SUCCESS;
            }
            op.ch.setWriteType(op.writeType);
            op.ch.setValue(chunk);
            return gatt.writeCharacteristic(op.ch);
        }

        void finish(Op op, boolean ok, byte[] value, String err) {
            if (current != op) return;
            main.removeCallbacks(op.timeout);
            current = null;
            if (!ok) {
                BleLog.e("op " + op.type + " failed: " + err);
                reject(op.jsId, "NetworkError", err == null ? "GATT operation failed." : err);
            } else if (op.type == Op.READ) {
                resolve(op.jsId, JSONObject.quote(Base64.encodeToString(value == null ? new byte[0] : value, Base64.NO_WRAP)));
            } else {
                resolve(op.jsId, "null");
            }
            next();
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value, int status) {
            final byte[] v = value == null ? null : value.clone();
            main.post(() -> {
                if (consumeStale(c)) return;
                if (current != null && current.ch == c) finish(current, status == BluetoothGatt.GATT_SUCCESS, v, "Read failed (status " + status + ")");
            });
        }

        @SuppressWarnings("deprecation")
        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            byte[] v = c.getValue();
            onCharacteristicRead(g, c, v == null ? new byte[0] : v, status);
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            main.post(() -> {
                if (consumeStale(c)) return;
                Op op = current;
                if (op == null || op.ch != c || op.type != Op.WRITE) return;
                if (status == BluetoothGatt.GATT_SUCCESS && op.remaining > 0) {
                    boolean started;
                    try { started = writePacket(op); } catch (Exception e) { started = false; }
                    if (!started) finish(op, false, null, "GATT write failed.");
                    return;
                }
                finish(op, status == BluetoothGatt.GATT_SUCCESS, null, "Write failed (status " + status + ")");
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            main.post(() -> {
                if (consumeStale(d.getCharacteristic())) return;
                Op op = current;
                // 与 onCharacteristicRead/onCharacteristicWrite 相同的交叉检查（op.ch == c）：没有它，
                // 一个针对另一个特征（而非实际排队的那个）CCCD 的描述符写回调（过期/串线的回调）
                // 可能被误认为完成了当前的 NOTIFY_ON/OFF 操作。
                if (op == null || op.ch != d.getCharacteristic() || (op.type != Op.NOTIFY_ON && op.type != Op.NOTIFY_OFF)) return;
                finish(op, status == BluetoothGatt.GATT_SUCCESS, null, "Descriptor write failed (status " + status + ")");
            });
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            // 已关闭 Conn 的 gatt 已被 closeGatt() 置空；Android 仍可能投递 close() 执行前就已排队的
            // 回调，而这里原本没有别的检查——会让过期的通知打到 WebView 当前显示的任意页面上
            // （换页时 pageStarted / 新文档的 hello 已经在 dropPageResources() 里关闭了所有打开的连接）
            if (g != gatt) return;
            final String b64 = Base64.encodeToString(value == null ? new byte[0] : value, Base64.NO_WRAP);
            if (logData) BleLog.i("<< " + (value == null ? 0 : value.length) + "B " + BleLog.hex(value, 24));
            final BluetoothGattService s = c.getService();
            try {
                JSONObject o = new JSONObject();
                o.put("device", address);
                o.put("service", s.getUuid().toString());
                o.put("serviceInstance", s.getInstanceId());
                o.put("uuid", c.getUuid().toString());
                o.put("instance", c.getInstanceId());
                o.put("value", b64);
                event("notify", o);
            } catch (Exception ignored) { }
        }

        @SuppressWarnings("deprecation")
        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            byte[] v = c.getValue();
            onCharacteristicChanged(g, c, v == null ? null : v.clone());
        }
    }

    private void connect(int doc, int id, String address) {
        if (adapter == null || !adapter.isEnabled()) {
            reject(id, "NetworkError", t("蓝牙未开启", "Bluetooth is off."));
            return;
        }
        if (!act.hasBlePermissions()) {
            // 例如 MIUI 更新后撤销了权限：重新申请，而不是永久失败
            act.ensureBlePermissions(granted -> {
                // 授权框打开期间页面已切换：不给已离开的页面建立 GATT 连接（见 gate）
                if (!samePage(doc)) { dropStale(id, "connect"); return; }
                if (granted) connect(doc, id, address);
                else reject(id, "SecurityError", t("缺少蓝牙权限", "Bluetooth permission missing."));
            });
            return;
        }
        Conn c = conns.get(address);
        if (c == null) {
            c = new Conn(address);
            conns.put(address, c);
        }
        if (c.ready && c.gatt != null) {
            resolve(id, "null");
            return;
        }
        c.connectIds.add(id);
        if (!c.connecting) {
            c.retries = 0;
            c.start();
        }
    }

    private void disconnect(String address) {
        Conn c = conns.get(address);
        if (c == null) return;
        boolean wasReady = c.ready;
        c.ready = false;
        if (c.connecting) c.failConnect("Connection cancelled.");
        else c.closeGatt();
        conns.remove(address);   // 上面的 failConnect() 已自行移除；已不存在时也无害
        if (wasReady) {
            try { event("disconnected", new JSONObject().put("device", address)); } catch (Exception ignored) { }
        }
    }

    private Conn readyConn(int id, String address) {
        Conn c = conns.get(address);
        if (c == null || !c.ready || c.gatt == null) {
            reject(id, "NetworkError", "GATT Server is disconnected. Cannot perform GATT operations.");
            return null;
        }
        return c;
    }

    private void getServices(int id, String address) throws Exception {
        Conn c = readyConn(id, address);
        if (c == null) return;
        JSONArray arr = new JSONArray();
        for (BluetoothGattService s : c.gatt.getServices()) {
            JSONObject o = new JSONObject();
            o.put("uuid", s.getUuid().toString());
            o.put("instance", s.getInstanceId());
            o.put("isPrimary", s.getType() == BluetoothGattService.SERVICE_TYPE_PRIMARY);
            arr.put(o);
        }
        resolve(id, arr.toString());
    }

    private BluetoothGattService findService(Conn c, String uuid, int inst) {
        for (BluetoothGattService s : c.gatt.getServices())
            if (s.getUuid().toString().equalsIgnoreCase(uuid) && s.getInstanceId() == inst) return s;
        return null;
    }

    private void getCharacteristics(int id, String address, String svc, int inst) throws Exception {
        Conn c = readyConn(id, address);
        if (c == null) return;
        BluetoothGattService s = findService(c, svc, inst);
        if (s == null) {
            reject(id, "NotFoundError", "Service not found.");
            return;
        }
        JSONArray arr = new JSONArray();
        for (BluetoothGattCharacteristic ch : s.getCharacteristics()) {
            int p = ch.getProperties();
            JSONObject props = new JSONObject();
            props.put("broadcast", (p & BluetoothGattCharacteristic.PROPERTY_BROADCAST) != 0);
            props.put("read", (p & BluetoothGattCharacteristic.PROPERTY_READ) != 0);
            props.put("writeWithoutResponse", (p & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0);
            props.put("write", (p & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0);
            props.put("notify", (p & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0);
            props.put("indicate", (p & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0);
            props.put("authenticatedSignedWrites", (p & BluetoothGattCharacteristic.PROPERTY_SIGNED_WRITE) != 0);
            props.put("reliableWrite", false);
            props.put("writableAuxiliaries", false);
            JSONObject o = new JSONObject();
            o.put("uuid", ch.getUuid().toString());
            o.put("instance", ch.getInstanceId());
            o.put("properties", props);
            arr.put(o);
        }
        resolve(id, arr.toString());
    }

    /** 参数：[device, svcUuid, svcInst, chrUuid, chrInst, (b64, mode)] */
    private void enqueueChar(int id, JSONArray a, int type, byte[] data, String mode) throws Exception {
        Conn c = readyConn(id, a.getString(0));
        if (c == null) return;
        BluetoothGattService s = findService(c, a.getString(1), a.getInt(2));
        BluetoothGattCharacteristic ch = null;
        if (s != null) {
            for (BluetoothGattCharacteristic x : s.getCharacteristics())
                if (x.getUuid().toString().equalsIgnoreCase(a.getString(3)) && x.getInstanceId() == a.getInt(4)) ch = x;
        }
        if (ch == null) {
            reject(id, "InvalidStateError", "Characteristic is no longer valid.");
            return;
        }
        Op op = new Op();
        op.jsId = id;
        op.type = type;
        op.ch = ch;
        op.data = data;
        if (type == Op.WRITE) {
            int p = ch.getProperties();
            if ("response".equals(mode)) op.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
            else if ("noresponse".equals(mode)) op.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
            // 与 Android 上的 Chrome 相同：已废弃的 writeValue() 沿用 Android 的默认写入类型，
            // 即只要特征支持就用“无响应写”
            else op.writeType = (p & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                        ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        }
        if (type == Op.WRITE && logData) BleLog.i(">> " + data.length + "B " + BleLog.hex(data, 24));
        else if (type == Op.NOTIFY_ON) BleLog.i("notify on " + ch.getUuid().toString().substring(4, 8));
        c.enqueue(op);
    }

    /**
     * MainActivity.onPageStarted：一个新文档开始了（见 gate 的第 2 条）。需要时作废旧文档的调用并清理
     * 它的资源；新文档已经报到过（已清理）时什么也不做。
     */
    void pageStarted(String url) {
        int target = LocalAssetServer.pageStartTarget(url);   // 与首页登记同一把锁内取快照
        if (gate.raise(target)) dropPageResources();
    }

    /**
     * 无条件结束当前页面（设置变了要重新加载、Activity 销毁）：之前所有文档的调用都作废，资源全部清理。
     * 随后加载的新文档序号一定更大，不受影响。
     */
    void close() {
        gate.raise(LocalAssetServer.lastDoc() + 1);
        dropPageResources();
    }

    /** 丢弃属于旧页面的一切：选择框、扫描、GATT 连接、排队的操作、屏幕常亮（主线程调用） */
    private void dropPageResources() {
        act.keepScreenOn(false);   // 上一页的屏幕常亮随它一起结束
        act.dismissPageDialogs();  // 为上一页弹出的“需要开启定位”对话框
        int open = 0;
        for (Conn c : conns.values()) if (c.ready || c.connecting) open++;
        if (open > 0) BleLog.i("page closed: dropping " + open + " connection(s)");
        if (chooser != null) {
            try { chooser.dismiss(); } catch (Exception ignored) { }
            chooser = null;
        }
        stopScanEngine("close");
        for (Conn c : conns.values()) {
            c.ready = false;
            c.connecting = false;
            c.closeGatt();
        }
        conns.clear();
    }
}
