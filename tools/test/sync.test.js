// "同步网页最新版" inside the app (needs internet). When the website did not change the app must
// answer "已是最新" and keep only the bundled version; otherwise a new version appears.
'use strict';
const L = require('./lib');

async function run(s) {
  s.check('phone is online', L.online());
  L.clearLog();   // the crash check below must only see this run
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
    // a really new website version is kept on the phone on purpose (it is a real, switchable version)
  } else {
    s.check('no duplicate version created', after.length === before.length, after);
  }
  await sp.ev(`document.getElementById('modal').hidden = true; true`);
  // "-v time" format: "11-25 20:31:02.123 E/AndroidRuntime( 1234): FATAL EXCEPTION: ..."
  s.check('no crash in log', !/FATAL EXCEPTION|E\/AndroidRuntime/.test(L.logcat(['AndroidRuntime'])));
  await sp.ev('BeeShell.close()');
  sp.close();
}

module.exports = run;
L.standalone(module, 'sync', run);
