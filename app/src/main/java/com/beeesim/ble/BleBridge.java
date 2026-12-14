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
 * Native implementation behind the Web Bluetooth polyfill (assets/core/webbluetooth.js) and the
 * plugin host (assets/core/bridge.js). JS calls {@link #invoke(String, int, String, String)};
 * results are delivered back with window.__beeBLE._resolve/_reject/_event.
 */
@SuppressLint("MissingPermission")
public final class BleBridge {
    private static final String TAG = "BeeBLE";
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final long OP_TIMEOUT_MS = 10_000;
    private static final long STALE_WAIT_MS = 8_000;   // max wait for the late answer of a timed-out op
    private static final long CONNECT_TIMEOUT_MS = 20_000;

    private final MainActivity act;
    private final WebView web;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final BluetoothAdapter adapter;
    private final Map<String, Conn> conns = new HashMap<>();
    private final boolean zh = Locale.getDefault().getLanguage().startsWith("zh");
    static volatile boolean logData = false;   // set from prefs in MainActivity.onCreate

    BleBridge(MainActivity act, WebView web) {
        this.act = act;
        this.web = web;
        BluetoothManager m = (BluetoothManager) act.getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = m == null ? null : m.getAdapter();
    }

    private String t(String zhText, String en) { return zh ? zhText : en; }

    /** error text for the page: never "null" (memory.md: messages must always say what went wrong) */
    static String msg(Throwable e) {
        String m = e == null ? null : e.getMessage();
        return m == null || m.isEmpty() || "null".equals(m) ? (e == null ? "Unknown error" : e.getClass().getSimpleName()) : m;
    }

    // ======================================================================== JS entry
    /** token: secret from window.__BEE_BOOT__ (see LocalAssetServer), proves the call comes from our page */
    @JavascriptInterface
    public void invoke(final String token, final int id, final String method, final String argsJson) {
        if (!LocalAssetServer.checkToken(token)) {
            // wrong token = not our page (foreign frame): drop silently. reject() would run
            // window.__beeBLE._reject(id) in the MAIN frame (evaluateJavascript always targets it),
            // letting a foreign frame fail an id of our own page's pending calls.
            Log.w(TAG, "dropped bridge call " + method + " (bad token)");
            return;
        }
        if (!act.isTrustedPage()) {
            // right token but the main frame is momentarily untrusted (page transition race): this
            // is our own page's call, so answer it instead of leaving its Promise hanging forever
            Log.w(TAG, "rejected bridge call " + method + " (page not trusted right now)");
            reject(id, "NotSupportedError", "untrusted frame");
            return;
        }
        main.post(() -> {
            try {
                dispatch(id, method, new JSONArray(argsJson == null ? "[]" : argsJson));
            } catch (Throwable e) {
                Log.e(TAG, "invoke " + method, e);
                reject(id, "NetworkError", msg(e));
            }
        });
    }

    private void dispatch(int id, String m, JSONArray a) throws Exception {
        switch (m) {
            case "availability": resolve(id, adapter != null ? "true" : "false"); break;
            case "requestDevice": requestDevice(id, a.getJSONObject(0)); break;
            case "prepareScan": prepareScan(id); break;
            case "startScan": startJsScan(id, a.getJSONObject(0)); break;
            case "stopScan": if ("js".equals(scanOwner)) stopScanEngine("js"); resolve(id, "null"); break;
            case "pickDevice": pickDevice(id, a.getString(0), optStr(a, 1)); break;
            case "connect": connect(id, a.getString(0)); break;
            case "disconnect": disconnect(a.getString(0)); resolve(id, "null"); break;
            case "getServices": getServices(id, a.getString(0)); break;
            case "getCharacteristics": getCharacteristics(id, a.getString(0), a.getString(1), a.getInt(2)); break;
            case "read": enqueueChar(id, a, Op.READ, null, null); break;
            case "write": enqueueChar(id, a, Op.WRITE, Base64.decode(a.getString(5), Base64.DEFAULT), a.optString(6, "auto")); break;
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
                ClipData clip = cm == null ? null : cm.getPrimaryClip();   // may be null even after hasPrimaryClip()
                CharSequence s = clip != null && clip.getItemCount() > 0 ? clip.getItemAt(0).coerceToText(act) : "";
                resolve(id, JSONObject.quote(s == null ? "" : s.toString()));
                break;
            }
            case "saveFile": {
                // decoding + writing a large file must not block the UI thread
                final String fn = a.getString(0), mt = a.getString(1), b64 = a.getString(2);
                new Thread(() -> {
                    try { resolve(id, JSONObject.quote(act.saveFile(fn, mt, b64))); }
                    catch (Throwable e) {
                        Log.e(TAG, "saveFile", e);   // the page (bridge.js saveUrl) shows the error toast
                        reject(id, "NetworkError", msg(e));
                    }
                }, "save-file").start();
                break;
            }
            case "setThemeColor": act.setThemeColor(a.getString(0)); resolve(id, "null"); break;
            case "setSystemBars": act.setSystemBars(optStr(a, 0), optStr(a, 1)); resolve(id, "null"); break;
            case "openSettings": act.openSettings(); resolve(id, "null"); break;
            case "setPluginSetting": {
                // persist without reloading the page (the plugin applies the change live)
                VersionManager.Version v = act.currentVersion();
                if (v == null) {
                    // no active source version right now: nothing was actually saved, say so instead
                    // of a silent fake success (the page would otherwise believe the setting stuck)
                    reject(id, "InvalidStateError", "No active source version; setting was not saved.");
                    break;
                }
                PluginManager.get(act).setSetting(v.id, a.getString(0), a.getString(1), a.opt(2), false);
                // only settings that change the effective theme need the native window colors refreshed
                if ("dark-mode".equals(a.getString(0)) && a.getString(1).matches("mode|system_oled")) act.onThemeMaybeChanged();
                resolve(id, "null");
                break;
            }
            case "es9": {
                // es9-direct plugin: one ES9+ call straight to the SM-DP+ (args: host, action, body, protocol, tls)
                VersionManager.Version v = act.currentVersion();
                PluginManager pmg = PluginManager.get(act);
                PluginManager.Plugin p = v == null ? null : pmg.find(v, "es9-direct");
                if (p == null || !pmg.isEnabled(v, p)) { reject(id, "NotAllowedError", "es9-direct plugin is disabled"); break; }
                final String host = a.getString(0), action = a.getString(1), body = a.getString(2), proto = optStr(a, 3);
                final boolean relaxed = "relaxed".equals(optStr(a, 4));
                new Thread(() -> {
                    try {
                        resolve(id, Es9Direct.call(act, host, action, body, proto, relaxed).toString());
                    } catch (Throwable e) {
                        // Es9Direct.call() is documented to never throw, but a bare thread body with
                        // no guard at all would leave the page's Promise hung forever if that ever
                        // stops being true (e.g. an OOM or a future refactor) - same defensive style
                        // already used by the saveFile thread branch above.
                        Log.e(TAG, "es9 " + action, e);
                        reject(id, "NetworkError", msg(e));
                    }
                }, "es9-" + action).start();
                break;
            }
            case "toast": act.toast(a.getString(0)); resolve(id, "null"); break;
            // plain page log: never persisted, an eSIM tag in it is neutralised by BleLog itself
            case "log": BleLog.i("[page] " + a.optString(0)); resolve(id, "null"); break;
            case "esimLog": {
                // the es9-direct plugin's own lines (taken over / blocked requests): saved with the eSIM
                // log, only while that plugin is on, and marked as coming from the page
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

    /** like optString, but a JS null / missing value is null (org.json's optString would return "null") */
    static String optStr(JSONArray a, int i) {
        return a.isNull(i) ? null : a.optString(i, null);
    }

    // ======================================================================== JS callbacks
    private volatile boolean dead;   // set by shutdown(): the WebView is (about to be) destroyed

    private void js(String code) {
        if (dead) return;
        main.post(() -> {
            if (dead || act.isDestroyed()) return;
            web.evaluateJavascript("window.__beeBLE&&window.__beeBLE." + code, null);
        });
    }

    /** final close from Activity.onDestroy: nothing is sent to the page any more */
    void shutdown() {
        dead = true;
        close();
    }
    void resolve(int id, String json) { js("_resolve(" + id + "," + json + ")"); }
    void reject(int id, String name, String msg) {
        js("_reject(" + id + "," + JSONObject.quote(name) + "," + JSONObject.quote(msg == null ? "" : msg) + ")");
    }
    void event(String type, JSONObject data) { js("_event(" + JSONObject.quote(type) + "," + data + ")"); }

    // ======================================================================== permissions / adapter
    private interface Ready { void go(); }

    private void ensureReady(int id, Ready r) {
        if (adapter == null) {
            reject(id, "NotFoundError", "Bluetooth adapter not available.");
            return;
        }
        act.ensureBlePermissions(granted -> {
            if (!granted) {
                BleLog.w("permission denied");
                reject(id, "NotFoundError", t("未授予蓝牙权限，User cancelled the requestDevice() chooser.",
                        "Bluetooth permission denied. User cancelled the requestDevice() chooser."));
                return;
            }
            act.ensureBluetoothEnabled(enabled -> {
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

    private void prepareScan(int id) { ensureReady(id, () -> resolve(id, "true")); }

    // ======================================================================== scan engine
    static final class Found {
        BluetoothDevice device; String name; int rssi; long seen;
        String label(boolean zh) {
            return (name == null || name.isEmpty() ? (zh ? "未知设备" : "Unknown device") : name);
        }
    }

    interface ScanSink { void found(Found f); void stopped(String reason); }

    private final Map<String, Found> scanned = new HashMap<>();
    private final ArrayDeque<Long> scanStarts = new ArrayDeque<>();   // elapsedRealtime of recent scan starts
    private ScanCallback scanCb;
    private String scanOwner;
    private ScanSink scanSink;
    private final Runnable scanTimeout = () -> stopScanEngine(null);

    /** one requestDevice() filter, parsed once per scan (not for every advertisement) */
    private static final class Filter {
        String name, namePrefix;
        final List<ParcelUuid> services = new ArrayList<>();
    }

    /** null = accept all devices; an empty list matches nothing */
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
            // a filter without any usable criterion must not turn into "match every device"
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

    /** returns null on success, else error message */
    private String startScanEngine(String owner, JSONObject opts, long durationMs, ScanSink sink) {
        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) return "Bluetooth LE scanner unavailable";
        final List<Filter> filters = parseFilters(opts);
        // Android silently returns NO results after the 5th scan start within 30 s: say so instead
        // (checked BEFORE stopping any scan already running - a rejected call must not kill a scan
        // that was otherwise progressing normally; the caller gets an error and nothing else changes)
        long now = android.os.SystemClock.elapsedRealtime();
        while (!scanStarts.isEmpty() && now - scanStarts.peekFirst() > 30_000) scanStarts.pollFirst();
        if (scanStarts.size() >= 5) {
            long secs = (30_000 - (now - scanStarts.peekFirst())) / 1000 + 1;
            return t("扫描过于频繁，请 " + secs + " 秒后再试", "Scanning too often, retry in " + secs + " s");
        }
        // a scan of another owner (native dialog vs page chooser) is told that it was replaced
        // (a rescan by the same owner is silent, so the page chooser does not flash "finished")
        stopScanEngine(owner.equals(scanOwner) ? "restart" : "replaced");
        // forget devices of earlier scans (connected ones keep their BluetoothDevice)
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
                    if (scanCb != me) return;   // result of an older scan arriving late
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

    // ---- scan driven by the page (ble-chooser plugin renders the UI)
    private void startJsScan(int id, JSONObject opts) {
        ensureReady(id, () -> {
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

    // ---- native fallback chooser (used when the ble-chooser plugin is disabled)
    private void requestDevice(int id, JSONObject opts) {
        ensureReady(id, () -> showChooser(id, opts));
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
                // rows are recycled and only their texts change, so RSSI updates do not rebuild views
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
                // discovery order, no re-sorting by RSSI: rows must not jump while the signal changes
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

    private AlertDialog chooser;   // native fallback chooser currently shown (closed on page change)

    private static String signal(int rssi) {
        return rssi >= -60 ? "▂▄▆█" : rssi >= -70 ? "▂▄▆" : rssi >= -82 ? "▂▄" : "▂";
    }

    // ======================================================================== GATT connection
    private final class Op {
        static final int READ = 1, WRITE = 2, NOTIFY_ON = 3, NOTIFY_OFF = 4;
        int jsId, type;
        BluetoothGattCharacteristic ch;
        byte[] data;
        int writeType;
        Runnable timeout;
        int remaining = 1;   // write may be split into several packets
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
        Runnable retryTask;      // pending 133 retry, cancelled by disconnect()/close()
        Runnable mtuTask;        // MTU fallback timer of the current attempt
        Op stale;                // op that timed out: its late callback must not complete the next op
        final Runnable nextTask = this::next;   // one instance, so it can be removed again
        /** fires STALE_WAIT_MS after a timeout even when nothing else is queued (the link state must not wait for the next op) */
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
            mtu = 23;          // a reused Conn must not keep the MTU of the previous connection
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
            // this Conn is fully given up on now: drop it so it does not sit in `conns` forever
            // (memory, and it kept making scanned.keySet().retainAll(conns.keySet()) above retain it)
            conns.remove(address);
            for (int id : connectIds) reject(id, "NetworkError", msg);
            connectIds.clear();
        }

        void closeGatt() {
            cancelTimers();
            stale = null;   // a late answer of a closed connection is meaningless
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
                    // negotiate a large MTU first (Chrome on Android does the same), then discover services
                    boolean asked = g.requestMtu(517);
                    main.removeCallbacks(mtuTask);
                    mtuTask = this::afterMtu;
                    main.postDelayed(mtuTask, asked ? 1500 : 200);
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    boolean wasReady = ready;
                    if (connecting && status == 133 && retries < 1) {   // classic Android GATT_ERROR, retry once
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
                if (g != gatt) return;   // callback of a closed / previous connection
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

        // ---- characteristic ops
        void enqueue(Op op) { queue.add(op); next(); }

        /** true if this callback is the late answer of the timed-out op (then it is consumed) */
        boolean consumeStale(BluetoothGattCharacteristic c) {
            if (current != null || stale == null || stale.ch != c) return false;
            BleLog.w("late callback of timed-out op " + stale.type + " ignored");
            stale = null;
            main.removeCallbacks(staleTask);
            next();
            return true;
        }

        /**
         * The timed-out op never got its callback: Android keeps the GATT client "busy" until it does,
         * so every further op would fail anyway. Drop the connection, the page reconnects (its normal
         * gattserverdisconnected handling) - better than a half-dead link.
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
            // After a timeout no new op is started until the abandoned one has answered: a new op can
            // never receive the old op's late callback (no time window that could be missed).
            if (stale != null) return;   // continued by consumeStale(), or staleTask declares the link stuck
            if (gatt == null || !ready) { failAllOps("GATT Server is disconnected."); return; }
            current = queue.poll();
            final Op op = current;
            op.timeout = () -> {
                if (current == op) {
                    current = null;
                    reject(op.jsId, "NetworkError", "GATT operation timed out.");
                    BleLog.w("op " + op.type + " timed out");
                    // The stack may still finish the abandoned request: its late callback is swallowed
                    // (consumeStale) and only then the queue continues; see next() / gattStuck().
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
                    if (d == null) {   // no CCCD: nothing more to write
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

        /** write one packet; payloads larger than MTU-3 are split regardless of write type */
        boolean writePacket(Op op) {
            byte[] chunk = op.data;
            int max = Math.max(20, mtu - 3);
            // the ATT_MTU-3 payload ceiling applies to BOTH write types at the GATT layer, not just
            // "no response" - onCharacteristicWrite()'s remaining > 0 continuation below already
            // drives this loop generically regardless of writeType, so fragmenting here for
            // WRITE_TYPE_DEFAULT too (writeValueWithResponse()) is all that was missing.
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
                // same cross-check as onCharacteristicRead/onCharacteristicWrite (op.ch == c): without
                // it, a descriptor-write callback for a DIFFERENT characteristic's CCCD than the one
                // actually queued (a stale/crossed callback) could be misread as finishing the
                // current NOTIFY_ON/OFF op.
                if (op == null || op.ch != d.getCharacteristic() || (op.type != Op.NOTIFY_ON && op.type != Op.NOTIFY_OFF)) return;
                finish(op, status == BluetoothGatt.GATT_SUCCESS, null, "Descriptor write failed (status " + status + ")");
            });
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            // an already-closed Conn's gatt is nulled out by closeGatt(); Android can still deliver a
            // callback it had already queued before close() ran, and nothing else here checked for
            // that - letting a stale notify fire into whatever page the WebView now shows (after a
            // navigation that otherwise does close() every open Conn - see MainActivity.onPageStarted)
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

    private void connect(int id, String address) {
        if (adapter == null || !adapter.isEnabled()) {
            reject(id, "NetworkError", t("蓝牙未开启", "Bluetooth is off."));
            return;
        }
        if (!act.hasBlePermissions()) {
            // e.g. MIUI revoked it after an update: ask again instead of failing for good
            act.ensureBlePermissions(granted -> {
                if (granted) connect(id, address);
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
        conns.remove(address);   // failConnect() above already removes itself; harmless if already gone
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

    /** args: [device, svcUuid, svcInst, chrUuid, chrInst, (b64, mode)] */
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
            // same as Chrome on Android: deprecated writeValue() keeps Android's default write type,
            // which is "no response" whenever the characteristic supports it
            else op.writeType = (p & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                        ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        }
        if (type == Op.WRITE && logData) BleLog.i(">> " + data.length + "B " + BleLog.hex(data, 24));
        else if (type == Op.NOTIFY_ON) BleLog.i("notify on " + ch.getUuid().toString().substring(4, 8));
        c.enqueue(op);
    }

    /** drops everything that belongs to the current page: chooser, scan, GATT connections, queued ops */
    void close() {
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
