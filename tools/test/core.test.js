// Core unit test (no phone needed): runs core/bridge.js + core/webbluetooth.js in a Node VM against a
// mocked native bridge and replays the exact Web Bluetooth call sequence used by beeesim.com/ble.
// Also loads every plugin's main.js to catch syntax/runtime errors at load time.
'use strict';
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const { Suite } = require('./lib');

const ASSETS = path.join(__dirname, '..', '..', 'app', 'src', 'main', 'assets');
const S = (u) => '0000' + u + '-0000-1000-8000-00805f9b34fb';

function makeContext(log) {
  const ctx = {
    console: { log() {}, error: console.error, warn() {} }, Promise, setTimeout, clearTimeout, setInterval, clearInterval,
    Uint8Array, ArrayBuffer, DataView, JSON, Object, Error, TypeError, EventTarget, Event, DOMException, atob, btoa, String, Math, Date, RegExp, Array, Map, Set
  };
  ctx.window = ctx;
  ctx.navigator = { language: 'zh-CN' };
  ctx.location = { pathname: '/ble/', href: 'https://beeesim.com/ble/', origin: 'https://beeesim.com' };
  ctx.URL = URL; ctx.Response = Response; ctx.Headers = Headers;
  ctx.XMLHttpRequest = class { open() {} send() {} };
  ctx.history = { pushState() {}, replaceState() {} };
  ctx.addEventListener = () => {};
  ctx.requestAnimationFrame = (f) => setTimeout(f, 0);
  ctx.innerWidth = 400; ctx.innerHeight = 800;
  ctx.localStorage = { _d: {}, getItem(k) { return this._d[k] || null; }, setItem(k, v) { this._d[k] = String(v); } };
  ctx.HTMLAnchorElement = class extends EventTarget { click() {} };
  ctx.MutationObserver = class { observe() {} };
  const el = () => ({ style: { setProperty() {} }, classList: { add() {}, remove() {}, toggle() {} }, setAttribute() {}, removeAttribute() {}, toggleAttribute() {}, getAttribute() { return null; },
    appendChild() {}, insertBefore() {}, remove() {}, addEventListener() {}, querySelector: () => el(),
    get firstChild() { return { setAttribute() {}, getAttribute() { return null; } }; },
    attachShadow() { return { innerHTML: '', querySelector: () => el(), addEventListener() {}, appendChild() {} }; } });
  ctx.document = { head: {}, body: el(), documentElement: el(), readyState: 'complete', addEventListener() {}, querySelector() { return null; }, createElement: el };
  ctx.__origFetchCalls = [];
  ctx.fetch = (u) => { ctx.__origFetchCalls.push(String(u)); return Promise.resolve(new Response('{"status":200,"data":"proxy"}')); };
  ctx.__BEE_BOOT__ = { site: { id: 'test', webVersion: '2.3.6' }, plugins: [], theme: 'oled', token: 'T0KEN' };
  ctx.BeeBLE = {
    invoke(token, id, method, args) {
      if (token !== 'T0KEN') { log.push('BAD-TOKEN:' + method); return; }
      args = JSON.parse(args);
      log.push(method);
      (ctx.__calls = ctx.__calls || []).push({ id, method, args });
      const ok = (v) => setTimeout(() => ctx.__beeBLE._resolve(id, v), 1);
      const bad = (n, m) => setTimeout(() => ctx.__beeBLE._reject(id, n, m), 1);
      switch (method) {
        case 'requestDevice': return ok({ id: 'AA:BB', name: args[0].filters[0].namePrefix + '-1234' });
        case 'connect': case 'disconnect': case 'startNotify': case 'setThemeColor': case 'setSystemBars': case 'setPluginSetting':
        case 'keepScreenOn': case 'prepareScan': case 'startScan': case 'stopScan': case 'toast': case 'log': case 'esimLog': return ok(null);
        case 'es9': return ok(ctx.__es9 ? ctx.__es9(args) : { error: 'no es9 mock' });
        case 'getServices': return ok([{ uuid: S('1800'), instance: 1, isPrimary: true }, { uuid: S('ae30'), instance: 9, isPrimary: true }]);
        case 'getCharacteristics': return ok([
          { uuid: S('ae01'), instance: 10, properties: { writeWithoutResponse: true, notify: false } },
          { uuid: S('ae02'), instance: 12, properties: { writeWithoutResponse: false, notify: true } }]);
        case 'write':
          ok(null);
          setTimeout(() => ctx.__beeBLE._event('notify', { device: 'AA:BB', service: S('ae30'), serviceInstance: 9, uuid: S('ae02'), instance: 12, value: args[5] }), 5);
          return;
        default: return bad('NotSupportedError', method);
      }
    }
  };
  vm.createContext(ctx);
  return ctx;
}

