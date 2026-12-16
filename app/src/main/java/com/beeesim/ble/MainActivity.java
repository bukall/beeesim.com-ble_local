package com.beeesim.ble;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.ActivityNotFoundException;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.PermissionRequest;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 离线版 BeeSIM BLE App：一个 Chromium WebView（Android System WebView），从 APK assets 加载
 * 镜像的 https://beeesim.com/ble/，外加一个原生 Web Bluetooth 桥接。
 */
public class MainActivity extends Activity {
    private static final String TAG = "BeeSIM";
    static final String START_URL = "https://beeesim.com/ble/";

    private static final int REQ_FILE = 1001;
    private static final int REQ_CAMERA = 1002;
    private static final int REQ_BLE = 1003;
    private static final int REQ_BT_ENABLE = 1004;

    interface BoolCallback { void done(boolean ok); }

    private WebView webView;
    private View statusBg, navBg;
    private LocalAssetServer server;
    private BleBridge ble;
    // 当前显示文档的来源：原生桥接只应答 https://beeesim.com
    private volatile boolean trustedPage = true;
    private long lastBack;
    private static long lastRendererGone;
    private SharedPreferences prefs;

    private ValueCallback<Uri[]> fileCallback;
    private PermissionRequest pendingWebPermission;
    private final List<BoolCallback> blePermCallbacks = new ArrayList<>();
    private final List<BoolCallback> btEnableCallbacks = new ArrayList<>();
    private final boolean zh = Locale.getDefault().getLanguage().startsWith("zh");

