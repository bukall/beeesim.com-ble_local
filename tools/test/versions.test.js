// Source versions + per-version plugin isolation.
// Creates a temporary fake "old" version on the phone (copy of the bundled one), tests switching,
// isolation and deletion, then removes it again.
'use strict';
const fs = require('fs');
const path = require('path');
const L = require('./lib');
const B = require('./beesim');

const TMP_ID = '2.3.5-TESTOLD';

function bundledVersion() {
  const dir = path.join(L.ROOT, 'app', 'src', 'main', 'assets', 'versions');
  const ids = fs.readdirSync(dir).filter(d => fs.existsSync(path.join(dir, d, 'version.json')));
  ids.sort();
  return { id: ids[ids.length - 1], dir: path.join(dir, ids[ids.length - 1]) };
}
function copyDir(a, b) {
  fs.mkdirSync(b, { recursive: true });
  for (const f of fs.readdirSync(a)) {
    const x = path.join(a, f), y = path.join(b, f);
    if (fs.statSync(x).isDirectory()) copyDir(x, y); else fs.copyFileSync(x, y);
  }
}
function pushFakeVersion(src) {
  const local = path.join(L.ROOT, 'tmp', TMP_ID);
  fs.rmSync(local, { recursive: true, force: true });
  copyDir(src, local);
  const vj = JSON.parse(fs.readFileSync(path.join(local, 'version.json'), 'utf8'));
  Object.assign(vj, { id: TMP_ID, webVersion: '2.3.5', entry: 'TESTOLD', source: 'downloaded', syncedAt: Date.now() - 30 * 86400e3 });
  fs.writeFileSync(path.join(local, 'version.json'), JSON.stringify(vj));
  L.shell('rm -rf /data/local/tmp/' + TMP_ID);
  L.adb('push', local, '/data/local/tmp/');
  L.shell(`run-as ${L.PKG} mkdir -p files/versions`);
  L.shell(`run-as ${L.PKG} cp -r /data/local/tmp/${TMP_ID} files/versions/`);
  L.shell('rm -rf /data/local/tmp/' + TMP_ID);
  fs.rmSync(local, { recursive: true, force: true });
  return L.shell(`run-as ${L.PKG} ls files/versions`).includes(TMP_ID);
}
async function settings() {
  L.startSettings();
  await L.sleep(1800);
  return L.page('app.beesim.local');
}
async function mainState() {
  await L.sleep(3500);
  const m = await L.page('beeesim.com/ble');
  await m.waitFor('!!window.__BEE_BOOT__', 8000);
  const st = await m.ev(`({site: __BEE_BOOT__.site.id, theme: document.documentElement.getAttribute('data-bee-theme'),
    plugins: __BEE_BOOT__.plugins.map(p => p.id), fab: !!document.querySelector('[data-bee-fab]')})`);
  m.close();
  return st;
}

async function run(s) {
  const cur = bundledVersion();
  L.startMain({ fresh: true });
  await L.sleep(3000);
  s.check('push temporary old version', pushFakeVersion(cur.dir));
  let sp = await settings();
  try {
    let st = JSON.parse(await sp.ev('BeeShell.state()'));
    s.check('versions listed', st.versions.some(v => v.id === TMP_ID) && st.versions.some(v => v.id === cur.id), st.versions.map(v => v.id + (v.active ? '*' : '')));
    await sp.ev(`location.hash = 'versions'; true`);
    await L.sleep(800);
    await sp.shot('ver_01_list');

    await sp.ev(`BeeShell.setPluginSetting('${TMP_ID}', 'dark-mode', 'mode', '"light"')`);
    await sp.ev(`BeeShell.setPluginEnabled('${TMP_ID}', 'settings-entry', false)`);
    const po = JSON.parse(await sp.ev(`BeeShell.plugins('${TMP_ID}')`)), pc = JSON.parse(await sp.ev(`BeeShell.plugins('${cur.id}')`));
    const mode = (l) => l.find(x => x.id === 'dark-mode').settings.mode;
    s.check('plugin settings stored per version', mode(po) === 'light' && mode(pc) !== 'light', { old: mode(po), cur: mode(pc) });

    await sp.ev(`BeeShell.activate('${TMP_ID}')`);
    await sp.ev('BeeShell.close()');
    sp.close();
    let m = await mainState();
    s.check('switch to old version reloads page', m.site === TMP_ID, m);
    s.check('old version runs with its own plugin config', m.theme === null && !m.fab, m);

    sp = await settings();
    await sp.ev(`BeeShell.activate('${cur.id}')`);
    await sp.ev('BeeShell.close()');
    sp.close();
    m = await mainState();
    s.check('switch back to bundled version', m.site === cur.id && m.theme === 'oled' && m.fab, m);
    sp = await settings();
  } finally {
    const removed = await sp.ev(`BeeShell.remove('${TMP_ID}')`).catch(() => false);
    s.check('delete temporary version', removed === true);
    const st = JSON.parse(await sp.ev('BeeShell.state()'));
    s.check('bundled version cannot be deleted', (await sp.ev(`BeeShell.remove('${cur.id}')`)) === false && st.versions.some(v => v.id === cur.id));
    await sp.ev('BeeShell.close()');
    sp.close();
  }
}

module.exports = run;
L.standalone(module, 'versions', run);
