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

  // ---- dark mode default: "default" here means the plugin's own default ('oled', see
  // dark-mode/plugin.json), not whatever the person running this suite had already chosen for
  // their own app - that setting is now persisted (ExtPrefs, survives app restarts and even
  // L.startMain({fresh:true})'s am force-stop/start, which does not clear app data). Force it to
  // the real default before asserting, then restore whatever it was.
  const modeBefore = await p.ev(`BeeApp.settings('dark-mode').mode`);
  await p.ev(`BeeApp.darkMode.set('oled').then(() => true)`);
  await L.sleep(400);
  const theme = await p.ev(`({attr: document.documentElement.getAttribute('data-bee-theme'), bg: getComputedStyle(document.body).backgroundColor})`);
  s.check('dark mode: OLED by default', theme.attr === 'oled' && theme.bg === 'rgb(0, 0, 0)', theme);
  if (modeBefore != null) {
    await p.ev(`BeeApp.darkMode.set(${JSON.stringify(modeBefore)}).then(() => true)`).catch(() => {});
    await L.sleep(300);
  }   // else it was never explicitly set - leaving it at 'oled' (the real default) is correct, not a side effect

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
    p.close();   // the previous page()/CDP connection (and its adb forward) must not leak
    p = await B.mainPage();
    await B.home(p);
    // "auto-connect the last device" (a persisted user setting) would pick the device after 0.9 s and
    // close the chooser while this step is still watching its rows: off for this step, restored below
    const autoPick = await p.ev(`BeeApp.settings('ble-chooser').auto_pick_last === true`);
    if (autoPick) await p.ev(`BeeApp.setSetting('ble-chooser', 'auto_pick_last', false).then(() => true)`);
    try {
    await p.ev('__t.btCard().click(); true');
    const ok = await p.waitFor(`__t.chooser() && __t.chooser().querySelector('.dev')`, 20000, 300);
    s.check('chooser shows device', !!ok);
    await p.ev(`(() => { const sr = __t.chooser(), list = sr.querySelector('.list');
      window.__mut = {added: 0, removed: 0, db: new Set(), scans: 0};
      const id = list.querySelector('.dev').getAttribute('data-id');
      BeeApp.native.on('scan', d => { if (d.id === id) __mut.scans++; });   // updates the row really received
      list.querySelector('.dev').__mark = 1;
      new MutationObserver(ms => ms.forEach(m => { if (m.target === list) { __mut.added += m.addedNodes.length; __mut.removed += m.removedNodes.length; } }))
        .observe(list, {childList: true});
      new MutationObserver(() => __mut.db.add(sr.querySelector('.dev .db').textContent)).observe(list, {subtree: true, characterData: true, childList: true});
    })()`);
    await L.sleep(7000);
    const m = await p.ev(`({added: __mut.added, removed: __mut.removed, scans: __mut.scans, dbTexts: __mut.db.size, same: __t.chooser().querySelector('.dev').__mark === 1})`);
    // the row must have received real updates (a stable RSSI is still re-sent every 400 ms), otherwise
    // "nothing was rebuilt" proves nothing
    s.check('rssi updates patch rows in place (no rebuild)', m.removed === 0 && m.same && m.scans >= 3, m);
    L.screenshot('ui_02_chooser');
    L.back();
    await L.sleep(800);
    s.check('back key closes chooser', !await p.ev('!!document.querySelector("[data-bee-chooser]")'));
    await B.closeOverlay(p);
    } finally {
      if (autoPick) await p.ev(`BeeApp.setSetting('ble-chooser', 'auto_pick_last', true).then(() => true)`).catch(() => {});
    }
  });

  // ---- navigation bar follows the theme (native side: JS null must not become the string "null")
  await s.step('navigation bar color', async () => {
    p.close();
    p = await B.mainPage();
    const mode = await p.ev(`BeeApp.settings('dark-mode').mode || 'oled'`);
    // Java side, read from its debug log: JS null for the status bar must arrive as null
    // (BleBridge.optStr, not the string "null") and the navigation bar must still be applied
    const applied = async (js) => {
      L.clearLog();
      await p.ev(js + '.then(() => true)');
      await L.sleep(700);
      return L.logcat(['BeeSIM']).split('\n').filter(l => /system bars|bad (status|navigation) bar/.test(l));
    };
    try {
      let lines = await applied(`BeeApp.native.call('setSystemBars', [null, '#ff0000'])`);
      s.check('setSystemBars(null, color): status stays null in Java, navigation bar applied',
        lines.some(l => /system bars status=null nav=#ff0000/.test(l)) && !lines.some(l => /bad (status|navigation) bar/.test(l)), lines);
      lines = await applied(`BeeApp.darkMode.set('light')`);
      s.check('light mode: navigation bar set to white', lines.some(l => /nav=#ffffff/i.test(l)), lines);
      lines = await applied(`BeeApp.darkMode.set(${JSON.stringify(mode)})`);
      s.check(mode + ' mode: navigation bar dark again', lines.some(l => /nav=#(000000|141416)/i.test(l)), lines);
    } finally {
      // whatever failed above: the user's theme and the bar colours are restored
      await p.ev(`BeeApp.darkMode.set(${JSON.stringify(mode)}).then(() => { BeeApp.darkMode.apply(); return true; })`).catch(() => {});
    }
    // on screen only where the phone has a navigation bar area (gesture navigation may have none)
    const dpr = await p.ev('devicePixelRatio'), cssH = await p.ev('innerHeight');
    const px0 = L.pixel(0, 0), navPx = px0.h - L.statusBarPx() - Math.round(cssH * dpr);
    if (navPx >= 8) {
      const dark = L.pixel(6, px0.h - Math.floor(navPx / 2));
      s.check('navigation bar area really dark on screen', dark.r < 30 && dark.g < 30 && dark.b < 30, { navPx, dark });
    } else console.log('  (no navigation bar area on this phone: ' + navPx + ' px, on-screen check skipped)');
  });

  // ---- a device name / page message with a line break must not inject HTML into the log page
  await s.step('log injection', async () => {
    await p.ev(`BeeApp.log('inj-test\\n<img src=x onerror="document.title=\\'PWNED\\'"> I x'); true`);
    await L.sleep(500);
  });

  // ---- settings opened from the launcher shortcut (log page) must be dark too
  await s.step('shortcut log page theme', async () => {
    L.startSettings('log');
    const sp = await L.page('app.beesim.local');
    await sp.waitFor(`location.hash === '#log' && !!document.getElementById('log')`, 6000);
    await L.sleep(400);
    const t = await sp.ev(`({theme: document.documentElement.getAttribute('data-theme'), bg: getComputedStyle(document.body).backgroundColor, hasLog: !!document.getElementById('log')})`);
    s.check('log page via shortcut uses OLED theme', t.theme === 'oled' && t.bg === 'rgb(0, 0, 0)' && t.hasLog, t);
    const inj = await sp.ev(`({img: !!document.querySelector('#log img'), title: document.title, shown: /inj-test\\\\n<img/.test(document.getElementById('log').textContent)})`);
    s.check('log page shows a message with a line break as text (no HTML injection)', !inj.img && inj.title !== 'PWNED' && inj.shown, inj);
    // second layer (B-R1 as reported): a raw log line that STARTS with HTML must be escaped too
    const raw = await sp.ev(`(() => { const d = document.createElement('div');
      d.innerHTML = shell.logHtml('<img src=x onerror="document.title=1"> I x\\n12:00:00.000 I <b>bold</b>');
      return { img: !!d.querySelector('img'), b: !!d.querySelector('b'), text: d.textContent }; })()`);
    s.check('log renderer escapes every part of a line (first field included)', !raw.img && !raw.b && /<img src=x/.test(raw.text) && /<b>bold<\/b>/.test(raw.text), raw);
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

  // ---- A-R5: a launcher shortcut (NEW_TASK|CLEAR_TASK, like the system uses) must not kill the
  // running main screen nor its Bluetooth connection
  await s.step('shortcut keeps main screen + connection', async () => {
    p.close();
    p = await B.mainPage();
    const dev = await B.connect(p);
    s.check('connected before the shortcut', !!dev, dev);
    const pid0 = L.pid();
    await p.ev(`window.__instance = 'keep-' + Date.now(); true`);
    const mark = await p.ev('window.__instance');
    p.close();
    L.startSettings('log', '0x10008000');
    await L.sleep(2500);
    s.check('shortcut opened the log page', /SettingsActivity/.test(L.topActivity()), L.topActivity());
    L.back();
    await L.sleep(1500);
    p = await B.mainPage();
    const after = await p.ev(`({mark: window.__instance, connected: __t.connected()})`);
    s.check('main screen survived (same process + same page)', L.pid() === pid0 && after.mark === mark, { pid0, pid: L.pid(), mark, after });
    s.check('Bluetooth stayed connected', after.connected, after);
    await B.disconnect(p);
    p.close();   // last page() connection of the suite - nothing reassigns or closes it otherwise
  });
}

module.exports = run;
L.standalone(module, 'ui', run);
