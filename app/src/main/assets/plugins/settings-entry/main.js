/* settings-entry plugin – draggable floating button with a small menu (shadow DOM, does not touch the site DOM). */
(function () {
  'use strict';
  var App = window.BeeApp;
  if (!App) return;
  var ID = 'settings-entry';
  var POS = 'bee.fab.pos';
  var zh = App.zh ? App.zh() : /^zh/i.test(navigator.language || 'zh');   // follows the site's language
  var T = zh ? { settings: 'App 设置', theme: '切换主题', light: '浅色', oled: 'OLED 纯黑', dark: '深色', ver: '源码版本' }
             : { settings: 'App settings', theme: 'Toggle theme', light: 'Light', oled: 'OLED black', dark: 'Dark', ver: 'Source' };
  function S() { return App.settings(ID); }
  function esc(s) { return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) { return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]; }); }
  var SIZES = { s: 40, m: 48, l: 56 };

  var GEAR = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12.22 2h-.44a2 2 0 0 0-2 2v.18a2 2 0 0 1-1 1.73l-.43.25a2 2 0 0 1-2 0l-.15-.08a2 2 0 0 0-2.73.73l-.22.38a2 2 0 0 0 .73 2.73l.15.1a2 2 0 0 1 1 1.72v.51a2 2 0 0 1-1 1.74l-.15.09a2 2 0 0 0-.73 2.73l.22.38a2 2 0 0 0 2.73.73l.15-.08a2 2 0 0 1 2 0l.43.25a2 2 0 0 1 1 1.73V20a2 2 0 0 0 2 2h.44a2 2 0 0 0 2-2v-.18a2 2 0 0 1 1-1.73l.43-.25a2 2 0 0 1 2 0l.15.08a2 2 0 0 0 2.73-.73l.22-.39a2 2 0 0 0-.73-2.73l-.15-.08a2 2 0 0 1-1-1.74v-.5a2 2 0 0 1 1-1.74l.15-.09a2 2 0 0 0 .73-2.73l-.22-.38a2 2 0 0 0-2.73-.73l-.15.08a2 2 0 0 1-2 0l-.43-.25a2 2 0 0 1-1-1.73V4a2 2 0 0 0-2-2z"/><circle cx="12" cy="12" r="3"/></svg>';
  var MOON = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z"/></svg>';
  var SUN = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M6.34 17.66l-1.41 1.41M19.07 4.93l-1.41 1.41"/></svg>';

  var CSS = ':host{all:initial;position:fixed;z-index:2147483500;font-family:system-ui,-apple-system,"PingFang SC",sans-serif;-webkit-tap-highlight-color:transparent;touch-action:none}' +
    ':host{--bg:rgba(255,255,255,.92);--fg:#1f2329;--sub:#6a7282;--line:rgba(0,0,0,.08);--menu:#fff;--press:#f0f2f5}' +
    ':host([data-theme=dark]),:host([data-theme=oled]){--bg:rgba(38,38,42,.92);--fg:#ececf1;--sub:#8d8d97;--line:rgba(255,255,255,.08);--menu:#1d1d20;--press:#2a2a2e}' +
    ':host([data-theme=oled]){--menu:#111113;--bg:rgba(28,28,31,.92)}' +
    '.fab{width:var(--sz);height:var(--sz);border-radius:50%;display:grid;place-items:center;color:var(--fg);background:var(--bg);' +
    'box-shadow:0 4px 16px rgba(0,0,0,.18),inset 0 0 0 1px var(--line);backdrop-filter:blur(10px);-webkit-backdrop-filter:blur(10px);transition:transform .15s,opacity .2s}' +
    '.fab:active{transform:scale(.92)}.fab svg{width:46%;height:46%}' +
    ':host(.dock){transition:left .25s cubic-bezier(.2,.9,.3,1),top .25s cubic-bezier(.2,.9,.3,1)}' +
    '.menu{position:fixed;min-width:220px;padding:6px;border-radius:16px;background:var(--menu);color:var(--fg);' +
    'box-shadow:0 12px 40px rgba(0,0,0,.28),inset 0 0 0 1px var(--line);transform-origin:var(--ox) var(--oy);animation:pop .16s ease-out}' +
    '@keyframes pop{from{opacity:0;transform:scale(.9)}to{opacity:1;transform:none}}' +
    '.it{display:flex;align-items:center;gap:12px;padding:11px 12px;border-radius:11px;font-size:15px;cursor:pointer}' +
    '.it:active{background:var(--press)}.it svg{width:20px;height:20px;flex:none;color:#409eff}' +
    '.it small{margin-left:auto;padding-left:10px;font-size:12px;color:var(--sub);white-space:nowrap}' +
    '.sep{height:1px;background:var(--line);margin:4px 8px}.ver{font-size:11px;color:var(--sub);padding:6px 12px 4px}' +
    '.veil{position:fixed;inset:0}';

  function init() {
    var host = document.createElement('div');
    host.setAttribute('data-bee-fab', '');
    var root = host.attachShadow({ mode: 'open' });
    root.innerHTML = '<style>' + CSS + '</style><div class="fab" role="button" aria-label="settings">' + GEAR + '</div>';
    document.body.appendChild(host);
    var fab = root.querySelector('.fab');

    function applyStyle() {
      var sz = SIZES[S().size] || 48;
      host.style.setProperty('--sz', sz + 'px');
      fab.style.opacity = Math.max(.3, Math.min(1, (+S().opacity || 85) / 100));
      host.setAttribute('data-theme', App.theme || 'light');
    }
    function size() { return SIZES[S().size] || 48; }
    function clamp(x, y) {
      var w = innerWidth, h = innerHeight, s = size();
      // on a short/narrow window the naive min/max bounds can invert (max < min), which would push
      // the button off-screen instead of just clamping it to one edge - keep max >= min always.
      var minX = 6, maxX = Math.max(minX, w - s - 6);
      var minY = 56, maxY = Math.max(minY, h - s - 72);
      return { x: Math.max(minX, Math.min(maxX, x)), y: Math.max(minY, Math.min(maxY, y)) };
    }
    function place(p, animate) {
      p = clamp(p.x, p.y);
      host.classList.toggle('dock', !!animate);
      host.style.left = p.x + 'px';
      host.style.top = p.y + 'px';
      return p;
    }
    var pos;
    try { pos = JSON.parse(localStorage.getItem(POS)); } catch (e) { }
    // a corrupted/edited value could parse into something that isn't {x,y} with finite numbers
    if (!pos || typeof pos.x !== 'number' || typeof pos.y !== 'number' || !isFinite(pos.x) || !isFinite(pos.y)) pos = null;
    if (!pos) pos = { x: innerWidth - size() - 10, y: innerHeight * 0.62 };
    applyStyle();
    pos = place(pos);

    // drag (pointer events) + tap (click event).
    // The menu must open on 'click', not on 'pointerup': the click that the browser synthesizes
    // after pointerup would otherwise land on the freshly created backdrop and close the menu at once.
    var start = null, moved = false, suppressClick = false;
    fab.addEventListener('pointerdown', function (e) {
      start = { x: e.clientX, y: e.clientY, px: pos.x, py: pos.y, id: e.pointerId };
      moved = false;
    });
    fab.addEventListener('pointermove', function (e) {
      if (!start || e.pointerId !== start.id) return;
      var dx = e.clientX - start.x, dy = e.clientY - start.y;
      if (!moved && Math.hypot(dx, dy) < 8) return;
      if (!moved) { moved = true; try { fab.setPointerCapture(e.pointerId); } catch (x) { } host.classList.remove('dock'); }
      e.preventDefault();
      pos = place({ x: start.px + dx, y: start.py + dy });
    });
    function endDrag() {
      if (!start) return;
      start = null;
      if (!moved) return;
      suppressClick = true;
      setTimeout(function () { suppressClick = false; }, 350);
      if (S().auto_dock !== false) {
        var s = size();
        pos = place({ x: pos.x + s / 2 < innerWidth / 2 ? 10 : innerWidth - s - 10, y: pos.y }, true);
      }
      try { localStorage.setItem(POS, JSON.stringify(pos)); } catch (e) { }
    }
    fab.addEventListener('pointerup', endDrag);
    fab.addEventListener('pointercancel', endDrag);
    fab.addEventListener('click', function (e) {
      e.stopPropagation();
      if (suppressClick || moved) { moved = false; return; }
      if (App.haptic) App.haptic();
      openMenu();
    });
    addEventListener('resize', function () { pos = place(pos); });

    // menu
    var menuEl = null, veil = null, removeBack = null;
    function closeMenu() {
      if (menuEl) { menuEl.remove(); veil.remove(); menuEl = veil = null; }
      if (removeBack) { removeBack(); removeBack = null; }
    }
    function openMenu() {
      if (menuEl) return closeMenu();
      var dm = App.darkMode, t = App.theme || 'light';
      veil = document.createElement('div');
      veil.className = 'veil';
      veil.addEventListener('click', closeMenu);
      menuEl = document.createElement('div');
      menuEl.className = 'menu';
      menuEl.innerHTML =
        '<div class="it" data-a="settings">' + GEAR + T.settings + '</div>' +
        (dm ? '<div class="it" data-a="theme">' + (t === 'light' ? MOON : SUN) + T.theme +
          '<small>' + (t === 'light' ? T.light : T[t] || t) + '</small></div>' : '') +
        '<div class="sep"></div><div class="ver">' + T.ver + ' v' + esc((App.site && App.site.webVersion) || '?') +
        ' · ' + esc((App.site && App.site.entry) || '') + '</div>';
      root.appendChild(veil);
      root.appendChild(menuEl);
      var s = size(), mw = menuEl.offsetWidth, mh = menuEl.offsetHeight;
      var left = pos.x + s / 2 < innerWidth / 2 ? pos.x : pos.x + s - mw;
      var top = pos.y - mh - 8 < 40 ? pos.y + s + 8 : pos.y - mh - 8;
      // the button can be dragged close to the bottom edge too - clamp so the menu never falls off-screen
      top = Math.max(8, Math.min(innerHeight - mh - 8, top));
      menuEl.style.left = Math.max(8, Math.min(innerWidth - mw - 8, left)) + 'px';
      menuEl.style.top = top + 'px';
      menuEl.style.setProperty('--ox', (pos.x + s / 2 - left) + 'px');
      menuEl.style.setProperty('--oy', top > pos.y ? '0px' : mh + 'px');
      menuEl.addEventListener('click', function (e) {
        var it = e.target.closest('.it');
        if (!it) return;
        var a = it.getAttribute('data-a');
        closeMenu();
        if (a === 'settings') App.openSettings();
        if (a === 'theme' && App.darkMode) App.darkMode.toggle().then(function (m) {
          App.toast((zh ? '已切换为：' : 'Theme: ') + (m === 'light' ? T.light : T[m] || m));
        });
      });
      removeBack = App.pushBack(closeMenu);
    }

    App.on('theme', applyStyle);
    App.on('setting:' + ID, applyStyle);
    App.settingsEntry = { open: openMenu, close: closeMenu, element: host };
  }
  App.ready(init);
})();
