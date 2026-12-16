/*
 * BeeSIM 离线应用 – 核心桥接与插件宿主（在网站自身脚本之前注入）。
 * 不修改网站源码；这里的一切都在运行时添加。
 *
 *   window.BeeApp  – 供插件使用的 API（设置、事件、路由、原生调用、hooks、toast）
 *   window.__beeBLE – 原生侧用来完成调用 / 推送事件的通道
 */
(function () {
  'use strict';
  var N = window.BeeBLE;
  if (window.BeeApp) return;
  var boot = window.__BEE_BOOT__ || { plugins: [] };
  // 原生桥接所需的令牌（`<密钥>.<文档序号>`，见 LocalAssetServer.tokenFor / tokenDoc）；只保存在这个闭包里
  var TOKEN = boot.token || '';
  try { delete boot.token; } catch (e) { boot.token = undefined; }

  // ------------------------------------------------------------------ 原生通道
  // 每次页面加载时调用 id 从随机偏移开始，这样属于上一个页面（重新加载、切换语言）的迟到原生应答
  // 永远不会完成新页面的调用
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
  // 立即发一个空调用：原生侧据此记下本文档的序号，更早文档仍在排队的调用随即作废、资源随即清理（见 BleBridge.gate / DocGate）
  call('hello', []).then(function () {
    // 报到成功：清掉自愈重载的防循环标记
    try { sessionStorage.removeItem('__beeHelloReload'); } catch (e) { }
  }, function (e) {
    // 原生侧的下限被提到本文档之上（见 BleBridge.gate 的已知残留）：重新加载一次拿到新序号。
    // 用 sessionStorage 防循环：万一重载后仍被拒，不再无限刷新
    if (e && e.name === 'AbortError') {
      try {
        if (!sessionStorage.getItem('__beeHelloReload')) {
          sessionStorage.setItem('__beeHelloReload', '1');
          location.reload();
        }
      } catch (x) { }
    }
  });
  // 从往返缓存（bfcache）恢复的页面带着旧令牌，原生调用会全部被拒；它的蓝牙连接也已在离开时断开：重新加载
  window.addEventListener('pageshow', function (e) { if (e && e.persisted) location.reload(); });

  window.__beeBLE = {
    _resolve: function (id, v) { var p = pending[id]; if (p) { delete pending[id]; p.resolve(v); } },
    _reject: function (id, name, msg) { var p = pending[id]; if (p) { delete pending[id]; p.reject(domErr(name, msg)); } },
    _event: function (type, d) {
      (nativeListeners[type] || []).slice().forEach(function (f) { try { f(d); } catch (e) { console.error(e); } });
    }
  };

  // ------------------------------------------------------------------ 事件
  var listeners = {};
  function on(evt, fn) { (listeners[evt] = listeners[evt] || []).push(fn); return function () { off(evt, fn); }; }
  function off(evt, fn) { var l = listeners[evt]; if (l) { var i = l.indexOf(fn); if (i >= 0) l.splice(i, 1); } }
  function emit(evt, data) {
    (listeners[evt] || []).slice().forEach(function (f) { try { f(data); } catch (e) { console.error('[BeeApp]', evt, e); } });
  }

  // ------------------------------------------------------------------ hooks（值过滤器）
  var hooks = {};
  function hook(name, fn) { (hooks[name] = hooks[name] || []).push(fn); }
  function applyHooks(name, v) {
    (hooks[name] || []).forEach(function (f) { try { var r = f(v); if (r !== undefined) v = r; } catch (e) { console.error(e); } });
    return v;
  }

  // ------------------------------------------------------------------ 插件注册表与设置
  var plugins = {};
  (boot.plugins || []).forEach(function (p) { plugins[p.id] = { id: p.id, name: p.name, version: p.version, base: p.base, settings: p.settings || {} }; });

  function settings(id) { return (plugins[id] && plugins[id].settings) || {}; }
  function setSetting(id, key, value) {
    if (!plugins[id]) return Promise.resolve();
    plugins[id].settings[key] = value;
    emit('setting:' + id, { key: key, value: value });
    // 不吞掉失败：调用方（例如 es9-direct 把宽松 TLS 恢复为标准）需要知道设置是否真的保存成功
    return call('setPluginSetting', [id, key, value]);
  }

  // ------------------------------------------------------------------ 路由（vue-router 使用 history API）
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

  // ------------------------------------------------------------------ theme-color -> 状态栏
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

  // ------------------------------------------------------------------ 屏幕常亮（wake lock）
  // 始终使用原生实现（FLAG_KEEP_SCREEN_ON）：视 WebView 版本不同，navigator.wakeLock 可能不存在，
  // 或存在但被宿主拒绝；而固件升级时绝不能让屏幕（连同 BLE 传输）休眠。
  // 可同时持有多个 sentinel：直到最后一个被释放，屏幕才不再常亮。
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

  // ------------------------------------------------------------------ 剪贴板（原生实现，无权限弹窗）
  var nativeWrite = function (t) { return call('copyText', [String(t)]).then(function () {}); };
  // 与 Chrome 一样，读取需要用户手势（粘贴按钮等）：不允许静默读取剪贴板
  var nativeRead = function () {
    var ua = navigator.userActivation;
    // 在旧到根本没有 navigator.userActivation 的 WebView 上，无法确认是否有用户手势——
    // 默认拒绝（fail closed，与上面所说 Chrome 的意图一致），而不是静默放行所有读取，
    // 这样各 WebView 版本的行为保持一致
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

  // ------------------------------------------------------------------ 下载（FileSaver 使用 <a download href=blob:>）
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
      // 告知用户（原生 toast；下载失败时网站本身什么也不显示）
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
  // 正在派发的下载点击事件的“已保存”标记栈：只在一次 dispatchEvent 内有效，
  // 不往事件对象上留属性（同一事件再次派发时仍会保存）
  var dispatchSaves = [];
  /** 造一个可取消的事件副本，尽量保留原事件的坐标 / 按键 / 修饰键 / 指针信息 */
  function cancelableCopy(ev) {
    var o = { bubbles: ev.bubbles, cancelable: true, composed: ev.composed };
    if (typeof MouseEvent === 'function' && ev instanceof MouseEvent) {
      o.view = ev.view; o.detail = ev.detail;
      o.screenX = ev.screenX; o.screenY = ev.screenY;
      o.clientX = ev.clientX; o.clientY = ev.clientY;
      o.ctrlKey = ev.ctrlKey; o.shiftKey = ev.shiftKey; o.altKey = ev.altKey; o.metaKey = ev.metaKey;
      o.button = ev.button; o.buttons = ev.buttons; o.relatedTarget = ev.relatedTarget;
      // PointerEvent 继承自 MouseEvent：用 PointerEvent 重建，保留 pointerId / pointerType 等字段
      if (typeof PointerEvent === 'function' && ev instanceof PointerEvent) {
        o.pointerId = ev.pointerId; o.pointerType = ev.pointerType; o.isPrimary = ev.isPrimary;
        o.width = ev.width; o.height = ev.height; o.pressure = ev.pressure;
        o.tangentialPressure = ev.tangentialPressure; o.tiltX = ev.tiltX; o.tiltY = ev.tiltY; o.twist = ev.twist;
        return new PointerEvent(ev.type, o);
      }
      return new MouseEvent(ev.type, o);
    }
    return new Event(ev.type, o);
  }
  var origDispatch = EventTarget.prototype.dispatchEvent;
  EventTarget.prototype.dispatchEvent = function (ev) {
    if (ev && ev.type === 'click' && this instanceof HTMLAnchorElement && isLocalDownload(this)) {
      // 网站自己挂在这个 anchor 上的监听器仍须执行，所以事件确实要派发。
      // 但浏览器的默认动作（导航到 blob:，最终会走到 onDownload 再保存一次文件）不能执行：在派发
      // **之前**取消事件——在一个可取消的副本上取消，因为 FileSaver 的 `new MouseEvent('click')`
      // 不可取消，preventDefault() 会不起作用。
      // 只保存一次：anchor 在文档中时，由下面捕获阶段的监听器保存（并标记本次派发）；脱离文档的
      // anchor（FileSaver 的常见情况）永远到不了那里，所以在这里保存。
      var e2 = ev;
      if (!ev.cancelable) {
        try { e2 = cancelableCopy(ev); } catch (x) { e2 = ev; }
      }
      var canCancel = !!e2.cancelable;
      if (canCancel) { try { e2.preventDefault(); } catch (x) { canCancel = false; } }
      var token = { saved: false };
      dispatchSaves.push(token);
      var res;
      try { res = origDispatch.call(this, e2); } finally { dispatchSaves.pop(); }
      // 副本构造失败（无法取消默认动作）时不再额外保存：默认动作会触发 onDownload 保存一次
      if (canCancel && !token.saved) { token.saved = true; saveUrl(this.href, this.download); }
      return res;
    }
    return origDispatch.apply(this, arguments);
  };
  document.addEventListener('click', function (ev) {
    var a = ev.target && ev.target.closest ? ev.target.closest('a') : null;
    if (!isLocalDownload(a)) return;
    ev.preventDefault();
    var token = dispatchSaves[dispatchSaves.length - 1];
    if (token) {
      if (token.saved) return;   // 这个事件本次派发已经保存过
      token.saved = true;
    }
    saveUrl(a.href, a.download);
  }, true);

  // ------------------------------------------------------------------ Android 返回键（优先关闭浮层）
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

  // ------------------------------------------------------------------ 语言（与网站 i18n 规则相同）
  function lang() {
    var l = null;
    try { l = localStorage.getItem('lang'); } catch (e) { }
    if (!l) l = navigator.language || 'en';
    return /^zh/i.test(l) ? 'zh-CN' : 'en';
  }

  // ------------------------------------------------------------------ 公开 API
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
