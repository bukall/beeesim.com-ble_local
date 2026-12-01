/* ble-chooser plugin – beautified Bluetooth device picker (bottom sheet, shadow DOM).
   Provides BeeApp.chooser.request(options) used by core/webbluetooth.js requestDevice(). */
(function () {
  'use strict';
  var App = window.BeeApp;
  if (!App) return;
  var ID = 'ble-chooser';
  var LAST = 'bee.chooser.last';
  var zh = App.zh ? App.zh() : /^zh/i.test(navigator.language || 'zh');   // follows the site's language
  var T = zh ? {
    title: '连接 BeeSIM', scanning: '正在搜索附近的设备…', found: '已发现 {n} 台设备', done: '搜索完成',
    none: '没有发现设备', tips: ['确认 BeeSIM 已开机并靠近手机', '确认设备没有被其他手机连接', '可点击“重新扫描”再试一次'],
    rescan: '重新扫描', cancel: '取消', connect: '连接', last: '上次连接', unknown: '未知设备', auto: '即将自动连接…',
    error: '扫描失败：'
  } : {
    title: 'Connect BeeSIM', scanning: 'Searching for nearby devices…', found: '{n} device(s) found', done: 'Scan finished',
    none: 'No device found', tips: ['Make sure BeeSIM is on and near the phone', 'Make sure no other phone is connected to it', 'Tap “Rescan” to try again'],
    rescan: 'Rescan', cancel: 'Cancel', connect: 'Connect', last: 'Last used', unknown: 'Unknown device', auto: 'Connecting automatically…',
    error: 'Scan failed: '
  };
  function S() { return App.settings(ID); }
  function domErr(name, msg) { try { return new DOMException(msg, name); } catch (e) { var x = new Error(msg); x.name = name; return x; } }
  function esc(s) { return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) { return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]; }); }
  // localStorage can throw (private mode, storage disabled by policy): never let that break scanning
  function lastId() { try { return localStorage.getItem(LAST); } catch (e) { return null; } }
  function level(rssi) { return rssi >= -60 ? 4 : rssi >= -70 ? 3 : rssi >= -82 ? 2 : 1; }

  var BT = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="m7 7 10 10-5 5V2l5 5L7 17"/></svg>';

  var CSS = '' +
    ':host{all:initial;position:fixed;inset:0;z-index:2147483600;font-family:system-ui,-apple-system,"PingFang SC","Microsoft YaHei",sans-serif;-webkit-tap-highlight-color:transparent}' +
    ':host{--bg:#fff;--card:#f4f6f9;--card-press:#e9edf3;--text:#1f2329;--sub:#6a7282;--line:#e8ebf0;--accent:#409eff;--accent2:#2f7fe6;--shadow:0 -10px 40px rgba(15,23,42,.18)}' +
    ':host([data-theme=dark]){--bg:#1d1d20;--card:#27272b;--card-press:#303035;--text:#ececf1;--sub:#8d8d97;--line:#2f2f34;--shadow:0 -10px 40px rgba(0,0,0,.6)}' +
    ':host([data-theme=oled]){--bg:#0b0b0c;--card:#161618;--card-press:#202023;--text:#ececf1;--sub:#85858f;--line:#1f1f22;--shadow:0 -1px 0 #222,0 -10px 40px rgba(0,0,0,.8)}' +
    '.mask{position:absolute;inset:0;background:rgba(0,0,0,.45);opacity:0;transition:opacity .25s}' +
    ':host([data-theme=oled]) .mask{background:rgba(0,0,0,.7)}' +
    '.sheet{position:absolute;left:0;right:0;bottom:0;max-height:82vh;display:flex;flex-direction:column;background:var(--bg);color:var(--text);' +
    'border-radius:22px 22px 0 0;box-shadow:var(--shadow);transform:translateY(105%);transition:transform .32s cubic-bezier(.2,.9,.25,1);padding-bottom:env(safe-area-inset-bottom)}' +
    '.open .mask{opacity:1}.open .sheet{transform:none}' +
    '.grab{width:38px;height:4px;border-radius:4px;background:var(--line);margin:10px auto 4px}' +
    '.head{display:flex;align-items:center;gap:14px;padding:10px 20px 14px}' +
    '.radar{position:relative;flex:none;width:48px;height:48px;border-radius:50%;display:grid;place-items:center;color:#fff;' +
    'background:linear-gradient(135deg,#5bb0ff,#2f7fe6);box-shadow:0 6px 16px rgba(47,127,230,.35)}' +
    '.radar svg{width:24px;height:24px}' +
    '.radar i{position:absolute;inset:0;border-radius:50%;border:2px solid #409eff;opacity:0}' +
    '.scanning .radar i{animation:ping 1.8s cubic-bezier(0,0,.2,1) infinite}.scanning .radar i+i{animation-delay:.9s}' +
    '@keyframes ping{0%{transform:scale(1);opacity:.55}100%{transform:scale(2.1);opacity:0}}' +
    '.ttl{font-size:18px;font-weight:700;letter-spacing:.2px}.st{font-size:13px;color:var(--sub);margin-top:3px}' +
    '.bar{height:2px;margin:0 20px;border-radius:2px;background:var(--line);overflow:hidden}' +
    '.bar b{display:block;height:100%;width:30%;background:var(--accent);border-radius:2px;transform:translateX(-100%)}' +
    '.scanning .bar b{animation:slide 1.3s ease-in-out infinite}@keyframes slide{to{transform:translateX(340%)}}' +
    '.list{overflow-y:auto;padding:12px 14px 4px;min-height:168px;-webkit-overflow-scrolling:touch}' +
    '.dev{display:flex;align-items:center;gap:12px;padding:12px 14px;margin-bottom:10px;border-radius:16px;background:var(--card);' +
    'cursor:pointer;transition:background .15s,transform .15s;animation:pop .28s ease-out}' +
    '.dev:active{background:var(--card-press);transform:scale(.985)}' +
    '@keyframes pop{from{opacity:0;transform:translateY(8px)}to{opacity:1;transform:none}}' +
    '.ic{flex:none;width:40px;height:40px;border-radius:12px;display:grid;place-items:center;color:var(--accent);background:rgba(64,158,255,.13)}' +
    '.ic svg{width:20px;height:20px}' +
    '.meta{flex:auto;min-width:0}.nm{font-size:15px;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}' +
    '.mac{font:12px/1.4 ui-monospace,Menlo,Consolas,monospace;color:var(--sub);margin-top:2px}' +
    '.badge{display:inline-block;margin-left:6px;padding:1px 7px;border-radius:999px;font-size:11px;font-weight:600;color:#1aa260;background:rgba(26,162,96,.14);vertical-align:2px}' +
    '.sig{flex:none;display:flex;flex-direction:column;align-items:flex-end;gap:3px}' +
    '.bars{display:flex;align-items:flex-end;gap:2px;height:14px}.bars span{width:4px;border-radius:2px;background:var(--line)}' +
    '.bars span:nth-child(1){height:5px}.bars span:nth-child(2){height:8px}.bars span:nth-child(3){height:11px}.bars span:nth-child(4){height:14px}' +
    '.l4 .bars span{background:#1aa260}.l3 .bars span:nth-child(-n+3){background:#1aa260}.l2 .bars span:nth-child(-n+2){background:#e6a23c}.l1 .bars span:nth-child(1){background:#f56c6c}' +
    '.db{font-size:11px;color:var(--sub)}' +
    '.empty{text-align:center;padding:22px 10px 10px;color:var(--sub);font-size:13px;line-height:1.9}' +
    '.empty .big{font-size:15px;color:var(--text);font-weight:600;margin-bottom:6px}' +
    '.foot{display:flex;gap:10px;padding:10px 16px 14px;border-top:1px solid var(--line)}' +
    '.btn{flex:1;height:44px;border-radius:12px;border:0;font-size:15px;font-weight:600;cursor:pointer;font-family:inherit}' +
    '.btn.pri{background:var(--accent);color:#fff}.btn.pri:active{background:var(--accent2)}' +
    '.btn.sec{background:var(--card);color:var(--text)}.btn.sec:active{background:var(--card-press)}' +
    '.btn[disabled]{opacity:.55}' +
    '.auto{font-size:12px;color:var(--accent);padding:0 20px 6px}';

  function build() {
    var host = document.createElement('div');
    host.setAttribute('data-bee-chooser', '');
    host.setAttribute('data-theme', App.theme || 'light');
    // dark-mode (or the system) can change the theme while the chooser is open (device unlocked
    // mid-scan, scheduled dark mode...); without this the sheet would be stuck in whatever theme
    // was active the moment it was built, unlike the rest of the shell which reacts live.
    var onTheme = function (t) { host.setAttribute('data-theme', t || 'light'); };
    App.on('theme', onTheme);
    var root = host.attachShadow({ mode: 'open' });
    root.innerHTML = '<style>' + CSS + '</style>' +
      '<div class="wrap"><div class="mask"></div><div class="sheet" role="dialog" aria-modal="true">' +
      '<div class="grab"></div>' +
      '<div class="head"><div class="radar">' + BT + '<i></i><i></i></div>' +
      '<div><div class="ttl">' + T.title + '</div><div class="st"></div></div></div>' +
      '<div class="bar"><b></b></div><div class="auto" hidden></div>' +
      '<div class="list"></div>' +
      '<div class="foot"><button class="btn sec" data-a="cancel">' + T.cancel + '</button>' +
      '<button class="btn pri" data-a="rescan">' + T.rescan + '</button></div></div></div>';
    (document.body || document.documentElement).appendChild(host);
    var wrap = root.querySelector('.wrap'), list = root.querySelector('.list'), st = root.querySelector('.st'),
      auto = root.querySelector('.auto'), rescanBtn = root.querySelector('[data-a=rescan]');
    var ui = {
      scanning: false,
      onPick: null, onCancel: null, onRescan: null,
      setScanning: function (on, count) {
        ui.scanning = on;
        wrap.classList.toggle('scanning', on);
        rescanBtn.disabled = on;
        st.textContent = on ? (count ? T.found.replace('{n}', count) : T.scanning) : (count ? T.done + ' · ' + T.found.replace('{n}', count) : T.done);
      },
      setError: function (m) { st.textContent = T.error + m; },
      setAuto: function (txt) { auto.hidden = !txt; auto.textContent = txt || ''; },
      // keyed, in-place rendering: rows are created once and only their signal/name is patched,
      // so RSSI updates never rebuild the list (no flicker / jumping). Order = discovery order,
      // the last used device is pinned to the top.
      rows: {},
      render: function (devs) {
        var last = lastId();
        var ids = Object.keys(devs);
        var empty = list.querySelector('.empty');
        if (!ids.length) {
          for (var k in ui.rows) { ui.rows[k].remove(); }
          ui.rows = {};
          var html = ui.scanning ? '<div class="empty">' + T.scanning + '</div>' :
            '<div class="empty"><div class="big">' + T.none + '</div>' + T.tips.map(esc).join('<br>') + '</div>';
          if (!empty || empty.getAttribute('data-s') !== String(ui.scanning)) {
            list.innerHTML = html;
            list.firstChild.setAttribute('data-s', String(ui.scanning));
          }
          return;
        }
        if (empty) empty.remove();
        var showMac = S().show_mac !== false;
        ids.forEach(function (id) {
          var d = devs[id], el = ui.rows[id];
          if (!el) {
            el = document.createElement('div');
            el.className = 'dev';
            el.setAttribute('data-id', id);
            el.innerHTML = '<div class="ic">' + BT + '</div><div class="meta"><div class="nm"></div>' +
              (showMac ? '<div class="mac">' + esc(id) + '</div>' : '') + '</div>' +
              '<div class="sig"><div class="bars"><span></span><span></span><span></span><span></span></div><div class="db"></div></div>';
            if (id === last && list.firstChild) list.insertBefore(el, list.firstChild); else list.appendChild(el);
            ui.rows[id] = el;
          }
          var nm = esc(d.name || T.unknown) + (id === last ? '<span class="badge">' + T.last + '</span>' : '');
          var nmEl = el.querySelector('.nm');
          if (nmEl.innerHTML !== nm) nmEl.innerHTML = nm;
          var lv = 'l' + level(d.rssi);
          if (el.getAttribute('data-l') !== lv) {
            el.classList.remove('l1', 'l2', 'l3', 'l4');
            el.classList.add(lv);
            el.setAttribute('data-l', lv);
          }
          var db = d.rssi + ' dBm', dbEl = el.querySelector('.db');
          if (dbEl.textContent !== db) dbEl.textContent = db;
        });
        ui.setScanning(ui.scanning, ids.length);
      },
      reset: function () {
        for (var k in ui.rows) ui.rows[k].remove();
        ui.rows = {};
        list.innerHTML = '';
      },
      close: function () {
        wrap.classList.remove('open');
        App.off('theme', onTheme);
        setTimeout(function () { host.remove(); }, 320);
      }
    };
    root.addEventListener('click', function (e) {
      var t = e.target;
      var dev = t.closest && t.closest('.dev');
      if (dev && ui.onPick) return ui.onPick(dev.getAttribute('data-id'));
      if (t.classList && t.classList.contains('mask') && ui.onCancel) return ui.onCancel();
      var a = t.getAttribute && t.getAttribute('data-a');
      if (a === 'cancel' && ui.onCancel) ui.onCancel();
      if (a === 'rescan' && ui.onRescan) ui.onRescan();
    });
    requestAnimationFrame(function () { requestAnimationFrame(function () { wrap.classList.add('open'); }); });
    return ui;
  }

  var active = null;   // cancel() of the sheet currently shown: only one chooser at a time

  function request(opts) {
    if (active) active();   // a second requestDevice() (double tap) replaces the open sheet
    return App.native.call('prepareScan', []).then(function () {
      if (active) active();
      return new Promise(function (resolve, reject) {
        var ui = build(), found = {}, finished = false, autoTimer = null;
        var removeBack = App.pushBack(function () { cancel(); });
        active = cancel;
        function cleanup() {
          finished = true;
          if (active === cancel) active = null;
          clearTimeout(autoTimer);
          removeBack();
          App.native.off('scan', onScan);
          App.native.off('scanstop', onStop);
          ui.close();
        }
        function cancel() {
          if (finished) return;
          cleanup();
          App.native.call('stopScan', []).catch(function () {});
          reject(domErr('NotFoundError', 'User cancelled the requestDevice() chooser.'));
        }
        function pick(id) {
          if (finished || !found[id]) return;
          if (S().haptic !== false) App.haptic();
          cleanup();
          App.native.call('pickDevice', [id, found[id].name || null]).then(function (r) {
            try { localStorage.setItem(LAST, id); } catch (e) {}
            resolve(r);
          }, reject);
        }
        function onScan(d) {
          if (finished) return;
          found[d.id] = d;
          ui.render(found);
          if (S().auto_pick_last && !autoTimer && d.id === lastId()) {
            ui.setAuto(T.auto + ' ' + (d.name || d.id));
            autoTimer = setTimeout(function () { pick(d.id); }, 900);
          }
        }
        function onStop(d) {
          if (finished) return;
          ui.scanning = false;
          ui.render(found);
          var reason = d && d.reason;
          // BleBridge.stopScanEngine() reports a real failure as "error <code>" - anything else
          // (timeout/restart/replaced/picked/rescan/close) is a normal stop, not a search failure
          if (reason && reason.indexOf('error') === 0) ui.setError(reason);
          else ui.setScanning(false, Object.keys(found).length);
        }
        function start() {
          ui.setScanning(true, 0);
          ui.render(found);
          var o = {};
          for (var k in opts) o[k] = opts[k];
          o.seconds = +S().scan_seconds || 20;
          App.native.call('startScan', [o]).catch(function (e) {
            ui.setScanning(false, 0);
            ui.setError(e.message);
          });
        }
        ui.onPick = pick;
        ui.onCancel = cancel;
        ui.onRescan = function () { found = {}; ui.reset(); clearTimeout(autoTimer); autoTimer = null; ui.setAuto(''); start(); };
        App.native.on('scan', onScan);
        App.native.on('scanstop', onStop);
        start();
      });
    });
  }

  App.chooser = { request: request };
})();
