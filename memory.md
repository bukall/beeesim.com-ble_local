# memory.md — 项目记忆

> 本文件是这个项目的**唯一记忆文件**。以后所有与本项目相关的记忆（约定、决策、坑、环境、测试方法、待办）都写在这里，按章节追加，过时的条目直接修改或删除。
> 最后更新：2026-12-16（1.2.0 第三批复查评审修复后）

## 1. 项目目标与硬性约定

- 把 <https://beeesim.com/ble/> 做成**离线可用的 Android App**：打开即是该网页；大部分功能离线（BLE 管理 eSIM），少数在线功能（登录、eSIM 下载、固件、日志上传）需要联网。
- 内核：Android System WebView（Chromium）。需要蓝牙 + 网络权限（另有相机、亮屏、振动）。
- **网页源码绝不修改**：`assets/versions/<id>/site/` 下的文件保持下载原样，方便随时从网页端同步新版。所有扩展（暗黑、蓝牙界面、设置入口、美化…）都以**插件**形式在运行时注入。
- **插件配置按源码版本隔离**：键为 `<版本id>|<插件id>|enabled/settings`（`ExtPrefs` 的 `plugins`，即外部目录 `prefs/plugins.json`）。新同步的版本继承当前版本的配置。
- **所有文件数据存在外部专属目录**：`getExternalFilesDir(null)`（即 `/storage/emulated/0/Android/data/com.beeesim.ble.offline/files`），无需 root、无需任何存储权限即可读写，用户也能直接用文件管理器访问。已下载网页版本（`App.dataDir()/versions`）、蓝牙/eSIM 日志（`App.dataDir()/logs`）、设置（`ExtPrefs`，`prefs/*.json`）都在这里。取不到时（极少见，如外置卡被拔出）那一次运行回退到内部存储 `getFilesDir()`；之后每次冷启动 `App.migrateToExternalDataDirOnce`（不用标志位）把内部还剩的 `versions/`、`logs/` 合并到外部再删（外部已有的完整文件不覆盖；旧版留下的、是内部文件严格前缀的截断文件会被替换；`*.log` 幂等追加；每个文件合并完立即删除内部源文件），`ExtPrefs` 把内部的 `prefs/*.json` 按键合并（外部值优先）再删（内部的 `.bak`、`.tmp` 一起删，损坏文件留底 `.bad-*` 挪到外部 `prefs/` 保留），旧 `shared_prefs/<名称>.xml` 只在 JSON 不存在时导入一次、写好后删除。所以内部存储只在回退期间短暂存放 App 数据；系统 WebView 自己的数据（Cookie、localStorage、缓存、`WebViewChromiumPrefs.xml`）不受 App 控制，始终在内部。
- 设置里必须能**切换源码版本**（网页更新后可退回旧版），旧版本保留；内置版本不可删除。
- 暗黑模式默认 **OLED 纯黑**。
- 回复用户一律简体中文。
- **代码注释一律用简体中文**（2026-12-16 起，全部已有注释已翻译）：Java / JS / Python / CSS / Gradle / XML / .gitignore 等本项目自有文件都适用；标识符、路径、URL、API/协议名、`@param` 等 Javadoc 标签、`//noinspection` 这类工具指令保持原文。网页镜像 `versions/**`、Gradle 生成的 `gradlew*` 与 `verification-metadata.xml` 不动。翻译只许改注释：先快照，改完用“去掉注释后逐 token 对比”的脚本核对（字符串、日志文本、`I18n.t` 的英文、测试描述一律不改），并保持原文件的换行风格（CRLF 的仍是 CRLF）。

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
- `VersionManager`：内置 `assets/versions/<id>`，下载到 App.dataDir()/versions/<id>（外部专属目录，见 README「数据存储位置」）；`app` prefs（现为 ExtPrefs，同目录下 prefs/ 子目录的 JSON 文件）的 `active_version`、`dirty`（设置改动后主界面 onResume 重新加载）。
- `PluginManager`：内置 `assets/plugins/<id>/plugin.json`，版本专属 `<version>/plugins/<id>/` 覆盖同 id；`compat`(minWeb/maxWeb/versions)。
- `SiteSync`：App 内同步，先下到 `.tmp-*`，完整后改名为 `<id>`；已存在则提示“已是最新”。关键 js/css 缺失则整体失败。
- `BleBridge`：扫描引擎（JS 驱动 `startScan/pickDevice`，或原生备用对话框 `requestDevice`）、GATT 串行队列、MTU 517、133 重试一次、日志 `BleLog`（设置 → 蓝牙日志；只有 debug 包同时写 logcat，tag `BeeBLE`；`[eSIM直连]` 行另存到 App.dataDir()/logs/esim.log（外部专属目录）。
- 设置页 `assets/shell/settings.*`，主机 `https://app.beesim.local/`，JS 接口 `BeeShell`（ShellBridge）。主题通过 URL `?theme=` 在首屏前设置。
- 桌面快捷方式：设置、蓝牙日志（`--es page log`，只接受 log/versions/plugins）。SettingsActivity `taskAffinity=""` + `excludeFromRecents`：静态快捷方式固定带 NEW_TASK|CLEAR_TASK，同 affinity 会销毁主界面并断开蓝牙。
- **桥接安全**：`LocalAssetServer.TOKEN`（每次进程随机）加文档序号（`<密钥>.<序号>`）经 `__BEE_BOOT__.token` 给页面，bridge.js 读到闭包后删除；`BleBridge.invoke(token, id, method, args)`；只信任 https 主框架。本站资源不加 ACAO（只有 `site/ext/` 第三方文件加）。`BeeShell` 每个接口先检查 `SettingsActivity.isTrustedPage()`。
- **页面切换** `MainActivity.onPageStarted` → `ble.pageStarted(url)`；设置变更后的重新加载与 onDestroy 走 `ble.close()`。旧页面资源（选择框、扫描、GATT、屏幕常亮）统一在 `BleBridge.dropPageResources()` 里清理，按文档序号只清理一次（见第 5 节“页面代次隔离”）；JS 调用 id 随机起点。
- **引用解析** `SiteRefs`（纯 Java，JVM 单元测试 `app/src/test/.../SiteRefsTest`，含用真实内置镜像做回归）：强引用（src/href、url()、import/from、显式路径、`__vite__mapDeps`）缺失才致命，裸字符串是弱引用。`tools/mirror.py` 同规则，`tools/test/mirror_rules_test.py`（core 套件会跑）。
- **es9-direct 插件（eSIM 直连下载，默认关闭）**：网站所有 ES9+ 请求走 `window.fetch('/fetch/v2/plugin/esim/rsp/es9plus/execute.do?action=<fn>', body{smdpAddress, protocol, ...})`，响应信封 `{status, data, msg}`，`handleReasonCode` 读 `data.header.functionExecutionStatus.statusCodeData.reasonCode`。插件 hook fetch → `BeeBLE es9` → `Es9Direct.call`（原生 HTTPS，绕开 CORS；信任系统 CA + `res/raw/esim_ci_roots.pem`），未知 eSIM 接口一律阻止。日志前缀 `[eSIM直连]`，不记录报文内容。
  - 还会拦截 `/fetch/v1/main/common/logger.do`（网站 uploadLogger：装卡后上传激活码 + EID + ES9+ 报文），设置项 `block_logger` 默认开。宽松 TLS 在下载开始（initiateAuthentication）时就把设置改回 strict，本次下载靠页面内存里的 laxSession（同 host，15 分钟）；relaxed 时原生同时放行 HostnameVerifier。严格模式只信任 AndroidCAStore 的 system: 别名 + eSIM CI，不信任 user: CA。对端必须是公网：直连时连接前先 DNS 解析检查、连接后在 socket 上复核（`isPublicAddress` 覆盖私网/CGNAT/文档段/ULA，NAT64、6to4、IPv4 兼容地址按内嵌 IPv4 判断，Teredo 拒绝）；走系统代理时无法检查（代理协议限制）。插件日志经 `esimLog` 持久化到外部专属目录的 logs/esim.log。
  - 运行的版本不是用户选的（未固定时跟随最新内置版本；固定的版本已不存在）时，插件配置从 `last_active` 继承（VersionManager.carryOverConfig，Application.onCreate 调用，任何入口都先执行），否则直连插件会被悄悄关掉。
  - versions.test 会 setActive（固定版本），整套测试前后原样保存 / 写回 app 与 plugins prefs。
  - 2026-11-25 用户实测：release 包长按桌面图标 → 设置 能打开（release 不导出 SettingsActivity 没影响快捷方式）。
  - 2026-11-25 实测（假 challenge，不会下载任何卡）：rsp-eu.redteamobile.com、rsp.truphone.com、consumer.rsp.world 均经 GSMA RSP2 Root CI1 握手成功并返回 ES9+ 错误；prod.smdp-plus.rsp.goog 返回的是 Symantec 测试根签发的证书，被正确拒绝。**真实下载尚未测试**（用户无可用的卡），出问题先看蓝牙日志 `[eSIM直连]` 行。
