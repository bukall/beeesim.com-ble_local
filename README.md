# BeeSIM BLE 离线版 Android App

把 <https://beeesim.com/ble/> 完整离线打包成 Android App：打开即是该网页，网页资源内置在 APK 中，蓝牙通过原生桥接实现。
**网页源码一行不改**——暗黑模式、蓝牙连接界面、设置入口等所有扩展功能都是运行时注入的**插件**，并且**按源码版本隔离**。

## 目录结构

```
app/src/main/
├── assets/
│   ├── versions/                      ← 网页源码版本（每个都是原样镜像，可多个并存）
│   │   └── 2.3.6-DrmplIO0/
│   │       ├── version.json           ← id / webVersion / entry / 文件数 / 时间
│   │       ├── site/ble/…             ← index.html、assets/*.js|css、imgs、favicon
│   │       ├── site/static/…          ← $toStaticUrl() 引用的图片
│   │       ├── site/ext/<host>/…      ← 第三方资源（图标字体）
│   │       └── plugins/<id>/…         ← (可选) 只属于该版本的插件
│   ├── core/
│   │   ├── bridge.js                  ← BeeApp 插件宿主 API、原生通道、剪贴板/下载/wakeLock
│   │   └── webbluetooth.js            ← Web Bluetooth API → 原生 BLE
│   ├── plugins/                       ← 内置插件（所有版本共享，配置按版本独立）
│   │   ├── dark-mode/                 ← 暗黑模式（默认 OLED 纯黑）
│   │   ├── ble-chooser/               ← 美化的蓝牙设备选择弹窗
│   │   ├── settings-entry/            ← 悬浮设置按钮 + 快捷菜单
│   │   └── ui-polish/                 ← 细节美化
│   └── shell/                         ← App 设置页（settings.html/css/js）
├── java/com/beeesim/ble/
│   ├── MainActivity.java              ← WebView 容器、权限、系统栏、返回键、下载、相机
│   ├── LocalAssetServer.java          ← 从当前版本离线提供网页 + 注入 core/插件
│   ├── VersionManager.java            ← 源码版本：内置 / 已下载、切换、删除
│   ├── PluginManager.java             ← 插件发现、按版本存储开关与设置、兼容性
│   ├── SiteSync.java                  ← App 内“同步网页最新版”（下载为新版本）
│   ├── BleBridge.java                 ← 原生 BLE：扫描、GATT、写入/通知、原生备用选择框
│   ├── BleLog.java                    ← 蓝牙日志环形缓冲（设置 → 蓝牙日志）
│   ├── SettingsActivity.java          ← 设置页容器
│   └── ShellBridge.java               ← 设置页 JS 接口
tools/
├── mirror.py          ← 在电脑上把网站最新版镜像为新的内置版本
├── cdp.js             ← 单命令 DevTools 工具（eval / evalfile / console / shot）
├── dev.py / pair.py   ← adb 截图/点击/日志、截图拼图
└── test/              ← 自动化测试套件（见下文“测试”）
```

## 工作原理

* **内核**：Android System WebView（Chromium 内核，随 Google Play 更新）。
* **离线**：WebView 访问的仍是 `https://beeesim.com/ble/`，`LocalAssetServer` 拦截请求，从**当前源码版本**返回文件；
  vue-router 历史路由回退到 `index.html`。登录、eSIM 下载、固件等接口（`/fetch/...`）不拦截，直接联网。
* **注入**：返回 `index.html` 时在 `<head>` 中插入 `window.__BEE_BOOT__`（版本信息 + 已启用插件及其设置）、
  `core/bridge.js`、`core/webbluetooth.js` 以及启用插件的 css/js。原文件不变。
* **蓝牙**：WebView 不支持 `navigator.bluetooth`，由 `webbluetooth.js` + `BleBridge` 实现网页用到的 Web Bluetooth API；
  MTU 517 协商、高优先级连接、GATT 串行队列 + 超时、133 错误重试、Chrome 同款服务黑名单。
  设备选择界面由 `ble-chooser` 插件提供；停用该插件时使用原生对话框。

## 源码版本（版本切换）

* 设置 → 源码版本：列出内置版本和已下载版本，可**切换**、**删除**（内置版本不可删）。
* **同步网页最新版**：App 内直接从 beeesim.com 下载为一个新版本（`files/versions/<id>`），旧版本保留；
  网页没变化时提示“已是最新”。新版本会继承当前版本的插件配置。
* 电脑端：`python tools\mirror.py` 把网站最新版镜像为新的**内置**版本后重新打包（`--prune 3` 只保留最新 3 个）。
* 版本 id = `网页版本号-入口文件hash`，例如 `2.3.6-DrmplIO0`。

## 插件

