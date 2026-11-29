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
  // the user's own plugin config of the current version is kept: switching back must restore exactly it
  const before = await mainState();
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
// Simulated by editing the app's prefs: "last_active" = a fake older version that had es9-direct on.
function readPrefs(name) { return L.shell(`run-as ${L.PKG} cat shared_prefs/${name}.xml 2>/dev/null`); }
function writePrefs(name, xml) {
  const local = path.join(L.ROOT, 'tmp', name + '.xml');
  fs.writeFileSync(local, xml);
  L.adb('push', local, '/data/local/tmp/' + name + '.xml');
  L.shell(`run-as ${L.PKG} cp /data/local/tmp/${name}.xml shared_prefs/${name}.xml`);
  L.shell(`rm -f /data/local/tmp/${name}.xml`);
  fs.rmSync(local, { force: true });
}
function setEntry(xml, tag, key, value) {
  const re = new RegExp(`\\s*<(boolean|string)[^>]*name="${key.replace(/[|.]/g, '\\$&')}"[^>]*?(/>|>[^<]*</string>)`, 'g');
  xml = xml.replace(re, '');
  if (value === null) return xml;
  const el = tag === 'boolean' ? `<boolean name="${key}" value="${value}" />` : `<string name="${key}">${value}</string>`;
  return xml.includes('<map />') ? xml.replace('<map />', `<map>\n    ${el}\n</map>`) : xml.replace('</map>', `    ${el}\n</map>`);
}
async function carryOver(s, cur, app0, plug0) {
  const FAKE = '2.3.0-FAKEPREV';
  L.shell('am force-stop ' + L.PKG);
  if (!/<map/.test(app0)) { s.check('carry-over: app prefs readable', false, app0.slice(0, 120)); return; }
  try {
    // the case under test is "never pinned": no active_version, last_active = the previous version
    writePrefs('app', setEntry(setEntry(app0, 'string', 'active_version', null), 'string', 'last_active', FAKE));
    let plug = /<map/.test(plug0) ? plug0 : "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map />\n";
    plug = setEntry(plug, 'boolean', `${cur.id}|es9-direct|enabled`, null);
    plug = setEntry(plug, 'boolean', `${FAKE}|es9-direct|enabled`, 'true');
    writePrefs('plugins', plug);
    L.startMain();
    const m = await mainState();
    s.check('bundled version changed (not pinned): plugin config carried over (es9-direct stays on)', m.site === cur.id && m.plugins.includes('es9-direct'), m);

    // Q4(b): first start after the update straight into Settings (launcher shortcut): carried over
    // already (Application.onCreate), before any screen shows plugin config
    L.shell('am force-stop ' + L.PKG);
    writePrefs('app', setEntry(setEntry(app0, 'string', 'active_version', null), 'string', 'last_active', FAKE));
    writePrefs('plugins', plug);
    L.startSettings('plugins');
    await L.sleep(3000);
    const pb = readPrefs('plugins');
    s.check('carry-over also when the first start goes straight into Settings',
      new RegExp(`name="${cur.id}\\|es9-direct\\|enabled" value="true"`).test(pb), pb.match(new RegExp(`${cur.id}\\|es9-direct[^/]*`, 'g')));

    // Q4(a): pinned to a version that no longer exists -> follows the newest, with the pinned config
    L.shell('am force-stop ' + L.PKG);
    writePrefs('app', setEntry(setEntry(app0, 'string', 'active_version', FAKE), 'string', 'last_active', FAKE));
    writePrefs('plugins', plug);
    L.startMain();
    const m2 = await mainState();
    const ap = readPrefs('app');
    s.check('pinned version gone: unpinned, config carried over', m2.site === cur.id && m2.plugins.includes('es9-direct') && !/name="active_version"/.test(ap), { m2, pinned: /active_version/.test(ap) });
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
    if (/<map/.test(app0)) writePrefs('app', app0);
    if (/<map/.test(plug0)) writePrefs('plugins', plug0); else L.shell(`run-as ${L.PKG} rm -f shared_prefs/plugins.xml`);
    const norm = (x) => x.replace(/\s+/g, ' ').trim();   // adb output vs file: line endings differ
    const back = readPrefs('app'), plugBack = readPrefs('plugins');
    s.check('user prefs restored exactly (pinned state, plugin config)', norm(back) === norm(app0) && norm(plugBack) === norm(plug0),
      { pinnedBefore: /active_version/.test(app0), pinnedAfter: /active_version/.test(back), appSame: norm(back) === norm(app0), pluginsSame: norm(plugBack) === norm(plug0) });
    L.startMain();
    await L.sleep(2500);
  }
};
module.exports = runAll;
L.standalone(module, 'versions', runAll);
