// UI tests of the plugins and the settings screen, using REAL taps (adb input) where it matters.
'use strict';
const L = require('./lib');
const B = require('./beesim');

async function fabCenter(p) {
  return p.ev(`(() => { const h = document.querySelector('[data-bee-fab]'); if (!h) return null;
    const r = h.shadowRoot.querySelector('.fab').getBoundingClientRect(); return {x: r.left + r.width / 2, y: r.top + r.height / 2}; })()`);
}
const menuOpen = `!!(document.querySelector('[data-bee-fab]') && document.querySelector('[data-bee-fab]').shadowRoot.querySelector('.menu'))`;

async function run(s) {
  let p = await B.mainPage({ fresh: true });
  await B.closeOverlay(p);
  await B.disconnect(p);

  // ---- dark mode default
  const theme = await p.ev(`({attr: document.documentElement.getAttribute('data-bee-theme'), bg: getComputedStyle(document.body).backgroundColor})`);
  s.check('dark mode: OLED by default', theme.attr === 'oled' && theme.bg === 'rgb(0, 0, 0)', theme);

  // ---- floating settings button: real finger tap
  await s.step('fab tap', async () => {
    const c = await fabCenter(p);
    s.check('fab present', !!c, c);
    await p.tapCss(c.x, c.y);
    const opened = await p.waitFor(menuOpen, 2500, 150);
    await L.sleep(400);                          // the menu must still be open after the synthetic click
    s.check('fab real tap opens menu (and it stays open)', opened && await p.ev(menuOpen));
    L.screenshot('ui_01_fab_menu');
    L.back();                                    // back key closes the menu first
    await L.sleep(600);
    s.check('back key closes fab menu', !await p.ev(menuOpen) && /MainActivity/.test(L.topActivity()));
  });
  await s.step('fab drag', async () => {
    const c = await fabCenter(p);
    const dpr = await p.ev('devicePixelRatio'), top = L.statusBarPx();
    L.swipePx(c.x * dpr, top + c.y * dpr, 200, top + (c.y - 120) * dpr, 500);
    await L.sleep(900);
    const c2 = await fabCenter(p);
    s.check('fab drag + dock to the left edge', c2.x < 60 && !await p.ev(menuOpen), { before: c, after: c2 });
    L.swipePx(c2.x * dpr, top + c2.y * dpr, 1100, top + c.y * dpr, 500);   // drag back to the right
    await L.sleep(900);
  });
  await s.step('fab -> settings', async () => {
    const c = await fabCenter(p);
    await p.tapCss(c.x, c.y);
    await p.waitFor(menuOpen, 2500, 150);
    const it = await p.ev(`(() => { const r = document.querySelector('[data-bee-fab]').shadowRoot.querySelector('[data-a=settings]').getBoundingClientRect(); return {x: r.left + r.width / 2, y: r.top + r.height / 2}; })()`);
    await p.tapCss(it.x, it.y);
    await L.sleep(2200);
    s.check('fab menu item "App settings" opens settings', /SettingsActivity/.test(L.topActivity()), L.topActivity());
    L.back();
    await L.sleep(1500);
    s.check('back returns to main', /MainActivity/.test(L.topActivity()), L.topActivity());
  });

  // ---- chooser: rows must be stable while RSSI changes
  await s.step('chooser stable rows', async () => {
    p = await B.mainPage();
    await B.home(p);
    await p.ev('__t.btCard().click(); true');
    const ok = await p.waitFor(`__t.chooser() && __t.chooser().querySelector('.dev')`, 20000, 300);
    s.check('chooser shows device', !!ok);
    await p.ev(`(() => { const sr = __t.chooser(), list = sr.querySelector('.list');
      window.__mut = {added: 0, removed: 0, db: new Set()};
      list.querySelector('.dev').__mark = 1;
      new MutationObserver(ms => ms.forEach(m => { if (m.target === list) { __mut.added += m.addedNodes.length; __mut.removed += m.removedNodes.length; } }))
        .observe(list, {childList: true});
      new MutationObserver(() => __mut.db.add(sr.querySelector('.dev .db').textContent)).observe(list, {subtree: true, characterData: true, childList: true});
    })()`);
    await L.sleep(7000);
    const m = await p.ev(`({added: __mut.added, removed: __mut.removed, rssiUpdates: __mut.db.size, same: __t.chooser().querySelector('.dev').__mark === 1})`);
    s.check('rssi updates patch rows in place (no rebuild)', m.removed === 0 && m.same, m);
    L.screenshot('ui_02_chooser');
    L.back();
    await L.sleep(800);
    s.check('back key closes chooser', !await p.ev('!!document.querySelector("[data-bee-chooser]")'));
    await B.closeOverlay(p);
  });

  // ---- settings opened from the launcher shortcut (log page) must be dark too
  await s.step('shortcut log page theme', async () => {
    L.startSettings('log');
    const sp = await L.page('app.beesim.local');
    await sp.waitFor(`location.hash === '#log' && !!document.getElementById('log')`, 6000);
    await L.sleep(400);
    const t = await sp.ev(`({theme: document.documentElement.getAttribute('data-theme'), bg: getComputedStyle(document.body).backgroundColor, hasLog: !!document.getElementById('log')})`);
    s.check('log page via shortcut uses OLED theme', t.theme === 'oled' && t.bg === 'rgb(0, 0, 0)' && t.hasLog, t);
    L.screenshot('ui_03_log_shortcut');
    const active = await sp.ev('JSON.parse(BeeShell.state()).activeId');
    for (const h of ['', 'versions', 'plugins', 'plugin/' + encodeURIComponent(active) + '/dark-mode']) {
      await sp.ev(`location.hash = ${JSON.stringify(h)}; true`);
      await L.sleep(700);
      const tt = await sp.ev(`document.documentElement.getAttribute('data-theme') + '|' + getComputedStyle(document.getElementById('modal')).display`);
      s.check('settings #' + (h || 'home') + ' themed, no stray modal', tt === 'oled|none', tt);
    }
    sp.close();
    L.back();
    await L.sleep(1200);
    s.check('back from deep-linked settings closes it', !/SettingsActivity/.test(L.topActivity()), L.topActivity());
  });
}

module.exports = run;
L.standalone(module, 'ui', run);
