// Source versions + per-version plugin isolation.
// Creates a temporary fake "old" version on the phone (copy of the bundled one), tests switching,
// isolation and deletion, then removes it again.
//
// All app data (versions/, logs/, and since round 4 the app/plugins settings themselves) lives
// under the app's external, no-permission-needed folder (App.dataDir(): getExternalFilesDir(null)),
// so this whole file talks to the device with plain `adb shell`/`adb push` - no `run-as` needed
// (that only ever worked for files under /data/data/<pkg>, which nothing here lives under anymore).
'use strict';
const fs = require('fs');
const path = require('path');
const L = require('./lib');
const B = require('./beesim');

const TMP_ID = '2.3.5-TESTOLD';

function extDir() { return `/storage/emulated/0/Android/data/${L.PKG}/files`; }

function bundledVersion() {
  const dir = path.join(L.ROOT, 'app', 'src', 'main', 'assets', 'versions');
  const ids = fs.readdirSync(dir).filter(d => fs.existsSync(path.join(dir, d, 'version.json')));
  // newest web version last; numeric compare ("2.3.10" > "2.3.9", a plain string sort gets this wrong)
  const num = (id) => (JSON.parse(fs.readFileSync(path.join(dir, id, 'version.json'), 'utf8')).webVersion || '0').split('.').map(Number);
  ids.sort((a, b) => { const x = num(a), y = num(b); for (let i = 0; i < Math.max(x.length, y.length); i++) { const d = (x[i] || 0) - (y[i] || 0); if (d) return d; } return 0; });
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
  const dst = `${extDir()}/versions/${TMP_ID}`;
  L.shell(`rm -rf '${dst}'`);
  L.shell(`mkdir -p '${extDir()}/versions'`);
  L.adb('push', local, dst);
  fs.rmSync(local, { recursive: true, force: true });
  return L.shell(`ls '${extDir()}/versions'`).includes(TMP_ID);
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
  // the user's own plugin config of the current version is kept: switching back must restore exactly it
  const before = await mainState();
  s.check('push temporary old version', pushFakeVersion(cur.dir));
  let sp = await settings();
  try {
    let st = JSON.parse(await sp.ev('BeeShell.state()'));
    const curModeBefore = JSON.parse(await sp.ev(`BeeShell.plugins('${cur.id}')`)).find(x => x.id === 'dark-mode').settings.mode;
    s.check('versions listed', st.versions.some(v => v.id === TMP_ID) && st.versions.some(v => v.id === cur.id), st.versions.map(v => v.id + (v.active ? '*' : '')));
    await sp.ev(`location.hash = 'versions'; true`);
    await L.sleep(800);
    await sp.shot('ver_01_list');

    await sp.ev(`BeeShell.setPluginSetting('${TMP_ID}', 'dark-mode', 'mode', '"light"')`);
    await sp.ev(`BeeShell.setPluginEnabled('${TMP_ID}', 'settings-entry', false)`);
    const po = JSON.parse(await sp.ev(`BeeShell.plugins('${TMP_ID}')`)), pc = JSON.parse(await sp.ev(`BeeShell.plugins('${cur.id}')`));
    const mode = (l) => l.find(x => x.id === 'dark-mode').settings.mode;
    // compare the CURRENT version against its own value from just before this step (not a hardcoded
    // "!== 'light'"), so the check is unaffected by whatever theme the person running the suite had
    // actually chosen for their own app before starting the test
    s.check('plugin settings stored per version', mode(po) === 'light' && mode(pc) === curModeBefore, { old: mode(po), cur: mode(pc), curBefore: curModeBefore });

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
    s.check('switch back to bundled version restores its own plugin config', m.site === cur.id && m.theme === before.theme && m.fab === before.fab, { before, after: m });
    sp = await settings();
  } finally {
    // a failure above may have left the fake version active: switch back first, otherwise it cannot be deleted
    await sp.ev(`BeeShell.activate('${cur.id}')`).catch(() => {});
    await sp.ev(`BeeShell.close()`).catch(() => {});
    sp.close();
    L.startMain({ fresh: true });      // main page reloads with the bundled version -> the fake one is no longer in use
    await L.sleep(3500);
    sp = await settings();
    const removed = await sp.ev(`BeeShell.remove('${TMP_ID}')`).catch(() => false);
    s.check('delete temporary version', removed === true);
    const st = JSON.parse(await sp.ev('BeeShell.state()'));
    s.check('bundled version cannot be deleted', (await sp.ev(`BeeShell.remove('${cur.id}')`)) === false && st.versions.some(v => v.id === cur.id));
    await sp.ev('BeeShell.close()');
    sp.close();
  }
}

