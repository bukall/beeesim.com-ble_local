/* dark-mode plugin – applies html[data-bee-theme] before the website renders (no flash) */
(function () {
  'use strict';
  var App = window.BeeApp;
  if (!App) return;
  var ID = 'dark-mode';
  var COLORS = {
    oled: { bg: '#000000', surface: '#0f0f10', header: '#000000' },
    dark: { bg: '#141416', surface: '#1d1d20', header: '#1d1d20' }
  };

  function s() { return App.settings(ID); }
  function effective() {
    var m = s().mode || 'oled';
    if (m === 'system') return App.systemDark ? (s().system_oled === false ? 'dark' : 'oled') : 'light';
    return m === 'dark' || m === 'light' ? m : 'oled';
  }
  function headerColor(t) {
    if (s().header_style === 'accent') return '#2f6fb8';
    return COLORS[t].header;
  }

  function apply() {
    var t = effective();
    var h = document.documentElement;
    if (t === 'light') {
      h.removeAttribute('data-bee-theme');
      h.classList.remove('van-theme-dark');
      h.style.colorScheme = '';
    } else {
      h.setAttribute('data-bee-theme', t);
      h.classList.add('van-theme-dark');
      h.style.colorScheme = 'dark';
    }
    h.toggleAttribute('data-bee-dim', s().dim_images !== false);
    h.toggleAttribute('data-bee-accent-header', s().header_style === 'accent');
    App.theme = t;
    App.emit('theme', t);
    App.refreshThemeColor();
    App.native.call('setSystemBars', [null, t === 'light' ? '#ffffff' : COLORS[t].bg]).catch(function () {});
  }

  // status bar follows the (dark) header instead of the website's blue theme-color
  App.hook('themeColor', function (c) {
    var t = effective();
    return t === 'light' ? c : headerColor(t);
  });

  App.on('setting:' + ID, apply);
  App.on('systemTheme', apply);

  App.darkMode = {
    effective: effective,
    apply: apply,
    set: function (mode) { return App.setSetting(ID, 'mode', mode); },
    /** cycles OLED -> 浅色 -> OLED (or 深色 -> 浅色 -> 深色) */
    toggle: function () {
      var t = effective();
      var next = t === 'light' ? (s().last_dark || 'oled') : 'light';
      // remember the dark variant locally (no extra native write / theme refresh), then ONE setting change
      if (t !== 'light') s().last_dark = t;
      var p = App.setSetting(ID, 'mode', next);
      if (t !== 'light') App.native.call('setPluginSetting', [ID, 'last_dark', t]).catch(function () {});
      return p.then(function () { return next; });
    }
  };
  apply();
})();
