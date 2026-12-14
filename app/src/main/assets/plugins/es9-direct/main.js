/* es9-direct plugin – the website's ES9+ calls (LPA <-> SM-DP+) go straight to the SM-DP+ server instead
   of the website's proxy. The website code is untouched: its request helper calls window.fetch with
   /fetch/v2/plugin/esim/rsp/es9plus/execute.do?action=<ES9+ function> and a JSON body that contains the
   SM-DP+ address; this plugin answers that fetch itself (native HTTPS, Es9Direct.java) with a response in
   the proxy's format {status, data, msg}, so the website's own error handling keeps working.
   Fail closed: an unknown eSIM endpoint of the website is blocked instead of silently using the proxy. */
(function () {
  'use strict';
  var App = window.BeeApp;
  if (!App || window.__beeEs9Direct) return;
  window.__beeEs9Direct = true;
  var ID = 'es9-direct';
  var zh = App.zh ? App.zh() : true;
  var EXACT = /\/fetch\/v2\/plugin\/esim\/rsp\/es9plus\/execute\.do$/;
  // The site's log upload: after EVERY install (success or failure, and on the manual "上传日志" button)
  // it posts smdpAddress + matchingId (= the activation code), the EID and the full ES9+ request /
  // response log to beeesim.com (utils-*.js uploadLogger -> q('save') -> /v1/main/common/logger.do).
  // With direct download on, that would hand the official server the same data again: blocked.
  var LOGGER = /\/fetch\/v1\/main\/common\/logger\.do$/;
  // anything else of the website that looks like eSIM provisioning or a log upload (future versions):
  // blocked. Checked AFTER the known endpoints, so the user's "allow log upload" choice is honoured.
  var SUSPICIOUS = /\/fetch\/.*(?:\/rsp\/|es9|es11|smdp|smds|logger)/i;
  function blockLogger() { return S().block_logger !== false; }
  var lastLoggerToast = 0;
  function loggerBlocked(path, via) {
    log('已阻止网站上传安装日志（含激活码 / EID / ES9+ 报文）到官方' + (via ? '（' + via + '）' : '') + '：' + path);
    if (Date.now() - lastLoggerToast > 10000) {
      lastLoggerToast = Date.now();
      toast(t('已阻止网站把本次安装日志（含激活码、EID）上传到官方', 'Blocked the website from uploading the install log (activation code, EID) to its server'));
    }
    return fail(t('eSIM 直连插件已阻止上传日志（可在插件设置里允许）', 'Log upload blocked by the eSIM direct plugin (can be allowed in its settings)'));
  }
  var OK_STATUS = /^Executed-(Success|WithWarning)$/;
  function S() { return App.settings(ID); }
  function t(a, b) { return zh ? a : b; }
  // saved with the eSIM log (native checks this plugin is on); plain page log only as a fallback
  function log(m) { App.native.call('esimLog', [m]).catch(function () { App.log('[es9-direct] ' + m); }); }
  // progress toasts can be switched off; errors and security warnings are always shown
  function show(m) { App.native.call('toast', [m]).catch(function () { App.toast(m, 3000); }); }
  function toast(m) { if (S().toast !== false) show(m); }
  function relaxed() { return S().tls === 'relaxed'; }

  function parse(input) {
    var raw = typeof input === 'string' ? input : (input && input.url) || String(input);
    try { return new URL(raw, location.href); } catch (e) { return null; }
  }
  // same rule as LocalAssetServer.isAppHost(): beeesim.com and www.beeesim.com are the same site
  function isOwnOrigin(u) {
    if (!u || u.protocol !== 'https:') return false;
    var h = u.hostname.toLowerCase();
    return h === 'beeesim.com' || h === 'www.beeesim.com';
  }
  function json(obj) {
    return new Response(JSON.stringify(obj), { status: 200, headers: { 'Content-Type': 'application/json;charset=UTF-8' } });
  }
  function fail(msg) {
    var e = new Error(msg);
    e.name = 'NetworkError';
    return e;
  }

  /** native result -> the proxy's {status, data, msg} that the website's handleReasonCode() understands */
  function envelope(r, action) {
    if (r.error) {
      var hint = r.tls ? t('；服务器证书校验失败，可在插件设置里临时改为“宽松”，或关闭本插件改走官方代理',
        '; the server certificate could not be verified: set the plugin to "relaxed" temporarily, or disable it to use the official proxy') : '';
      throw fail(t('直连 DP+ 服务器失败（' + action + '）：', 'Direct SM-DP+ connection failed (' + action + '): ') + r.error + hint);
      // (the caller shows this message as an error toast)
    }
    var body = null;
    if (r.body) { try { body = JSON.parse(r.body); } catch (e) { body = null; } }
    if (r.http === 204 || (r.http >= 200 && r.http < 300 && !r.body)) return { status: 200, data: {}, msg: 'success' };
    var fes = body && body.header && body.header.functionExecutionStatus;
    if (r.http >= 200 && r.http < 300 && fes && OK_STATUS.test(fes.status)) return { status: 200, data: body, msg: 'success' };
    var sc = (fes && fes.statusCodeData) || {};
    var msg = fes
      ? '[' + (sc.subjectCode || '-') + '/' + (sc.reasonCode || '-') + '] ' + (sc.message || fes.status || '')
      : t('DP+ 服务器返回 HTTP ', 'SM-DP+ answered HTTP ') + r.http + (body ? '' : t('（不是 JSON）', ' (not JSON)'));
    return { status: r.http >= 400 ? r.http : 500, data: body, msg: msg.trim() };
  }

  var STEP = {
    initiateAuthentication: function (h) { return t('直连 ' + h + ' 下载 eSIM（不经过官方代理）', 'Downloading the eSIM directly from ' + h + ' (no proxy)'); },
    getBoundProfilePackage: function (h) { return t('正在从 ' + h + ' 直连下载配置文件…', 'Downloading the profile directly from ' + h + '…'); },
    handleNotification: function (h) { return t('直连发送通知到 ' + h, 'Sending the notification directly to ' + h); }
  };

  function direct(u, init, origInput) {
    var action = u.searchParams.get('action') || '';
    if (init && typeof init.body === 'string') return directWithBody(u, action, init.body);
    // fetch(request) with no second argument: the body lives on the Request object, not on `init`
    // (which is then undefined/{}). The site only ever calls fetch(url, {body: string}) today, but
    // treating the Request-object calling style as "body missing" instead of reading it would
    // silently break the direct-download path if that ever changes.
    if (origInput && typeof origInput === 'object' && typeof origInput.text === 'function' && origInput.bodyUsed === false) {
      return origInput.text().then(function (text) { return directWithBody(u, action, text); });
    }
    return directWithBody(u, action, '');
  }
  function directWithBody(u, action, bodyText) {
    var data = {};
    try { data = JSON.parse(bodyText || '{}'); } catch (e) { return Promise.reject(fail('es9-direct: request body is not JSON')); }
    var host = String(data.smdpAddress || '').trim();
    if (!host) return Promise.reject(fail(t('直连失败：缺少 DP+ 地址', 'Direct connection failed: SM-DP+ address missing')));
    var lax = useRelaxed(action, host);
    if (STEP[action]) toast(STEP[action](host));
    log('接管 ' + action + ' → ' + host + (lax ? '（TLS 宽松）' : ''));
    var t0 = Date.now();
    function endRelaxed() {
      if (!lax || !laxSession) return;
      laxSession = null;
      log('本次下载的 TLS 宽松已结束');
    }
    return App.native.call('es9', [host, action, bodyText, data.protocol || null, lax ? 'relaxed' : 'strict']).then(function (r) {
      var env;
      try { env = envelope(r, action); } catch (e) {
        log(action + ' 失败 ' + (Date.now() - t0) + ' ms：' + e.message);
        show(e.message);
        endRelaxed();
        throw e;
      }
      log(action + ' → status ' + env.status + (env.status === 200 ? '' : ' ' + env.msg) + '，' + (Date.now() - t0) + ' ms');
      if (env.status !== 200) { show(t('DP+ 服务器拒绝：', 'SM-DP+ refused: ') + env.msg); endRelaxed(); }
      else if (action === 'handleNotification' || action === 'cancelSession') endRelaxed();
      return json(env);
    }, function (e) {
      log(action + ' 原生调用失败：' + (e && e.message));
      endRelaxed();
      var err = fail(t('直连失败：', 'Direct connection failed: ') + (e && e.message));
      show(err.message);
      throw err;
    });
  }

  // "relaxed" is consumed when a download STARTS (initiateAuthentication): the stored setting goes back
  // to strict at once, the relaxation lives only in this page's memory for that download (same host,
  // max. 15 min). So a BLE-side failure, a reload, an app kill... can never leave it switched on.
  var laxSession = null;
  var LAX_MS = 15 * 60 * 1000;
  function useRelaxed(action, host) {
    if (action === 'initiateAuthentication') {
      laxSession = null;
      if (!relaxed()) return false;
      App.setSetting(ID, 'tls', 'strict');
      laxSession = { host: host, until: Date.now() + LAX_MS };
      log('TLS 宽松：只用于本次下载（' + host + '），设置已恢复为标准');
      show(t('⚠ 本次下载不校验 ' + host + ' 的证书（宽松），中间人可读到激活码和 EID。设置已恢复为标准，下次下载会正常校验',
        '⚠ This download does not verify ' + host + ' (relaxed): a man in the middle could read the activation code and EID. The setting is back to standard for the next download'));
      return true;
    }
    if (laxSession && laxSession.host === host && Date.now() < laxSession.until) return true;
    laxSession = null;
    return false;
  }

  var origFetch = window.fetch;
  window.fetch = function (input, init) {
    var u = parse(input);
    if (isOwnOrigin(u)) {
      if (EXACT.test(u.pathname)) return direct(u, init || {}, input);
      if (LOGGER.test(u.pathname)) {
        if (blockLogger()) return Promise.reject(loggerBlocked(u.pathname + '?' + (u.searchParams.get('action') || '')));
        log('网站上传安装日志到官方（用户已在插件设置里允许）：' + u.pathname);
        return origFetch.apply(this, arguments);
      }
      if (SUSPICIOUS.test(u.pathname)) {
        log('已阻止未知的 eSIM 接口（避免走官方代理）：' + u.pathname);
        toast(t('eSIM 直连插件不认识这个接口，已阻止发送。请关闭插件后重试，并把蓝牙日志发给开发者',
          'Unknown eSIM endpoint blocked by the direct-download plugin. Disable the plugin to use the proxy, and send the log to the developer'));
        return Promise.reject(fail(t('已被 eSIM 直连插件阻止：', 'Blocked by the eSIM direct plugin: ') + u.pathname));
      }
    }
    return origFetch.apply(this, arguments);
  };
  // the website uses fetch; an XHR to an eSIM endpoint (future version) is blocked the same way
  var origOpen = XMLHttpRequest.prototype.open, origSend = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function (m, url) {
    var u = parse(url);
    var own = isOwnOrigin(u);
    this.__beeLogger = own && LOGGER.test(u.pathname) && blockLogger() ? u.pathname : null;
    this.__beeBlocked = own && !LOGGER.test(u.pathname) && (EXACT.test(u.pathname) || SUSPICIOUS.test(u.pathname)) ? u.pathname : null;
    return origOpen.apply(this, arguments);
  };
  // navigator.sendBeacon is fire-and-forget (no response, can't be rejected like fetch/XHR): the
  // website doesn't use it for the logger/ES9+ paths today, but block it the same way in case a
  // future version does - sendBeacon returns a boolean, so "blocked" is simply "not sent" (false).
  if (navigator.sendBeacon) {
    var origSendBeacon = navigator.sendBeacon.bind(navigator);
    navigator.sendBeacon = function (url, data) {
      var u = parse(url);
      if (isOwnOrigin(u) && LOGGER.test(u.pathname) && blockLogger()) { loggerBlocked(u.pathname, 'sendBeacon'); return false; }
      if (isOwnOrigin(u) && (EXACT.test(u.pathname) || SUSPICIOUS.test(u.pathname)) && !LOGGER.test(u.pathname)) { log('已阻止 sendBeacon eSIM 请求：' + u.pathname); return false; }
      return origSendBeacon(url, data);
    };
  }
  XMLHttpRequest.prototype.send = function () {
    if (this.__beeLogger) throw loggerBlocked(this.__beeLogger, 'XHR');
    if (this.__beeBlocked) {
      log('已阻止 XHR eSIM 请求：' + this.__beeBlocked);
      toast(t('eSIM 直连插件已阻止一个未知的 eSIM 请求，请关闭插件后重试', 'An unknown eSIM request was blocked by the direct-download plugin'));
      throw fail('Blocked by es9-direct: ' + this.__beeBlocked);
    }
    return origSend.apply(this, arguments);
  };
  App.es9Direct = { envelope: envelope, active: true };
  log('已启用：网页的 ES9+ 请求将直连 SM-DP+ 服务器（证书校验：' + (relaxed() ? '宽松，下一次下载后恢复' : '标准') +
    '；阻止上传安装日志：' + (S().block_logger !== false ? '是' : '否') + '）');
})();
