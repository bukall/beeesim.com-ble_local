// 离线测试：关闭 Wi-Fi + 移动数据，然后冷启动、加载每个页面、通过 BLE 连接 BeeSIM
// 并读取 eSIM 列表。结束后一定会把网络重新打开。
'use strict';
const L = require('./lib');
const B = require('./beesim');

async function run(s) {
  const saved = L.networkState();
  if (saved.wifi === null || saved.data === null) {
    // 关闭一个读不到状态的开关，事后会让它保持关闭（或被错误地打开）
    s.check('Wi-Fi / mobile-data switches readable (test needs to restore them)', false, saved);
    return;
  }
  try {
    L.network(false);
    s.check('network disabled', await L.waitOnline(false, 30000));
    L.clearLog();
    let p = await B.mainPage({ fresh: true });
    // 在页面加载之前开始监听（挂好监听器后重新加载），并记录每个请求：
    // 缺失的本地文件会落到网络请求上并在离线时失败，所以对 beeesim.com/ble 或 /static
    // 的失败请求正是这项检查要抓的 bug。
    const failed = [], reqs = {};
    await p.send('Network.enable');
    p.on(d => {
      if (d.method === 'Network.requestWillBeSent') reqs[d.params.requestId] = d.params.request.url;
      if (d.method === 'Network.loadingFailed') failed.push({ url: reqs[d.params.requestId] || '?', err: d.params.errorText });
      if (d.method === 'Network.responseReceived' && d.params.response.status >= 400) failed.push({ url: d.params.response.url, err: 'HTTP ' + d.params.response.status });
    });
    await p.ev('location.reload(); true').catch(() => {});   // 同一个 DevTools 会话在重新加载后仍然有效
    await L.sleep(1500);
    await p.waitFor(`!!document.querySelector('#app') && !!document.querySelector('#app').__vue_app__`, 15000);
    await B.install(p);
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
    // 离线时只有应用自己的文件能加载：beeesim.com/ble/、/static/ 或已镜像的第三方主机下
    // 任何失败的请求都是缺失的本地文件。在线 API 调用（/fetch/...）允许失败。
    const local = failed.filter(f => /^https:\/\/beeesim\.com\/(ble\/|static\/)|^https:\/\/at\.alicdn\.com\//.test(f.url) && !/\/fetch\//.test(f.url));
    s.check('no local asset failed to load (incl. first page load)', local.length === 0, local.slice(0, 5));
    s.check('request listener really saw the page load', Object.keys(reqs).length > 5, Object.keys(reqs).length + ' requests');
    p.close();
  } finally {
    L.network(true, saved);
    // 原来有开关开着才等网络恢复；无论哪种情况都核对两个开关确实回到原值（只看“能上网”会放过
    // “原来 Wi-Fi 关、数据开，恢复后两个都开”这类错误）
    const back = saved.wifi || saved.data ? await L.waitOnline(true, 60000) : null;
    const now = L.networkState();
    s.check('network switches restored to ' + JSON.stringify(saved), now.wifi === saved.wifi && now.data === saved.data, now);
    if (back !== null) s.check('network back online', back);
  }
}

module.exports = run;
L.standalone(module, 'offline', run);
