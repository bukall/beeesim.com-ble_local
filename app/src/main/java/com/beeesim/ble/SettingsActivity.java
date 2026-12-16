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

/** App 设置（主题、源码版本、插件、蓝牙日志 …），由 assets/shell/ 渲染。 */
public class SettingsActivity extends Activity {
    static final String HOST = "app.beesim.local";
    private WebView web;
    private FrameLayout root;
    private ShellBridge shell;
    private volatile String currentHost = HOST;

    /** BeeShell 接口只应答我们自己的设置页（它对每个 frame 都可见） */
    boolean isTrustedPage() { return HOST.equals(currentHost); }

    /** https url 的 host，否则返回 null（http / 其他 scheme 一律不信任） */
    private static String trustedHost(String url) {
        Uri u = Uri.parse(url);
        return "https".equalsIgnoreCase(u.getScheme()) ? u.getHost() : null;
    }

    /** 在其他 App 中打开 http(s) 链接；从不指定显式组件（与 MainActivity 相同的加固） */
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
        super.onCreate(b);   // 调试 / 日志开关：见 App.init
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
                // 这里返回 null 会让这个请求落到真实网络上 -
                // 下面的 shouldOverrideUrlLoading 只会看到顶层导航，看不到子资源加载
                // （img/script/css/fetch/XHR，或 iframe 自己的首个请求）。
                // 本页自己的资源除了我们自己的 host 外不引用任何 host（已核对：没有 fetch()/
                // XHR，除了那个惰性的、从不在 WebView 中加载、而是通过 B.openUrl() 在系统浏览器中
                // 打开的字符串外，没有非 HOST 的 URL）- 所以在这里拒绝其他所有 host，就把
                // “这个 WebView 永远不访问真实网络”变成了由代码强制保证的事，
                // 而不只是当前资源内容恰好从不触发。
                if (!HOST.equals(u.getHost())) return LocalAssetServer.notFound();
                if (!"GET".equalsIgnoreCase(r.getMethod())) return LocalAssetServer.notFound();   // 同样绝不走网络
                String path = u.getPath() == null || u.getPath().equals("/") ? "/settings.html" : u.getPath();
                String asset = "shell" + path;
                try {
                    // 我们自己的 host：绝不落到网络上（".local" 甚至会走 mDNS）
                    if (!VersionManager.get(SettingsActivity.this).assetExists(asset)) return LocalAssetServer.notFound();
                    return LocalAssetServer.response(asset, getAssets().open(asset), false);
                } catch (IOException e) {
                    return LocalAssetServer.notFound();   // 我们自己的 host：读取失败时也绝不落到网络上
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest r) {
                if (HOST.equals(r.getUrl().getHost())) return false;
                // 子框架不能把用户带到其他 App（与 MainActivity 的规则一致）
                if (!r.isForMainFrame()) return true;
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

            @Override
            @SuppressLint("NewApi")   // 系统只在 API 26+ 调用它，那里才有 RenderProcessGoneDetail
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                // 同一个 App 的 WebView 共用渲染进程：返回 false（默认）会让系统杀掉整个 App 进程，
                // 主界面自己的恢复逻辑也就没用了。与 MainActivity 同样处理：移除并销毁失效的 WebView、
                // 字段置空，然后关闭设置页（主界面会在自己的 onRenderProcessGone 里重建它的 WebView）。
                android.util.Log.e("BeeShell", "WebView renderer gone (" + (detail != null && detail.didCrash() ? "crash" : "killed by the system") + ")");
                if (shell != null) shell.detach();
                if (view != null) {
                    android.view.ViewParent p = view.getParent();
                    if (p instanceof android.view.ViewGroup) ((android.view.ViewGroup) p).removeView(view);
                    view.destroy();
                }
                web = null;
                finish();
                return true;
            }
        });
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
        // intent 可能来自启动器快捷方式（或者在 debug 构建里——那里本 activity 为测试套件而 export——
        // 来自 adb / 其他 App）：只接受已知的深层链接
        String page = getIntent().getStringExtra("page");
        if (page != null && !page.matches("log|versions|plugins")) page = null;
        web.loadUrl("https://" + HOST + "/settings.html?theme=" + PluginManager.get(this).theme() + (page != null ? "#" + page : ""));
    }

    /** 页面背后窗口的颜色 + 系统栏图标的浅色/深色 */
    void applyTheme() {
        runOnUiThread(() -> {
            String t = PluginManager.get(this).theme();
            App.rememberSplash(this, t);   // 快捷方式可以冷启动直接进入设置页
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

    /** 系统深色模式切换：原地重新应用主题，而不是重建（保留当前页面） */
    @Override
    public void onConfigurationChanged(android.content.res.Configuration cfg) {
        super.onConfigurationChanged(cfg);
        applyTheme();
        if (web != null) web.evaluateJavascript("window.shell&&shell.refresh&&shell.refresh()", null);
    }

    private void handleBack() {
        if (web == null) { finish(); return; }   // 渲染进程已丢失（见 onRenderProcessGone）
        web.evaluateJavascript("window.shell&&shell.back&&shell.back()", r -> {
            if (!"true".equals(r)) finish();
        });
    }

    /** Android 12 及以下；13+ 使用在 onCreate 中注册的 OnBackInvokedCallback。 */
    @SuppressLint("GestureBackNavigation")
    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() { handleBack(); }

    @Override
    public void finish() {
        // 从启动器快捷方式打开：返回 App，而不是离开它
        if (isTaskRoot()) {
            startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
        super.finish();
    }

    @Override
    protected void onPause() {
        ExtPrefs.flushAll();   // 见 ExtPrefs.flushAll：在这里改的设置必须能在进程被杀后保留
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (shell != null) shell.detach();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
