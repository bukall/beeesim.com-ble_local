// 设备端测试套件的共用辅助函数（debug 构建；必须启用 WebView 调试）。
// 一切都通过 adb + App 各 WebView 的 Chrome DevTools Protocol 完成。
'use strict';
const { execFileSync } = require('child_process');
const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..', '..');
// adb：优先 $ADB，否则取 $ANDROID_HOME / $ANDROID_SDK_ROOT / local.properties 里的 <sdk>/platform-tools/adb
// （sdk.dir，由 Android Studio 写入，已 gitignore），再否则用 PATH 中的 "adb"。仓库里不写任何本机路径。
function findAdb() {
  if (process.env.ADB) return process.env.ADB;
  const exe = process.platform === 'win32' ? 'adb.exe' : 'adb';
  let sdk = process.env.ANDROID_HOME || process.env.ANDROID_SDK_ROOT;
  if (!sdk) {
    try {
      const m = fs.readFileSync(path.join(ROOT, 'local.properties'), 'utf8').match(/^sdk\.dir=(.*)$/m);
      if (m) sdk = m[1].trim().replace(/\\(.)/g, '$1');   // properties 转义：C\:\\x -> C:\x
    } catch (e) { }
  }
  const p = sdk ? path.join(sdk, 'platform-tools', exe) : null;
  return p && fs.existsSync(p) ? p : exe;
}
const ADB = findAdb();
const PKG = process.env.PKG || 'com.beeesim.ble.offline';
const MAIN = PKG + '/com.beeesim.ble.MainActivity';
const SETTINGS = PKG + '/com.beeesim.ble.SettingsActivity';
const OUT = process.env.TEST_OUT || path.join(ROOT, 'test-shots', 'latest');
fs.mkdirSync(OUT, { recursive: true });

const sleep = (ms) => new Promise(r => setTimeout(r, ms));

// 连接了多部手机时，每条命令都使用 ADB_SERIAL（或第一台设备）。
let serial = process.env.ADB_SERIAL || null;
function withSerial(args) {
  if (args[0] === 'devices') return args;
  if (!serial) {
    const l = execFileSync(ADB, ['devices'], { encoding: 'utf8' }).split('\n').slice(1).filter(x => /\tdevice\s*$/.test(x));
    if (l.length) serial = l[0].split('\t')[0];
  }
  return serial ? ['-s', serial, ...args] : args;
}
/** 返回 stdout（失败时加上 stderr）。非 shell 命令的失败会被报告，而不是吞掉。 */
function adb(...args) {
  try {
    return execFileSync(ADB, withSerial(args), { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 64 << 20 }).trim();
  } catch (e) {
    const out = ((e.stdout || '') + (e.stderr || '')).trim();
    // "shell" 的退出码往往是有意义的（grep / pidof 什么也没找到）：只对 adb 本身的失败发出警告
    if (args[0] !== 'shell') console.warn(`  [adb ${args.slice(0, 2).join(' ')}] failed: ${out.split('\n')[0]}`);
    return out;
  }
}
function adbBin(...args) {
  return execFileSync(ADB, withSerial(args), { stdio: ['ignore', 'pipe', 'ignore'], maxBuffer: 64 << 20 });
}
/** 与 adb() 类似，但失败时会抛出异常（用于失败必须中止运行的步骤，例如安装 APK） */
function adbStrict(...args) {
  try {
    return execFileSync(ADB, withSerial(args), { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 64 << 20 }).trim();
  } catch (e) {
    // 第一行往往只是进度（"Performing Streamed Install"）：报告说明原因的那一行
    // （adb: failed... / Failure [...] / error:），否则报告最后一个非空行
    const lines = ((e.stdout || '') + '\n' + (e.stderr || '')).split(/\r?\n/).map(s => s.trim()).filter(Boolean);
    const why = lines.find(s => /failure|failed|error/i.test(s)) || lines[lines.length - 1] || ('exit code ' + e.status);
    const what = args[0] === 'shell' ? ['shell', args[1]].join(' ') : args.slice(0, 2).join(' ');
    throw new Error(`adb ${what} failed: ${why}`);
  }
}
const shell = (cmd) => adb('shell', cmd);
const shellStrict = (cmd) => adbStrict('shell', cmd);