async function run(s) {
  const log = [];
  const ctx = makeContext(log);
  for (const f of ['bridge.js', 'webbluetooth.js']) vm.runInContext(fs.readFileSync(path.join(ASSETS, 'core', f), 'utf8'), ctx, { filename: f });
  s.check('BeeApp + navigator.bluetooth installed', !!ctx.BeeApp && !!ctx.navigator.bluetooth);

  const nav = ctx.navigator;
  const device = await nav.bluetooth.requestDevice({ filters: [{ namePrefix: 'BeeSIM' }], optionalServices: [S('ae30')] });
  s.check('requestDevice', device.name === 'BeeSIM-1234', device.name);
  let disc = 0;
  device.addEventListener('gattserverdisconnected', () => disc++);
  const server = await device.gatt.connect();
  s.check('gatt.connect', device.gatt.connected);
  const services = await server.getPrimaryServices();
  s.check('only services from filters/optionalServices are exposed (0x1800 hidden)', services.length === 1 && services[0].uuid === S('ae30'), services.map(x => x.uuid));
  let blocked = null;
  try { await server.getPrimaryService(0x1812); } catch (e) { blocked = e.name; }
  s.check('blocklisted service (HID 0x1812) -> SecurityError like Chrome', blocked === 'SecurityError', blocked);
  let badFilter = null;
  try { await nav.bluetooth.requestDevice({ filters: [{ manufacturerData: [{ companyIdentifier: 1 }] }] }); } catch (e) { badFilter = e.name; }
  s.check('unsupported filter is refused instead of matching every device', badFilter === 'NotSupportedError', badFilter);
  let emptyEx = null;
  try { await nav.bluetooth.requestDevice({ filters: [{ namePrefix: 'BeeSIM' }], exclusionFilters: [] }); } catch (e) { emptyEx = e.name; }
  s.check('empty exclusionFilters -> TypeError (spec)', emptyEx === 'TypeError', emptyEx);
  const chars = await services[0].getCharacteristics();
  let write, got = null;
  for (const c of chars) {
    if (c.properties.writeWithoutResponse) write = c;
    else if (c.properties.notify) (await c.startNotifications()).addEventListener('characteristicvaluechanged', (e) => { got = new Uint8Array(e.target.value.buffer); });
  }
  await write.writeValue(new Uint8Array([0x80, 0xe2, 0x91, 0x00]));
  await new Promise(r => setTimeout(r, 30));
  s.check('write + notification round trip', got && got.join(',') === '128,226,145,0', got && [...got]);
  // bubbling characteristic -> service -> device, stopPropagation on the characteristic ends it
  let onDev = 0, srvTarget = null;
  device.addEventListener('characteristicvaluechanged', (e) => { onDev++; srvTarget = e.target; });
  await write.writeValue(new Uint8Array([1]));
  await new Promise(r => setTimeout(r, 30));
  const bubbled = onDev === 1 && srvTarget && srvTarget.uuid === S('ae02');
  const notifyChar = chars.find(c => c.properties.notify);
  notifyChar.addEventListener('characteristicvaluechanged', (e) => e.stopPropagation());
  await write.writeValue(new Uint8Array([2]));
  await new Promise(r => setTimeout(r, 30));
  s.check('notification bubbles to the device with the characteristic as target; stopPropagation stops it', bubbled && onDev === 1, { onDev });
  let blockedChar = null;
  try { await services[0].getCharacteristic(0x2a03); } catch (e) { blockedChar = e.name; }
  s.check('blocklisted characteristic -> SecurityError', blockedChar === 'SecurityError', blockedChar);
  device.gatt.disconnect();
  s.check('disconnect fires gattserverdisconnected once', !device.gatt.connected && disc === 1);
  ctx.__beeBLE._event('disconnected', { device: 'AA:BB' });
  s.check('late native disconnect does not fire twice', disc === 1);
  s.check('wakeLock + clipboard polyfilled', !!nav.wakeLock && !!nav.clipboard && typeof nav.clipboard.writeText === 'function');

  // bridge security / page-change safety
  s.check('every native call carries the page token', !log.some(m => m.startsWith('BAD-TOKEN')));
  s.check('token is not left in window.__BEE_BOOT__', ctx.__BEE_BOOT__.token === undefined);
  s.check('call ids start at a random offset (late answers of a previous page cannot match)', ctx.__calls[0].id > 1, ctx.__calls[0].id);

  // wake lock: native, the screen stays on until the LAST sentinel is released
  const before = ctx.__calls.length;
  const wa = await nav.wakeLock.request('screen'), wb = await nav.wakeLock.request('screen');
  await wa.release();
  const offEarly = ctx.__calls.slice(before).some(c => c.method === 'keepScreenOn' && c.args[0] === false);
  await wb.release();
  const offLast = ctx.__calls.slice(before).some(c => c.method === 'keepScreenOn' && c.args[0] === false);
  s.check('wakeLock released only after the last sentinel', !offEarly && offLast);

  // every plugin: manifest valid + main.js loads
  const pdir = path.join(ASSETS, 'plugins');
  for (const id of fs.readdirSync(pdir)) {
    const mf = path.join(pdir, id, 'plugin.json');
    if (!fs.existsSync(mf)) continue;
    let m;
    try { m = JSON.parse(fs.readFileSync(mf, 'utf8')); } catch (e) { s.check('plugin ' + id + ' manifest', false, e.message); continue; }
    s.check('plugin ' + id + ' manifest', m.id === id && m.name && Array.isArray(m.settings || []), m.version);
    if (id === 'es9-direct') s.check('es9-direct is opt-in (default_enabled: false)', m.default_enabled === false, m.default_enabled);
    for (const f of [...(m.js || []), ...(m.css || [])]) s.check(`plugin ${id} file ${f} exists`, fs.existsSync(path.join(pdir, id, f)));
    for (const f of m.js || []) {
      const c2 = makeContext([]);
      c2.__BEE_BOOT__.plugins = [{ id, settings: Object.fromEntries((m.settings || []).map(x => [x.key, x.default])) }];
      try {
        for (const cf of ['bridge.js', 'webbluetooth.js']) vm.runInContext(fs.readFileSync(path.join(ASSETS, 'core', cf), 'utf8'), c2);
        vm.runInContext(fs.readFileSync(path.join(pdir, id, f), 'utf8'), c2, { filename: id + '/' + f });
        await new Promise(r => setTimeout(r, 5));
        s.check(`plugin ${id} loads without error`, true);
        if (id === 'dark-mode') {
          // JS null must reach the native side as JSON null (BleBridge.optStr), not as a color string
          const sb = (c2.__calls || []).find(c => c.method === 'setSystemBars');
          s.check('dark-mode: setSystemBars(null, color) keeps the status bar untouched', !!sb && sb.args[0] === null && /^#/.test(sb.args[1]), sb && sb.args);
        }
        if (id === 'es9-direct') await es9Checks(s, c2);
        if (id === 'ble-chooser') {
          // a second requestDevice() replaces the open sheet instead of stacking two choosers / scans
          const opts = { filters: [{ namePrefix: 'BeeSIM' }], optionalServices: [] };
          let first = 'pending';
          c2.BeeApp.chooser.request(opts).then(() => { first = 'resolved'; }, (e) => { first = e.name; });
          await new Promise(r => setTimeout(r, 10));
          c2.BeeApp.chooser.request(opts).catch(() => {});
          await new Promise(r => setTimeout(r, 20));
          s.check('ble-chooser: second request cancels the first one', first === 'NotFoundError', first);
        }
      } catch (e) { s.check(`plugin ${id} loads without error`, false, e.message); }
    }
  }
}

/** es9-direct: ES9+ calls of the website are answered natively in the proxy's response format */
async function es9Checks(s, c) {
  const URLP = '/fetch/v2/plugin/esim/rsp/es9plus/execute.do?action=';
  const call = (action, body) => c.fetch(URLP + action, { method: 'POST', body: JSON.stringify(body) }).then(r => r.json());
  const ok = (extra) => JSON.stringify(Object.assign({ header: { functionExecutionStatus: { status: 'Executed-Success' } } }, extra));
  let seen = null;
  c.__es9 = (a) => { seen = a; return { http: 200, body: ok({ transactionId: 'T1', serverSigned1: 'S1' }), ms: 5 }; };
  let r = await call('initiateAuthentication', { smdpAddress: 'rsp.example.com', euiccChallenge: 'AA', euiccInfo1: 'BB', protocol: 'gsma/rsp/v2.2.2' });
  s.check('es9-direct: initiateAuthentication goes native, not to the proxy', seen && seen[0] === 'rsp.example.com' && seen[1] === 'initiateAuthentication' && seen[3] === 'gsma/rsp/v2.2.2' && seen[4] === 'strict' && c.__origFetchCalls.length === 0, seen);
  s.check('es9-direct: success -> proxy envelope {status:200, data}', r.status === 200 && r.data.transactionId === 'T1' && r.data.serverSigned1 === 'S1', r);
  const toasts = (c.__calls || []).filter(x => x.method === 'toast').map(x => x.args[0]);
  s.check('es9-direct: toast shown when the download starts', toasts.some(m => /rsp\.example\.com/.test(m) && /直连/.test(m)), toasts);

  c.__es9 = () => ({ http: 200, body: JSON.stringify({ header: { functionExecutionStatus: { status: 'Failed', statusCodeData: { subjectCode: '8.2.6', reasonCode: '3.8', message: 'Refused' } } } }) });
  r = await call('authenticateClient', { transactionId: 'T1', authenticateServerResponse: 'X', smdpAddress: 'rsp.example.com' });
  s.check('es9-direct: SM-DP+ error keeps reasonCode for the site (status != 200)', r.status !== 200 && r.data.header.functionExecutionStatus.statusCodeData.reasonCode === '3.8' && /3\.8/.test(r.msg), r);

  c.__es9 = () => ({ http: 204, body: '' });
  r = await call('handleNotification', { pendingNotification: 'P', smdpAddress: 'rsp.example.com' });
  s.check('es9-direct: handleNotification 204 -> success', r.status === 200, r);

  c.__es9 = () => ({ error: 'Trust anchor for certification path not found.', tls: true });
  let err = null;
  try { await call('getBoundProfilePackage', { transactionId: 'T1', prepareDownloadResponse: 'X', smdpAddress: 'rsp.example.com' }); } catch (e) { err = e.message; }
  s.check('es9-direct: TLS failure rejects with a hint (no silent proxy fallback)', err && /证书/.test(err) && c.__origFetchCalls.length === 0, err);

  err = null;
  try { await c.fetch('/fetch/v2/plugin/esim/rsp/es11/handshake.do', { method: 'POST', body: '{}' }); } catch (e) { err = e.message; }
  s.check('es9-direct: unknown eSIM endpoint is blocked (fail closed)', err && c.__origFetchCalls.length === 0, err);

  // P1: the site's install-log upload (activation code + EID + ES9+ log) must not reach beeesim.com
  err = null;
  try { await c.fetch('/fetch/v1/main/common/logger.do?action=save', { method: 'POST', body: JSON.stringify({ eid: 'E', smdpAddress: 'rsp.example.com', matchingId: 'MID' }) }); } catch (e) { err = e.message; }
  s.check('es9-direct: install-log upload to beeesim.com is blocked', err && c.__origFetchCalls.length === 0, err);
  // Q1: the user can allow it again (setting block_logger off) - then it goes out unchanged, no "unknown endpoint"
  c.BeeApp.settings('es9-direct').block_logger = false;
  const b0 = (c.__calls || []).length;
  err = null;
  try { await c.fetch('/fetch/v1/main/common/logger.do?action=save', { method: 'POST', body: '{}' }); } catch (e) { err = e.message; }
  const unknownToast = (c.__calls || []).slice(b0).some(x => x.method === 'toast' && /不认识|Unknown/.test(x.args[0]));
  s.check('es9-direct: block_logger off -> log upload allowed (no misleading toast)', !err && c.__origFetchCalls.length === 1 && !unknownToast, { err, calls: c.__origFetchCalls, unknownToast });
  c.__origFetchCalls.length = 0;
  c.BeeApp.settings('es9-direct').block_logger = true;
  // XHR honours the same switch
  const xhrBlocked = (() => { const x = new c.XMLHttpRequest(); x.open('POST', '/fetch/v1/main/common/logger.do?action=save'); try { x.send('{}'); return false; } catch (e) { return /日志|Log/.test(e.message); } })();
  c.BeeApp.settings('es9-direct').block_logger = false;
  const xhrAllowed = (() => { const x = new c.XMLHttpRequest(); x.open('POST', '/fetch/v1/main/common/logger.do?action=save'); try { x.send('{}'); return true; } catch (e) { return false; } })();
  c.BeeApp.settings('es9-direct').block_logger = true;
  s.check('es9-direct: XHR log upload follows block_logger', xhrBlocked && xhrAllowed, { xhrBlocked, xhrAllowed });

  // P4 / Q3: relaxed TLS is consumed when the download STARTS: the setting is strict again right away,
  // the rest of THAT download (same host) stays relaxed, anything after it is strict - even when the
  // download never reaches handleNotification (BLE-side failure, reload...)
  c.BeeApp.settings('es9-direct').tls = 'relaxed';
  const before = (c.__calls || []).length;
  const modes = [];
  c.__es9 = (a) => { modes.push(a[1] + ':' + a[0] + ':' + a[4]); return { http: 200, body: ok({}) }; };
  await call('initiateAuthentication', { smdpAddress: 'rsp.example.com', protocol: 'gsma/rsp/v2.2.2' });
  const settingAfterStart = c.BeeApp.settings('es9-direct').tls;
  const warned = (c.__calls || []).slice(before).some(x => x.method === 'toast' && /宽松/.test(x.args[0]));
  await call('authenticateClient', { transactionId: 'T', smdpAddress: 'rsp.example.com' });
  await call('authenticateClient', { transactionId: 'T', smdpAddress: 'other.example.com' });   // other host: strict
  // download aborted on the BLE side: no handleNotification. Next download:
  await call('initiateAuthentication', { smdpAddress: 'rsp.example.com', protocol: 'gsma/rsp/v2.2.2' });
  await call('getBoundProfilePackage', { transactionId: 'T2', smdpAddress: 'rsp.example.com' });
  const want = ['initiateAuthentication:rsp.example.com:relaxed', 'authenticateClient:rsp.example.com:relaxed', 'authenticateClient:other.example.com:strict',
    'initiateAuthentication:rsp.example.com:strict', 'getBoundProfilePackage:rsp.example.com:strict'];
  s.check('es9-direct: relaxed TLS only for the download it started (setting reset at once)',
    settingAfterStart === 'strict' && warned && JSON.stringify(modes) === JSON.stringify(want), { settingAfterStart, warned, modes });

  // P5: with progress toasts off, an error is still shown
  c.BeeApp.settings('es9-direct').toast = false;
  const b2 = (c.__calls || []).length;
  c.__es9 = () => ({ error: 'boom' });
  try { await call('getBoundProfilePackage', { smdpAddress: 'rsp.example.com' }); } catch (e) { }
  s.check('es9-direct: errors are shown even with progress toasts off', (c.__calls || []).slice(b2).some(x => x.method === 'toast' && /boom/.test(x.args[0])));

  await c.fetch('/fetch/v1/main/user/mall.do');
  s.check('es9-direct: other website requests are untouched', c.__origFetchCalls.length === 1 && /mall\.do/.test(c.__origFetchCalls[0]), c.__origFetchCalls);
}

/** tools/mirror.py reference rules (python unit test, same cases as the JVM SiteRefsTest) */
function mirrorRules(s) {
  const { execFileSync } = require('child_process');
  const py = process.env.PYTHON || (process.platform === 'win32' && fs.existsSync('C:\\Python314\\python.exe') ? 'C:\\Python314\\python.exe' : 'python');
  try {
    const out = execFileSync(py, [path.join(__dirname, 'mirror_rules_test.py')], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] });
    s.check('mirror.py reference rules (python)', true, (out.trim().split('\n').pop() || '').trim());
  } catch (e) {
    s.check('mirror.py reference rules (python)', false, ((e.stderr || '') + (e.stdout || '') || e.message).trim().split('\n').slice(-6).join(' | '));
  }
}

const runAll = async (s) => { await run(s); mirrorRules(s); };
module.exports = runAll;
if (require.main === module) {
  const suite = new Suite('core');
  runAll(suite).catch(e => suite.check('crashed', false, e.stack)).then(() => { const r = suite.done(); process.exit(r.total > 0 && r.pass === r.total ? 0 : 1); });
}
