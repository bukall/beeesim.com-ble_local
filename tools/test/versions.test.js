// 源版本 + 按版本隔离的插件配置。
// 在手机上创建一个临时的假“旧”版本（内置版本的副本），测试切换、
// 隔离和删除，然后再把它删掉。
//
// 所有应用数据（versions/、logs/，以及从第 4 轮起的 app/plugins 设置本身）都放在
// 应用的外部专属目录下，无需权限（App.dataDir()：getExternalFilesDir(null)），
// 所以整个文件用普通的 `adb shell`/`adb push` 与设备交互——不需要 `run-as`
// （它只对 /data/data/<pkg> 下的文件有效，而这里已经没有任何东西放在那里了）。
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
  // 最新的网页版本排在最后；按数字比较（"2.3.10" > "2.3.9"，普通字符串排序会排错）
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
// 某些 ROM（如 MIUI）上 adb push 整个目录时，adb 创建远端目录的 chmod 会被 FUSE 拒绝
// （remote secure_mkdirs failed: Operation not permitted）。改成先用 shell 建好目录，再逐个文件 push
function pushDir(local, remote) {
  L.shell(`mkdir -p '${remote}'`);
  for (const f of fs.readdirSync(local)) {
    const a = path.join(local, f), b = `${remote}/${f}`;
    if (fs.statSync(a).isDirectory()) pushDir(a, b);
    else L.adbStrict('push', a, b);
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
  try { pushDir(local, dst); }
  finally { fs.rmSync(local, { recursive: true, force: true }); }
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
  // 保留用户当前版本自己的插件配置：切换回来后必须原样恢复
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
    // 把“当前”版本与它在这一步之前的值比较（而不是硬编码
    // "!== 'light'"），这样检查结果不受运行测试套件的人在开始测试前
    // 给自己的应用实际选择了什么主题的影响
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
    // 上面的失败可能让假版本仍处于当前状态：先切换回去，否则无法删除
    await sp.ev(`BeeShell.activate('${cur.id}')`).catch(() => {});
    await sp.ev(`BeeShell.close()`).catch(() => {});
    sp.close();
    L.startMain({ fresh: true });      // 主页面用内置版本重新加载 -> 假版本不再被使用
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

// ---- P2 / A-R22：APK 更新带来新的内置版本，而用户从未固定过版本。新版本 id
// 必须继承之前运行的版本的插件配置（这里：es9-direct 开启）。
// 通过直接在设备上编辑应用自己的 ExtPrefs JSON 文件来模拟（app/plugins "prefs"——
// 见 ExtPrefs.java）："last_active" = 一个开启了 es9-direct 的假旧版本。
function readPrefs(name) {
  const out = L.shell(`cat '${extDir()}/prefs/${name}.json' 2>/dev/null`);
  try { return JSON.parse(out); } catch { return {}; }
}
function writePrefs(name, obj) {
  const local = path.join(L.ROOT, 'tmp', name + '.json');
  fs.writeFileSync(local, JSON.stringify(obj));
  L.shell(`mkdir -p '${extDir()}/prefs'`);
  try { L.adbStrict('push', local, `${extDir()}/prefs/${name}.json`); }
  finally { fs.rmSync(local, { force: true }); }
}
// 稳定的 stringify（键已排序），使经过设备往返后按内容比较，而不受
// ExtPrefs 写回时恰好采用的 JSON 键顺序影响
function canon(obj) { return JSON.stringify(obj, Object.keys(obj).sort()); }

async function carryOver(s, cur, app0, plug0) {
  const FAKE = '2.3.0-FAKEPREV';
  L.shell('am force-stop ' + L.PKG);
  try {
    // 被测情形是“从未固定”：没有 active_version，last_active = 之前的版本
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

    // Q4(b)：更新后首次启动直接进入设置（启动器快捷方式）：配置已经继承
    // （Application.onCreate），早于任何页面显示插件配置
    L.shell('am force-stop ' + L.PKG);
    writePrefs('app', appUnpinned);
    writePrefs('plugins', plug);
    L.startSettings('plugins');
    await L.sleep(3000);
    const pb = readPrefs('plugins');
    s.check('carry-over also when the first start goes straight into Settings', pb[`${cur.id}|es9-direct|enabled`] === true, pb);

    // Q4(a)：固定到一个已不存在的版本 -> 跟随最新版本，并沿用被固定版本的配置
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

// 整个测试套件会切换版本（这会固定一个版本）并修改 prefs：先保存手机上的 app + 插件 prefs，
// 结束时再写回，这样用户的真实状态（是否固定、自己的插件设置）
// 与运行前完全一致。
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