- **GATT 超时**：超时后队列一直等旧操作的迟到回调（`consumeStale`），最长 8 秒；等不到就判定卡死、断开连接让网页重连（Android 的 busy 标志本来也会让后续操作全失败）。
- 进程级开关（`BleLog.mirror`、`log_data`、WebView 调试）在 `App`（Application）里初始化：快捷方式可以直接冷启动到设置页。
- SettingsActivity 只在 debug 包导出（`manifestPlaceholders.settingsExported`，测试要 `am start -n`）；release 不导出，桌面快捷方式照常可用。
- **同步**：`SiteSync.start(ctx)` 返回 false 表示已在进行；监听器 `attach/detach`，结果一直保存到某个设置页 `takeSyncResult()` 确认为止；进度 `state().syncProgress`。
- 版本/插件元数据有缓存（内置只读一次，已下载按目录/version.json 修改时间）；`LocalAssetServer` 无全局锁，按快照服务。
- `log_data` 与 logcat 镜像（`BleLog.mirror`）默认只在 debug 包开启；日志一条永远一行（换行被转义）。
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
- Android 30 秒内超过 5 次 startScan 会被系统静默节流（BleBridge 现在会直接提示“扫描过于频繁”）。
- org.json `optString(i, null)` 对 JS 的 null 返回字符串 "null"：原生读可空字符串一律用 `BleBridge.optStr`。
- 方法引用 `this::next` 每次生成新 Runnable，`removeCallbacks(this::next)` 永远移除不掉：要移除的定时任务必须存成字段。
- 云端/子 agent 评审期间不要同时改仓库：评审员会读到中间状态（JS 已改 Java 未改）。
- 依赖有 sha256 校验（gradle/verification-metadata.xml）：升级 AGP/依赖后要从 **clean** 构建、带 lint 和单元测试重新生成（命令见 settings.gradle 注释），再手工补 linux/osx 的 aapt2（AGP 只解析当前系统的那个），否则别的机器/CI 构建直接失败。
- 常规检查：`gradlew clean assembleDebug assembleRelease testDebugUnitTest testReleaseUnitTest lintDebug lintRelease` + `node tools\test\run.js core`；lint 有 error 即失败（abortOnError）。
- Android 13+ 冷启动窗口颜色：`SplashScreen.setSplashScreenTheme` 在每次换主题时记下 AppTheme / AppTheme.Light，下次启动生效。
- 默认字符串资源是英文（values），中文在 values-zh。
- 真机测试必须先解锁手机：锁屏时 adb 点击无效、WebView 停止渲染，CDP 调用会超时（测试会干净地失败，不会卡住）。
- 电脑休眠会让远程会话断开、写文件授权失败，长任务前把睡眠设为“从不”。
- **双份数据不能“较新者胜”**：外部存储不可用的那次运行读不到真实设置，只会写出一份**更新但为空**的内部副本；合并必须按键、外部优先（ExtPrefs）。同理“读不出来就用默认值并立刻回写”会把损坏文件永久清空：先改名留底（`.bad-<时间>`），再从 `.bak`（每次写入前的上一份完整文件）恢复，`.bak` 也坏才用默认值。
- **“大小相同 = 已复制完”只对不变的文件成立**：迁移续传时外部文件可能已被 App 改过/追加过（esim.log、version.json）。现在：复制走临时文件 + rename（所以本版本写出的目标一定完整）→ 已存在就不覆盖；但**旧版本（756e00c）是直接写目标的**，它中断留下的半文件是内部文件的严格前缀，必须识别出来替换，否则删掉内部完整副本后数据永久损坏。
- **“追加合并”必须幂等**：每个源文件合并完立即删除（而不是整个目录最后再删），再加上“外部文件任意位置已包含这段内容就不追加”（KMP 流式查找）；追加本身写临时文件再整体替换，删内部源之前先 fsync 目标文件。
- **`apply()` 后台写要有落盘点**：自定义 SharedPreferences 的异步写入，必须在 onPause 等待（平台 QueuedWork 也是这么做的），否则切后台被杀进程会丢最后一次设置。
- **拦截 `dispatchEvent` 时别漏算 document 上的监听**：锚点在文档里时，捕获阶段的 document 监听器已经保存过一次，包装函数再存一次就是双份下载；用“本次派发”的标记（一个只在这次 `dispatchEvent` 内有效的栈顶对象，不写进事件对象）保证一次。`new MouseEvent('click')` 默认不可取消，`preventDefault()` 无效，要换成可取消的副本再派发（副本要带上 clientX/clientY/button/修饰键等字段，否则网站看到的点击信息全丢；副本构造失败时不要谎报已取消，交给 onDownload 保存）。
- **字段置空后，异步回调里也要判空**：`webView` 在渲染进程丢失时置 null，`runOnUiThread`/`evaluateJavascript` 回调可能在此之后执行（haptic、返回键回调、下载）。
- **页面调用的“副作用”也要按页面代次隔离**：随机 call id 只能防止旧页面的结果落到新页面，挡不住已排队的保存文件、改设置等副作用。现在的做法：LocalAssetServer 每次为主框架返回 index.html 时序号 +1，写进该文档的令牌 `<密钥>.<序号>`，并记下“URL → 序号”（子框架不给有效令牌）；BleBridge 的 DocGate 记最小有效序号（只升不降），在两个时刻提高、只清理一次资源：新文档的第一个调用 `hello`（bridge.js 启动即发），或 onPageStarted(url)（返回过首页的 URL 提到它的序号，否则——404、图片、错误页、外站——提到比所有已返回序号都大）。**不能用 onPageStarted 时自增的计数器给调用打戳**：新内核在导航提交后才异步投递 onPageStarted，新文档最早的调用可能先到，会被误判为旧调用而永久挂起（2026-12-16 复核发现的回归）；也**不能只取 onPageStarted 那一刻的最新序号**：提交的页面可能不是经 serveIndex 返回的。新文档已报到时 onPageStarted 不再清理（否则会拆掉新页面刚建立的资源）。拦下的调用要 reject，不能静默丢弃。已知残留：onPageStarted 送达前又开始了一次同 URL 的主框架请求、而它最终没有提交时会误拦当前页（概率很低，报 AbortError 不挂起，README 已知限制有记录）。“序号 +1 + 登记 URL”（`newDocFor`）和 onPageStarted 读取“URL 序号 + 最新序号”（`pageStartTarget(url)`）必须在同一把锁内，否则读到两步之间的中间状态会把下限提得比新文档还高（第五轮复核发现）。页面切换时为旧页面弹出的“需要开启定位”对话框也在 dropPageResources 里关闭。首页 `no-store` + `pageshow` 持久化时重载，防 bfcache 带旧序号。主框架请求一开始就删掉该 URL 的旧记录（同 URL 这次不返回首页时不能沿用旧序号）；权限 / 开蓝牙 / 定位的异步回调也要先检查文档还在（授权框期间页面可能已切换）。DocGate 有 JVM 单测（DocGateTest），按新旧两种内核的回调顺序模拟。
- **改动用户手机状态的测试，恢复后要逐项核对与原值一致**：只看“能上网”会放过“原来 Wi-Fi 关、数据开，恢复后两个都开”这类错误；读不到原值就不要动。
- **插件交给网页显示的外部文字要先转义**：网页用 innerHTML 显示 SM-DP+ 的错误消息（网页自身问题，不修网页），但直连时这段文字是 es9-direct 交给网页的，插件负责转义。
- **“已保存”必须真的落盘才算数**：插件设置写入用 `commit()` 返回是否成功；es9-direct 把宽松 TLS 恢复为 strict 时等它成功才继续下载（失败就取消并提示），否则会出现“界面说已恢复标准、重启后又宽松”的安全语义违约。bridge.js 的 `setSetting` 不能吞掉 rejection。
- **同入口的旧下载版本不能被当成当前版本改写**：只复用 id 完全相同的已下载版本；同入口但版本号/首页 CRC 不同的旧副本是另一个版本（保留可切回）。修复已下载版本时按内容逐文件比较并覆盖（缺失补上、内容不同覆盖），不能只补缺失文件——否则同路径的静态图片/字体/favicon 永远不会更新。
- **同步和 es9 直连的公网判断要覆盖 IPv4 映射地址**：`::ffff:a.b.c.d` 与 IPv4 兼容地址、NAT64、6to4 都按内嵌 IPv4 判断；`tools/mirror.py` 用 `ip.ipv4_mapped`，Java 侧显式处理前 10 字节为 0 且第 10/11 字节为 0xff。
- **插件设置/异步写入失败要能看见**：`ExtPrefs.writeSnapshot` 的备份改名在不支持覆盖的文件系统上要先删旧 `.bak` 再重试；BleBridge/ShellBridge 设置写入失败要 reject / toast；不要静默 `catch (Exception ignored)`。
- **ES9 直连线程池不能用单线程**：一次挂死的连接（20 s 连接 + 60 s 读）会堵住之后所有调用；用 4 线程小池。保存文件仍单线程排队。`write` 的 base64 在 JavaBridge 线程解码，不在主线程。
- **同步只信本站**：下载不自动跟随重定向（仅同站，最多 3 次）、单文件 32 MB / 总量 256 MB 上限（解压后计，防 gzip 炸弹）、第三方主机必须解析到公网地址（与 es9 直连同一规则），tools/mirror.py 同规则。
- **并行编辑同一文件会互相覆盖**（本轮又发生多次：后一个编辑基于旧内容写回，把前一个改动整个抹掉）：同一文件的编辑必须串行，改完用 grep 核对。
- **日志落盘按通道判断，不按文本判断**：曾用 `contains("[eSIM直连]")` 决定是否写 esim.log，页面文本和 BLE 设备名都能伪造；第七轮在页面入口替换标签后又把 es9-direct 插件自己的日志也挡掉了（回归）。现在只有 `BleLog.esim*` / `esimLog` 通道落盘。
- 测试时用户自己的持久化设置会影响断言（主题、ble-chooser 的“自动连接上次设备”会在 0.9 秒后自动关掉选择框）：测试要先把相关设置设成已知值，结束后恢复。
- **测试数据别留在用户手机上**：对着真机注入的测试日志行/设置要在结束时清掉或还原。

