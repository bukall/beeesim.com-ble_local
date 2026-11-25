// Single-command DevTools helper for the app's WebViews (debug build).
//   node tools/cdp.js eval "<js expression>"        evaluate in the main page, print JSON result
//   node tools/cdp.js evalfile <file.js>            same, expression read from a file (avoids shell quoting)
//   node tools/cdp.js console <seconds>             stream console messages + exceptions
//   node tools/cdp.js shot <file.jpg>               page screenshot
//   node tools/cdp.js url                           print the page URL
// Set URLMATCH=app.beesim.local to talk to the settings page instead of the website.
'use strict';
const fs = require('fs');
const L = require('./test/lib');

(async () => {
  let [cmd, arg] = process.argv.slice(2);
  if (cmd === 'evalfile') { cmd = 'eval'; arg = fs.readFileSync(arg, 'utf8'); }
  const p = await L.page(process.env.URLMATCH || 'beeesim.com/ble');
  if (cmd === 'eval') {
    console.log(JSON.stringify(await p.ev(arg), null, 1));
  } else if (cmd === 'console') {
    await p.send('Runtime.enable');
    p.on(d => {
      if (d.method === 'Runtime.consoleAPICalled')
        console.log(`[${d.params.type}]`, d.params.args.map(a => a.value !== undefined ? (typeof a.value === 'string' ? a.value : JSON.stringify(a.value)) : (a.description || a.type)).join(' '));
      if (d.method === 'Runtime.exceptionThrown') console.log('[EXCEPTION]', d.params.exceptionDetails.exception?.description || d.params.exceptionDetails.text);
    });
    await L.sleep((+arg || 10) * 1000);
  } else if (cmd === 'shot') {
    const r = await p.send('Page.captureScreenshot', { format: 'jpeg', quality: 70 });
    fs.writeFileSync(arg, Buffer.from(r.result.data, 'base64'));
    console.log('saved', arg);
  } else {
    console.log(p.url);
  }
  p.close();
  process.exit(0);
})().catch(e => { console.error('CDP ERROR', e.message); process.exit(1); });