// ------------------------------------------------------------------ 设备状态
function device() {
  const list = adb('devices').split('\n').slice(1).filter(l => /\tdevice\s*$/.test(l)).map(l => l.split('\t')[0]);
  if (!list.length) throw new Error('no adb device connected');
  if (serial && !list.includes(serial)) throw new Error('ADB_SERIAL ' + serial + ' not connected (' + list.join(', ') + ')');
  if (!serial) serial = list[0];
  if (list.length > 1) console.log('  several devices attached, using ' + serial + ' (set ADB_SERIAL to choose)');
  return serial;
}
let savedStayOn = null;   // 第一次 wakeAndUnlock 之前用户的“充电时保持唤醒”设置值
function wakeAndUnlock() {
  shellStrict('input keyevent KEYCODE_WAKEUP');
  if (savedStayOn === null) {
    const v = shellStrict('settings get global stay_on_while_plugged_in').trim();
    savedStayOn = /^\d+$/.test(v) ? v : '0';
  }
  shellStrict('svc power stayon usb');          // 插着线时保持屏幕常亮（由 restoreScreen 撤销）
  shell('wm dismiss-keyguard');                 // 旧系统可能没有这个命令：失败不致命
  return !/isKeyguardShowing=true/.test(shell('dumpsys window | grep isKeyguardShowing'));
}
/** 撤销 wakeAndUnlock 设置的“充电时保持唤醒”，让手机在运行结束后恢复正常 */
function restoreScreen() {
  if (!hasDevice() || savedStayOn === null) return;
  shellStrict('settings put global stay_on_while_plugged_in ' + savedStayOn);   // 恰好恢复为用户之前的值
}
/** 测试运行需要运行时权限；一个待处理的系统权限对话框会阻塞一切 */
function grantPermissions() {
  if (/GrantPermissionsActivity/.test(topActivity())) { back(); }
  const sdk = parseInt(shellStrict('getprop ro.build.version.sdk'), 10) || 0;
  // Android 12+ 用 BLUETOOTH_SCAN/CONNECT；更早的版本只有位置权限（对不存在的权限执行 pm grant 会失败）
  const perms = sdk >= 31 ? ['BLUETOOTH_SCAN', 'BLUETOOTH_CONNECT', 'CAMERA'] : ['ACCESS_FINE_LOCATION', 'CAMERA'];
  for (const perm of perms) shellStrict(`pm grant ${PKG} android.permission.${perm}`);
  // dumpsys 里还有次要用户（如小米的第二空间 User 999）的权限块，它们的 granted=false 不能算到当前用户头上：
  // 只取当前用户的 runtime permissions 段来核对
  const user = shellStrict('am get-current-user').trim();
  const dump = shell(`dumpsys package ${PKG}`);
  const at = dump.indexOf('User ' + user + ':');
  if (at < 0) return false;
  const rest = dump.slice(at);
  const next = rest.slice(1).search(/\n\s*User \d+:/);
  const block = next >= 0 ? rest.slice(0, next + 1) : rest;
  const rt = block.indexOf('runtime permissions:');
  if (rt < 0) return false;
  const section = block.slice(rt);
  return perms.every(p => new RegExp(p + ': granted=true').test(section));
}
function pid() { return shell('pidof ' + PKG).split(/\s+/)[0] || ''; }
function startMain({ fresh = false } = {}) {
  if (fresh) shell('am force-stop ' + PKG);
  shell('am start -n ' + MAIN);
}
/** flags：例如 0x10008000 = NEW_TASK|CLEAR_TASK，即启动器启动静态快捷方式时使用的值 */
function startSettings(page, flags) {
  shell('am start' + (flags ? ' -f ' + flags : '') + ' -n ' + SETTINGS + (page ? ' --es page ' + page : ''));
}
/** 屏幕上某个像素（设备像素）的颜色，从原始 screencap 中读取：{r, g, b} */
function pixel(x, y) {
  const buf = adbBin('exec-out', 'screencap');
  const w = buf.readUInt32LE(0), h = buf.readUInt32LE(4);
  const header = buf.length - w * h * 4;           // 12 或 16 字节，取决于 Android 版本
  const o = header + (Math.round(y) * w + Math.round(x)) * 4;
  return { r: buf[o], g: buf[o + 1], b: buf[o + 2], w, h };
}
function topActivity() {
  const m = shell('dumpsys activity activities | grep -m1 -E "topResumedActivity|ResumedActivity"').match(/(\S+\/\S+)\s/);
  return m ? m[1] : '';
}
function statusBarPx() {
  // Android 14+ 输出 InsetsSource type=ITYPE_STATUS_BAR frame=[0,0][1080,100]；旧版本是 type=statusBars frame=...
  const out = shell('dumpsys window | grep -m1 -E "type=statusBars frame|ITYPE_STATUS_BAR frame"');
  const m = out.match(/frame=\[\d+,\d+\]\[\d+,(\d+)\]/);
  return m ? +m[1] : 0;
}
function tapPx(x, y) { shell(`input tap ${Math.round(x)} ${Math.round(y)}`); }
function swipePx(x1, y1, x2, y2, ms = 300) { shell(`input swipe ${Math.round(x1)} ${Math.round(y1)} ${Math.round(x2)} ${Math.round(y2)} ${ms}`); }
function back() { shell('input keyevent KEYCODE_BACK'); }
function screenshot(name) {
  const file = path.join(OUT, name + '.png');
  fs.writeFileSync(file, adbBin('exec-out', 'screencap', '-p'));
  return file;
}
/** 连接了 adb 设备时为 true（否则 logcat 会永远阻塞在 "waiting for device"） */
function hasDevice() { return /\tdevice\s*$/m.test(adb('devices')); }
function logcat(tags = ['BeeSIM', 'BeeBLE', 'BeeSync', 'BeeShell', 'AndroidRuntime']) {
  if (!hasDevice()) return '';
  return adb('logcat', '-d', '-v', 'time', '-s', ...tags.map(t => t + ':*'));
}
function clearLog() { if (hasDevice()) adb('logcat', '-c'); }
/** 当前的 Wi-Fi / 移动数据开关，便于测试精确恢复用户原来的状态 */
// 读取的是用户的“开关”，而不是当前的连接：连着 Wi-Fi 时 Android 通常不会保持任何
// 蜂窝网络在线，所以“有没有蜂窝 NetworkAgent”会错误地报告数据已关，恢复步骤随后就会
// 把用户的移动数据关掉。读不出来的开关为 null（未知）：绝不猜测——需要切换它的测试拒绝运行（见 offline.test.js）。
function networkState() {
  const num = (k) => { const v = shell('settings get global ' + k).trim(); return /^[0-9]+$/.test(v) ? v !== '0' : null; };
  // 双卡系统按 SIM 分别保存开关（mobile_data1、mobile_data2...），可能不设置不带后缀的键
  let data = num('mobile_data');
  if (data === null) {
    const per = [1, 2].map(i => num('mobile_data' + i)).filter(v => v !== null);
    if (per.length) data = per.some(Boolean);
  }
  let wifi = num('wifi_on');
  if (wifi === null) {
    const st = shell('cmd wifi status 2>/dev/null | head -1');
    wifi = /Wifi is enabled/.test(st) ? true : /Wifi is disabled/.test(st) ? false : null;
  }
  return { wifi, data };
}
/** 打开/关闭 Wi-Fi + 移动数据（或恢复已保存的状态；null = 未知开关则不动它）。务必在 finally 块中恢复！ */
function network(on, saved) {
  const wifi = saved ? saved.wifi : on, data = saved ? saved.data : on;
  if (wifi !== null) {
    shell(wifi ? 'svc wifi enable' : 'svc wifi disable');
    shell(wifi ? 'cmd wifi set-wifi-enabled enabled' : 'cmd wifi set-wifi-enabled disabled');
  }
  if (data !== null) shell(data ? 'svc data enable' : 'svc data disable');
}
/** “有默认网络” – 许多网络屏蔽了 ICMP ping，所以去问 connectivity 服务 */
function online() {
  const m = shell('dumpsys connectivity | grep -m1 "Active default network"');
  return /Active default network: \d+/.test(m);
}
async function waitOnline(want, timeout = 30000) {
  const t0 = Date.now();
  while (Date.now() - t0 < timeout) { if (online() === want) return true; await sleep(1500); }
  return false;
}

