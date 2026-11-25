// BeeSIM-page specific helpers on top of lib.js (selectors of beeesim.com/ble v2.3.x).
'use strict';
const L = require('./lib');

/** installs window.__t helpers in the main page */
async function install(p) {
  await p.ev(`window.__t = {
    r: () => document.querySelector('#app').__vue_app__.config.globalProperties.$router,
    route: () => __t.r().currentRoute.value.fullPath,
    text: () => document.querySelector('#app').innerText.replace(/\\n{2,}/g, '\\n').slice(0, 1500),
    overlay: () => [...document.querySelectorAll('.mb-popup,.van-toast,.van-popup,[role=dialog]')].filter(e => e.offsetWidth > 0).map(e => e.innerText.trim()).filter(Boolean).join(' | ').slice(0, 800),
    popBtn: (re) => { re = new RegExp(re); const b = [...document.querySelectorAll('.mb-popup *')].filter(e => e.offsetWidth > 0 && e.children.length === 0 && re.test(e.textContent.trim())); if (!b[0]) return false; b[0].click(); return b[0].textContent.trim(); },
    clickText: (re) => { re = new RegExp(re); const els = [...document.querySelectorAll('button,a,span,div,h2,h3,p')].filter(e => e.offsetParent && re.test(e.textContent.trim()) && e.textContent.trim().length < 40);
      els.sort((a, b) => a.textContent.length - b.textContent.length); if (!els[0]) return false; els[0].click(); return els[0].textContent.trim(); },
    busy: () => [...document.querySelectorAll('.loader, .mb-popup')].some(e => e.offsetWidth > 0 && /刷新中|加载中|连接中|升级中|Loading/.test(e.innerText)) || /刷新中|连接中/.test(document.querySelector('#app').innerText),
    connected: () => /已连接/.test((document.querySelector('[aria-pressed]') || {}).innerText || ''),
    btCard: () => document.querySelector('[aria-pressed]'),
    chooser: () => { const h = document.querySelector('[data-bee-chooser]'); return h && h.shadowRoot; }
  }; true`);
}
async function waitIdle(p, max = 20000) {
  const t0 = Date.now();
  await L.sleep(600);
  while (Date.now() - t0 < max && await p.ev('__t.busy()')) await L.sleep(400);
  return Date.now() - t0;
}
async function closeOverlay(p) {
  return p.ev(`__t.popBtn('^(取消|Cancel)$') || __t.popBtn('^(确认|确定|知道了|OK)$')`);
}
async function go(p, name, wait = 1500) {
  await p.ev(`__t.r().push({name: ${JSON.stringify(name)}})`);
  await L.sleep(wait);
  await waitIdle(p, 6000);
  return p.ev('({route: __t.route(), text: __t.text()})');
}
async function home(p) {
  await p.ev(`__t.r().replace({name: 'Index'})`);
  await L.sleep(900);
}

/** opens the chooser (plugin sheet), waits for a BeeSIM device and picks it. Returns device name. */
async function connect(p, { timeout = 25000 } = {}) {
  await home(p);
  if (await p.ev('__t.connected()')) return p.ev(`__t.btCard().innerText.match(/BeeSIM-\\w+/)?.[0] || 'connected'`);
  // the site remembers the last device ("设备断开自动重连"): then it reconnects directly without a chooser.
  // A click right after a disconnect can be swallowed, so retry a few times.
  let st = null;
  for (let attempt = 0; attempt < 3 && !st; attempt++) {
    await L.sleep(attempt ? 1500 : 300);
    await p.ev('__t.btCard().click(); true');
    st = await p.waitFor(`__t.connected() ? 'connected' : (__t.chooser() && __t.chooser().querySelector('.dev')) ? 'chooser' : null`, attempt === 2 ? timeout : 8000, 300);
  }
  if (!st) throw new Error('no BeeSIM device found (chooser empty and no auto-reconnect)');
  if (st === 'chooser') {
    const dev = await p.ev(`__t.chooser().querySelector('.dev .nm').textContent`);
    await p.ev(`__t.chooser().querySelector('.dev').click(); true`);
    void dev;
  }
  const ok = await p.waitFor('__t.connected()', 20000, 400);
  if (!ok) throw new Error('connect timed out');
  await waitIdle(p, 30000);
  return p.ev(`(__t.btCard().innerText.match(/BeeSIM-\\w+/) || ['connected'])[0]`);
}
async function disconnect(p) {
  await home(p);
  if (!await p.ev('__t.connected()')) return true;
  await p.ev('__t.btCard().click(); true');
  await L.sleep(700);
  await p.ev(`__t.popBtn('^(确认|确定)$')`);
  return !!await p.waitFor('!__t.connected()', 8000);
}
async function profiles(p) {
  return p.ev(`[...document.querySelectorAll('main h2.text-sm.font-semibold')].filter(h => /^\\d{18,20}F?$/.test((h.nextElementSibling || {}).textContent || '')).map(h => h.textContent)`);
}
/** main page connection with helpers installed (starts the app if needed) */
async function mainPage({ fresh = false } = {}) {
  if (fresh || !L.pid()) { L.startMain({ fresh }); await L.sleep(3500); }
  const p = await L.page('beeesim.com/ble');
  await p.waitFor(`!!document.querySelector('#app') && !!document.querySelector('#app').__vue_app__`, 15000);
  await install(p);
  return p;
}

module.exports = { install, waitIdle, closeOverlay, go, home, connect, disconnect, profiles, mainPage };
