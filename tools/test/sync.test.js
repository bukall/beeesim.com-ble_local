// 在应用内执行“同步网页最新版”（需要联网）。网站没有变化时，应用必须
// 回答“已是最新”并只保留内置版本；否则会出现一个新版本。
'use strict';
const L = require('./lib');

async function run(s) {
  s.check('phone is online', L.online());
  L.clearLog();   // 下面的崩溃检查只能看到本次运行的日志
  L.startSettings('versions');
  await L.sleep(2000);
  const sp = await L.page('app.beesim.local');
  const before = JSON.parse(await sp.ev('BeeShell.state()')).versions.map(v => v.id);
  await sp.ev(`window.__sync = null; window.__prog = 0;
    (function (o) { shell.onEvent = function (t, d) { if (t === 'syncDone') window.__sync = d; else window.__prog = d.files; return o.apply(this, arguments); }; })(shell.onEvent);
    document.querySelector('[data-act=sync]').click(); true`);
  const t0 = Date.now();
  const r = await sp.waitFor('window.__sync', 150000, 1000);
  const secs = ((Date.now() - t0) / 1000).toFixed(1);
  s.check('sync finished without error', r && r.ok, Object.assign({ seconds: secs, files: await sp.ev('__prog') }, r || {}));
  s.check('message is never "null"', r && r.message && !/null/i.test(r.message), r && r.message);
  await sp.shot('sync_01_done');
  const after = JSON.parse(await sp.ev('BeeShell.state()')).versions.map(v => v.id);
  if (r && r.ok && !r.existed) {
    s.check('new version added, old ones kept', before.every(v => after.includes(v)) && after.includes(r.id), after);
    // 真正新的网站版本会被有意保留在手机上（它是一个真实、可切换的版本）
  } else {
    s.check('no duplicate version created', after.length === before.length, after);
  }
  await sp.ev(`document.getElementById('modal').hidden = true; true`);
  // "-v time" 格式："11-25 20:31:02.123 E/AndroidRuntime( 1234): FATAL EXCEPTION: ..."
  s.check('no crash in log', !/FATAL EXCEPTION|E\/AndroidRuntime/.test(L.logcat(['AndroidRuntime'])));
  await sp.ev('BeeShell.close()');
  sp.close();
}

module.exports = run;
L.standalone(module, 'sync', run);