// ------------------------------------------------------------------ CDP
let portSeq = 9500 + Math.floor(Math.random() * 300);
async function page(match, { timeout = 15000 } = {}) {
  const t0 = Date.now();
  let lastErr;
  while (Date.now() - t0 < timeout) {
    try {
      const p = pid();
      if (!p) throw new Error('app not running');
      const port = ++portSeq;
      adb('forward', 'tcp:' + port, 'localabstract:webview_devtools_remote_' + p);
      try {
        const list = await (await fetch(`http://127.0.0.1:${port}/json`)).json();
        const target = list.filter(x => x.type === 'page' && x.url.includes(match)).pop();
        if (!target) throw new Error('no page matching ' + match + ' in ' + JSON.stringify(list.map(x => x.url)));
        return await connect(target.webSocketDebuggerUrl, target.url, port);
      } catch (e) { adb('forward', '--remove', 'tcp:' + port); throw e; }   // 不遗留端口转发
    } catch (e) { lastErr = e; await sleep(600); }
  }
  throw lastErr;
}
async function connect(wsUrl, url, port) {
  const ws = new WebSocket(wsUrl);
  await new Promise((r, j) => { ws.onopen = r; ws.onerror = () => j(new Error('ws error')); });
  let id = 0;
  const pend = {}, listeners = [];
  ws.onmessage = (m) => {
    const d = JSON.parse(m.data);
    const p = d.id && pend[d.id];
    if (p) { delete pend[d.id]; p.resolve(d); } else listeners.forEach(f => f(d));
  };
  // 每个 DevTools 调用都有超时：页面关闭 / socket 断开必须让该步骤失败，而不是让整个运行挂起
  const send = (method, params = {}, timeout = 60000) => new Promise((resolve, reject) => {
    // 已关闭的 socket 会悄悄丢弃消息：立即失败，而不是等到超时
    if (ws.readyState !== 1) return reject(new Error('DevTools socket closed: ' + method));
    const i = ++id;
    const t = setTimeout(() => { delete pend[i]; reject(new Error('CDP timeout: ' + method)); }, timeout);
    pend[i] = {
      resolve: (d) => { clearTimeout(t); resolve(d); },
      reject: (e) => { clearTimeout(t); reject(e); }
    };
    try { ws.send(JSON.stringify({ id: i, method, params })); } catch (e) { clearTimeout(t); delete pend[i]; reject(e); }
  });
  // 断开时让所有挂起的调用以失败结束（不能伪造成功结果，否则 shot() 等非 ev() 调用会把断开当成功）
  ws.onclose = () => { Object.keys(pend).forEach(k => { const p = pend[k]; delete pend[k]; p.reject(new Error('DevTools socket closed')); }); };
  const ev = async (expr) => {
    const r = await send('Runtime.evaluate', { expression: expr, awaitPromise: true, returnByValue: true, userGesture: true });
    if (r.result.exceptionDetails) throw new Error('JS: ' + (r.result.exceptionDetails.exception?.description || r.result.exceptionDetails.text));
    return r.result.result.value;
  };
  const waitFor = async (expr, timeout = 10000, step = 250) => {
    const t0 = Date.now();
    while (Date.now() - t0 < timeout) {
      try { const v = await ev(expr); if (v) return v; } catch (e) { }
      await sleep(step);
    }
    return null;
  };
  const shot = async (name) => {
    const r = await send('Page.captureScreenshot', { format: 'jpeg', quality: 65 });
    if (r.result && r.result.data) fs.writeFileSync(path.join(OUT, name + '.jpg'), Buffer.from(r.result.data, 'base64'));
  };
  /** 在此 WebView 的某个 CSS 像素点上真实地点击一下（WebView 从状态栏下方开始） */
  const tapCss = async (x, y, offsetTopPx) => {
    const dpr = await ev('devicePixelRatio');
    tapPx(x * dpr, (offsetTopPx == null ? statusBarPx() : offsetTopPx) + y * dpr);
  };
  return { ws, send, ev, waitFor, shot, tapCss, on: (f) => listeners.push(f), url, close: () => { try { ws.close(); } catch (e) { } if (port) adb('forward', '--remove', 'tcp:' + port); } };
}

