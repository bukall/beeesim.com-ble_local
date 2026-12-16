// 面向应用 WebView 的单命令 DevTools 辅助工具（debug 构建）。
//   node tools/cdp.js eval "<js expression>"        在主页面中求值，输出 JSON 结果
//   node tools/cdp.js evalfile <file.js>            同上，表达式从文件读取（避免 shell 引号问题）
//   node tools/cdp.js console <seconds>             持续输出 console 消息 + 异常
//   node tools/cdp.js shot <file.jpg>               页面截图
//   node tools/cdp.js url                           输出页面 URL
// 设置 URLMATCH=app.beesim.local 可改为与设置页而不是网站交互。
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