    private final android.content.BroadcastReceiver btState = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            int s = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
            if (ble == null || (s != BluetoothAdapter.STATE_ON && s != BluetoothAdapter.STATE_OFF)) return;
            try { ble.event("availability", new org.json.JSONObject().put("value", s == BluetoothAdapter.STATE_ON)); }
            catch (Exception ignored) { }
        }
    };

    private String t(String zhText, String en) { return zh ? zhText : en; }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = ExtPrefs.get(this, "app");
        prefs.edit().putBoolean("dirty", false).apply();
        // 日志 / 调试开关：见 App.init（Application.onCreate）
        // 在任何地方读取当前版本之前执行（窗口主题、asset server）
        String adopted = VersionManager.get(this).adoptNewBundled();
        if (adopted != null) Toast.makeText(this, adopted, Toast.LENGTH_LONG).show();
        buildLayout();
        applyWindowTheme();

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        // 本 App 提供或链接的内容都不是 content:// URI（文件选择器的结果在 Java 里经由
        // MediaStore/ContentResolver 处理，从不再加载回 WebView）；关闭它可以
        // 缩小攻击面，且不损失任何功能。
        s.setAllowContentAccess(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setTextZoom(100);
        s.setSupportZoom(false);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setSupportMultipleWindows(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        String ver;
        try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { ver = "1"; }
        s.setUserAgentString(s.getUserAgentString() + " BeeSIM-Android/" + ver);

        server = new LocalAssetServer(this);
        ble = new BleBridge(this, webView);
        webView.addJavascriptInterface(ble, "BeeBLE");
        webView.setWebViewClient(new Client());
        webView.setWebChromeClient(new Chrome());
        webView.setDownloadListener((url, ua, disposition, mime, len) -> onDownload(url, disposition, mime));

        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
        // 蓝牙开/关 -> navigator.bluetooth 'availabilitychanged'
        android.content.IntentFilter f = new android.content.IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        // 受保护的系统广播，由蓝牙进程（另一个 uid）发送：必须为 EXPORTED
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(btState, f, Context.RECEIVER_EXPORTED);
        else registerReceiver(btState, f);

        if (savedInstanceState == null || webView.restoreState(savedInstanceState) == null) {
            webView.loadUrl(START_URL);
        }
    }

    // ------------------------------------------------------------------ 布局 / edge-to-edge
    private void buildLayout() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        statusBg = new View(this);
        statusBg.setBackgroundColor(Color.parseColor("#51a2ff"));
        webView = new WebView(this);
        navBg = new View(this);
        navBg.setBackgroundColor(Color.WHITE);
        root.addView(statusBg, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0));
        root.addView(webView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(navBg, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0));
        setContentView(root);

        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (Build.VERSION.SDK_INT >= 26) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            root.setSystemUiVisibility(flags);
        }
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top, bottom, left, right;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets sb = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                Insets ime = insets.getInsets(WindowInsets.Type.ime());
                top = sb.top; left = sb.left; right = sb.right;
                bottom = Math.max(sb.bottom, ime.bottom);
            } else {
                top = insets.getSystemWindowInsetTop();
                left = insets.getSystemWindowInsetLeft();
                right = insets.getSystemWindowInsetRight();
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(left, 0, right, 0);
            setHeight(statusBg, top);
            setHeight(navBg, bottom);
            return Build.VERSION.SDK_INT >= 30 ? WindowInsets.CONSUMED : insets.consumeSystemWindowInsets();
        });
    }

    private static void setHeight(View v, int h) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp.height != h) {
            lp.height = h;
            v.setLayoutParams(lp);
        }
    }

    void setThemeColor(String color) {
        runOnUiThread(() -> {
            try {
                int c = Color.parseColor(color.trim());
                statusBg.setBackgroundColor(c);
                setBarIcons(isLight(c), null);
            } catch (Exception ignored) { }
        });
    }

    void keepScreenOn(boolean on) {
        runOnUiThread(() -> {
            if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
    }

    boolean isTrustedPage() { return trustedPage; }

    private static boolean isTrustedUrl(String url) {
        Uri u = Uri.parse(url);
        return "https".equalsIgnoreCase(u.getScheme()) && LocalAssetServer.isAppHost(u.getHost());
    }

    /** 权限请求的来源：必须是 https 且是本站的页面（不是只有 host 对得上） */
    private static boolean isTrustedOrigin(Uri u) {
        if (u == null || !"https".equalsIgnoreCase(u.getScheme()) || !LocalAssetServer.isAppHost(u.getHost())) return false;
        String path = u.getPath();
        return path == null || path.isEmpty() || path.equals("/") || path.equals("/ble") || path.startsWith("/ble/");
    }

    // ------------------------------------------------------------------ 返回导航
    private void handleBack() {
        if (webView == null) { finish(); return; }
        // 插件渲染的浮层（设备选择框、菜单）先关闭
        webView.evaluateJavascript("(window.BeeApp&&BeeApp.handleBack&&BeeApp.handleBack())?1:0", r -> {
            if ("1".equals(r)) return;
            // 异步回调：期间渲染进程可能已经丢失（webView 已置空）
            if (webView == null) return;
            if (webView.canGoBack()) { webView.goBack(); return; }
            long now = System.currentTimeMillis();
            if (prefs.getBoolean("exit_confirm", true) && now - lastBack > 2000) {
                lastBack = now;
                toast(t("再按一次退出", "Press back again to exit"));
                return;
            }
            finish();
        });
    }

    // ------------------------------------------------------------------ 供桥接 / 插件使用的辅助方法
    VersionManager.Version currentVersion() { return server == null ? null : server.version(); }

    boolean isDarkTheme() { return !"light".equals(PluginManager.get(this).theme(currentVersion())); }

    void toast(String msg) { runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()); }

    void haptic() {
        runOnUiThread(() -> {
            WebView w = webView;   // onRenderProcessGone() -> recreate() 进行期间为 null
            if (w != null) w.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
        });
    }

    void openSettings() {
        runOnUiThread(() -> startActivity(new Intent(this, SettingsActivity.class)));
    }

    /** WebView 背后的窗口背景，避免深色主题下的白闪 */
    void applyWindowTheme() {
        // 取本页正在运行的版本的主题（设置页可能已经切换了当前版本）
        String t = PluginManager.get(this).theme(server != null ? currentVersion() : VersionManager.get(this).active());
        int bg = "oled".equals(t) ? Color.BLACK : "dark".equals(t) ? 0xFF141416 : Color.WHITE;
        getWindow().getDecorView().setBackgroundColor(bg);
        App.rememberSplash(this, t);   // 下次冷启动：启动画面用相同的明暗（Android 13+）
        if (webView != null) webView.setBackgroundColor(bg);
        if (!"light".equals(t)) {
            statusBg.setBackgroundColor(bg);
            navBg.setBackgroundColor(bg);
            setBarIcons(false, false);
        } else {
            // 回到浅色（例如关闭了深色模式插件）：撤销深色导航栏；状态栏
            // 跟随页面的 theme-color，页面加载时会再次推送它
            navBg.setBackgroundColor(Color.WHITE);
            setBarIcons(null, true);
        }
    }

    void onThemeMaybeChanged() { runOnUiThread(this::applyWindowTheme); }

    private static boolean isLight(int c) {
        double l = (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)) / 255.0;
        return l > 0.72;
    }

    private Boolean lightStatus, lightNav;

    private void setBarIcons(Boolean status, Boolean nav) {
        if (status != null) lightStatus = status;
        if (nav != null) lightNav = nav;
        boolean ls = lightStatus != null && lightStatus, ln = lightNav == null || lightNav;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c == null) return;
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            int v = (ls ? WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS : 0) | (ln ? WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS : 0);
            c.setSystemBarsAppearance(v, mask);
        } else {
            View d = getWindow().getDecorView();
            int f = d.getSystemUiVisibility() & ~(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | (Build.VERSION.SDK_INT >= 26 ? View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0));
            if (ls) f |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (ln && Build.VERSION.SDK_INT >= 26) f |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            d.setSystemUiVisibility(f);
        }
    }

    void setSystemBars(String status, String nav) {
        runOnUiThread(() -> {
            // status 与 nav 各自独立应用：其中一个值无效不能妨碍另一个
            try {
                if (status != null && !status.isEmpty()) {
                    int c = Color.parseColor(status.trim());
                    statusBg.setBackgroundColor(c);
                    setBarIcons(isLight(c), null);
                }
            } catch (Exception e) { Log.w(TAG, "bad status bar color " + status); }
            try {
                if (nav != null && !nav.isEmpty()) {
                    int c = Color.parseColor(nav.trim());
                    navBg.setBackgroundColor(c);
                    setBarIcons(null, isLight(c));
                }
            } catch (Exception e) { Log.w(TAG, "bad navigation bar color " + nav); }
            // debug 构建：记录实际应用的值（测试套件会检查它；使用手势导航且底部 inset 为 0 的手机
            // 没有导航栏区域，因此无法在屏幕上检查）
            if (BleLog.mirror) Log.d(TAG, "system bars status=" + status + " nav=" + nav);
        });
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration cfg) {
        super.onConfigurationChanged(cfg);
        boolean night = (cfg.uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        if (ble != null) {
            try { ble.event("systemTheme", new org.json.JSONObject().put("dark", night)); } catch (Exception ignored) { }
        }
        applyWindowTheme();
    }

    /** Android 12 及以下。在 13+（包括 16 的预测性返回手势）上由 onCreate 中注册的
     *  OnBackInvokedCallback 处理返回（enableOnBackInvokedCallback="true"），而不是这个方法。 */
    @SuppressLint("GestureBackNavigation")
    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() { handleBack(); }

    // ------------------------------------------------------------------ WebView clients
    private final class Client extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            WebResourceResponse r = server.handle(request);
            return r != null ? r : super.shouldInterceptRequest(view, request);
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri u = request.getUrl();
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            String path = u.getPath() == null ? "" : u.getPath();
            if ((scheme.equals("https") || scheme.equals("http"))
                    && LocalAssetServer.isAppHost(u.getHost())
                    && (path.equals("/ble") || path.startsWith("/ble/"))) {
                return false;   // 留在 App 内
            }
            if (!request.isForMainFrame()) {
                // 子 frame（iframe）不能把用户带到其他 App（支付/地图 iframe 会嵌入
                // 第三方内容，我们不希望它们悄悄启动 intent）；但该 frame 内部的普通
                // http(s) 导航（网站目前没有，但以后可能会加——例如支付/地图嵌入）
                // 不属于跨 App 跳转，应允许它在 iframe 内正常加载，而不是被悄悄丢弃。两种情况都会记日志，
                // 以免将来加了 iframe 后看起来“什么也没发生”且毫无痕迹。
                boolean webScheme = scheme.equals("https") || scheme.equals("http");
                if (!webScheme) Log.w(TAG, "blocked non-web navigation from a sub-frame: " + u);
                return !webScheme;
            }
            // 只有用户的点击才直接打开其他 App；脚本导航和服务器
            // 重定向（可能紧跟在脚本导航之后）都要先询问
            if (request.hasGesture() && !request.isRedirect()) openExternal(u);
            else confirmExternal(u);
            return true;
        }

        @Override
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
            trustedPage = isTrustedUrl(url);
            // 新文档（重新加载、切换语言、切换版本……）：与 Chrome 一样，丢弃上一页的 GATT 连接、扫描、
            // 待处理操作和屏幕常亮。是否真的换了文档由 BleBridge 按文档序号判断（新文档已报到时不重复清理）
            if (ble != null) ble.pageStarted(url);
            else keepScreenOn(false);
        }

        @Override
        public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
            trustedPage = isTrustedUrl(url);
        }

        @Override
        @SuppressLint("NewApi")   // 系统只在 API 26+ 调用它，那里才有 RenderProcessGoneDetail（没有 AndroidX，无法用 @RequiresApi）
        public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
            boolean crashed = detail != null && detail.didCrash();
            long now = android.os.SystemClock.elapsedRealtime();
            Log.e(TAG, "WebView renderer gone (" + (crashed ? "crash" : "killed by the system") + ")");
            // Android 官方对此回调的建议：先把失效的 WebView 从视图
            // 层级中移除并销毁，再对 Activity 做其他任何事。下面的 recreate()
            // 会通过 onCreate 重建一个新的 WebView，但刚失去渲染进程的这个
            // 在此期间不能继续挂在界面上/被操作。
            if (view != null) {
                // 桥接自己的 `web` 字段也指向这个 WebView：先停掉它，以免已排队的
                // js() 回调在 recreate() 执行 onDestroy() 之前的几毫秒内触及已销毁的实例
                // （shutdown() 是幂等的，onDestroy 会再调用一次）
                if (ble != null) ble.shutdown();
                android.view.ViewParent parent = view.getParent();
                if (parent instanceof ViewGroup) ((ViewGroup) parent).removeView(view);
                view.destroy();
            }
            // Activity 实例（及其生命周期回调）会一直存在，直到 recreate() 把它
            // 拆除完毕；把字段置空，使下面的 onSaveInstanceState/onPause/onDestroy 不会
            // 调用这个已销毁 WebView 的任何方法（按 SDK 的说法这是未定义行为）。
            webView = null;
            if (now - lastRendererGone < 15_000) {
                // 重启后马上又丢失（崩溃或被杀）：停止循环，而不是
                // 无休止地重建
                toast(t("页面连续崩溃，请重新打开 App", "The page keeps crashing, please reopen the app"));
                finish();
                return true;
            }
            lastRendererGone = now;
            recreate();
            return true;
        }
    }

    private final class Chrome extends WebChromeClient {
        @Override
        public void onPermissionRequest(PermissionRequest request) {
            runOnUiThread(() -> {
                Uri origin = request.getOrigin();   // SDK 文档说它永不为 null，但厂商定制的 WebView 不是我们能控制的契约
                if (!isTrustedOrigin(origin)) {
                    request.deny();
                    return;
                }
                boolean wantsCamera = false;
                for (String r : request.getResources())
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) wantsCamera = true;
                if (!wantsCamera) {
                    request.deny();
                    return;
                }
                if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    request.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                } else {
                    // 同一时间只弹一个系统对话框：较早的待处理请求会被应答（拒绝）
                    if (pendingWebPermission != null && pendingWebPermission != request) pendingWebPermission.deny();
                    boolean asking = pendingWebPermission != null;
                    pendingWebPermission = request;
                    if (!asking) requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
                }
            });
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            if (fileCallback != null) fileCallback.onReceiveValue(null);
            fileCallback = callback;
            try {
                startActivityForResult(params.createIntent(), REQ_FILE);
            } catch (ActivityNotFoundException e) {
                fileCallback = null;
                callback.onReceiveValue(null);
                return false;
            }
            return true;
        }

        @Override
        public boolean onConsoleMessage(ConsoleMessage m) {
            // 页面 console 可能含有令牌 / ICCID：仅在 debug 构建中镜像到 logcat
            if (BleLog.mirror) Log.d(TAG, "[console] " + m.message() + " (" + m.sourceId() + ":" + m.lineNumber() + ")");
            return true;
        }
    }

    private void confirmExternal(Uri u) {
        runOnUiThread(() -> new AlertDialog.Builder(this)
                .setTitle(t("打开外部链接？", "Open external link?"))
                .setMessage(u.toString())
                .setPositiveButton(t("打开", "Open"), (d, w) -> openExternal(u))
                .setNegativeButton(t("取消", "Cancel"), null)
                .show());
    }

    private void openExternal(Uri u) {
        try {
            String scheme = u == null || u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            Intent i;
            if ("intent".equals(scheme)) {
                // 网页的 intent:// 链接：只接受其中承载的 http(s) 链接本身，重新构造一个干净的
                // ACTION_VIEW Intent（丢弃 action/extras/flags/categories/selector），
                // 不能借隐式 Intent 拉起其他 App 的任意组件或夹带参数
                Intent parsed = Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME);
                Uri data = parsed.getData();
                if (!Intent.ACTION_VIEW.equals(parsed.getAction()) || data == null) {
                    Toast.makeText(this, t("无法打开链接：", "Cannot open link: ") + u, Toast.LENGTH_SHORT).show();
                    return;
                }
                String ds = data.getScheme() == null ? "" : data.getScheme().toLowerCase(Locale.ROOT);
                if (!"https".equals(ds) && !"http".equals(ds)) {
                    Toast.makeText(this, t("无法打开链接：", "Cannot open link: ") + u, Toast.LENGTH_SHORT).show();
                    return;
                }
                i = new Intent(Intent.ACTION_VIEW, data);
            } else if ("https".equals(scheme) || "http".equals(scheme)) {
                i = new Intent(Intent.ACTION_VIEW, u);
            } else {
                // 只允许网页链接（http/https）；tel:/mailto:/自定义 scheme 等一律不启动
                Toast.makeText(this, t("无法打开链接：", "Cannot open link: ") + u, Toast.LENGTH_SHORT).show();
                return;
            }
            i.addCategory(Intent.CATEGORY_BROWSABLE);
            i.setComponent(null);
            i.setSelector(null);
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, t("无法打开链接：", "Cannot open link: ") + u, Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------------ 下载
    private void onDownload(String url, String disposition, String mime) {
        String name = URLUtil.guessFileName(url, disposition, mime);
        if (url.startsWith("blob:") || url.startsWith("data:")) {
            if (webView == null) return;   // 页面已拆除：没有谁可以读取 blob 了
            webView.evaluateJavascript("window.__beeBLE&&window.__beeBLE.saveUrl("
                    + org.json.JSONObject.quote(url) + "," + org.json.JSONObject.quote(name) + ")", null);
        } else {
            // 与 shouldOverrideUrlLoading 中非手势情况相同的“离开 App 前先询问”策略
            confirmExternal(Uri.parse(url));
        }
    }

    /** 把 base64 内容保存到 Download/BeeSIM，返回便于人阅读的位置。 */
    String saveFile(String name, String mime, String b64) throws Exception {
        byte[] data = Base64.decode(b64, Base64.DEFAULT);
        String safe = (name == null ? "" : name).replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim();
        if (safe.replace(".", "").isEmpty()) safe = "download";   // 空 / "." / ".." 文件名
        String where;
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, safe);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, mime == null || mime.isEmpty() ? "application/octet-stream" : mime);
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/BeeSIM");
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1);   // 写完之前对其他 App 隐藏
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new IllegalStateException("MediaStore insert failed");
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os == null) throw new java.io.IOException("cannot open " + uri);
                os.write(data);
            } catch (Exception e) {
                try { getContentResolver().delete(uri, null, null); } catch (Exception ignored) { }   // 不留下空文件
                throw e;
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            int updated = getContentResolver().update(uri, done, null, null);
            if (updated != 1) {
                try { getContentResolver().delete(uri, null, null); } catch (Exception ignored) { }
                throw new java.io.IOException("could not finalize MediaStore entry " + uri);
            }
            String actual = safe;
            try (android.database.Cursor c = getContentResolver().query(uri, new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst() && c.getString(0) != null) actual = c.getString(0);
            } catch (Exception ignored) { }
            where = "Download/BeeSIM/" + actual;
        } else {
            // Android 9 及以下：App 目录（无需存储权限）；提示消息会写明位置
            File base = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (base == null) base = new File(getFilesDir(), "Download");   // 外部存储此刻不可用
            File dir = new File(base, "BeeSIM");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File f = uniqueFile(dir, safe);   // MediaStore（Android 10+）会自己处理重名；这条路径也必须处理
            try (FileOutputStream os = new FileOutputStream(f)) { os.write(data); }
            where = f.getAbsolutePath();
        }
        final String msg = (Build.VERSION.SDK_INT >= 29 ? t("已保存：", "Saved: ") : t("已保存到 App 目录：", "Saved to the app folder: ")) + where;
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
        return where;
    }

    /** "name (1).ext"、"name (2).ext"…… - 与 Android 10+ 上 MediaStore 自身的重名区分方式相同 */
    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 10_000; i++) {
            f = new File(dir, base + " (" + i + ")" + ext);
            if (!f.exists()) return f;
        }
        return f;
    }

    // ------------------------------------------------------------------ 蓝牙权限 / 状态
    private String[] blePermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    boolean hasBlePermissions() {
        for (String p : blePermissions())
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    private long blePermAskedAt, btEnableAskedAt;

    void ensureBlePermissions(BoolCallback cb) {
        if (hasBlePermissions()) { cb.done(true); return; }
        // 结果一直没回来的请求（期间 activity 被重建）不能永远阻塞
        if (!blePermCallbacks.isEmpty() && System.currentTimeMillis() - blePermAskedAt > 60_000) finishBlePerm(false);
        blePermCallbacks.add(cb);
        if (blePermCallbacks.size() == 1) {
            blePermAskedAt = System.currentTimeMillis();
            requestPermissions(blePermissions(), REQ_BLE);
        }
    }

    private void finishBlePerm(boolean ok) {
        List<BoolCallback> l = new ArrayList<>(blePermCallbacks);
        blePermCallbacks.clear();
        for (BoolCallback c : l) c.done(ok);
    }

    @SuppressLint("MissingPermission")
    void ensureBluetoothEnabled(BoolCallback cb) {
        BluetoothManager m = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter a = m == null ? null : m.getAdapter();
        if (a == null) { cb.done(false); return; }
        if (a.isEnabled()) { cb.done(true); return; }
        if (!btEnableCallbacks.isEmpty() && System.currentTimeMillis() - btEnableAskedAt > 60_000) finishBtEnable(false);
        btEnableCallbacks.add(cb);
        if (btEnableCallbacks.size() == 1) {
            btEnableAskedAt = System.currentTimeMillis();
            try {
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT_ENABLE);
            } catch (Exception e) {
                finishBtEnable(false);
            }
        }
    }

    private void finishBtEnable(boolean ok) {
        List<BoolCallback> l = new ArrayList<>(btEnableCallbacks);
        btEnableCallbacks.clear();
        for (BoolCallback c : l) c.done(ok);
    }

    /** 为当前页面弹出的“需要开启定位”对话框；页面切换时由 BleBridge.dropPageResources 关闭 */
    private AlertDialog locationDialog;

    /** 关闭为当前页面弹出的对话框（主线程调用） */
    void dismissPageDialogs() {
        if (locationDialog != null) {
            try { locationDialog.dismiss(); } catch (Exception ignored) { }
            locationDialog = null;
        }
    }

    /** Android <= 11 只有在开启“位置信息”时才会返回 BLE 扫描结果。 */
    boolean ensureLocationForScan() {
        if (Build.VERSION.SDK_INT >= 31) return true;
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        boolean on;
        if (lm == null) on = true;
        else if (Build.VERSION.SDK_INT >= 28) on = lm.isLocationEnabled();
        else on = lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        if (!on && (locationDialog == null || !locationDialog.isShowing()) && !isFinishing()) {
            locationDialog = new AlertDialog.Builder(this)
                    .setTitle(t("需要开启定位", "Location required"))
                    .setMessage(t("Android 11 及以下系统扫描蓝牙设备需要开启“位置信息”服务。", "Android 11 and below require Location services to scan for Bluetooth devices."))
                    .setPositiveButton(t("去开启", "Open settings"), (d, w) -> {
                        try { startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)); } catch (Exception ignored) { }
                    })
                    .setNegativeButton(t("取消", "Cancel"), null)
                    .show();
        }
        return on;
    }

    // ------------------------------------------------------------------ 结果回调
    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        boolean all = grantResults.length > 0;
        for (int g : grantResults) if (g != PackageManager.PERMISSION_GRANTED) all = false;
        if (requestCode == REQ_CAMERA && pendingWebPermission != null) {
            if (all) pendingWebPermission.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
            else pendingWebPermission.deny();
            pendingWebPermission = null;
        } else if (requestCode == REQ_BLE) {
            if (!all) {
                Toast.makeText(this, t("需要“附近的设备/蓝牙”权限才能连接 BeeSIM", "Bluetooth permission is required to connect BeeSIM"), Toast.LENGTH_LONG).show();
            }
            finishBlePerm(all);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE) {
            if (fileCallback != null) {
                fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
                fileCallback = null;
            }
        } else if (requestCode == REQ_BT_ENABLE) {
            BluetoothManager m = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter a = m == null ? null : m.getAdapter();
            finishBtEnable(resultCode == RESULT_OK || (a != null && a.isEnabled()));
        }
    }

    // ------------------------------------------------------------------ 生命周期
    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) webView.saveState(outState);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView == null) return;   // 已被 onRenderProcessGone() 拆除；recreate() 正在进行
        webView.onResume();
        if (prefs.getBoolean("clear_main_webview_cache", false)) {
            // 设置页里的“清除网页数据”运行在另一个 WebView 中（那里的 ShellBridge 没有
            // 这个 WebView 的引用）：它改为设置这个标志，使主页面自己的 HTTP/JS
            // 缓存也真正被清空，而不只是设置页的缓存。
            prefs.edit().putBoolean("clear_main_webview_cache", false).apply();
            webView.clearCache(true);
        }
        if (prefs.getBoolean("dirty", false)) {
            prefs.edit().putBoolean("dirty", false).apply();
            App.init(this);
            String before = server.version() == null ? "" : server.version().id;
            server.reload();
            applyWindowTheme();
            String after = server.version() == null ? "" : server.version().id;
            if (ble != null) ble.close();          // 源码/插件变了：从一个干净的页面重新开始
            if (!before.equals(after)) webView.loadUrl(START_URL);
            else webView.reload();
        }
    }

    @Override
    protected void onPause() {
        if (webView != null) webView.onPause();
        ExtPrefs.flushAll();   // 刚应用的设置必须在进程可能被杀之前落盘
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(btState); } catch (Exception ignored) { }
        // 下面的应答发往一个正在销毁的页面：桥接会丢弃它们（不会调用已销毁的 WebView）
        if (ble != null) ble.shutdown();
        // 待处理的网页请求已无法由这个 activity 应答
        if (pendingWebPermission != null) { try { pendingWebPermission.deny(); } catch (Exception ignored) { } pendingWebPermission = null; }
        if (fileCallback != null) { fileCallback.onReceiveValue(null); fileCallback = null; }
        finishBlePerm(false);
        finishBtEnable(false);
        if (webView != null) {
            webView.stopLoading();
            webView.destroy();
        }
        super.onDestroy();
    }
}