// ------------------------------------------------------------------ 报告
function short(v) {
  const s = typeof v === 'string' ? v : JSON.stringify(v);
  return s && s.length > 240 ? s.slice(0, 240) + '…' : s;
}
class Suite {
  constructor(name) { this.name = name; this.results = []; this.t0 = Date.now(); }
  check(name, ok, info) {
    this.results.push({ name, ok: !!ok, info });
    console.log(`  ${ok ? 'PASS' : 'FAIL'}  ${name}${info !== undefined ? '  ' + short(info) : ''}`);
    return !!ok;
  }
  /** 运行 fn，抛出的错误算作一次失败的检查 */
  async step(name, fn) {
    try { return await fn(); } catch (e) { this.check(name, false, String(e.message || e)); return null; }
  }
  done() {
    const pass = this.results.filter(r => r.ok).length;
    const rep = { suite: this.name, pass, total: this.results.length, seconds: +((Date.now() - this.t0) / 1000).toFixed(1), results: this.results };
    fs.writeFileSync(path.join(OUT, this.name + '.json'), JSON.stringify(rep, null, 1));
    console.log(`[${this.name}] ${pass}/${this.results.length} passed (${rep.seconds}s)`);
    return rep;
  }
}
async function runSuite(name, fn) {
  console.log(`\n=== ${name} ===`);
  const s = new Suite(name);
  try { await fn(s); } catch (e) { s.check('suite crashed', false, String(e.stack || e)); }
  return s.done();
}
/** 在测试套件文件末尾调用：使 `node tools/test/<suite>.js` 可以单独运行它 */
function standalone(mod, name, fn) {
  if (require.main !== mod) return;
  device();
  try {
    if (!wakeAndUnlock()) console.log('WARNING: screen is locked – unlock the phone');
    if (!grantPermissions()) { console.log('Bluetooth permissions could not be granted, stopping'); process.exit(2); }
  } catch (e) { console.log(e.message + ', stopping'); process.exit(2); }
  runSuite(name, fn).then(r => { restoreScreen(); process.exit(r.total > 0 && r.pass === r.total ? 0 : 1); });
}

module.exports = {
  ROOT, ADB, PKG, OUT, sleep, adb, shell, device, hasDevice, wakeAndUnlock, restoreScreen, pixel, grantPermissions, pid, startMain, startSettings, topActivity,
  statusBarPx, tapPx, swipePx, back, screenshot, logcat, clearLog, network, networkState, online, waitOnline, page, Suite, runSuite, standalone, adbStrict
};