// ---- P2 / A-R22: an APK update brings a new bundled version while the user never pinned one. The new
// version id must inherit the plugin config of the version that ran before (here: es9-direct ON).
// Simulated by editing the app's own ExtPrefs JSON files directly on the device (app/plugins "prefs" -
// see ExtPrefs.java): "last_active" = a fake older version that had es9-direct on.
function readPrefs(name) {
  const out = L.shell(`cat '${extDir()}/prefs/${name}.json' 2>/dev/null`);
  try { return JSON.parse(out); } catch { return {}; }
}
function writePrefs(name, obj) {
  const local = path.join(L.ROOT, 'tmp', name + '.json');
  fs.writeFileSync(local, JSON.stringify(obj));
  L.shell(`mkdir -p '${extDir()}/prefs'`);
  L.adb('push', local, `${extDir()}/prefs/${name}.json`);
  fs.rmSync(local, { force: true });
}
// stable stringify (sorted keys) so a round trip through the device is compared by content, not by
// the JSON key order ExtPrefs happens to write things back in
function canon(obj) { return JSON.stringify(obj, Object.keys(obj).sort()); }

async function carryOver(s, cur, app0, plug0) {
  const FAKE = '2.3.0-FAKEPREV';
  L.shell('am force-stop ' + L.PKG);
  try {
    // the case under test is "never pinned": no active_version, last_active = the previous version
    const appUnpinned = { ...app0, last_active: FAKE };
    delete appUnpinned.active_version;
    writePrefs('app', appUnpinned);
    let plug = { ...plug0 };
    delete plug[`${cur.id}|es9-direct|enabled`];
    plug[`${FAKE}|es9-direct|enabled`] = true;
    writePrefs('plugins', plug);
    L.startMain();
    const m = await mainState();
    s.check('bundled version changed (not pinned): plugin config carried over (es9-direct stays on)', m.site === cur.id && m.plugins.includes('es9-direct'), m);

    // Q4(b): first start after the update straight into Settings (launcher shortcut): carried over
    // already (Application.onCreate), before any screen shows plugin config
    L.shell('am force-stop ' + L.PKG);
    writePrefs('app', appUnpinned);
    writePrefs('plugins', plug);
    L.startSettings('plugins');
    await L.sleep(3000);
    const pb = readPrefs('plugins');
    s.check('carry-over also when the first start goes straight into Settings', pb[`${cur.id}|es9-direct|enabled`] === true, pb);

    // Q4(a): pinned to a version that no longer exists -> follows the newest, with the pinned config
    L.shell('am force-stop ' + L.PKG);
    const appPinnedToGone = { ...app0, active_version: FAKE, last_active: FAKE };
    writePrefs('app', appPinnedToGone);
    writePrefs('plugins', plug);
    L.startMain();
    const m2 = await mainState();
    const ap = readPrefs('app');
    s.check('pinned version gone: unpinned, config carried over', m2.site === cur.id && m2.plugins.includes('es9-direct') && !('active_version' in ap), { m2, pinned: 'active_version' in ap });
  } finally {
    L.shell('am force-stop ' + L.PKG);
  }
}

// The whole suite switches versions (which pins one) and edits prefs: the app + plugin prefs of the
// phone are saved first and written back at the end, so the user's real state (pinned or not, own
// plugin settings) is exactly what it was before the run.
const runAll = async (s) => {
  L.shell('am force-stop ' + L.PKG);
  const app0 = readPrefs('app'), plug0 = readPrefs('plugins');
  const cur = bundledVersion();
  try {
    await run(s);
    await carryOver(s, cur, app0, plug0);
  } finally {
    L.shell('am force-stop ' + L.PKG);
    writePrefs('app', app0);
    writePrefs('plugins', plug0);
    const back = readPrefs('app'), plugBack = readPrefs('plugins');
    s.check('user prefs restored exactly (pinned state, plugin config)', canon(back) === canon(app0) && canon(plugBack) === canon(plug0),
      { pinnedBefore: 'active_version' in app0, pinnedAfter: 'active_version' in back, appSame: canon(back) === canon(app0), pluginsSame: canon(plugBack) === canon(plug0) });
    L.startMain();
    await L.sleep(2500);
  }
};
module.exports = runAll;
L.standalone(module, 'versions', runAll);
