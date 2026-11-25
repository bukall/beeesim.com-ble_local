# memory.md — 项目记忆

> 本文件是这个项目的**唯一记忆文件**。以后所有与本项目相关的记忆（约定、决策、坑、环境、测试方法、待办）都写在这里，按章节追加，过时的条目直接修改或删除。
> 最后更新：2026-11-25

## 1. 项目目标与硬性约定

- 把 <https://beeesim.com/ble/> 做成**离线可用的 Android App**：打开即是该网页；大部分功能离线（BLE 管理 eSIM），少数在线功能（登录、eSIM 下载、固件、日志上传）需要联网。
- 内核：Android System WebView（Chromium）。需要蓝牙 + 网络权限（另有相机、亮屏、振动）。
- **网页源码绝不修改**：`assets/versions/<id>/site/` 下的文件保持下载原样，方便随时从网页端同步新版。所有扩展（暗黑、蓝牙界面、设置入口、美化…）都以**插件**形式在运行时注入。
- **插件配置按源码版本隔离**：键为 `<版本id>|<插件id>|enabled/settings`（SharedPreferences `plugins`）。新同步的版本继承当前版本的配置。
- 设置里必须能**切换源码版本**（网页更新后可退回旧版），旧版本保留；内置版本不可删除。
- 暗黑模式默认 **OLED 纯黑**。
- 回复用户一律简体中文。

## 2. 环境

- 远程仓库 `https://github.com/bukall/beeesim.com-ble_local.git`，分支 `main`。
- 构建：`.\gradlew.bat assembleDebug assembleRelease`（需先设置 JAVA_HOME 指向 JDK 17）。release 目前用 debug 签名。
- 开发机本地路径、SDK/JDK 安装路径、测试设备型号与序列号等**不写入本文件**（会提交 git）——这类信息只记在本机的 `memory.local.md`（已 gitignore，不随仓库分发）。
- **隐私规则（硬性）**：本文件以及任何会被提交到 git 的文件，不得出现开发机用户名/主机名/本机路径、测试设备型号或 adb 序列号、MAC 地址等可识别本机或本人的信息。提交前先检查代码和注释里有没有类似内容顺带泄露。需要记这类信息时写到本机专用、已 gitignore 的 `memory.local.md` 里。
- 云端沙箱访问不了 beeesim.com（DNS 失败），下载网站必须在本机或手机上做。

## 3. 网站（beeesim.com/ble）要点

- Vite + Vue3 SPA，base `/ble/`，vue-router history 模式；当前版本 **BeeSIM Web v2.3.6**，入口 `index-DrmplIO0.js`，29 个文件约 1.1MB。
- **服务器大多数文件只存了 gzip 版本**：请求不带 `Accept-Encoding: gzip` 会 404（index-*.js 和 Page*.js 例外）。所有下载器都必须带这个头并自行解压。
- 静态图片通过 `$toStaticUrl('/imgs/...')` → `https://beeesim.com/static/imgs/...`；图标字体来自 `at.alicdn.com`（放到 `site/ext/<host>/`）。
- 接口：同源 `/fetch/v1/...`、`/fetch/v2/...`（不拦截，直接联网，所以 origin 必须保持 `https://beeesim.com`）。
- 蓝牙：`requestDevice({filters:[{namePrefix:'BeeSIM'}], optionalServices:['0000ae30-…']})`，主服务 ae30，写特征 ae01（writeWithoutResponse），通知 ae02；使用已废弃的 `writeValue()`（Chrome 在有 WNR 属性时走 no-response，桥接保持一致）。
- 网站自带“设备断开自动重连”：断开后再点蓝牙卡片会直接重连上次设备，不弹选择框。
- 版本号来源：JS 中 `BeeSIM Web vX.Y.Z`；版本 id = `<webVersion>-<入口hash>`。

## 4. 架构速记

- `LocalAssetServer`：`shouldInterceptRequest` 从**当前版本**返回文件；`/ble/__core__/*` → `assets/core`，`/ble/__plugins__/<id>/*` → 插件；返回 index.html 时注入 `window.__BEE_BOOT__` + core + 启用插件。
- `VersionManager`：内置 `assets/versions/<id>`，下载 `files/versions/<id>`；`app` prefs 的 `active_version`、`dirty`（设置改动后主界面 onResume 重新加载）。
- `PluginManager`：内置 `assets/plugins/<id>/plugin.json`，版本专属 `<version>/plugins/<id>/` 覆盖同 id；`compat`(minWeb/maxWeb/versions)。
- `SiteSync`：App 内同步，先下到 `.tmp-*`，完整后改名为 `<id>`；已存在则提示“已是最新”。关键 js/css 缺失则整体失败。
- `BleBridge`：扫描引擎（JS 驱动 `startScan/pickDevice`，或原生备用对话框 `requestDevice`）、GATT 串行队列、MTU 517、133 重试一次、日志 `BleLog`（设置 → 蓝牙日志，logcat tag `BeeBLE`）。
- 设置页 `assets/shell/settings.*`，主机 `https://app.beesim.local/`，JS 接口 `BeeShell`（ShellBridge）。主题通过 URL `?theme=` 在首屏前设置。
- 桌面快捷方式：设置、蓝牙日志（`--es page log`）。
- 插件 API 见 README（`BeeApp.settings/setSetting/on/hook/pushBack/native.call/...`）。