插件 = 一个目录 + `plugin.json`，放在 `assets/plugins/<id>/`（所有版本可用）或 `versions/<ver>/plugins/<id>/`（只属于该版本，同 id 时覆盖内置插件）。

```json
{
  "id": "my-plugin",
  "name": "我的插件",
  "description": "说明",
  "version": "1.0.0",
  "order": 50,
  "default_enabled": true,
  "run_at": "document_start",          // 或 document_end
  "compat": { "minWeb": "2.0.0", "maxWeb": "", "versions": ["*"] },
  "js": ["main.js"],
  "css": ["style.css"],
  "settings": [
    { "key": "enabled_x", "type": "bool",   "label": "开关", "default": true },
    { "key": "mode",      "type": "select", "label": "模式", "default": "a", "options": [{"value": "a", "label": "A"}] },
    { "key": "n",         "type": "number", "label": "数值", "default": 5, "min": 1, "max": 10, "step": 1 }
  ]
}
```

设置页会根据 `settings` 自动生成表单。插件开关与设置**按源码版本分别保存**（`<版本id>|<插件id>|...`）。

插件 JS 可用的 `window.BeeApp`：

| API | 说明 |
|---|---|
| `BeeApp.settings(id)` / `setSetting(id,k,v)` | 读取 / 保存本插件在当前版本下的设置 |
| `BeeApp.on(evt,fn)` / `emit` | 事件：`route`、`theme`、`systemTheme`、`setting:<id>` |
| `BeeApp.onRoute(fn)` / `route()` | 网页路由变化 |
| `BeeApp.hook('themeColor', fn)` | 修改状态栏颜色 |
| `BeeApp.pushBack(fn)` | 注册返回键处理（弹窗优先关闭） |
| `BeeApp.native.call(method,args)` | 调用原生（`toast`、`haptic`、`openSettings`、`setSystemBars`…） |
| `BeeApp.site` / `BeeApp.app` / `BeeApp.theme` | 当前源码版本、App 信息、当前主题 |
| `BeeApp.toast(msg)` / `openSettings()` / `ready(fn)` | 便捷方法 |

## 设置入口

* 网页上的悬浮齿轮按钮（`settings-entry` 插件，可拖动、自动贴边）→ App 设置 / 快速切换主题。
* 桌面长按 App 图标 → “设置” / “蓝牙日志”（插件被停用时也能进入）。

## 权限

| 权限 | 用途 |
|---|---|
| INTERNET / ACCESS_NETWORK_STATE | 登录、eSIM 下载、固件升级、同步网页新版本 |
| BLUETOOTH_SCAN / BLUETOOTH_CONNECT (Android 12+) | 扫描、连接 BeeSIM |
| BLUETOOTH / BLUETOOTH_ADMIN / ACCESS_FINE_LOCATION (≤ Android 11) | 旧系统 BLE 扫描 |
| CAMERA | 扫描 eSIM 二维码 |
| WAKE_LOCK / VIBRATE | 保持亮屏 / 振动反馈 |

## 构建

```powershell
$env:JAVA_HOME="<你的 JDK 17 安装路径>"
.\gradlew.bat assembleDebug assembleRelease
```

输出在 `app/build/outputs/apk/`，`dist/` 中保存发布用 APK（release 目前使用 debug 签名）。

## 测试

```powershell
node tools\test\run.js                    # 全部套件：core + web + ui + versions + sync + offline
node tools\test\run.js core ui            # 指定套件
node tools\test\run.js --install web      # 先构建并安装 debug 包
```

| 套件 | 需要手机 | 内容 |
|---|---|---|
| core | 否 | Node VM 运行 core 脚本 + 模拟原生蓝牙，回放网页的 Web Bluetooth 调用；加载每个插件检查清单和脚本 |
| web | 是 | 连接 BeeSIM、读 eSIM 列表、复制 EID、剩余容量、各页面、TLV 解析、断开重连、无 JS 异常 |
| ui | 是 | **真实点击**悬浮按钮/拖动贴边、菜单进设置、选择框 RSSI 更新不重建列表、返回键、快捷方式日志页暗黑 |
| versions | 是 | 临时推送一个假旧版本，测试切换、插件按版本隔离、删除（结束后清理） |
| sync | 是 | App 内“同步网页最新版” |
| offline | 是 | 关闭 Wi-Fi + 移动数据后冷启动、浏览页面、BLE 连接读卡；结束后恢复原网络状态 |

* 结果：`test-shots/latest/`（每个套件的 json、截图、`logcat.txt`、`summary.json`）。
* 测试**不会**启用/停用/删除/添加 eSIM、升级固件或登录。
* 运行前自动：唤醒屏幕、充电时保持亮屏、授予蓝牙/相机权限。需要 debug 包（WebView 可调试）。
