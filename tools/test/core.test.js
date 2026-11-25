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
  ctx.location = { pathname: '/ble/', href: 'https://beeesim.com/ble/' };
  ctx.history = { pushState() {}, replaceState() {} };
  ctx.addEventListener = () => {};
  ctx.requestAnimationFrame = (f) => setTimeout(f, 0);
  ctx.innerWidth = 400; ctx.innerHeight = 800;
  ctx.localStorage = { _d: {}, getItem(k) { return this._d[k] || null; }, setItem(k, v) { this._d[k] = String(v); } };
  ctx.HTMLAnchorElement = class extends EventTarget { click() {} };
  ctx.MutationObserver = class { observe() {} };
  const el = () => ({ style: { setProperty() {} }, classList: { add() {}, remove() {}, toggle() {} }, setAttribute() {}, removeAttribute() {}, toggleAttribute() {},
    appendChild() {}, addEventListener() {}, attachShadow() { return { innerHTML: '', querySelector: () => el(), addEventListener() {}, appendChild() {} }; } });
  ctx.document = { head: {}, body: el(), documentElement: el(), readyState: 'complete', addEventListener() {}, querySelector() { return null; }, createElement: el };
  ctx.fetch = () => Promise.reject(new Error('no fetch'));
  ctx.__BEE_BOOT__ = { site: { id: 'test', webVersion: '2.3.6' }, plugins: [], theme: 'oled' };
  ctx.BeeBLE = {
    invoke(id, method, args) {
      args = JSON.parse(args);
      log.push(method);
      const ok = (v) => setTimeout(() => ctx.__beeBLE._resolve(id, v), 1);
      const bad = (n, m) => setTimeout(() => ctx.__beeBLE._reject(id, n, m), 1);
      switch (method) {
        case 'requestDevice': return ok({ id: 'AA:BB', name: args[0].filters[0].namePrefix + '-1234' });
        case 'connect': case 'disconnect': case 'startNotify': case 'setThemeColor': case 'setSystemBars': case 'setPluginSetting': return ok(null);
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
  s.check('blocklisted 0x1800 hidden, only optionalServices exposed', services.length === 1 && services[0].uuid === S('ae30'), services.map(x => x.uuid));
  const chars = await services[0].getCharacteristics();
  let write, got = null;
  for (const c of chars) {
    if (c.properties.writeWithoutResponse) write = c;
    else if (c.properties.notify) (await c.startNotifications()).addEventListener('characteristicvaluechanged', (e) => { got = new Uint8Array(e.target.value.buffer); });
  }
  await write.writeValue(new Uint8Array([0x80, 0xe2, 0x91, 0x00]));
  await new Promise(r => setTimeout(r, 30));
  s.check('write + notification round trip', got && got.join(',') === '128,226,145,0', got && [...got]);
  device.gatt.disconnect();
  s.check('disconnect fires gattserverdisconnected once', !device.gatt.connected && disc === 1);
  ctx.__beeBLE._event('disconnected', { device: 'AA:BB' });
  s.check('late native disconnect does not fire twice', disc === 1);
  s.check('wakeLock + clipboard polyfilled', !!nav.wakeLock && !!nav.clipboard && typeof nav.clipboard.writeText === 'function');

  // every plugin: manifest valid + main.js loads
  const pdir = path.join(ASSETS, 'plugins');
  for (const id of fs.readdirSync(pdir)) {
    const mf = path.join(pdir, id, 'plugin.json');
    if (!fs.existsSync(mf)) continue;
    let m;
    try { m = JSON.parse(fs.readFileSync(mf, 'utf8')); } catch (e) { s.check('plugin ' + id + ' manifest', false, e.message); continue; }
    s.check('plugin ' + id + ' manifest', m.id === id && m.name && Array.isArray(m.settings || []), m.version);
    for (const f of [...(m.js || []), ...(m.css || [])]) s.check(`plugin ${id} file ${f} exists`, fs.existsSync(path.join(pdir, id, f)));
    for (const f of m.js || []) {
      const c2 = makeContext([]);
      c2.__BEE_BOOT__.plugins = [{ id, settings: Object.fromEntries((m.settings || []).map(x => [x.key, x.default])) }];
      try {
        for (const cf of ['bridge.js', 'webbluetooth.js']) vm.runInContext(fs.readFileSync(path.join(ASSETS, 'core', cf), 'utf8'), c2);
        vm.runInContext(fs.readFileSync(path.join(pdir, id, f), 'utf8'), c2, { filename: id + '/' + f });
        await new Promise(r => setTimeout(r, 5));
        s.check(`plugin ${id} loads without error`, true);
      } catch (e) { s.check(`plugin ${id} loads without error`, false, e.message); }
    }
  }
}

module.exports = run;
if (require.main === module) {
  const suite = new Suite('core');
  run(suite).catch(e => suite.check('crashed', false, e.stack)).then(() => { const r = suite.done(); process.exit(r.pass === r.total ? 0 : 1); });
}
