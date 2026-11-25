// Shared helpers for the on-device test suite (debug build; WebView debugging must be enabled).
// Everything goes through adb + the Chrome DevTools Protocol of the app's WebViews.
'use strict';
const { execFileSync } = require('child_process');
const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..', '..');
const ADB = process.env.ADB || 'C:\\AndroidDev\\sdk\\platform-tools\\adb.exe';
const PKG = process.env.PKG || 'com.beeesim.ble.offline';
const MAIN = PKG + '/com.beeesim.ble.MainActivity';
const SETTINGS = PKG + '/com.beeesim.ble.SettingsActivity';
const OUT = process.env.TEST_OUT || path.join(ROOT, 'test-shots', 'latest');
fs.mkdirSync(OUT, { recursive: true });

const sleep = (ms) => new Promise(r => setTimeout(r, ms));

function adb(...args) {
  try {
    return execFileSync(ADB, args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 64 << 20 }).trim();
  } catch (e) {
    return ((e.stdout || '') + (e.stderr || '')).trim();
  }
}
function adbBin(...args) {
  return execFileSync(ADB, args, { stdio: ['ignore', 'pipe', 'ignore'], maxBuffer: 64 << 20 });
}
const shell = (cmd) => adb('shell', cmd);

// ------------------------------------------------------------------ device state
function device() {
  const list = adb('devices').split('\n').slice(1).filter(l => /\tdevice\s*$/.test(l));
  if (!list.length) throw new Error('no adb device connected');
  return list[0].split('\t')[0];
}
function wakeAndUnlock() {
  shell('input keyevent KEYCODE_WAKEUP');
  shell('svc power stayon usb');          // keep the screen on while plugged in
  shell('wm dismiss-keyguard');
  return !/isKeyguardShowing=true/.test(shell('dumpsys window | grep isKeyguardShowing'));
}
/** test runs need the runtime permissions; a pending system permission dialog would block everything */
function grantPermissions() {
  if (/GrantPermissionsActivity/.test(topActivity())) { back(); }
  for (const perm of ['BLUETOOTH_SCAN', 'BLUETOOTH_CONNECT', 'CAMERA'])
    shell(`pm grant ${PKG} android.permission.${perm}`);
  return !/granted=false/.test(shell(`dumpsys package ${PKG} | grep -E "BLUETOOTH_(SCAN|CONNECT): granted"`));
}
function pid() { return shell('pidof ' + PKG).split(/\s+/)[0] || ''; }
function startMain({ fresh = false } = {}) {
  if (fresh) shell('am force-stop ' + PKG);
  shell('am start -n ' + MAIN);
}
function startSettings(page) {
  shell('am start -n ' + SETTINGS + (page ? ' --es page ' + page : ''));
}
function topActivity() {
  const m = shell('dumpsys activity activities | grep -m1 -E "topResumedActivity|ResumedActivity"').match(/(\S+\/\S+)\s/);
  return m ? m[1] : '';
}
function statusBarPx() {
  const m = shell('dumpsys window | grep -m1 "type=statusBars frame"').match(/frame=\[\d+,\d+\]\[\d+,(\d+)\]/);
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
function logcat(tags = ['BeeSIM', 'BeeBLE', 'BeeSync', 'BeeShell', 'AndroidRuntime']) {
  return adb('logcat', '-d', '-v', 'time', '-s', ...tags.map(t => t + ':*'));
}
function clearLog() { adb('logcat', '-c'); }
/** current Wi-Fi / mobile-data switches, so a test can restore exactly what the user had */
function networkState() {
  return {
    wifi: /Wifi is enabled/.test(shell('cmd wifi status 2>/dev/null | head -1')),
    data: /MOBILE|CELLULAR/.test(shell('dumpsys connectivity | grep -E "^  NetworkAgentInfo.*(MOBILE|CELLULAR).*INTERNET" | head -1'))
  };
}
/** Wi-Fi + mobile data on/off (or restore a saved state). Always restore in a finally block! */
function network(on, saved) {
  const wifi = saved ? saved.wifi : on, data = saved ? saved.data : on;
  shell(wifi ? 'svc wifi enable' : 'svc wifi disable');
  shell(wifi ? 'cmd wifi set-wifi-enabled enabled' : 'cmd wifi set-wifi-enabled disabled');
  shell(data ? 'svc data enable' : 'svc data disable');
}
/** "has a default network" – ICMP ping is blocked on many networks, so ask the connectivity service */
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
      const list = await (await fetch(`http://127.0.0.1:${port}/json`)).json();
      const target = list.filter(x => x.type === 'page' && x.url.includes(match)).pop();
      if (!target) throw new Error('no page matching ' + match + ' in ' + JSON.stringify(list.map(x => x.url)));
      return await connect(target.webSocketDebuggerUrl, target.url);
    } catch (e) { lastErr = e; await sleep(600); }
  }
  throw lastErr;
}
async function connect(wsUrl, url) {
  const ws = new WebSocket(wsUrl);
  await new Promise((r, j) => { ws.onopen = r; ws.onerror = () => j(new Error('ws error')); });
  let id = 0;
  const pend = {}, listeners = [];
  ws.onmessage = (m) => {
    const d = JSON.parse(m.data);
    if (d.id && pend[d.id]) { pend[d.id](d); delete pend[d.id]; } else listeners.forEach(f => f(d));
  };
  const send = (method, params = {}) => new Promise(r => { const i = ++id; pend[i] = r; ws.send(JSON.stringify({ id: i, method, params })); });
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
  /** real finger tap on a CSS-pixel point of this WebView (the WebView starts below the status bar) */
  const tapCss = async (x, y, offsetTopPx) => {
    const dpr = await ev('devicePixelRatio');
    tapPx(x * dpr, (offsetTopPx == null ? statusBarPx() : offsetTopPx) + y * dpr);
  };
  return { ws, send, ev, waitFor, shot, tapCss, on: (f) => listeners.push(f), url, close: () => { try { ws.close(); } catch (e) { } } };
}

// ------------------------------------------------------------------ reporting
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
  /** runs fn, a thrown error counts as a failed check */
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
/** call at the bottom of a suite file: lets `node tools/test/<suite>.js` run it standalone */
function standalone(mod, name, fn) {
  if (require.main !== mod) return;
  device();
  if (!wakeAndUnlock()) console.log('WARNING: screen is locked – unlock the phone');
  if (!grantPermissions()) console.log('WARNING: Bluetooth permissions missing');
  runSuite(name, fn).then(r => process.exit(r.pass === r.total ? 0 : 1));
}

module.exports = {
  ROOT, ADB, PKG, OUT, sleep, adb, shell, device, wakeAndUnlock, grantPermissions, pid, startMain, startSettings, topActivity,
  statusBarPx, tapPx, swipePx, back, screenshot, logcat, clearLog, network, networkState, online, waitOnline, page, Suite, runSuite, standalone
};