## 6. 测试（tools/test）

- `node tools\test\run.js` 跑全部；`node tools\test\run.js core ui` 跑指定套件；`--install` 先构建安装 debug 包。
- 套件：`core`（无需手机，Node VM 跑 core + 所有插件加载）、`web`（网页功能，非破坏性）、`ui`（真实点击悬浮按钮/拖动、选择框稳定性、快捷方式主题、返回键）、`versions`（临时推送假旧版本到外部专属目录测切换与隔离，用 adb push/shell 操作，结束后删除）、`sync`（App 内同步）、`offline`（关 Wi-Fi + 数据，冷启动 + BLE 读卡，结束必定恢复网络）。
- 结果在 `test-shots/latest/`（json + 截图 + logcat.txt + summary.json），目录已 gitignore。
- **测试永远不做**：启用/停用/删除 eSIM、添加 eSIM、固件升级、登录、上传日志。
- 其它工具：`tools/cdp.js`（eval/console/shot 单命令）、`tools/dev.py`（截图/点击/日志）、`tools/pair.py`（截图拼图）、`tools/mirror.py`（电脑端镜像网站为新的内置版本）。

## 7. 版本记录

- 1.0.0：首版离线 App + Web Bluetooth 桥接。
- 1.1.0：版本管理 + 插件体系（dark-mode / ble-chooser / settings-entry / ui-polish）+ 设置页 + 蓝牙日志 + App 内同步。
- 1.1.1：修复选择框跳动、悬浮按钮无法点击、快捷方式日志页无暗黑（及首屏浅→暗闪烁）、同步提示 null（NPE）、深链返回键；测试整理为 tools/test，全部 79 项通过（2026-11-25）。
- 1.2.0：新增 es9-direct 插件（eSIM 直连下载，默认关闭）。
- 1.2.0：两位评审员（A 33 条、B 41 条）全部问题修复：同步完整性、BLE 生命周期（可取消重试、页面切换复位、超时迟到回调）、null 语义、桥接令牌/CORS/intent 加固、日志注入、性能缓存、测试假阳性与挂起等；正式签名改为读 keystore.properties（2026-11-25）。
- 1.2.0：第三批多位评审员（temp.md，合计 60+ 条，含大量重复）全部问题核实修复，含：同步路径穿越/原子性/版本号识别失败兜底、离线隔离（LocalAssetServer 读取失败不再落到真实网络）、WebView 渲染进程崩溃清理、依赖校验元数据补全、mirror.py 与 App 内同步规则对齐、桥接 Promise 挂起/静默失败、Web Bluetooth 属性校验、es9-direct 域名/sendBeacon 拦截范围、悬浮按钮边界、iframe 导航策略等；数据目录迁移到外部专属存储 `Android/data/<package>/files`；memory.md 隐私泄露清理并 force-push 覆盖远端历史（2026-11-29）。
- 1.2.0：第四~九轮评审（temp.md 元评审，59 条）+ 设置外部化（ExtPrefs）+ 仓库去掉本机路径（2026-12-01）。随后两份追加评审（2026-12-14）修复：ExtPrefs 双副本改按键合并（外部优先）、损坏设置文件改名留底不覆盖、apply() 改后台写 / commit() 如实返回；迁移续传不再按大小判断（临时文件 + rename，已存在不覆盖，`*.log` 追加）；eSIM 日志落盘改为按通道（修复第七轮把插件日志也挡掉的回归，BLE 设备名也无法伪造）；渲染进程丢失时先停桥接；设置页非 GET 也不出网；根相对/byBase 引用同时去掉 `?` 与 `#`；`isPublicAddress` 识别 NAT64/6to4/兼容地址内嵌 IPv4、拒绝 Teredo 与文档段；ui 测试不受“自动连接上次设备”设置影响。真机全套 124 项（ui 修正后 25/25）通过，并在一台留有旧版内部数据的真机上验证了升级迁移（旧日志字节一致、设置完整、旧 xml 删除）。
- 1.2.0：第二批复查评审（2026-12-14，三位评审员）修复 10 项：迁移识别旧版截断文件并替换、日志追加幂等；Blob 下载经 `dispatchEvent` 只保存一次；`webView` 置空后的回调判空；同步/镜像禁止跨站重定向、加大小上限、第三方主机须为公网地址（原 DEFER 的网络加固，已完成）；桥接参数改在 JavaBridge 线程解析，保存文件/ES9 改为固定单线程；页面代次隔离（旧页面已排队调用不再产生副作用）；ExtPrefs 增加 `.bak` 恢复与 onPause 落盘；内置版本入口相同但首页不同时另存为下载版本；版本统计刷新失败会提示；测试脚本安装失败即停、读不到网络开关不猜、离线测试校验开关恢复。
- 1.2.0：上一条修复的复核（2026-12-16）又修 14 项：页面代次改为文档序号写进令牌（修掉“新页面最早的调用被当成旧调用丢掉”的回归，旧调用改为 reject）；离线测试逐项核对开关恢复；内部回退目录的 `.bak/.tmp/.bad-*` 一并清理；es9-direct 交给网页的 SM-DP+ 错误文字先 HTML 转义；设置页处理渲染进程丢失；mirror.py 公网判断与 App 完全一致、入口相同首页不同时提示；SiteSync 网络约束补 JVM 单测（SiteSyncTest）；core 测试覆盖可取消副本分支；README/memory 描述纠正。随后全部代码注释译为中文。
- 1.2.0：第三批复查评审（2026-12-16，三位评审员）修复：ES9 线程池改 4 线程；`hello` 被 AbortError 拒绝时自动重载一次（sessionStorage 防循环）；ExtPrefs 备份改名失败先删旧 `.bak` 重试；迁移追加改“任意位置已包含”+ 临时文件原子替换 + fsync；bridge.js 副本保留坐标/按键/修饰键、本次派发标记不写事件对象、副本失败不谎报已取消；测试 adb 关键步骤（唤醒/恢复/授权）改严格模式；mirror.py 重定向超限按 PolicyException 不重试；openExternal 只允许 http(s) 与 intent:// 里的 ACTION_VIEW http(s) 链接；相机权限校验 scheme+path；es9-direct XHR 被阻止时异步派发 error/loadend；write 的 base64 移到 JavaBridge 线程；BleLog.hex 去 String.format；SiteSync 不丢弃未读结果、线程启动失败复位 running、fetch 异常路径 disconnect、已下载版本按内容同步且只复用相同 id；插件设置 commit 落盘并报告失败、es9-direct 等恢复 strict 成功才继续；isPublicAddress 支持 IPv4 映射地址；日志页切 tab 清定时器；document_end 注入避开内联脚本里的 `</body>`；插件 manifest 按版本缓存；lib.js WebSocket 断开改为 reject；dev.py 参数检查与关闭文件；SettingsActivity 子框架不跳外部 App。真机全套 134/134 通过（web 21、ui 25、versions 12、sync 5、offline 14）。设备测试脚本另修三处环境问题：MIUI 多用户（User 999）权限块导致 `grantPermissions` 误判（只核对当前用户的 runtime permissions）；Android 14 状态栏输出 `InsetsSource type=ITYPE_STATUS_BAR` 导致 `statusBarPx()` 返回 0、真实点击偏移；MIUI 上 `adb push` 整个目录被 FUSE 拒绝（先 `mkdir -p` 再逐文件 push）。随后复核再修：插件设置的同步 commit 移到单线程 `SETTINGS_WORKER`（不占主线程），且 worker 里不再按页面代次丢弃写入（设置是全局持久状态，是否执行已在 invoke 入口决定）；版本插件清单缓存 stamp 加入 `plugin.json` 文件长度；`SiteSync.repair` 覆盖失败改为先改名保留 `.old` 再替换（失败还原），残留 `.tmp/.old` 会被清理且不计入版本统计，补 JVM 单测；`bridge.js` 重建可取消点击副本时保留 `PointerEvent` 的指针字段。真机全套 135/135 通过（core 58、web 21、ui 25、versions 12、sync 5、offline 14），JVM 单测 30/30；另在一台 Android 15（SDK 35）设备上全新安装同一构建，全套 135/135 同样通过，设置写入后重载页面的持久化定向验证 OK。

## 8. 待办 / 想法

- README 已记录一条"已知问题（来自官方网页，等待官方修复）"：SM-DP+ 错误文案被网页自身代码通过 innerHTML 不转义渲染，属于网页源码问题，等官方修复、同步新版网页后移除该记录。
- 正式签名：只差证书本身（放 keystore.properties 即可，见 README）。
- 同步较慢（约 35 秒 / 29 文件，逐个串行 + 重试），可改为并发下载（网页未变化时现在拿到首页就返回）。
- 可考虑在网页内暗黑模式下处理网站的 toast/loader 组件细节。

## 9. Git

- `.gitignore` 忽略：build 产物、`local.properties`、`dist/`（APK 用 Release 发布，不进仓库）、签名文件、`*.log`、`tools/mirror_report.json`、`test-shots/`、`tmp/`、`_raw/`、`.tmp-*` 半成品版本。
- 网站镜像 `app/src/main/assets/versions/**` **要提交**（离线源码本身就是项目的一部分）。
- 只 commit，不擅自 push（push 前先问用户）。
