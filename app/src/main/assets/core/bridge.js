/*
 * BeeSIM offline app – core bridge & plugin host (injected before the website's own scripts).
 * The website source is NOT modified; everything here is added at runtime.
 *
 *   window.BeeApp  – API for plugins (settings, events, routing, native calls, hooks, toast)
 *   window.__beeBLE – channel used by the native side to resolve calls / push events
 */
(function () {
  'use strict';
  var N = window.BeeBLE;
  if (window.BeeApp) return;
  var boot = window.__BEE_BOOT__ || { plugins: [] };
  // secret required by the native bridge; kept in this closure only (see LocalAssetServer.TOKEN)
  var TOKEN = boot.token || '';
  try { delete boot.token; } catch (e) { boot.token = undefined; }

  // ------------------------------------------------------------------ native channel
  // call ids start at a random offset for every page load, so a late native answer that belongs to a
  // previous page (reload, language switch) can never resolve a call of the new page
  var seq = Math.floor(Math.random() * 0x3fffffff), pending = {}, nativeListeners = {};
  function domErr(name, msg) {
    try { return new DOMException(msg, name); } catch (e) { var er = new Error(msg); er.name = name; return er; }
  }
  function call(method, args) {
    return new Promise(function (resolve, reject) {
      if (!N) return reject(domErr('NotSupportedError', 'native bridge unavailable'));
      var id = ++seq;
      pending[id] = { resolve: resolve, reject: reject };
      try { N.invoke(TOKEN, id, method, JSON.stringify(args || [])); }
      catch (e) { delete pending[id]; reject(e); }
    });
  }
  window.__beeBLE = {
    _resolve: function (id, v) { var p = pending[id]; if (p) { delete pending[id]; p.resolve(v); } },
    _reject: function (id, name, msg) { var p = pending[id]; if (p) { delete pending[id]; p.reject(domErr(name, msg)); } },
    _event: function (type, d) {
      (nativeListeners[type] || []).slice().forEach(function (f) { try { f(d); } catch (e) { console.error(e); } });
    }
  };

  // ------------------------------------------------------------------ events
  var listeners = {};
  function on(evt, fn) { (listeners[evt] = listeners[evt] || []).push(fn); return function () { off(evt, fn); }; }
  function off(evt, fn) { var l = listeners[evt]; if (l) { var i = l.indexOf(fn); if (i >= 0) l.splice(i, 1); } }
  function emit(evt, data) {
    (listeners[evt] || []).slice().forEach(function (f) { try { f(data); } catch (e) { console.error('[BeeApp]', evt, e); } });
  }

  // ------------------------------------------------------------------ hooks (value filters)
  var hooks = {};
  function hook(name, fn) { (hooks[name] = hooks[name] || []).push(fn); }
  function applyHooks(name, v) {
    (hooks[name] || []).forEach(function (f) { try { var r = f(v); if (r !== undefined) v = r; } catch (e) { console.error(e); } });
    return v;
  }

  // ------------------------------------------------------------------ plugin registry & settings
  var plugins = {};
  (boot.plugins || []).forEach(function (p) { plugins[p.id] = { id: p.id, name: p.name, version: p.version, base: p.base, settings: p.settings || {} }; });

  function settings(id) { return (plugins[id] && plugins[id].settings) || {}; }
  function setSetting(id, key, value) {
    if (!plugins[id]) return Promise.resolve();
    plugins[id].settings[key] = value;
    emit('setting:' + id, { key: key, value: value });
    return call('setPluginSetting', [id, key, value]).catch(function () {});
  }

  // ------------------------------------------------------------------ routing (vue-router uses history API)
  function route() { return location.pathname.replace(/^\/ble/, '') || '/'; }
  var lastRoute = null;
  function checkRoute() {
    var r = route();
    if (r !== lastRoute) { lastRoute = r; emit('route', r); }
  }
  ['pushState', 'replaceState'].forEach(function (m) {
    var o = history[m];
    history[m] = function () { var res = o.apply(this, arguments); setTimeout(checkRoute, 0); return res; };
  });
  window.addEventListener('popstate', function () { setTimeout(checkRoute, 0); });

  // ------------------------------------------------------------------ theme-color -> status bar
  var lastColor = null;
  function pushThemeColor() {
    var m = document.querySelector('meta[name="theme-color"]');
    var c = applyHooks('themeColor', (m && m.getAttribute('content')) || '#51a2ff');
    if (c && c !== lastColor) { lastColor = c; call('setThemeColor', [c]).catch(function () {}); }
  }
  function watchTheme() {
    pushThemeColor();
    new MutationObserver(pushThemeColor).observe(document.head, { subtree: true, childList: true, attributes: true, attributeFilter: ['content'] });
  }
  if (document.head) watchTheme(); else document.addEventListener('DOMContentLoaded', watchTheme);

  // ------------------------------------------------------------------ toast
  function toast(msg, ms) {
    var el = document.createElement('div');
    el.textContent = msg;
    el.setAttribute('style', 'position:fixed;left:50%;bottom:calc(84px + env(safe-area-inset-bottom));transform:translateX(-50%);' +
      'z-index:2147483646;max-width:80vw;padding:10px 16px;border-radius:999px;font:500 13px/1.3 system-ui,sans-serif;' +
      'background:rgba(30,30,30,.92);color:#fff;box-shadow:0 6px 24px rgba(0,0,0,.25);opacity:0;transition:opacity .2s');
    (document.body || document.documentElement).appendChild(el);
    requestAnimationFrame(function () { el.style.opacity = '1'; });
    setTimeout(function () { el.style.opacity = '0'; setTimeout(function () { el.remove(); }, 250); }, ms || 1800);
  }

  // ------------------------------------------------------------------ wake lock
  // Always the native implementation (FLAG_KEEP_SCREEN_ON): depending on the WebView version
  // navigator.wakeLock is missing, or present but rejected by the embedder, and a firmware upgrade
  // must never let the screen (and with it the BLE transfer) go to sleep.
  // Several sentinels may be held at once: the screen stays on until the last one is released.
  var wakeHeld = 0;
  try {
    Object.defineProperty(navigator, 'wakeLock', {
      configurable: true,
      value: {
        request: function (type) {
          return call('keepScreenOn', [true]).then(function () {
            wakeHeld++;
            var s = new EventTarget();
            s.type = type || 'screen'; s.released = false; s.onrelease = null;
            s.release = function () {
              if (s.released) return Promise.resolve();
              s.released = true;
              wakeHeld = Math.max(0, wakeHeld - 1);
              return (wakeHeld ? Promise.resolve() : call('keepScreenOn', [false])).then(function () {
                var ev = new Event('release'); s.dispatchEvent(ev);
                if (typeof s.onrelease === 'function') s.onrelease(ev);
              });
            };
            return s;
          });
        }
      }
    });
  } catch (e) { console.error('[BeeApp] wakeLock polyfill failed', e); }

  // ------------------------------------------------------------------ clipboard (native, no permission prompt)
  var nativeWrite = function (t) { return call('copyText', [String(t)]).then(function () {}); };
  // like Chrome, reading needs a user gesture (paste button...): no silent clipboard reads
  var nativeRead = function () {
    var ua = navigator.userActivation;
    // on a WebView old enough to not expose navigator.userActivation at all, there is no way to
    // verify a gesture was present - failing closed (like Chrome's stated intent above) instead of
    // silently letting every read through keeps behavior consistent across WebView versions
    if (!ua || !ua.isActive) return Promise.reject(domErr('NotAllowedError', 'Read permission denied.'));
    return call('readText', []);
  };
  if (navigator.clipboard) {
    try {
      Object.defineProperty(navigator.clipboard, 'writeText', { value: nativeWrite, configurable: true });
      Object.defineProperty(navigator.clipboard, 'readText', { value: nativeRead, configurable: true });
    } catch (e) {}
  } else {
    Object.defineProperty(navigator, 'clipboard', { value: { writeText: nativeWrite, readText: nativeRead }, configurable: true });
  }

  // ------------------------------------------------------------------ downloads (FileSaver uses <a download href=blob:>)
  function saveUrl(url, name) {
    return fetch(url).then(function (r) { return r.blob(); }).then(function (blob) {
      return new Promise(function (resolve, reject) {
        var fr = new FileReader();
        fr.onload = function () {
          var s = String(fr.result), i = s.indexOf(',');
          resolve(call('saveFile', [name || 'download', blob.type || 'application/octet-stream', s.substring(i + 1)]));
        };
        fr.onerror = function () { reject(fr.error); };
        fr.readAsDataURL(blob);
      });
    }).catch(function (e) {
      console.error('download failed', e);
      // tell the user (native toast; the site itself shows nothing when a download fails)
      call('toast', [(lang() === 'zh-CN' ? '下载失败：' : 'Download failed: ') + ((e && e.message) || e)]).catch(function () {});
    });
  }
  window.__beeBLE.saveUrl = saveUrl;
  function isLocalDownload(a) {
    return a && a.hasAttribute && a.hasAttribute('download') && /^(blob:|data:)/i.test(a.href || '');
  }
  var origClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    if (isLocalDownload(this)) { saveUrl(this.href, this.download); return; }
    return origClick.apply(this, arguments);
  };
  var origDispatch = EventTarget.prototype.dispatchEvent;
  EventTarget.prototype.dispatchEvent = function (ev) {
    if (ev && ev.type === 'click' && this instanceof HTMLAnchorElement && isLocalDownload(this)) {
      // run the real dispatch (capture/target/bubble) so any listener the site itself attached to
      // this anchor still fires normally - only the browser's own default navigation is suppressed,
      // not the event's listeners. Previously this returned early and skipped origDispatch entirely.
      try { ev.preventDefault(); } catch (e) {}
      var r = origDispatch.apply(this, arguments);
      saveUrl(this.href, this.download);
      return r;
    }
    return origDispatch.apply(this, arguments);
  };
  document.addEventListener('click', function (ev) {
    var a = ev.target && ev.target.closest ? ev.target.closest('a') : null;
    if (isLocalDownload(a)) { ev.preventDefault(); saveUrl(a.href, a.download); }
  }, true);

  // ------------------------------------------------------------------ Android back key (overlays first)
  var backStack = [];
  function pushBack(fn) {
    backStack.push(fn);
    return function () { var i = backStack.indexOf(fn); if (i >= 0) backStack.splice(i, 1); };
  }
  function handleBack() {
    var fn = backStack.pop();
    if (!fn) return false;
    try { fn(); } catch (e) { console.error(e); }
    return true;
  }

  // ------------------------------------------------------------------ language (same rule as the site's i18n)
  function lang() {
    var l = null;
    try { l = localStorage.getItem('lang'); } catch (e) { }
    if (!l) l = navigator.language || 'en';
    return /^zh/i.test(l) ? 'zh-CN' : 'en';
  }

  // ------------------------------------------------------------------ public API
  window.BeeApp = {
    lang: lang,
    zh: function () { return lang() === 'zh-CN'; },
    pushBack: pushBack,
    handleBack: handleBack,
    boot: boot,
    app: boot.app || {},
    site: boot.site || {},
    theme: boot.theme || 'light',
    systemDark: !!boot.systemDark,
    plugins: plugins,
    native: {
      call: call,
      on: function (type, fn) { (nativeListeners[type] = nativeListeners[type] || []).push(fn); },
      off: function (type, fn) { var l = nativeListeners[type]; if (l) { var i = l.indexOf(fn); if (i >= 0) l.splice(i, 1); } }
    },
    enabled: function (id) { return !!plugins[id]; },
    settings: settings,
    setSetting: setSetting,
    on: on, off: off, emit: emit,
    hook: hook, applyHooks: applyHooks,
    route: route,
    onRoute: function (fn) { on('route', fn); },
    refreshThemeColor: function () { lastColor = null; pushThemeColor(); },
    openSettings: function () { return call('openSettings', []); },
    toast: toast,
    haptic: function () { return call('haptic', []).catch(function () {}); },
    ready: function (fn) {
      if (document.readyState !== 'loading') setTimeout(fn, 0);
      else document.addEventListener('DOMContentLoaded', fn);
    },
    log: function () {
      var s = Array.prototype.map.call(arguments, function (a) { return typeof a === 'string' ? a : JSON.stringify(a); }).join(' ');
      call('log', [s]).catch(function () {});
    }
  };
  window.BeeApp.native.on('systemTheme', function (d) {
    window.BeeApp.systemDark = !!d.dark;
    emit('systemTheme', !!d.dark);
  });
  window.BeeApp.ready(checkRoute);
  console.log('[BeeSIM] core ready · site ' + (boot.site && boot.site.id) + ' · plugins: ' +
    (boot.plugins || []).map(function (p) { return p.id; }).join(', '));
})();
