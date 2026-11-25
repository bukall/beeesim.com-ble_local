// Functional test of the website inside the app (non-destructive: never enables/disables/deletes
// eSIM profiles, never upgrades firmware, never logs in).
'use strict';
const L = require('./lib');
const B = require('./beesim');

async function run(s) {
  const p = await B.mainPage({ fresh: true });
  const exceptions = [];
  await p.send('Runtime.enable');
  p.on(d => { if (d.method === 'Runtime.exceptionThrown') exceptions.push(d.params.exceptionDetails.exception?.description || d.params.exceptionDetails.text); });
  await B.closeOverlay(p);

  const boot = await p.ev(`({site: __BEE_BOOT__.site.id, plugins: __BEE_BOOT__.plugins.map(x => x.id), bt: !!navigator.bluetooth})`);
  s.check('page boots with core + plugins', boot.bt && boot.plugins.length > 0, boot);

  const dev = await s.step('ble connect', () => B.connect(p));
  s.check('ble connect', !!dev, dev);
  await p.shot('web_01_connected');

  await s.step('refresh esim list', async () => {
    if (!await p.ev(`__t.clickText('^刷新eSIM列表$')`)) throw new Error('button not found');
    await B.waitIdle(p, 40000);
    const rows = await B.profiles(p);
    s.check('refresh esim list', rows.length > 0, rows);
  });
  await s.step('copy EID', async () => {
    const eid = await p.ev(`(() => { const e = [...document.querySelectorAll('div,p,span')].find(x => /^EID\\s*\\d{32}$/.test(x.textContent.trim())); if (!e) return null; (e.querySelector('.iconify') || e).click(); return e.textContent.trim(); })()`);
    await L.sleep(800);
    const clip = await p.ev('navigator.clipboard.readText()');
    s.check('copy EID via native clipboard', !!eid && eid.includes(clip), { eid, clip });
  });
  await s.step('free memory', async () => {
    await p.ev(`__t.clickText('^查看剩余可用容量$')`);
    await B.waitIdle(p, 20000);
    const o = await p.waitFor(`/剩余可用容量[\\s\\S]*\\d/.test(__t.overlay()) && __t.overlay()`, 15000);
    s.check('free memory dialog', !!o, o);
    await B.closeOverlay(p);
  });
  await s.step('profile detail', async () => {
    await L.sleep(500);
    await p.ev(`(() => { const h = [...document.querySelectorAll('main h2.text-sm.font-semibold')].find(h => /^\\d{18,20}F?$/.test((h.nextElementSibling || {}).textContent || '')); (h.closest('.relative') || h).click(); })()`);
    await L.sleep(2000);
    const r = await p.ev('({route: __t.route(), text: __t.text()})');
    s.check('profile detail page', /profile\/detail\?iccid=/.test(r.route) && /ICCID/.test(r.text), r.route);
    await p.shot('web_02_profile');
  });
  const pages = [
    ['NotificationManager', /通知管理/], ['Firmware', /固件升级/], ['Personal', /设置语言/], ['Language', /中文/],
    ['PageSetting', /单次最大写入字节数/], ['Login', /登录 BeeSIM/], ['EsimAdder', /添加eSIM/]
  ];
  for (const [name, re] of pages) {
    await s.step('page ' + name, async () => {
      const r = await B.go(p, name);
      s.check('page ' + name, re.test(r.text), r.route);
      await B.closeOverlay(p);
    });
  }
  await s.step('tlv parser', async () => {
    await B.go(p, 'TLVParser');
    await p.ev(`(() => { const t = document.querySelector('textarea,input'); t.value = 'BF2D0BA009E3074F05A0000005591'; t.dispatchEvent(new Event('input', {bubbles: true})); })()`);
    await L.sleep(400);
    await p.ev(`__t.clickText('^(解析|Parse)$')`);
    await L.sleep(1000);
    s.check('tlv parser', /"tag": "4F"/.test(await p.ev('__t.text()')));
  });
  await B.home(p);
  await s.step('disconnect / reconnect', async () => {
    s.check('disconnect', await B.disconnect(p));
    const d2 = await B.connect(p);
    s.check('reconnect', !!d2, d2);
  });
  s.check('no JS exceptions', exceptions.length === 0, exceptions.slice(0, 5));
  const errs = L.logcat(['BeeBLE']).split('\n').filter(l => / E\/BeeBLE/.test(l));
  s.check('no BLE errors in log', errs.length === 0, errs.slice(-5));
  p.close();
}

module.exports = run;
L.standalone(module, 'web', run);
