// Offline test: Wi-Fi + mobile data OFF, then cold start, load every page, connect BeeSIM over BLE
// and read the eSIM list. Network is ALWAYS switched back on afterwards.
'use strict';
const L = require('./lib');
const B = require('./beesim');

async function run(s) {
  const saved = L.networkState();
  try {
    L.network(false);
    s.check('network disabled', await L.waitOnline(false, 30000));
    L.clearLog();
    const p = await B.mainPage({ fresh: true });
    const failed = [];
    await p.send('Network.enable');
    p.on(d => { if (d.method === 'Network.loadingFailed') failed.push(d.params.errorText); });
    const boot = await p.ev(`({title: document.title, plugins: __BEE_BOOT__.plugins.length, text: document.querySelector('#app').innerText.slice(0, 60)})`);
    s.check('cold start offline shows the app', /BeeSIM/.test(boot.title) && /BeeSIM/.test(boot.text), boot);
    await B.closeOverlay(p);
    for (const name of ['Personal', 'PageSetting', 'TLVParser', 'EsimAdder', 'NotificationManager']) {
      const r = await B.go(p, name, 1000);
      s.check('offline page ' + name, r.route !== '/' && r.text.length > 10, r.route);
      await B.closeOverlay(p);
    }
    await B.home(p);
    const dev = await s.step('offline ble connect', () => B.connect(p));
    s.check('offline ble connect', !!dev, dev);
    await s.step('offline esim list', async () => {
      await p.ev(`__t.clickText('^刷新eSIM列表$')`);
      await B.waitIdle(p, 40000);
      const rows = await B.profiles(p);
      s.check('offline eSIM list via BLE', rows.length > 0, rows.length + ' profiles');
    });
    await p.shot('offline_01_home');
    await s.step('online feature fails gracefully', async () => {
      const r = await B.go(p, 'Firmware', 3500);
      s.check('firmware page offline (online feature) does not break the app', /固件升级/.test(r.text), (await p.ev('__t.overlay()')).slice(0, 80));
      await B.closeOverlay(p);
      await B.home(p);
    });
    s.check('no local asset failed to load', !failed.some(e => !/INTERNET|NAME_NOT_RESOLVED|NETWORK/.test(e)), failed.slice(0, 5));
    p.close();
  } finally {
    L.network(true, saved);
    s.check('network restored to ' + JSON.stringify(saved), (!saved.wifi && !saved.data) || await L.waitOnline(true, 60000), L.networkState());
  }
}

module.exports = run;
L.standalone(module, 'offline', run);
