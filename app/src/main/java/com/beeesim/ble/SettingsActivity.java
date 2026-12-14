package com.beeesim.ble;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.window.OnBackInvokedDispatcher;

import java.io.IOException;

/** App settings (theme, source versions, plugins, Bluetooth log …) rendered from assets/shell/. */
public class SettingsActivity extends Activity {
    static final String HOST = "app.beesim.local";
    private WebView web;
    private FrameLayout root;
    private ShellBridge shell;
    private volatile String currentHost = HOST;

    /** the BeeShell interface only answers our own settings page (it is exposed to every frame) */
    boolean isTrustedPage() { return HOST.equals(currentHost); }

    /** host of an https url, or null (http / other schemes are never trusted) */
    private static String trustedHost(String url) {
        Uri u = Uri.parse(url);
        return "https".equalsIgnoreCase(u.getScheme()) ? u.getHost() : null;
    }

    /** opens an http(s) link in another app; never an explicit component (same hardening as MainActivity) */
    void openExternal(Uri u) {
        String scheme = u == null || u.getScheme() == null ? "" : u.getScheme().toLowerCase(java.util.Locale.ROOT);
        if (!scheme.equals("https") && !scheme.equals("http")) return;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, u).addCategory(Intent.CATEGORY_BROWSABLE);
            startActivity(i);
        } catch (Exception ignored) { }
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);   // debugging / log switches: App.init
        root = new FrameLayout(this);
        web = new WebView(this);
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        else root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top, bottom, left, right;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets sb = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                Insets ime = insets.getInsets(WindowInsets.Type.ime());
                top = sb.top; left = sb.left; right = sb.right; bottom = Math.max(sb.bottom, ime.bottom);
            } else {
                top = insets.getSystemWindowInsetTop(); left = insets.getSystemWindowInsetLeft();
                right = insets.getSystemWindowInsetRight(); bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(left, top, right, bottom);
            return Build.VERSION.SDK_INT >= 30 ? WindowInsets.CONSUMED : insets.consumeSystemWindowInsets();
        });
        applyTheme();

        WebSettings s = web.getSettings();
        web.setBackgroundColor(0x00000000);
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setTextZoom(100);
        shell = new ShellBridge(this, web);
        web.addJavascriptInterface(shell, "BeeShell");
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onConsoleMessage(ConsoleMessage m) {
                if (BleLog.mirror) android.util.Log.d("BeeShell", m.message() + " (" + m.sourceId() + ":" + m.lineNumber() + ")");
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest r) {
                Uri u = r.getUrl();
                // returning null here would fall through to the real network for this request -
                // shouldOverrideUrlLoading below only ever sees top-level navigations, not a
                // sub-resource load (img/script/css/fetch/XHR, or an iframe's own first request).
                // This page's own assets never reference any host but our own (checked: no fetch()/
                // XHR, no non-HOST URL besides the one inert, never-loaded-in-WebView string opened
                // via B.openUrl() in the system browser) - so denying every other host here turns
                // "this WebView never reaches the real network" into something the code enforces,
                // not just something the current asset content happens to never trigger.
                if (!HOST.equals(u.getHost())) return LocalAssetServer.notFound();
                if (!"GET".equalsIgnoreCase(r.getMethod())) return LocalAssetServer.notFound();   // never the network either
                String path = u.getPath() == null || u.getPath().equals("/") ? "/settings.html" : u.getPath();
                String asset = "shell" + path;
                try {
                    // our own host: never fall through to the network (".local" would even go to mDNS)
                    if (!VersionManager.get(SettingsActivity.this).assetExists(asset)) return LocalAssetServer.notFound();
                    return LocalAssetServer.response(asset, getAssets().open(asset), false);
                } catch (IOException e) {
                    return LocalAssetServer.notFound();   // our own host: never fall through to the network on a read failure either
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest r) {
                if (HOST.equals(r.getUrl().getHost())) return false;
                openExternal(r.getUrl());
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                currentHost = trustedHost(url);
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                currentHost = trustedHost(url);
            }
        });
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
        // the intent may come from a launcher shortcut (or, in debug builds where this activity is
        // exported for the test suite, from adb / other apps): only accept the known deep links
        String page = getIntent().getStringExtra("page");
        if (page != null && !page.matches("log|versions|plugins")) page = null;
        web.loadUrl("https://" + HOST + "/settings.html?theme=" + PluginManager.get(this).theme() + (page != null ? "#" + page : ""));
    }

    /** colors for the window behind the page + light/dark system bar icons */
    void applyTheme() {
        runOnUiThread(() -> {
            String t = PluginManager.get(this).theme();
            App.rememberSplash(this, t);   // a shortcut can cold-start straight into Settings
            int bg = "oled".equals(t) ? 0xFF000000 : "dark".equals(t) ? 0xFF141416 : 0xFFF2F3F7;
            root.setBackgroundColor(bg);
            if (web != null) web.setBackgroundColor(bg);
            boolean light = "light".equals(t);
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController c = getWindow().getInsetsController();
                if (c != null) {
                    int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    c.setSystemBarsAppearance(light ? mask : 0, mask);
                }
            } else {
                int f = root.getSystemUiVisibility();
                int lightFlags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | (Build.VERSION.SDK_INT >= 26 ? View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
                root.setSystemUiVisibility(light ? f | lightFlags : f & ~lightFlags);
            }
        });
    }

    /** system dark mode switched: re-theme in place instead of recreating (keeps the current page) */
    @Override
    public void onConfigurationChanged(android.content.res.Configuration cfg) {
        super.onConfigurationChanged(cfg);
        applyTheme();
        if (web != null) web.evaluateJavascript("window.shell&&shell.refresh&&shell.refresh()", null);
    }

    private void handleBack() {
        web.evaluateJavascript("window.shell&&shell.back&&shell.back()", r -> {
            if (!"true".equals(r)) finish();
        });
    }

    /** Android 12 and below; 13+ uses the OnBackInvokedCallback registered in onCreate. */
    @SuppressLint("GestureBackNavigation")
    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() { handleBack(); }

    @Override
    public void finish() {
        // opened from the launcher shortcut: return to the app instead of leaving it
        if (isTaskRoot()) {
            startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
        super.finish();
    }

    @Override
    protected void onDestroy() {
        if (shell != null) shell.detach();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
