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
│   │   ├── es9-direct/                ← eSIM 直连下载（默认关闭，见下文）
│   │   └── ui-polish/                 ← 细节美化
│   └── shell/                         ← App 设置页（settings.html/css/js）
├── java/com/beeesim/ble/
│   ├── MainActivity.java              ← WebView 容器、权限、系统栏、返回键、下载、相机
│   ├── LocalAssetServer.java          ← 从当前版本离线提供网页 + 注入 core/插件
│   ├── VersionManager.java            ← 源码版本：内置 / 已下载、切换、删除
│   ├── PluginManager.java             ← 插件发现、按版本存储开关与设置、兼容性
│   ├── SiteSync.java                  ← App 内“同步网页最新版”（下载为新版本）
│   ├── BleBridge.java                 ← 原生 BLE：扫描、GATT、写入/通知、原生备用选择框
│   ├── BleLog.java                    ← 蓝牙日志环形缓冲（设置 → 蓝牙日志）+ eSIM 直连日志落盘
│   ├── ExtPrefs.java                  ← App/插件设置（外部目录 prefs/*.json，替代系统 SharedPreferences）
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
  MTU 517 协商、高优先级连接、GATT 串行队列 + 超时（超时后吞掉迟到回调）、133 错误重试（可取消）、
  Web Bluetooth 官方 GATT 黑名单（WebBluetoothCG/registries，服务 + 特征）。不支持的过滤条件（manufacturerData 等）会直接报错，不会变成“匹配所有设备”。
* **桥接安全**：原生接口只响应 `https://beeesim.com` 主页面，且每次调用都要带随机令牌（启动时注入 `__BEE_BOOT__`，
  core 读取后立即删除）；本站资源不再带 `Access-Control-Allow-Origin`，跨域 iframe 拿不到令牌。设置页接口只响应设置页自身。
* **页面切换**：每次新文档（刷新、切换语言、切换版本）都会断开原生 GATT、停止扫描、关闭原生选择框、清除亮屏，旧页面的迟到应答不会落到新页面；旧页面已发出但尚未执行的原生调用（保存文件、改设置、eSIM 直连请求等）会被拒绝，不再产生副作用（每个页面拿到的令牌带有它的文档序号，页面启动时立即向原生侧报到；新页面没有报到能力时——404、直接打开的图片、错误页——旧页面的调用同样全部作废）。从往返缓存恢复的页面会自动重新加载。
  设备选择界面由 `ble-chooser` 插件提供；停用该插件时使用原生对话框。

## 源码版本（版本切换）

* 设置 → 源码版本：列出内置版本和已下载版本，可**切换**、**删除**（内置版本不可删）。
* **同步网页最新版**：App 内直接从 beeesim.com 下载为一个新版本（外部专属目录 `Android/data/<package>/files/versions/<id>`，见下方「已知限制」一节），旧版本保留；
  网页没变化时提示“已是最新”。新版本会继承当前版本的插件配置。
* **同步规则**（App 内同步 `SiteSync` + `SiteRefs` 与 `tools/mirror.py` 一致，两边各有单元测试）：
  * 404 / SPA 兜底页 / 多次重试仍失败 / 传输不完整（Content-Length 不符，gzip 校验 CRC）的文件都算缺失。
  * 引用分**强**（`src/href`、CSS `url()`、`import/from`、`./` `../` `/` `https://` 开头的显式路径、`__vite__mapDeps` 里的 `assets/…`）和**弱**（压缩代码里只是长得像文件名的裸字符串）。
    只有**强引用**的 `/ble/assets/*.js|css` 缺失才整次失败、不保存；弱引用缺失只记录。
  * 版本号取所有文件里最高的 `BeeSIM Web vX`；入口 `index-*.js` 找不到直接失败。
  * “已是最新”：入口 hash 与某个**内置**版本相同且首页 `index.html` 逐字节一致时，拿到首页就返回（首页不同则继续下载，见“已知限制”）；id 与某个**已下载**版本完全相同时会完整下载一遍，按内容逐文件同步该副本（缺失的补上，内容不同的覆盖——包括首页、同路径的静态图片 / 字体 / favicon / manifest），然后提示“已是最新”或“已补全或更新 N 个文件”。同入口但 id 不同的旧副本是另一个版本，不会被当成当前版本改写，而是另存为新版本（旧版本保留可切回）。
  * 第三方资源（图标字体）失败不阻止保存，但会在结果里提示。
  * 下载约束：只用 https；重定向只跟随同站（beeesim.com 与 www 互通），最多 3 次；单个文件解压后最多 32 MB（超出按该文件下载失败处理，强引用的 js/css 因此整次失败）、整次同步最多 256 MB（超出立即中止）；
    第三方主机必须解析到公网地址（与 eSIM 直连同一判断），否则跳过并计入“第三方资源失败”。
  * 没有做内容哈希校验：服务器不提供校验值，Vite 文件名里的 hash 由打包图计算、无法从文件内容复算；真实性依赖 HTTPS。
* App 升级带来更新的**内置**版本时，如果之前手动固定在旧版本，会自动切到新内置版本（继承插件配置），旧版本保留可切回。
* 电脑端：`python tools\mirror.py` 把网站最新版镜像为新的**内置**版本后重新打包（`--prune 3` 只保留网页版本号最新的 3 个）。
* 版本 id = `网页版本号-入口文件hash`，例如 `2.3.6-DrmplIO0`（内置版本入口相同但首页不同时，下载版本的 id 末尾再加 `-i<首页的 CRC>`；首页再变化时 CRC 变化，会另存为一个新版本，旧版本保留）。

## 插件

插件 = 一个目录 + `plugin.json`，放在 `assets/plugins/<id>/`（所有版本可用）或 `versions/<ver>/plugins/<id>/`（只属于该版本，同 id 时覆盖内置插件）。

（下面是合法 JSON，可直接复制。`id` 必须与目录名一致，不一致时以目录名为准；`run_at`：`document_start` 在网站脚本之前同步执行，
`document_end` 以 `type=module` 方式在网站自身的模块脚本之后执行（此时 Vue 已挂载）；`required: true` 的插件不能被关闭。）

```json
{
  "id": "my-plugin",
  "name": "我的插件",
  "description": "说明",
  "version": "1.0.0",
  "author": "me",
  "order": 50,
  "default_enabled": true,
  "required": false,
  "run_at": "document_start",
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
| `BeeApp.lang()` / `BeeApp.zh()` | 网站当前语言（与网站 i18n 同规则：localStorage `lang`，否则系统语言） |

## eSIM 直连下载（es9-direct 插件，默认关闭）

网站下载 eSIM 时，所有 ES9+ 请求（InitiateAuthentication / AuthenticateClient / GetBoundProfilePackage /
HandleNotification）都发给官方代理 `/fetch/v2/plugin/esim/rsp/es9plus/execute.do`，由代理转发给运营商的 SM-DP+。
开启插件后：

* 插件接管网站对这个地址的 `fetch`，改由原生 `Es9Direct` 直接 `POST https://<SM-DP+>/gsma/rsp2/es9plus/<function>`
  （`X-Admin-Protocol` 取网站算出的 `gsma/rsp/vX.Y.Z`，请求体去掉代理专用的 `protocol` 字段），再把结果包装成代理的
  `{status, data, msg}` 格式交回网站，网站自己的进度条和错误提示照常工作。下载、写卡流程本身不变。
* **不会**悄悄退回官方代理：直连失败就报错；网站如果以后换了别的 eSIM 接口，插件会直接阻止该请求并提示（fail closed）。
* **同时阻止安装日志上传**：网站每次装卡后（成功或失败，以及手动“上传日志”）会把 `smdpAddress + matchingId`（即激活码）、EID 和完整的
  ES9+ 往返日志发到 `/fetch/v1/main/common/logger.do`。插件开启时默认拦截（设置项“阻止网站上传安装日志”）。
  开启后官方还能看到的只有与下载无关的请求（登录、固件检查等）。
* SM-DP+ 地址只接受公网域名：IP、`localhost`、`.local`、`beeesim.com` 一律拒绝。
* 证书：系统 CA + `res/raw/esim_ci_roots.pem`（GSMA RSP2 Root CI1、OISTE、Entrust 等 8 个正式 eSIM 根证书，来源与校验值见文件头）。
  SM-DP+ 的 TLS 证书大多由 GSMA CI 签发，Android 本身不信任。
  “系统 CA”指 Android 自带且用户没有停用的根证书；**用户自己安装的 CA 不信任**（与 Android 默认、WebView 一致），
  抓包证书、MDM 或被诱导安装的证书都无法解密直连流量。
* 只连接公网地址：域名解析到内网 / 本机 / 运营商 NAT 等地址时拒绝；直连（不走系统代理）时先做 DNS 解析检查，连接后再在实际用到的 socket 上复核一次。
  **例外**：系统配置了网络代理时，代理对应用屏蔽了它实际连接的地址，这时无法做公网地址检查——这是代理协议本身的限制，浏览器对系统代理也有同样的盲区，不是本应用的代码缺陷。不走代理的直连路径不受此影响。
* “宽松”证书模式：只对**下一次**下载生效。下载一开始，设置就同步落盘恢复为标准（写入失败会取消本次下载并提示，不会在设置没保存时继续），
  宽松只保存在页面内存里，用于这一次下载（同一服务器、最多 15 分钟）。所以下载中途失败、刷新、App 被杀，都不会让它一直开着。每次使用都会弹出警告。
  宽松时 eUICC 仍会校验 SM-DP+ 的签名（不会装上伪造的卡），但传输**不再保密**：中间人可以读到激活码、EID、ICCID。
  **这套“只用一次、同主机、最多 15 分钟”的节流只在插件 JS 层实现**；原生 `Es9Direct`/`BleBridge` 只认参数里的
  `"relaxed"`/`"strict"` 标志本身，不在原生层重复加这层限制——哪一层决定什么时候传 `relaxed`，就由那一层负责节流，
  原生层始终按字面执行，不会替调用方多做或少做校验。如果网站未来自己需要以别的方式触发不校验证书的直连请求，
  原生层不会额外拦着它。
* 下载开始、下载配置文件、发送通知时弹出进度提示（可关）；错误和安全提示总会弹出。
* 日志：设置 → 蓝牙日志 →“eSIM 直连（已保存）”，前缀 `[eSIM直连]`，保存在外部专属目录的 `logs/esim.log`（最多约 256 KB，App 重启不丢，
  不参与备份 / 换机迁移）：服务器、ES9+ 功能、HTTP 状态、`functionExecutionStatus` 与 subjectCode/reasonCode、耗时、
  TLS 失败时的证书链、被阻止的日志上传。**不记录请求/响应内容**（含 eUICC 身份和会话签名数据）。
  可在日志页清空；“清除网页数据”也会一并删除。
* “阻止网站上传安装日志”可以关闭（例如要把日志发给官方客服），关闭后网站照常上传。
* eSIM 直连拦截的是网站对本域（含 `www.beeesim.com`）发出的 `fetch`/`XHR`/`navigator.sendBeacon`；这是插件的覆盖范围，
  不是通用的网络沙箱——网站若改用其它跨域地址、Worker 等方式发请求，不在拦截范围内。

## 已知问题（来自官方网页，等待官方修复）

* SM-DP+（或处于中间人位置的一方）返回的 `statusCodeData.message` 等错误文案，网页自己的代码会不转义地通过
  `innerHTML` 渲染到弹窗里。这是 `assets/versions/<id>/site/` 下网页自身的代码（本项目不修改网页源码），通过官方代理
  下载时会遇到（开启 es9-direct 直连时，这些文字由插件交给网页，插件会先做 HTML 转义作为缓解）；等官方修复网页的转义问题后，同步新版网页即可去掉这条记录。

## 数据存储位置

* 已下载的网页版本、蓝牙/eSIM 日志都保存在外部专属目录 `/storage/emulated/0/Android/data/<package>/files/`（`versions/`、`logs/` 子目录）——无需 root、无需任何存储权限即可读写，也是用户用文件管理器能直接看到的位置。
* App/插件设置（原来的系统 SharedPreferences）同样保存在这个目录下的 `prefs/` 子目录（JSON 文件）。第一次用到某份设置而对应
  JSON 还不存在时，从旧的 `shared_prefs/<名称>.xml` 导入，写好 JSON 后删除该 xml。每次写入前把当前文件改名为 `<名称>.json.bak`
  （上一份完整设置）再换上新文件；某份 JSON 损坏读不出来时，原文件改名为 `<名称>.json.bad-<时间>` 保留（回退期间留在内部存储的留底会在合并时挪到外部 `prefs/`），并从 `.bak` 恢复（最多
  丢最后一次改动），`.bak` 也不可用才恢复默认。后台写入（apply）在两个界面的 onPause 时等待落盘，切到后台后被系统杀进程也不丢设置。
* 老版本升级上来的用户：每次冷启动都会把内部存储里还剩的 `versions/`、`logs/` 逐文件合并到外部目录，每个文件合并完立即删除内部的；中途失败
  下次冷启动接着合并（外部已有的完整文件不覆盖；外部文件若是内部文件的截断前缀——旧版本迁移中断留下的半成品——则用内部完整文件替换；
  `esim.log` 追加合并：追加先写临时文件再整体替换，内部这段内容只要已出现在外部文件任意位置就不再追加；删内部源之前先 fsync 目标文件）。
  残留的极小窗口：rename 之后的目录项本身没有 fsync（Java 层不易对目录 fsync），若恰好在 rename 与删内部源之间掉电，外部文件可能仍是旧版本而内部源已删除；仅影响日志追加合并，不影响网页与设置。
* 外部存储偶尔不可用（极少见）时，那一次运行的数据临时写到内部存储；之后外部可用时：`versions/`、`logs/` 按上一条合并回去，
  设置文件按键合并（外部已有的值优先，只补外部没有的键）后删除内部副本。内部存储只在这种回退期间短暂存放 App 数据。
* 不在此目录的只有**系统 WebView 自己的数据**（Cookie、网页 localStorage/IndexedDB、HTTP 缓存，以及 WebView 写的
  `shared_prefs/WebViewChromiumPrefs.xml` 等）：位置由系统 WebView 决定，App 无法改到外部目录；“清除网页数据”清除的就是这部分。

## 已知限制（平台约束与有意取舍，非网页源码问题）

* 页面切换时旧页面调用的作废依赖“文档序号”（见上文“页面切换”）。一个极少见的时序下会误判：某个页面提交后、系统通知
  “页面已开始”之前，又发起了一次同一地址的导航，而那次导航最终没有提交（首页已返回但被取消，或者根本没有返回首页）；
  或者先提交的是 404、图片这类不会报到的页面。这时正在显示的页面之后的原生调用会报 `AbortError`（不会卡住）；
  `bridge.js` 启动时的报到被 `AbortError` 拒绝时会自动重新加载一次（`sessionStorage` 防循环），通常无需手动刷新。改了设置后 App 会重新加载页面，
  这次重新加载如果被中断（极少见），也是同样的表现。
* 设置页的 `BeeShell` 接口按“主框架 URL 的 host”校验（与主页面不同，没有文档令牌）。设置页本身不含任何 iframe，正常无法被跨源内容调用；
  Android 9 以下 `addJavascriptInterface` 对子框架可见，属于纵深防御上的小缺口，当前没有可利用路径。

* 内置（随 APK 资源打包的）源码版本在设备上是只读的，无法原地更新。同步时如果入口脚本与某个内置版本相同，会再逐字节比较网页首页 `index.html`：
  一致才提示“已是最新”；不一致（只改了 meta 标签、title、favicon 链接等）则继续完整下载，另存为一个已下载版本（版本 id 末尾带 `-i<首页的 CRC>` 以区别于内置版本）。
  已下载（非内置）的版本在 id 相同时按内容逐文件同步（首页、同路径的静态图片 / 字体等有变化都会覆盖）。
* 剪贴板读取（`navigator.clipboard.readText`）必须由用户手势触发；WebView 太旧（约 Chrome 72 以前，没有
  `navigator.userActivation`）时 App 无法确认是否有手势，一律拒绝（`NotAllowedError`），网页的“粘贴”按钮在这类旧内核上
  不可用，需要手动长按输入框粘贴。复制（写入剪贴板）不受影响。这是有意取舍：宁可不读，也不让网页在没有手势时读剪贴板。
* `webbluetooth.js` 的 GATT 事件逐层用原生 `dispatchEvent` 派发：`stopImmediatePropagation()` 能阻止继续冒泡和本层的 `on<type>` 回调，
  但同一对象上排在后面的 `addEventListener` 监听器仍会执行（网页目前每个对象只挂一个监听器）。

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

输出在 `app/build/outputs/apk/`。`dist/` 只是本地存放发布包的目录（已 gitignore，APK 通过 GitHub Release 发布）。

**正式签名**：在工程根目录放 `keystore.properties`（已 gitignore）：
```
storeFile=C:/path/release.jks
storePassword=...
keyAlias=...
keyPassword=...
```
没有这个文件时 release 回退到 debug 签名，构建日志会给出警告。`res/xml/shortcuts.xml` 的 `targetPackage` 必须等于 applicationId，构建时会自动检查。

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
* 运行前自动：唤醒屏幕、充电时保持亮屏（结束后恢复）、授予蓝牙/相机权限。需要 debug 包（WebView 可调试）。
* 连了多台设备时用环境变量 `ADB_SERIAL` 指定。adb 依次取：环境变量 `ADB` → `ANDROID_HOME` / `ANDROID_SDK_ROOT` 下的 `platform-tools` → `local.properties` 的 `sdk.dir`（Android Studio 自动生成、已 gitignore）→ PATH 里的 `adb`；`--install` 构建用 `JAVA_HOME` 里的 JDK 17。没有匹配的套件或 0 项检查都按失败处理。
* offline 测试只读 Wi-Fi / 移动数据的**开关**设置（不是当前连接），结束后按原开关恢复，并核对两个开关确实回到原值（原来有开着的还要等网络恢复）；读不到开关时该测试直接失败、不改动网络。
