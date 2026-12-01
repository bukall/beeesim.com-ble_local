/* BeeSIM offline – App settings page. Talks to native via window.BeeShell (ShellBridge.java). */
(function () {
  'use strict';
  var B = window.BeeShell;
  var $ = function (s, r) { return (r || document).querySelector(s); };
  var view = $('#view'), title = $('#title'), barR = $('#barR');
  var st = {}, syncState = null;

  var ICON = {
    theme: '<svg viewBox="0 0 24 24"><path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z"/></svg>',
    layers: '<svg viewBox="0 0 24 24"><path d="m12 2 10 5-10 5L2 7l10-5Z"/><path d="m2 17 10 5 10-5"/><path d="m2 12 10 5 10-5"/></svg>',
    sync: '<svg viewBox="0 0 24 24"><path d="M21 12a9 9 0 0 0-15-6.7L3 8"/><path d="M3 3v5h5"/><path d="M3 12a9 9 0 0 0 15 6.7l3-2.7"/><path d="M16 16h5v5"/></svg>',
    plug: '<svg viewBox="0 0 24 24"><path d="M12 22v-5"/><path d="M9 8V2"/><path d="M15 8V2"/><path d="M18 8v5a6 6 0 0 1-12 0V8Z"/></svg>',
    bt: '<svg viewBox="0 0 24 24"><path d="m7 7 10 10-5 5V2l5 5L7 17"/></svg>',
    log: '<svg viewBox="0 0 24 24"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8Z"/><path d="M14 2v6h6"/><path d="M16 13H8"/><path d="M16 17H8"/></svg>',
    bug: '<svg viewBox="0 0 24 24"><path d="m8 2 1.88 1.88"/><path d="M14.12 3.88 16 2"/><path d="M9 7.13v-1a3 3 0 1 1 6 0v1"/><path d="M12 20c-3.3 0-6-2.7-6-6v-3a4 4 0 0 1 4-4h4a4 4 0 0 1 4 4v3c0 3.3-2.7 6-6 6"/><path d="M12 20v-9"/></svg>',
    exit: '<svg viewBox="0 0 24 24"><path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4"/><path d="m16 17 5-5-5-5"/><path d="M21 12H9"/></svg>',
    trash: '<svg viewBox="0 0 24 24"><path d="M3 6h18"/><path d="M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6"/><path d="M8 6V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2"/></svg>',
    broom: '<svg viewBox="0 0 24 24"><path d="m13 11 9-9"/><path d="M14.6 12.6c.8.8.9 2.1.2 3L10 22l-8-8 6.4-4.8c.9-.7 2.2-.6 3 .2Z"/><path d="m6.8 10.4 6.8 6.8"/></svg>',
    info: '<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="10"/><path d="M12 16v-4"/><path d="M12 8h.01"/></svg>',
    globe: '<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="10"/><path d="M2 12h20"/><path d="M12 2a15.3 15.3 0 0 1 4 10 15.3 15.3 0 0 1-4 10 15.3 15.3 0 0 1-4-10 15.3 15.3 0 0 1 4-10z"/></svg>',
    chev: '<svg class="chev" viewBox="0 0 24 24"><path d="m9 18 6-6-6-6"/></svg>',
    copy: '<svg viewBox="0 0 24 24"><rect width="14" height="14" x="8" y="8" rx="2"/><path d="M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2"/></svg>',
    share: '<svg viewBox="0 0 24 24"><circle cx="18" cy="5" r="3"/><circle cx="6" cy="12" r="3"/><circle cx="18" cy="19" r="3"/><path d="m8.6 13.5 6.8 4"/><path d="m15.4 6.5-6.8 4"/></svg>',
    refresh: '<svg viewBox="0 0 24 24"><path d="M21 12a9 9 0 1 1-9-9c2.5 0 4.8 1 6.5 2.7L21 8"/><path d="M21 3v5h-5"/></svg>',
    down: '<svg viewBox="0 0 24 24"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><path d="m7 10 5 5 5-5"/><path d="M12 15V3"/></svg>'
  };
  var PIC = { 'dark-mode': ICON.theme, 'ble-chooser': ICON.bt, 'es9-direct': ICON.down, 'settings-entry': '<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="3"/><path d="M12 1v4M12 19v4M4.2 4.2l2.9 2.9M16.9 16.9l2.9 2.9M1 12h4M19 12h4M4.2 19.8l2.9-2.9M16.9 7.1l2.9-2.9"/></svg>', 'ui-polish': '<svg viewBox="0 0 24 24"><path d="m12 3-1.9 5.8L4 10l5 3.6L7.5 20 12 16.5 16.5 20 15 13.6 20 10l-6.1-1.2Z"/></svg>' };

  function esc(s) { return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) { return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]; }); }
  function J(s) { try { return JSON.parse(s); } catch (e) { return null; } }
  function load() {
    st = J(B.state()) || {};
    applyTheme(st.theme);
    // a sync started earlier (this page may have been closed and reopened meanwhile) keeps showing progress
    if (!st.syncing) syncState = null;
    else if (st.syncProgress && st.syncProgress.files) syncState = '已下载 ' + st.syncProgress.files + ' 个文件 · ' + st.syncProgress.path;
    else if (!syncState) syncState = '正在同步…';
    return st;
  }
  function applyTheme(t) { document.documentElement.setAttribute('data-theme', t || 'light'); }
  function fmtSize(b) { return b > 1048576 ? (b / 1048576).toFixed(2) + ' MB' : Math.round(b / 1024) + ' KB'; }
  function fmtDate(ms) { if (!ms) return '-'; var d = new Date(ms), p = function (n) { return (n < 10 ? '0' : '') + n; }; return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate()) + ' ' + p(d.getHours()) + ':' + p(d.getMinutes()); }
  function active() { return (st.versions || []).filter(function (v) { return v.active; })[0] || {}; }
  function toast(m) { var t = $('#toast'); t.textContent = m; t.hidden = false; clearTimeout(toast._t); toast._t = setTimeout(function () { t.hidden = true; }, 2000); }
  // one dialog at a time; a new one first answers the open one with "cancel" (no dangling promise)
  function confirmBox(o) {
    if (modalClose) modalClose();
    return new Promise(function (res) {
      var m = $('#modal');
      m.innerHTML = '<div class="sheet"><h3>' + esc(o.title) + '</h3><p>' + esc(o.text) + '</p><div class="acts">' +
        '<button class="btn" data-r="0">' + esc(o.cancel || '取消') + '</button><button class="btn ' + (o.danger ? 'dan' : 'pri') + '" data-r="1">' + esc(o.ok || '确定') + '</button></div></div>';
      m.hidden = false;
      var done = function (r) { m.hidden = true; m.innerHTML = ''; modalClose = null; res(r); };
      modalClose = function () { done(false); };
      m.onclick = function (e) { if (e.target === m) return done(false); var r = e.target.getAttribute('data-r'); if (r != null) done(r === '1'); };
    });
  }
  var modalClose = null;
  function row(o) {
    // title/sub/value escaped here once and for all: every call site used to have to remember to
    // esc() its own dynamic data (most did, a few single-origin static-string calls did not need
    // to) - a single future call site with user/device data and no esc() would be an XSS otherwise.
    return '<div class="row' + (o.tap ? ' tap' : '') + (o.cls ? ' ' + o.cls : '') + (o.icon ? '' : ' noicon') + '"' + (o.tap ? ' data-go="' + esc(o.tap) + '"' : '') + (o.act ? ' data-act="' + esc(o.act) + '"' : '') + '>' +
      (o.icon ? '<div class="ic ' + (o.color || 'b') + '">' + o.icon + '</div>' : '') +
      '<div class="rt"><b>' + esc(o.title) + '</b>' + (o.sub ? '<small>' + esc(o.sub) + '</small>' : '') + '</div>' +
      (o.value != null ? '<span class="rv">' + esc(o.value) + '</span>' : '') +
      (o.toggle ? '<button class="tg" role="switch" data-pref="' + o.toggle + '" aria-checked="' + !!o.on + '"></button>' : '') +
      (o.tap || o.act ? ICON.chev : '') + '</div>';
  }
  function setBar(t, right) {
    title.textContent = t;
    barR.innerHTML = right || '';
    $('.bar').classList.toggle('has-r', !!right);
  }

  // ------------------------------------------------------------------ pages
  function darkPlugin(vid) { return (J(B.plugins(vid || active().id)) || []).filter(function (p) { return p.id === 'dark-mode'; })[0]; }

  function pageHome() {
    load();
    setBar('设置');
    var a = active(), app = st.app || {}, dp = darkPlugin();
    var mode = dp && dp.enabled ? (dp.settings.mode || 'oled') : 'off';
    var plugins = J(B.plugins(a.id)) || [];
    var on = plugins.filter(function (p) { return p.enabled; }).length;
    var themes = [['oled', 'OLED 纯黑'], ['dark', '深色'], ['light', '浅色'], ['system', '跟随系统']];
    view.innerHTML =
      '<div class="hero"><img src="logo.png" alt=""><div><h2>BeeSIM 离线版</h2><p>BLE eSIM 管理 · 网页源码离线运行</p>' +
      '<div class="chips"><span class="chip acc">App ' + esc(app.versionName) + '</span><span class="chip ok">源码 v' + esc(a.webVersion) + '</span>' +
      '<span class="chip">' + esc(a.entry) + '</span></div></div></div>' +

      '<div class="gt">外观</div><div class="group"><div class="seg" id="seg">' +
      themes.map(function (t) { return '<button data-mode="' + t[0] + '" aria-pressed="' + (mode === t[0]) + '"><span class="sw ' + t[0] + '"></span>' + t[1] + '</button>'; }).join('') +
      '</div>' + (mode === 'off' ? '<div class="note" style="margin:0 14px 12px">“暗黑模式”插件在当前版本已停用，选择主题将自动启用它。</div>' : '') + '</div>' +

      '<div class="gt">源码版本</div><div class="group">' +
      row({ icon: ICON.layers, color: 'p', title: '版本管理', sub: '当前 v' + a.webVersion + ' · ' + (a.source === 'bundled' ? '内置' : '已下载') + ' · 共 ' + (st.versions || []).length + ' 个版本', tap: 'versions' }) +
      row({ icon: ICON.sync, color: 'g', title: '同步网页最新版', sub: '从 beeesim.com/ble 下载为新版本，旧版本保留可切换', act: 'sync' }) +
      '</div>' +

      '<div class="gt">插件</div><div class="group">' +
      row({ icon: ICON.plug, color: 'o', title: '插件管理', sub: '按源码版本独立配置，不修改网页源码', value: on + '/' + plugins.length, tap: 'plugins' }) +
      '</div>' +

      '<div class="gt">蓝牙</div><div class="group">' +
      row({ icon: ICON.log, color: 'c', title: '蓝牙日志', sub: '扫描、连接、MTU、收发数据记录', tap: 'log' }) +
      row({ icon: ICON.bt, color: 'b', title: '记录收发数据（HEX）', sub: '可能含 EID/ICCID 等，分享日志前请确认；关闭后只记录连接事件', toggle: 'log_data', on: st.prefs && st.prefs.log_data }) +
      '</div>' +

      '<div class="gt">高级</div><div class="group">' +
      row({ icon: ICON.exit, color: 'k', title: '退出前确认', sub: '在首页按返回键时需再按一次退出', toggle: 'exit_confirm', on: st.prefs && st.prefs.exit_confirm }) +
      row({ icon: ICON.bug, color: 'k', title: '网页调试', sub: '允许电脑 Chrome 通过 chrome://inspect 调试', toggle: 'web_debug', on: st.prefs && st.prefs.web_debug }) +
      row({ icon: ICON.broom, color: 'o', title: '清除网页缓存', act: 'clearCache' }) +
      row({ icon: ICON.trash, color: 'r', title: '清除网页数据', sub: '登录状态、网页内蓝牙设置等将被重置', act: 'clearData', cls: 'danger' }) +
      '</div>' +

      '<div class="gt">关于</div><div class="group">' +
      row({ icon: ICON.info, color: 'k', title: 'App 版本', value: app.versionName + ' (' + app.versionCode + ')' }) +
      row({ icon: ICON.globe, color: 'k', title: '浏览器内核', sub: app.webview }) +
      row({ icon: ICON.info, color: 'k', title: '设备', sub: app.model + ' · Android ' + app.android }) +
      row({ icon: ICON.globe, color: 'b', title: '网页版', sub: 'https://beeesim.com/ble/', act: 'openSite' }) +
      '</div><div class="note">修改会在返回主界面后自动生效。网页源码保持原样，所有扩展功能均以插件形式注入。</div>';

    $('#seg').onclick = function (e) {
      var b = e.target.closest('button'); if (!b) return;
      var m = b.getAttribute('data-mode'), vid = active().id;
      var dp = darkPlugin(vid);
      if (dp && !dp.enabled) B.setPluginEnabled(vid, 'dark-mode', true);
      B.setPluginSetting(vid, 'dark-mode', 'mode', JSON.stringify(m));
      pageHome();
    };
  }

  function pageVersions() {
    load();
    setBar('源码版本');
    var vs = st.versions || [];
    view.innerHTML =
      '<div class="sync" id="sync"><button class="btn pri blk" data-act="sync"' + (st.syncing ? ' disabled' : '') + '>' + ICON.down + '同步网页最新版</button>' +
      (syncState ? '<div class="prog"><b></b></div><small>' + esc(syncState) + '</small>' : '') + '</div>' +
      vs.map(function (v) {
        return '<div class="vcard' + (v.active ? ' cur' : '') + '"><div class="vtop"><span class="vnum">v' + esc(v.webVersion) + '</span><span class="vhash">' + esc(v.entry) + '</span>' +
          (v.active ? '<span class="chip acc" style="margin-left:auto">当前使用</span>' : '') + '</div>' +
          '<div class="vmeta"><span>' + (v.source === 'bundled' ? '📦 内置于 App' : '⬇️ 已下载') + '</span><span>🕒 ' + fmtDate(v.syncedAt) + '</span>' +
          '<span>' + v.files + ' 个文件 · ' + fmtSize(v.bytes) + '</span></div>' +
          '<div class="vact">' + (v.active ? '<button class="btn" data-plug="' + esc(v.id) + '">插件配置</button>' :
            '<button class="btn pri" data-use="' + esc(v.id) + '">使用此版本</button><button class="btn" data-plug="' + esc(v.id) + '">插件配置</button>' +
            (v.source !== 'bundled' ? '<button class="btn dan" data-del="' + esc(v.id) + '">删除</button>' : '')) + '</div></div>';
      }).join('') +
      '<div class="note">每个版本都是网页的完整离线副本，互不影响。网页更新后点“同步”即可下载为新版本；如果新版有问题，随时切换回旧版。插件的开关和设置按版本分别保存，新下载的版本会继承当前版本的插件配置。</div>';
    view.onclick = function (e) {
      var t = e.target.closest('button'); if (!t) return;
      var use = t.getAttribute('data-use'), del = t.getAttribute('data-del'), plug = t.getAttribute('data-plug');
      if (use) confirmBox({ title: '切换源码版本', text: '切换到该版本后，网页会重新加载，并使用该版本自己的插件配置。', ok: '切换' }).then(function (ok) {
        if (ok) { toast(B.activate(use) ? '已切换，返回后生效' : '切换失败：该版本可能已被删除'); pageVersions(); }
      });
      if (del) confirmBox({ title: '删除版本', text: '将删除该版本的离线文件和它的插件配置，此操作不可恢复。', ok: '删除', danger: true }).then(function (ok) {
        if (ok) { toast(B.remove(del) ? '已删除' : '没有删除：内置版本、正在使用的版本（主界面重新加载后可删），或文件删除失败'); pageVersions(); }
      });
      if (plug) go('plugins/' + encodeURIComponent(plug));
    };
  }

  function pagePlugins(vid) {
    load();
    vid = vid || active().id;
    setBar('插件管理');
    var vs = st.versions || [], list = J(B.plugins(vid)) || [];
    view.innerHTML = '<div class="vtabs">' + vs.map(function (v) {
      return '<button data-v="' + esc(v.id) + '" aria-pressed="' + (v.id === vid) + '">v' + esc(v.webVersion) + ' · ' + esc(v.entry.slice(0, 8)) + (v.active ? ' ●' : '') + '</button>';
    }).join('') + '</div>' +
      (list.length ? list.map(function (p) {
        return '<div class="pcard"><div class="pi">' + (PIC[p.id] || ICON.plug) + '</div><div class="rt" data-p="' + esc(p.id) + '"><b>' + esc(p.name) +
          '<span class="tag">' + esc(p.version) + '</span>' + (p.origin === 'version' ? '<span class="tag">版本专属</span>' : '') +
          (!p.compatible ? '<span class="tag warn">不兼容</span>' : '') + '</b><small>' + esc(p.description) + '</small></div>' +
          '<button class="tg" role="switch" data-pid="' + esc(p.id) + '" aria-checked="' + p.enabled + '"' + (!p.compatible || p.required ? ' disabled' : '') + '></button></div>';
      }).join('') : '<div class="empty">该版本没有可用插件</div>') +
      '<button class="btn blk" data-reset style="margin-top:6px">恢复该版本的默认插件配置</button>' +
      '<div class="note">点击插件名称可查看详情和设置项。插件配置只对所选源码版本生效。</div>';
    view.onclick = function (e) {
      var v = e.target.closest('[data-v]');
      if (v) return go('plugins/' + encodeURIComponent(v.getAttribute('data-v')), true);
      var tg = e.target.closest('.tg[data-pid]');
      if (tg) {
        if (tg.disabled) return;
        var on = tg.getAttribute('aria-checked') !== 'true';
        tg.setAttribute('aria-checked', on);
        B.setPluginEnabled(vid, tg.getAttribute('data-pid'), on);
        load();
        return;
      }
      var p = e.target.closest('[data-p]');
      if (p) return go('plugin/' + encodeURIComponent(vid) + '/' + encodeURIComponent(p.getAttribute('data-p')));
      if (e.target.closest('[data-reset]')) confirmBox({ title: '恢复默认', text: '该版本所有插件的开关和设置将恢复为默认值。', ok: '恢复' }).then(function (ok) {
        if (ok) { B.resetPlugins(vid); toast('已恢复默认'); pagePlugins(vid); }
      });
    };
  }

  function pagePlugin(vid, pid) {
    load();
    var p = (J(B.plugins(vid)) || []).filter(function (x) { return x.id === pid; })[0];
    if (!p) { view.innerHTML = '<div class="empty">插件不存在</div>'; return; }
    setBar(p.name);
    var ver = (st.versions || []).filter(function (v) { return v.id === vid; })[0] || {};
    var schema = p.settingsSchema || [];
    view.innerHTML = '<div class="group"><div class="desc">' + esc(p.description) + '</div><div class="kv">' +
      '<span>插件版本</span><span>' + esc(p.version) + '</span><span>作者</span><span>' + esc(p.author || '-') + '</span>' +
      '<span>来源</span><span>' + (p.origin === 'version' ? '源码版本专属' : '内置插件') + '</span>' +
      '<span>作用于</span><span>源码 v' + esc(ver.webVersion) + ' · ' + esc(ver.entry) + '</span>' +
      '<span>兼容</span><span>' + (p.compatible ? '✅ 兼容' : '⚠️ 不兼容此版本') + '</span></div></div>' +
      '<div class="gt">状态</div><div class="group">' +
      '<div class="row noicon"><div class="rt"><b>启用插件</b></div><button class="tg" role="switch" id="pen" aria-checked="' + p.enabled + '"' + (!p.compatible || p.required ? ' disabled' : '') + '></button></div></div>' +
      (schema.length ? '<div class="gt">设置</div><div class="group" id="form">' + schema.map(function (f) {
        var v = p.settings[f.key];
        if (f.type === 'bool') return '<div class="row noicon"><div class="rt"><b>' + esc(f.label) + '</b></div><button class="tg" role="switch" data-k="' + esc(f.key) + '" data-t="bool" aria-checked="' + !!v + '"></button></div>';
        if (f.type === 'select') return '<div class="field"><label>' + esc(f.label) + '</label><div class="opts">' + (f.options || []).map(function (o) {
          return '<button data-k="' + esc(f.key) + '" data-t="select" data-val="' + esc(o.value) + '" aria-pressed="' + (o.value === v) + '">' + esc(o.label) + '</button>';
        }).join('') + '</div></div>';
        if (f.type === 'number') return '<div class="field"><label>' + esc(f.label) + '</label><div class="rng"><input type="range" data-k="' + esc(f.key) + '" data-t="number" min="' + esc(f.min || 0) + '" max="' + esc(f.max || 100) + '" step="' + esc(f.step || 1) + '" value="' + esc(v) + '"><output>' + esc(v) + '</output></div></div>';
        return '<div class="field"><label>' + esc(f.label) + '</label><input data-k="' + esc(f.key) + '" data-t="text" value="' + esc(v) + '"></div>';
      }).join('') + '</div>' : '') +
      '<div class="note">设置立即保存，返回主界面后生效。</div>';
    $('#pen').onclick = function () {
      if (this.disabled) return;
      var on = this.getAttribute('aria-checked') !== 'true';
      this.setAttribute('aria-checked', on);
      B.setPluginEnabled(vid, pid, on);
      load();
    };
    var form = $('#form');
    if (form) {
      form.onclick = function (e) {
        var el = e.target.closest('[data-k]'); if (!el || el.tagName === 'INPUT') return;
        var k = el.getAttribute('data-k'), t = el.getAttribute('data-t');
        if (t === 'bool') { var on = el.getAttribute('aria-checked') !== 'true'; el.setAttribute('aria-checked', on); B.setPluginSetting(vid, pid, k, JSON.stringify(on)); }
        if (t === 'select') {
          [].forEach.call(form.querySelectorAll('[data-k="' + k + '"]'), function (b) { b.setAttribute('aria-pressed', b === el); });
          B.setPluginSetting(vid, pid, k, JSON.stringify(el.getAttribute('data-val')));
        }
        load();
      };
      form.oninput = function (e) {
        var el = e.target; if (el.getAttribute('data-t') === 'number') el.nextElementSibling.textContent = el.value;
      };
      form.onchange = function (e) {
        var el = e.target, t = el.getAttribute('data-t'); if (!t) return;
        B.setPluginSetting(vid, pid, el.getAttribute('data-k'), JSON.stringify(t === 'number' ? +el.value : el.value));
      };
    }
  }

  /** log text -> HTML; EVERY part is escaped (a raw line may start with anything, see B-R1) */
  function logHtml(txt) {
    return txt.split('\n').map(function (l) {
      if (!l) return '';
      var m = l.match(/^(\S+) (\w) (.*)$/); if (!m) return esc(l);
      var cls = m[2] === 'E' ? 'e' : m[2] === 'W' ? 'w' : /^>>/.test(m[3]) ? 'tx' : /^<</.test(m[3]) ? 'rx' : '';
      return '<span class="t">' + esc(m[1]) + '</span> <span class="' + cls + '">' + esc(m[3]) + '</span>';
    }).join('\n');
  }

  var logTimer = null;
  var logTab = 'ble';   // 'ble' = in-memory Bluetooth log, 'esim' = saved eSIM direct-download log
  function pageLog() {
    setBar('蓝牙日志', '<button id="lauto">自动刷新</button>');
    view.innerHTML = '<div class="vtabs" id="ltabs"><button data-tab="ble" aria-pressed="' + (logTab === 'ble') + '">蓝牙（本次运行）</button>' +
      '<button data-tab="esim" aria-pressed="' + (logTab === 'esim') + '">eSIM 直连（已保存）</button></div>' +
      '<div class="logbar"><button class="btn" data-l="refresh">' + ICON.refresh + '刷新</button><button class="btn" data-l="copy">' + ICON.copy + '复制</button>' +
      '<button class="btn" data-l="share">' + ICON.share + '分享</button><button class="btn dan" data-l="clear">' + ICON.trash + '清空</button></div><pre class="log" id="log"></pre>';
    var pre = $('#log');
    function text() { return (logTab === 'esim' ? B.esimLog() : B.bleLog()) || ''; }
    var lastSize = -2;
    function tick() {   // auto refresh: the saved eSIM log is only re-read when its size changed
      if (logTab === 'esim') { var n = B.esimLogSize(); if (n === lastSize) return; lastSize = n; }
      render();
    }
    function render() {
      var txt = text();
      var atBottom = pre.scrollTop + pre.clientHeight >= pre.scrollHeight - 30;
      pre.innerHTML = txt ? logHtml(txt) : '<span class="t">' + (logTab === 'esim'
        ? '暂无 eSIM 直连记录。开启“eSIM 直连下载”插件后下载 eSIM，这里会保存每一步的服务器、结果码和耗时（不含报文内容），App 重启后也保留。'
        : '暂无日志。连接 BeeSIM 后这里会显示扫描、连接和数据收发记录。') + '</span>';
      if (atBottom) pre.scrollTop = pre.scrollHeight;
    }
    render();
    pre.scrollTop = pre.scrollHeight;
    var auto = $('#lauto');
    auto.onclick = function () {
      if (logTimer) { clearInterval(logTimer); logTimer = null; auto.textContent = '自动刷新'; }
      else { logTimer = setInterval(tick, 1000); auto.textContent = '停止刷新'; }
    };
    view.onclick = function (e) {
      var tb = e.target.closest('[data-tab]');
      if (tb) { logTab = tb.getAttribute('data-tab'); return pageLog(); }
      var b = e.target.closest('[data-l]'); if (!b) return;
      var a = b.getAttribute('data-l');
      if (a === 'refresh') render();
      if (a === 'copy') B.copy(text());
      if (a === 'share') B.share(text());
      if (a === 'clear') {
        if (logTab === 'esim') confirmBox({ title: '清空 eSIM 直连日志', text: '已保存的直连下载记录会被删除，出问题时将无法排查。', ok: '清空', danger: true })
          .then(function (ok) { if (ok) { B.esimLogClear(); setTimeout(render, 300); } });
        else { B.bleLogClear(); render(); }
      }
    };
  }

  // ------------------------------------------------------------------ actions
  function startSync() {
    if (st.syncing) return toast('同步正在进行中');
    syncState = '正在连接 beeesim.com …';
    // B.sync() returning false means a sync was ALREADY running natively and this call did not
    // start a new one (see ShellBridge.sync() javadoc) - st.syncing must not be set from this call
    // in that case, or this page would believe it owns a sync that it never started.
    if (B.sync()) st.syncing = true;
    else toast('同步正在进行中');
    if (location.hash !== '#versions') go('versions'); else pageVersions();
  }

  document.addEventListener('click', function (e) {
    var g = e.target.closest('[data-go]');
    if (g) return go(g.getAttribute('data-go'));
    var tg = e.target.closest('.tg[data-pref]');
    if (tg) {
      var on = tg.getAttribute('aria-checked') !== 'true', pref = tg.getAttribute('data-pref');
      var apply = function () {
        tg.setAttribute('aria-checked', on);
        B.setPref(pref, on);
        if (pref === 'web_debug') toast(on ? '已允许网页调试' : '已关闭网页调试');
      };
      // remote debugging exposes the login session to any connected computer: confirm first
      if (pref === 'web_debug' && on) confirmBox({ title: '允许网页调试？', text: '开启后，连接 USB 的电脑可以通过 chrome://inspect 查看和控制网页，包括登录状态。仅在排查问题时开启，用完请关闭。', ok: '开启', danger: true }).then(function (ok) { if (ok) apply(); });
      else apply();
      return;
    }
    var a = e.target.closest('[data-act]');
    if (!a) return;
    var act = a.getAttribute('data-act');
    if (act === 'sync') startSync();
    if (act === 'clearCache') B.clearCache();
    if (act === 'openSite') B.openUrl('https://beeesim.com/ble/');
    if (act === 'clearData') confirmBox({ title: '清除网页数据', text: '会清除网页保存的登录状态、蓝牙设置和设备记录。eSIM 和设备本身不受影响。', ok: '清除', danger: true }).then(function (ok) { if (ok) B.clearData(); });
  });

  // ------------------------------------------------------------------ router
  // navigation depth inside the settings page: a deep link (#log from the launcher shortcut) has no
  // in-page history, so the back key must close the screen instead of calling history.back()
  var depth = 0;
  function go(h, replace) {
    if (replace) location.replace('#' + h);
    else if (location.hash.replace(/^#/, '') !== h) { depth++; location.hash = h; }   // same hash: no history entry
    else render();
  }
  function render() {
    if (logTimer) { clearInterval(logTimer); logTimer = null; }
    view.onclick = null;
    load();   // every page (also deep links like #log from the launcher shortcut) applies the theme
    var h;
    try { h = decodeURIComponent(location.hash.replace(/^#/, '')); } catch (e) { h = ''; }   // malformed %xx
    var parts = h.split('/');
    $('#back').style.visibility = 'visible';
    window.scrollTo(0, 0);
    view.style.animation = 'none'; void view.offsetWidth; view.style.animation = '';
    if (parts[0] === 'versions') pageVersions();
    else if (parts[0] === 'plugins') pagePlugins(parts[1]);
    else if (parts[0] === 'plugin') pagePlugin(parts[1], parts[2]);
    else if (parts[0] === 'log') pageLog();
    else pageHome();
  }
  try { applyTheme((J(B.state()) || {}).theme); } catch (e) { }
  window.addEventListener('hashchange', render);
  $('#back').onclick = function () { if (!shell.back()) B.close(); };

  window.shell = {
    logHtml: logHtml,                   // used by the test suite (log injection, B-R1)
    refresh: function () { load(); },   // theme follows the system ("跟随系统"): re-read and apply
    back: function () {
      if (modalClose) { modalClose(); return true; }
      if (depth > 0) { depth--; history.back(); return true; }
      return false;
    },
    onEvent: function (type, d) {
      if (type === 'sync') { syncState = '已下载 ' + d.files + ' 个文件 · ' + d.path; var s = $('#sync small'); if (s) s.textContent = syncState; }
      if (type === 'syncDone') {
        // the same result can arrive twice (pending result read at start-up + the event): show it once
        if (d.seq && d.seq === shownSyncSeq) return;
        shownSyncSeq = d.seq;
        B.takeSyncResult();   // acknowledge: this page shows the result, it must not be shown again
        syncState = null;
        st.syncing = false;
        if (!d.ok) { confirmBox({ title: '同步失败', text: (d.message && d.message !== 'null') ? d.message : '网络错误，请稍后重试', ok: '好的' }); if (location.hash === '#versions') pageVersions(); return; }
        if (location.hash === '#versions') pageVersions();
        if (d.existed) { toast(d.message); return; }
        confirmBox({ title: '同步完成', text: d.message + '。是否立即切换到新版本？旧版本仍会保留，可随时切回。', ok: '切换到新版本', cancel: '稍后' }).then(function (ok) {
          if (ok) { toast(B.activate(d.id) ? '已切换，返回后生效' : '切换失败：该版本可能已被删除'); }
          if (location.hash === '#versions') pageVersions(); else render();
        });
      }
    }
  };
  var shownSyncSeq = 0;
  render();
  // a sync that finished while no settings page was open: show its result now
  var pendingSync = J(B.takeSyncResult());
  if (pendingSync) setTimeout(function () { shell.onEvent('syncDone', pendingSync); }, 0);
  setTimeout(function () { document.documentElement.classList.add('ready'); }, 300);
})();
