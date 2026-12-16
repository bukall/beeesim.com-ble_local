// 测试运行器。
//   node tools/test/run.js                 -> core + 全部设备测试套件（web, ui, versions, sync, offline）
//   node tools/test/run.js core ui         -> 只运行指定的测试套件
//   node tools/test/run.js --install       -> 先构建并安装 debug APK
// 结果：test-shots/latest/<suite>.json + 截图，汇总在 test-shots/latest/summary.json
'use strict';
const path = require('path');
const fs = require('fs');
const { execSync } = require('child_process');
const L = require('./lib');

const ALL = ['core', 'web', 'ui', 'versions', 'sync', 'offline'];
const DEVICE = new Set(['web', 'ui', 'versions', 'sync', 'offline']);

(async () => {
  const args = process.argv.slice(2);
  const install = args.includes('--install');
  const names = args.filter(a => !a.startsWith('--'));
  const suites = names.length ? names : ALL;
  const unknown = suites.filter(n => !ALL.includes(n));
  if (unknown.length) { console.log('unknown suite(s): ' + unknown.join(', ') + '   (known: ' + ALL.join(', ') + ')'); process.exit(2); }
  if (install) {
    console.log('building debug APK …');
    // JDK 17 取自 JAVA_HOME（或 PATH 上的 java），与任何 gradle 构建一样——见 README "构建"
    if (!process.env.JAVA_HOME) console.log('note: JAVA_HOME is not set, gradle uses java from PATH');
    try { execSync(process.platform === 'win32' ? 'gradlew.bat assembleDebug --console=plain -q' : './gradlew assembleDebug --console=plain -q', { cwd: L.ROOT, stdio: 'inherit' }); }
    catch (e) { console.log('gradle build failed (see above), stopping'); process.exit(2); }   // gradle 已经输出了原因
    // 安装失败必须中止运行：否则测试套件测的是之前装的随便哪个 APK
    let out;
    try { out = L.adbStrict('install', '-r', path.join(L.ROOT, 'app', 'build', 'outputs', 'apk', 'debug', 'app-debug.apk')); }
    catch (e) { console.log(e.message + '\ninstall failed, stopping'); process.exit(2); }   // 只打印原因，不打整段堆栈
    console.log(out);
    if (!/^Success/m.test(out)) { console.log('install did not report Success, stopping'); process.exit(2); }
  }
  if (suites.some(n => DEVICE.has(n))) {
    try { console.log('device:', L.device()); }
    catch (e) { console.log(e.message + ', stopping'); process.exit(2); }   // 没有设备 / ADB_SERIAL 不对：只打印原因
    try {
      if (!L.wakeAndUnlock()) console.log('WARNING: the screen is locked – unlock the phone, results will be wrong');
      if (!L.grantPermissions()) { console.log('Bluetooth permissions could not be granted, stopping'); process.exit(2); }
    } catch (e) { console.log(e.message + ', stopping'); process.exit(2); }
    L.clearLog();
  }
  const reports = [];
  const onDevice = suites.some(n => DEVICE.has(n));
  try {
    for (const n of suites) {
      const file = path.join(__dirname, n + '.test.js');
      if (!fs.existsSync(file)) { console.log('missing suite file', file); process.exit(2); }
      reports.push(await L.runSuite(n, require(file)));
    }
  } finally {
    // 测试套件抛出的未捕获异常（逃出了它自己的 try/finally，或运行器本身的 bug）不能跳过撤销
    // wakeAndUnlock() 对屏幕/保持唤醒的修改——让设备停留在“充电时保持唤醒”是对用户手机的持久、
    // 容易被忽略的副作用
    if (onDevice) {
      fs.writeFileSync(path.join(L.OUT, 'logcat.txt'), L.logcat());
      L.restoreScreen();
    }
  }
  const pass = reports.reduce((a, r) => a + r.pass, 0), total = reports.reduce((a, r) => a + r.total, 0);
  const summary = { date: new Date().toISOString(), pass, total, suites: reports.map(r => ({ suite: r.suite, pass: r.pass, total: r.total, seconds: r.seconds, failed: r.results.filter(x => !x.ok).map(x => x.name) })) };
  fs.writeFileSync(path.join(L.OUT, 'summary.json'), JSON.stringify(summary, null, 1));
  console.log('\n================ SUMMARY ================');
  summary.suites.forEach(x => console.log(`${x.pass === x.total ? 'OK  ' : 'FAIL'} ${x.suite.padEnd(9)} ${x.pass}/${x.total}  ${x.seconds}s  ${x.failed.join('; ')}`));
  console.log(`TOTAL ${pass}/${total}   -> ${path.relative(L.ROOT, L.OUT)}`);
  process.exit(total > 0 && pass === total ? 0 : 1);   // 0 项检查不算通过
})();