## 5. 踩过的坑（别再犯）

- WebView 没有 `navigator.bluetooth`，必须自己桥接。
- 悬浮按钮：菜单不能在 `pointerup` 里打开——浏览器随后合成的 `click` 会落在新建的遮罩上把菜单立即关掉。改为在 `click` 中打开（2026-11-25 修复）。
- 蓝牙选择框：每次 RSSI 更新都 `innerHTML` 重建列表会让卡片一跳一跳；必须按 MAC 键控、原地更新（2026-11-25 修复）。
- 设置页 `#modal{display:flex}` 会覆盖 `hidden` 属性导致整页被遮罩；需要 `[hidden]{display:none!important}`。
- 设置页深链（快捷方式 `#log`）没有页内历史，返回键不能用 `history.back()`，用导航深度计数。
- 暗色下 `.text-info` 等灰色覆盖会把状态色（`aria-checked:text-blue-500`、`aria-selected:text-primary`）也盖掉，要单独提权。
- `SiteSync` 早期 NPE：`URI.getPath()` 可能为 null 被加进 `ArrayDeque` → 提示“null”。错误信息统一走 `SiteSync.describe()`，永不显示 null。
- PowerShell `Get-Content`/`Set-Content` 会按系统 GBK 读写，改含中文的文件会乱码——用 Python 或编辑工具改文件。
- 多个编辑工具并行修改同一文件会互相覆盖，改同一文件要串行。
- MIUI 可能在重装后/用户操作后撤销蓝牙权限，并弹出系统授权框挡住一切——测试前 `pm grant`（测试库已自动做）。
- 手机锁屏/Doze 时网络请求会 “Software caused connection abort”；测试前 `svc power stayon usb` + 解锁。
- Android 30 秒内超过 5 次 startScan 会被系统静默节流。

## 6. 测试（tools/test）

- `node tools\test\run.js` 跑全部；`node tools\test\run.js core ui` 跑指定套件；`--install` 先构建安装 debug 包。
- 套件：`core`（无需手机，Node VM 跑 core + 所有插件加载）、`web`（网页功能，非破坏性）、`ui`（真实点击悬浮按钮/拖动、选择框稳定性、快捷方式主题、返回键）、`versions`（临时推送假旧版本测切换与隔离，结束后删除）、`sync`（App 内同步）、`offline`（关 Wi-Fi + 数据，冷启动 + BLE 读卡，结束必定恢复网络）。
- 结果在 `test-shots/latest/`（json + 截图 + logcat.txt + summary.json），目录已 gitignore。
- **测试永远不做**：启用/停用/删除 eSIM、添加 eSIM、固件升级、登录、上传日志。
- 其它工具：`tools/cdp.js`（eval/console/shot 单命令）、`tools/dev.py`（截图/点击/日志）、`tools/pair.py`（截图拼图）、`tools/mirror.py`（电脑端镜像网站为新的内置版本）。

## 7. 版本记录

- 1.0.0：首版离线 App + Web Bluetooth 桥接。
- 1.1.0：版本管理 + 插件体系（dark-mode / ble-chooser / settings-entry / ui-polish）+ 设置页 + 蓝牙日志 + App 内同步。
- 1.1.1：修复选择框跳动、悬浮按钮无法点击、快捷方式日志页无暗黑（及首屏浅→暗闪烁）、同步提示 null（NPE）、深链返回键；测试整理为 tools/test，全部 79 项通过（2026-11-25）。

## 8. 待办 / 想法

- 正式签名（替换 debug 签名）。
- 同步较慢（约 35 秒 / 29 文件，逐个串行 + 重试），可改为并发下载。
- 可考虑在网页内暗黑模式下处理网站的 toast/loader 组件细节。

## 9. Git

- `.gitignore` 忽略：build 产物、`local.properties`、`dist/`（APK 用 Release 发布，不进仓库）、签名文件、`*.log`、`tools/mirror_report.json`、`test-shots/`、`tmp/`、`_raw/`、`.tmp-*` 半成品版本。
- 网站镜像 `app/src/main/assets/versions/**` **要提交**（离线源码本身就是项目的一部分）。
- 只 commit，不擅自 push（push 前先问用户）。
