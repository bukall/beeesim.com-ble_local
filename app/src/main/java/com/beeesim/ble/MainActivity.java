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
 * Offline BeeSIM BLE app: a Chromium WebView (Android System WebView) that loads the
 * mirrored https://beeesim.com/ble/ from APK assets, plus a native Web Bluetooth bridge.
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
    // origin of the document currently shown: the native bridge only answers https://beeesim.com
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
        // log / debugging switches: App.init (Application.onCreate)
        // before anything reads the active version (window theme, asset server)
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
        // nothing this app serves or links to is a content:// URI (file picker results go through
        // MediaStore/ContentResolver in Java, never loaded back into the WebView); disabling this
        // shrinks the attack surface with no loss of functionality.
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
        // Bluetooth switched on/off -> navigator.bluetooth 'availabilitychanged'
        android.content.IntentFilter f = new android.content.IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        // protected system broadcast, sent by the Bluetooth process (another uid): must be EXPORTED
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(btState, f, Context.RECEIVER_EXPORTED);
        else registerReceiver(btState, f);

        if (savedInstanceState == null || webView.restoreState(savedInstanceState) == null) {
            webView.loadUrl(START_URL);
        }
    }

    // ------------------------------------------------------------------ layout / edge-to-edge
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

    // ------------------------------------------------------------------ back navigation
    private void handleBack() {
        if (webView == null) { finish(); return; }
        // overlays rendered by plugins (device chooser, menus) close first
        webView.evaluateJavascript("(window.BeeApp&&BeeApp.handleBack&&BeeApp.handleBack())?1:0", r -> {
            if ("1".equals(r)) return;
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

    // ------------------------------------------------------------------ helpers used by the bridge / plugins
    VersionManager.Version currentVersion() { return server == null ? null : server.version(); }

    boolean isDarkTheme() { return !"light".equals(PluginManager.get(this).theme(currentVersion())); }

    void toast(String msg) { runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()); }

    void haptic() {
        runOnUiThread(() -> webView.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP));
    }

    void openSettings() {
        runOnUiThread(() -> startActivity(new Intent(this, SettingsActivity.class)));
    }

    /** window background behind the WebView, avoids white flashes in dark themes */
    void applyWindowTheme() {
        // theme of the version this page is running (Settings may have switched the active one already)
        String t = PluginManager.get(this).theme(server != null ? currentVersion() : VersionManager.get(this).active());
        int bg = "oled".equals(t) ? Color.BLACK : "dark".equals(t) ? 0xFF141416 : Color.WHITE;
        getWindow().getDecorView().setBackgroundColor(bg);
        App.rememberSplash(this, t);   // next cold start: splash in the same brightness (Android 13+)
        if (webView != null) webView.setBackgroundColor(bg);
        if (!"light".equals(t)) {
            statusBg.setBackgroundColor(bg);
            navBg.setBackgroundColor(bg);
            setBarIcons(false, false);
        } else {
            // back to light (e.g. dark-mode plugin switched off): undo the dark navigation bar; the
            // status bar follows the page's theme-color, which the page pushes again when it loads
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
            // status and nav are applied independently: an invalid value for one must not block the other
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
            // debug builds: what was applied (the test suite checks this; phones with gesture navigation
            // and no bottom inset show no navigation bar area, so it cannot be checked on screen)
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

    /** Android 12 and below. On 13+ (incl. 16's predictive back gesture) the OnBackInvokedCallback
     *  registered in onCreate handles back (enableOnBackInvokedCallback="true"), not this method. */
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
                return false;   // stay inside the app
            }
            if (!request.isForMainFrame()) {
                // a sub-frame (iframe) may not take the user to another app (payment/map iframes
                // embed third-party content we don't want silently launching intents); but ordinary
                // http(s) navigation WITHIN that frame (the site has none today, but may add one -
                // e.g. a payment/map embed) is not a cross-app jump and should be allowed to load
                // normally inside the iframe rather than being silently dropped. Logged either way
                // so a future iframe addition does not look like it "just does nothing" with no trace.
                boolean webScheme = scheme.equals("https") || scheme.equals("http");
                if (!webScheme) Log.w(TAG, "blocked non-web navigation from a sub-frame: " + u);
                return !webScheme;
            }
            // only a tap of the user opens another app directly; script navigations and server
            // redirects (which may follow a script navigation) ask first
            if (request.hasGesture() && !request.isRedirect()) openExternal(u);
            else confirmExternal(u);
            return true;
        }

        @Override
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
            trustedPage = isTrustedUrl(url);
            // a new document (reload, language switch, version switch...): like Chrome, drop the GATT
            // connections, scans and pending operations of the previous page
            if (ble != null) ble.close();
            keepScreenOn(false);   // wake locks of the previous page end with it
        }

        @Override
        public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
            trustedPage = isTrustedUrl(url);
        }

        @Override
        @SuppressLint("NewApi")   // the system only calls this on API 26+, where RenderProcessGoneDetail exists (no AndroidX for @RequiresApi)
        public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
            boolean crashed = detail != null && detail.didCrash();
            long now = android.os.SystemClock.elapsedRealtime();
            Log.e(TAG, "WebView renderer gone (" + (crashed ? "crash" : "killed by the system") + ")");
            // Android's own guidance for this callback: remove the dead WebView from the view
            // hierarchy and destroy it before doing anything else with the Activity. recreate()
            // below rebuilds a fresh WebView via onCreate, but the one that just lost its renderer
            // must not stay attached/interacted with in the meantime.
            if (view != null) {
                // the bridge's own `web` field points at this WebView too: stop it first, so a
                // js() callback already queued cannot reach the destroyed instance in the few ms
                // before recreate() runs onDestroy() (shutdown() is idempotent, onDestroy calls it again)
                if (ble != null) ble.shutdown();
                android.view.ViewParent parent = view.getParent();
                if (parent instanceof ViewGroup) ((ViewGroup) parent).removeView(view);
                view.destroy();
            }
            // the Activity instance (and its lifecycle callbacks) survives until recreate() finishes
            // tearing it down; null the field so onSaveInstanceState/onPause/onDestroy below do not
            // call any method on this now-destroyed WebView (that is undefined behavior per the SDK).
            webView = null;
            if (now - lastRendererGone < 15_000) {
                // gone again right after a restart (crashed or killed): stop the loop instead of
                // recreating forever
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
                Uri origin = request.getOrigin();   // the SDK documents this as never null, but an OEM WebView build is not a contract we control
                if (origin == null || !LocalAssetServer.isAppHost(origin.getHost())) {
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
                    // only one system dialog at a time: an older pending request is answered (denied)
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
            // page console can contain tokens / ICCIDs: mirrored to logcat in debug builds only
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
            Intent i = "intent".equals(u.getScheme())
                    ? Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME)
                    : new Intent(Intent.ACTION_VIEW, u);
            // standard intent:// hardening: a web link must never target an explicit (possibly
            // non-exported) component of this or another app, nor smuggle one in via a selector
            i.addCategory(Intent.CATEGORY_BROWSABLE);
            i.setComponent(null);
            i.setSelector(null);
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, t("无法打开链接：", "Cannot open link: ") + u, Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------------ downloads
    private void onDownload(String url, String disposition, String mime) {
        String name = URLUtil.guessFileName(url, disposition, mime);
        if (url.startsWith("blob:") || url.startsWith("data:")) {
            webView.evaluateJavascript("window.__beeBLE&&window.__beeBLE.saveUrl("
                    + org.json.JSONObject.quote(url) + "," + org.json.JSONObject.quote(name) + ")", null);
        } else {
            // same "ask before leaving the app" policy as shouldOverrideUrlLoading's non-gesture case
            confirmExternal(Uri.parse(url));
        }
    }

    /** Saves base64 content to Download/BeeSIM, returns a human readable location. */
    String saveFile(String name, String mime, String b64) throws Exception {
        byte[] data = Base64.decode(b64, Base64.DEFAULT);
        String safe = (name == null ? "" : name).replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim();
        if (safe.replace(".", "").isEmpty()) safe = "download";   // empty / "." / ".." names
        String where;
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, safe);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, mime == null || mime.isEmpty() ? "application/octet-stream" : mime);
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/BeeSIM");
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1);   // hidden from other apps until complete
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new IllegalStateException("MediaStore insert failed");
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os == null) throw new java.io.IOException("cannot open " + uri);
                os.write(data);
            } catch (Exception e) {
                try { getContentResolver().delete(uri, null, null); } catch (Exception ignored) { }   // no empty leftovers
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
            // Android 9 and below: app folder (no storage permission needed); the message names it
            File base = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (base == null) base = new File(getFilesDir(), "Download");   // external storage unavailable right now
            File dir = new File(base, "BeeSIM");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File f = uniqueFile(dir, safe);   // MediaStore (Android 10+) dedupes names on its own; this path must do it too
            try (FileOutputStream os = new FileOutputStream(f)) { os.write(data); }
            where = f.getAbsolutePath();
        }
        final String msg = (Build.VERSION.SDK_INT >= 29 ? t("已保存：", "Saved: ") : t("已保存到 App 目录：", "Saved to the app folder: ")) + where;
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
        return where;
    }

    /** "name (1).ext", "name (2).ext", ... - same disambiguation MediaStore itself does on Android 10+ */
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

    // ------------------------------------------------------------------ Bluetooth permissions / state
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
        // a request whose result never came back (activity recreated meanwhile) must not block forever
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

    /** Android <= 11 only returns BLE scan results while Location is switched on. */
    boolean ensureLocationForScan() {
        if (Build.VERSION.SDK_INT >= 31) return true;
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        boolean on;
        if (lm == null) on = true;
        else if (Build.VERSION.SDK_INT >= 28) on = lm.isLocationEnabled();
        else on = lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        if (!on) {
            new AlertDialog.Builder(this)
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

    // ------------------------------------------------------------------ results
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

    // ------------------------------------------------------------------ lifecycle
    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) webView.saveState(outState);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView == null) return;   // torn down by onRenderProcessGone(); recreate() is already under way
        webView.onResume();
        if (prefs.getBoolean("clear_main_webview_cache", false)) {
            // "clear web data" in Settings runs in a different WebView (ShellBridge there has no
            // reference to this one): it sets this flag instead so the main page's own HTTP/JS
            // cache is actually wiped too, not just the settings page's.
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
            if (ble != null) ble.close();          // source/plugins changed: start from a clean page
            if (!before.equals(after)) webView.loadUrl(START_URL);
            else webView.reload();
        }
    }

    @Override
    protected void onPause() {
        if (webView != null) webView.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(btState); } catch (Exception ignored) { }
        // answers below go to a page that is being destroyed: the bridge drops them (no destroyed-WebView calls)
        if (ble != null) ble.shutdown();
        // pending web requests can no longer be answered by this activity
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
