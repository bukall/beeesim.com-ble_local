// 核心单元测试（无需手机）：在 Node VM 中针对模拟的原生桥接运行 core/bridge.js + core/webbluetooth.js，
// 并重放 beeesim.com/ble 实际使用的 Web Bluetooth 调用序列。
// 同时加载每个插件的 main.js，以便在加载时发现语法/运行时错误。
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
  ctx.XMLHttpRequest = class extends EventTarget { open() {} send() {} };
  ctx.history = { pushState() {}, replaceState() {} };
  ctx.addEventListener = () => {};
  ctx.requestAnimationFrame = (f) => setTimeout(f, 0);
  ctx.innerWidth = 400; ctx.innerHeight = 800;
  ctx.localStorage = { _d: {}, getItem(k) { return this._d[k] || null; }, setItem(k, v) { this._d[k] = String(v); } };
  ctx.HTMLAnchorElement = class extends EventTarget { click() {} };
  // bridge.js 用 new MouseEvent(...) 造可取消的副本再派发：没有它，下载测试只会走回退分支
  ctx.MouseEvent = class extends Event {
    constructor(type, init) {
      init = init || {};
      super(type, init);
      this.view = init.view; this.detail = init.detail;
      this.screenX = init.screenX; this.screenY = init.screenY;
      this.clientX = init.clientX; this.clientY = init.clientY;
      this.ctrlKey = init.ctrlKey; this.shiftKey = init.shiftKey; this.altKey = init.altKey; this.metaKey = init.metaKey;
      this.button = init.button; this.buttons = init.buttons; this.relatedTarget = init.relatedTarget;
    }
  };
  // PointerEvent 是 MouseEvent 的子类：bridge.js 重建可取消副本时要保留指针字段
  ctx.PointerEvent = class extends ctx.MouseEvent {
    constructor(type, init) {
      init = init || {};
      super(type, init);
      this.pointerId = init.pointerId; this.pointerType = init.pointerType; this.isPrimary = init.isPrimary;
      this.width = init.width; this.height = init.height; this.pressure = init.pressure;
      this.tangentialPressure = init.tangentialPressure; this.tiltX = init.tiltX; this.tiltY = init.tiltY; this.twist = init.twist;
    }
  };
  // saveUrl()：fetch(blob) -> FileReader -> 原生 saveFile（让下载测试能端到端跑通）
  ctx.FileReader = class { readAsDataURL() { this.result = 'data:application/octet-stream;base64,AA=='; setTimeout(() => this.onload && this.onload(), 0); } };
  ctx.MutationObserver = class { observe() {} };
  const el = () => ({ style: { setProperty() {} }, classList: { add() {}, remove() {}, toggle() {} }, setAttribute() {}, removeAttribute() {}, toggleAttribute() {}, getAttribute() { return null; },
    appendChild() {}, insertBefore() {}, remove() {}, addEventListener() {}, querySelector: () => el(),
    get firstChild() { return { setAttribute() {}, getAttribute() { return null; } }; },
    attachShadow() { return { innerHTML: '', querySelector: () => el(), addEventListener() {}, appendChild() {} }; } });
  ctx.__docClick = [];   // document 级的 click 监听器（bridge.js 在这里注册它的下载拦截器）
  ctx.document = { head: {}, body: el(), documentElement: el(), readyState: 'complete', addEventListener(t, f) { if (t === 'click') ctx.__docClick.push(f); }, querySelector() { return null; }, createElement: el };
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
        case 'keepScreenOn': case 'prepareScan': case 'startScan': case 'stopScan': case 'toast': case 'log': case 'esimLog': case 'hello': return ok(null);
        case 'saveFile': return ok('/sdcard/Download/' + args[0]);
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
  // 冒泡顺序 特征 -> 服务 -> 设备，在特征上调用 stopPropagation 即终止冒泡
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

  // 桥接安全 / 页面切换安全
  s.check('every native call carries the page token', !log.some(m => m.startsWith('BAD-TOKEN')));
  s.check('token is not left in window.__BEE_BOOT__', ctx.__BEE_BOOT__.token === undefined);
  s.check('call ids start at a random offset (late answers of a previous page cannot match)', ctx.__calls[0].id > 1, ctx.__calls[0].id);
  s.check('bridge announces its document right away (hello is the first native call)', ctx.__calls[0].method === 'hello', ctx.__calls[0].method);

  // 下载：对 blob: 链接调用 anchor.dispatchEvent(click) 恰好只保存**一次**，无论 anchor 挂在
  // document 上（捕获阶段监听器能看到）还是已脱离文档（FileSaver 的常见情况）
  {
    const A = ctx.HTMLAnchorElement;
    const mk = (inDoc) => {
      const a = new A();
      a.href = 'blob:https://beeesim.com/x'; a.download = 'f.bin';
      a.hasAttribute = (n) => n === 'download'; a.closest = () => a;
      // 模拟经过 document 的捕获阶段：document 监听器在派发过程中运行
      if (inDoc) a.addEventListener('click', (ev) => ctx.__docClick.forEach(f => f(ev)));
      return a;
    };
    const saves = () => ctx.__origFetchCalls.filter(u => u.startsWith('blob:')).length;
    for (const inDoc of [true, false]) {
      const n0 = saves(), a = mk(inDoc);
      let siteListener = 0, seen = null;
      a.addEventListener('click', (ev) => { siteListener++; seen = { cancelable: ev.cancelable, prevented: ev.defaultPrevented, clientX: ev.clientX, button: ev.button, ctrlKey: ev.ctrlKey }; });
      vm.runInContext('0', ctx);
      const raw = new ctx.MouseEvent('click', { clientX: 42, button: 2, ctrlKey: true });   // 不可取消、带坐标/按键信息
      const ret = a.dispatchEvent(raw);
      // 默认动作必须已被取消（否则会再经 onDownload 存第二份），所以网站监听器看到的是可取消且已取消的副本；
      // 坐标 / 按键 / 修饰键信息必须保留
      s.check('download via dispatchEvent saves once (' + (inDoc ? 'in document' : 'detached') + '), site listener still runs, default action cancelled, mouse info kept',
        saves() - n0 === 1 && siteListener === 1 && !!seen && seen.cancelable && seen.prevented && ret === false
          && seen.clientX === 42 && seen.button === 2 && seen.ctrlKey === true, { saves: saves() - n0, siteListener, seen, ret });
      // 同一个事件对象再次派发：仍然保存（不能把“已保存”标记留在事件对象上）
      const n1 = saves();
      a.dispatchEvent(raw);
      s.check('re-dispatching the same event saves again (' + (inDoc ? 'in document' : 'detached') + ')', saves() - n1 === 1, saves() - n1);
    }
    {
      const n2 = saves(), a2 = mk(false);
      let ptr = null;
      a2.addEventListener('click', (ev) => { ptr = { pointerId: ev.pointerId, pointerType: ev.pointerType, isPrimary: ev.isPrimary, clientX: ev.clientX }; });
      const ret2 = a2.dispatchEvent(new ctx.PointerEvent('click', { pointerId: 7, pointerType: 'touch', isPrimary: true, clientX: 10 }));
      s.check('programmatic pointer click keeps pointer fields and is cancelled',
        saves() - n2 === 1 && ret2 === false && !!ptr && ptr.pointerId === 7 && ptr.pointerType === 'touch' && ptr.isPrimary === true && ptr.clientX === 10,
        { ptr, ret2 });
    }
  }

  // wake lock：原生实现，直到**最后一个** sentinel 释放前屏幕保持常亮
  const before = ctx.__calls.length;
  const wa = await nav.wakeLock.request('screen'), wb = await nav.wakeLock.request('screen');
  await wa.release();
  const offEarly = ctx.__calls.slice(before).some(c => c.method === 'keepScreenOn' && c.args[0] === false);
  await wb.release();
  const offLast = ctx.__calls.slice(before).some(c => c.method === 'keepScreenOn' && c.args[0] === false);
  s.check('wakeLock released only after the last sentinel', !offEarly && offLast);

  // 每个插件：manifest 有效 + main.js 能加载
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
          // JS 的 null 必须以 JSON null 到达原生侧（BleBridge.optStr），而不是颜色字符串
          const sb = (c2.__calls || []).find(c => c.method === 'setSystemBars');
          s.check('dark-mode: setSystemBars(null, color) keeps the status bar untouched', !!sb && sb.args[0] === null && /^#/.test(sb.args[1]), sb && sb.args);
        }
        if (id === 'es9-direct') await es9Checks(s, c2);
        if (id === 'ble-chooser') {
          // 第二次 requestDevice() 会替换已打开的面板，而不是叠加两个选择框 / 两次扫描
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

/** es9-direct：网站的 ES9+ 调用由原生侧应答，并采用代理的响应格式 */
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

  // 直连时 SM-DP+ 的错误文字会被网页用 innerHTML 显示：交给网页之前必须已转义；原生 toast 仍显示原文
  c.__es9 = () => ({ http: 200, body: JSON.stringify({ header: { functionExecutionStatus: { status: 'Failed', statusCodeData: { subjectCode: '8.1', reasonCode: '3.8', message: '<img src=x onerror=alert(1)>' } } } }) });
  r = await call('authenticateClient', { transactionId: 'T1', authenticateServerResponse: 'X', smdpAddress: 'rsp.example.com' });
  const scd = r.data.header.functionExecutionStatus.statusCodeData;
  const lastToast = ((c.__calls || []).filter(x => x.method === 'toast').pop() || { args: [''] }).args[0];
  // 异常结构：statusCodeData 是字符串 / message 是嵌套对象——不能抛 TypeError，嵌套文字也要转义
  c.__es9 = () => ({ http: 200, body: JSON.stringify({ header: { functionExecutionStatus: { status: 'Failed', statusCodeData: '<b>x</b>' } } }) });
  let odd = null;
  try { odd = await call('authenticateClient', { transactionId: 'T1', smdpAddress: 'rsp.example.com' }); } catch (e) { odd = { err: e.name + ': ' + e.message }; }
  c.__es9 = () => ({ http: 200, body: JSON.stringify({ header: { functionExecutionStatus: { status: 'Failed', statusCodeData: { reasonCode: '3.8', message: { text: '<img src=x>' } } } } }) });
  const nested = await call('authenticateClient', { transactionId: 'T1', smdpAddress: 'rsp.example.com' });
  c.__es9 = () => ({ http: 500, body: JSON.stringify('<b>x</b>') });   // 整个响应体是一个 JSON 字符串
  const strBody = await call('authenticateClient', { transactionId: 'T1', smdpAddress: 'rsp.example.com' });
  s.check('es9-direct: an error body that is a JSON string is escaped too', strBody.status !== 200 && strBody.data === '&lt;b&gt;x&lt;/b&gt;', strBody);
  s.check('es9-direct: malformed statusCodeData does not throw, nested text is escaped',
    odd && !odd.err && odd.status !== 200 && odd.data.header.functionExecutionStatus.statusCodeData === '&lt;b&gt;x&lt;/b&gt;'
      && nested.data.header.functionExecutionStatus.statusCodeData.message.text === '&lt;img src=x&gt;', { odd, nested: nested.data });
  s.check('es9-direct: SM-DP+ error text is HTML-escaped before it reaches the page',
    !/[<>]/.test(r.msg) && !/[<>]/.test(scd.message) && /&lt;img/.test(r.msg) && scd.reasonCode === '3.8' && /<img/.test(lastToast), { msg: r.msg, message: scd.message, lastToast });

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

  // P1：网站的安装日志上传（激活码 + EID + ES9+ 日志）不得到达 beeesim.com
  err = null;
  try { await c.fetch('/fetch/v1/main/common/logger.do?action=save', { method: 'POST', body: JSON.stringify({ eid: 'E', smdpAddress: 'rsp.example.com', matchingId: 'MID' }) }); } catch (e) { err = e.message; }
  s.check('es9-direct: install-log upload to beeesim.com is blocked', err && c.__origFetchCalls.length === 0, err);
  // Q1：用户可以重新允许（关闭 block_logger 设置）——此时请求原样发出，不会提示“unknown endpoint”
  c.BeeApp.settings('es9-direct').block_logger = false;
  const b0 = (c.__calls || []).length;
  err = null;
  try { await c.fetch('/fetch/v1/main/common/logger.do?action=save', { method: 'POST', body: '{}' }); } catch (e) { err = e.message; }
  const unknownToast = (c.__calls || []).slice(b0).some(x => x.method === 'toast' && /不认识|Unknown/.test(x.args[0]));
  s.check('es9-direct: block_logger off -> log upload allowed (no misleading toast)', !err && c.__origFetchCalls.length === 1 && !unknownToast, { err, calls: c.__origFetchCalls, unknownToast });
  c.__origFetchCalls.length = 0;
  c.BeeApp.settings('es9-direct').block_logger = true;
  // XHR 遵循同一个开关：被阻止时异步派发 error/loadend（不破坏调用方的异步错误处理）
  const xhrBlocked = await new Promise((resolve) => {
    const x = new c.XMLHttpRequest();
    const events = [];
    let syncThrow = null;
    x.addEventListener('error', () => events.push('error'));
    x.addEventListener('loadend', () => events.push('loadend'));
    x.open('POST', '/fetch/v1/main/common/logger.do?action=save');
    try { x.send('{}'); } catch (e) { syncThrow = e; }
    setTimeout(() => resolve(!syncThrow && events.join(',') === 'error,loadend' && x.readyState === 4 && x.status === 0), 30);
  });
  c.BeeApp.settings('es9-direct').block_logger = false;
  const xhrAllowed = (() => { const x = new c.XMLHttpRequest(); x.open('POST', '/fetch/v1/main/common/logger.do?action=save'); try { x.send('{}'); return true; } catch (e) { return false; } })();
  c.BeeApp.settings('es9-direct').block_logger = true;
  s.check('es9-direct: XHR log upload follows block_logger (async error events, no sync throw)', xhrBlocked && xhrAllowed, { xhrBlocked, xhrAllowed });

  // P4 / Q3：宽松 TLS 在下载**开始**时即被消耗：设置立即恢复为严格，
  // **该次**下载的剩余部分（同一主机）保持宽松，之后的一切都是严格——即使该次下载
  // 始终没走到 handleNotification（BLE 侧失败、重新加载……）
  c.BeeApp.settings('es9-direct').tls = 'relaxed';
  const before = (c.__calls || []).length;
  const modes = [];
  c.__es9 = (a) => { modes.push(a[1] + ':' + a[0] + ':' + a[4]); return { http: 200, body: ok({}) }; };
  await call('initiateAuthentication', { smdpAddress: 'rsp.example.com', protocol: 'gsma/rsp/v2.2.2' });
  const settingAfterStart = c.BeeApp.settings('es9-direct').tls;
  const warned = (c.__calls || []).slice(before).some(x => x.method === 'toast' && /宽松/.test(x.args[0]));
  await call('authenticateClient', { transactionId: 'T', smdpAddress: 'rsp.example.com' });
  await call('authenticateClient', { transactionId: 'T', smdpAddress: 'other.example.com' });   // 其他主机：严格
  // 下载在 BLE 侧中止：没有 handleNotification。下一次下载：
  await call('initiateAuthentication', { smdpAddress: 'rsp.example.com', protocol: 'gsma/rsp/v2.2.2' });
  await call('getBoundProfilePackage', { transactionId: 'T2', smdpAddress: 'rsp.example.com' });
  const want = ['initiateAuthentication:rsp.example.com:relaxed', 'authenticateClient:rsp.example.com:relaxed', 'authenticateClient:other.example.com:strict',
    'initiateAuthentication:rsp.example.com:strict', 'getBoundProfilePackage:rsp.example.com:strict'];
  s.check('es9-direct: relaxed TLS only for the download it started (setting reset at once)',
    settingAfterStart === 'strict' && warned && JSON.stringify(modes) === JSON.stringify(want), { settingAfterStart, warned, modes });

  // P5：关闭进度 toast 时，错误仍会显示
  c.BeeApp.settings('es9-direct').toast = false;
  const b2 = (c.__calls || []).length;
  c.__es9 = () => ({ error: 'boom' });
  try { await call('getBoundProfilePackage', { smdpAddress: 'rsp.example.com' }); } catch (e) { }
  s.check('es9-direct: errors are shown even with progress toasts off', (c.__calls || []).slice(b2).some(x => x.method === 'toast' && /boom/.test(x.args[0])));

  await c.fetch('/fetch/v1/main/user/mall.do');
  s.check('es9-direct: other website requests are untouched', c.__origFetchCalls.length === 1 && /mall\.do/.test(c.__origFetchCalls[0]), c.__origFetchCalls);
}

/** tools/mirror.py 参考规则（python 单元测试，用例与 JVM 的 SiteRefsTest 相同） */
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
