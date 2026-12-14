// Test runner.
//   node tools/test/run.js                 -> core + all device suites (web, ui, versions, sync, offline)
//   node tools/test/run.js core ui         -> only the given suites
//   node tools/test/run.js --install       -> build + install the debug APK first
// Results: test-shots/latest/<suite>.json + screenshots, summary in test-shots/latest/summary.json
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
    // JDK 17 comes from JAVA_HOME (or java on PATH), as for any gradle build - see README "构建"
    if (!process.env.JAVA_HOME) console.log('note: JAVA_HOME is not set, gradle uses java from PATH');
    execSync(process.platform === 'win32' ? 'gradlew.bat assembleDebug --console=plain -q' : './gradlew assembleDebug --console=plain -q', { cwd: L.ROOT, stdio: 'inherit' });
    console.log(L.adb('install', '-r', path.join(L.ROOT, 'app', 'build', 'outputs', 'apk', 'debug', 'app-debug.apk')));
  }
  if (suites.some(n => DEVICE.has(n))) {
    console.log('device:', L.device());
    if (!L.wakeAndUnlock()) console.log('WARNING: the screen is locked – unlock the phone, results will be wrong');
    if (!L.grantPermissions()) console.log('WARNING: Bluetooth permissions could not be granted');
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
    // an uncaught exception from a suite (one escaping its own try/finally, or a bug in the
    // runner itself) must not skip undoing wakeAndUnlock()'s screen/stay-awake change - leaving
    // the device awake-while-charging is a persistent, easy-to-miss side effect on the user's phone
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
  process.exit(total > 0 && pass === total ? 0 : 1);   // 0 checks is not a pass
})();
