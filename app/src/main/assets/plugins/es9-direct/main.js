/* es9-direct 插件 – 网站的 ES9+ 调用（LPA <-> SM-DP+）直接发往 SM-DP+ 服务器，而不经过网站的代理。
   网站代码不做改动：它的请求辅助函数用 /fetch/v2/plugin/esim/rsp/es9plus/execute.do?action=<ES9+ 函数>
   和一个包含 SM-DP+ 地址的 JSON body 调用 window.fetch；本插件自己应答这个 fetch（原生 HTTPS，
   Es9Direct.java），返回代理格式 {status, data, msg} 的响应，所以网站自身的错误处理照常工作。
   默认拒绝（fail closed）：网站的未知 eSIM 接口会被阻止，而不是悄悄走代理。 */
(function () {
  'use strict';
  var App = window.BeeApp;
  if (!App || window.__beeEs9Direct) return;
  window.__beeEs9Direct = true;
  var ID = 'es9-direct';
  var zh = App.zh ? App.zh() : true;
  var EXACT = /\/fetch\/v2\/plugin\/esim\/rsp\/es9plus\/execute\.do$/;
  // 网站的日志上传：每次安装之后（无论成功失败，以及手动点“上传日志”按钮时），它都会把
  // smdpAddress + matchingId（= 激活码）、EID 以及完整的 ES9+ 请求 / 响应日志发到 beeesim.com
  // （utils-*.js uploadLogger -> q('save') -> /v1/main/common/logger.do）。
  // 开启直连下载时，这等于又把同样的数据交给官方服务器：因此阻止。
  var LOGGER = /\/fetch\/v1\/main\/common\/logger\.do$/;
  // 网站其他任何看起来像 eSIM 配置下发或日志上传的请求（将来的版本）：阻止。
  // 在已知接口之后才检查，所以用户“允许上传日志”的选择会被遵从。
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
  // 随 eSIM 日志保存（原生端会检查本插件是否开启）；普通页面日志只作为回退
  function log(m) { App.native.call('esimLog', [m]).catch(function () { App.log('[es9-direct] ' + m); }); }
  // 进度 toast 可以关闭；错误和安全警告始终显示
  function show(m) { App.native.call('toast', [m]).catch(function () { App.toast(m, 3000); }); }
  function toast(m) { if (S().toast !== false) show(m); }
  function relaxed() { return S().tls === 'relaxed'; }

  function parse(input) {
    var raw = typeof input === 'string' ? input : (input && input.url) || String(input);
    try { return new URL(raw, location.href); } catch (e) { return null; }
  }
  // 与 LocalAssetServer.isAppHost() 规则相同：beeesim.com 和 www.beeesim.com 是同一站点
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

  /** 对象里所有字符串（含嵌套对象/数组）原地 HTML 转义，最多 8 层 */
  function escDeep(o, depth) {
    for (var k in o) {
      if (!Object.prototype.hasOwnProperty.call(o, k)) continue;
      if (typeof o[k] === 'string') o[k] = escHtml(o[k]);
      else if (o[k] && typeof o[k] === 'object' && depth < 8) escDeep(o[k], depth + 1);
    }
  }
  function escHtml(s) {
    return String(s).replace(/[&<>"']/g, function (c) { return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]; });
  }

  /** 原生结果 -> 网站 handleReasonCode() 能理解的代理格式 {status, data, msg} */
  function envelope(r, action) {
    if (r.error) {
      var hint = r.tls ? t('；服务器证书校验失败，可在插件设置里临时改为“宽松”，或关闭本插件改走官方代理',
        '; the server certificate could not be verified: set the plugin to "relaxed" temporarily, or disable it to use the official proxy') : '';
      throw fail(t('直连 DP+ 服务器失败（' + action + '）：', 'Direct SM-DP+ connection failed (' + action + '): ') + r.error + hint);
      // （调用方会把这条消息作为错误 toast 显示）
    }
    var body = null;
    if (r.body) { try { body = JSON.parse(r.body); } catch (e) { body = null; } }
    if (r.http === 204 || (r.http >= 200 && r.http < 300 && !r.body)) return { status: 200, data: {}, msg: 'success' };
    var fes = body && body.header && body.header.functionExecutionStatus;
    if (r.http >= 200 && r.http < 300 && fes && OK_STATUS.test(fes.status)) return { status: 200, data: body, msg: 'success' };
    var sc = fes && fes.statusCodeData;
    if (!sc || typeof sc !== 'object') sc = {};   // 异常结构（例如字符串）：拼消息时按空对象处理
    var msg = (fes
      ? '[' + (sc.subjectCode || '-') + '/' + (sc.reasonCode || '-') + '] ' + (sc.message || fes.status || '')
      : t('DP+ 服务器返回 HTTP ', 'SM-DP+ answered HTTP ') + r.http + (body ? '' : t('（不是 JSON）', ' (not JSON)'))).trim();
    // 网页会把 msg 和 statusCodeData 里的文字用 innerHTML 显示（网页自身的问题，见 README「已知问题」）。
    // 直连时这些文字来自 SM-DP+（或宽松 TLS 下的中间人），由本插件交给网页，所以先在这里转义，
    // 防止借错误消息在可信页面里执行脚本。转义的是整个错误响应（结构异常、字段嵌套时也覆盖）；
    // 成功响应在上面已原样返回（网页要把数据原样转给 eUICC），不受影响。
    if (body && typeof body === 'object') escDeep(body, 0);
    else if (typeof body === 'string') body = escHtml(body);   // 响应体本身是一个 JSON 字符串
    var env = { status: r.http >= 400 ? r.http : 500, data: body, msg: escHtml(msg) };
    Object.defineProperty(env, 'plain', { value: msg });   // 原生 toast / 日志用的纯文本，不进 JSON
    return env;
  }

  var STEP = {
    initiateAuthentication: function (h) { return t('直连 ' + h + ' 下载 eSIM（不经过官方代理）', 'Downloading the eSIM directly from ' + h + ' (no proxy)'); },
    getBoundProfilePackage: function (h) { return t('正在从 ' + h + ' 直连下载配置文件…', 'Downloading the profile directly from ' + h + '…'); },
    handleNotification: function (h) { return t('直连发送通知到 ' + h, 'Sending the notification directly to ' + h); }
  };

  function direct(u, init, origInput) {
    var action = u.searchParams.get('action') || '';
    if (init && typeof init.body === 'string') return directWithBody(u, action, init.body);
    // 不带第二个参数的 fetch(request)：body 在 Request 对象上，而不在 `init` 上（此时 `init` 为
    // undefined/{}）。目前网站只会调用 fetch(url, {body: string})，但如果把 Request 对象的调用方式
    // 当作“缺少 body”而不去读取，一旦网站改了写法，直连下载路径就会悄悄失效。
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
    return useRelaxed(action, host).then(function (lax) {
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
        log(action + ' → status ' + env.status + (env.status === 200 ? '' : ' ' + (env.plain || env.msg)) + '，' + (Date.now() - t0) + ' ms');
        if (env.status !== 200) { show(t('DP+ 服务器拒绝：', 'SM-DP+ refused: ') + (env.plain || env.msg)); endRelaxed(); }
        else if (action === 'handleNotification' || action === 'cancelSession') endRelaxed();
        return json(env);
      }, function (e) {
        log(action + ' 原生调用失败：' + (e && e.message));
        endRelaxed();
        var err = fail(t('直连失败：', 'Direct connection failed: ') + (e && e.message));
        show(err.message);
        throw err;
      });
    });
  }

  // “宽松”在一次下载开始时（initiateAuthentication）即被消耗：保存的设置立刻恢复为严格，
  // 宽松状态只存在于本页内存中、只用于这次下载（同一 host，最长 15 分钟）。
  // 所以蓝牙侧失败、页面重载、App 被杀……都不可能让它一直处于开启状态。
  var laxSession = null;
  var LAX_MS = 15 * 60 * 1000;
  /** 返回 Promise<boolean>：宽松模式只在设置真的已恢复为 strict 之后才生效 */
  function useRelaxed(action, host) {
    if (action === 'initiateAuthentication') {
      laxSession = null;
      if (!relaxed()) return Promise.resolve(false);
      return App.setSetting(ID, 'tls', 'strict').then(function () {
        laxSession = { host: host, until: Date.now() + LAX_MS };
        log('TLS 宽松：只用于本次下载（' + host + '），设置已恢复为标准');
        show(t('⚠ 本次下载不校验 ' + host + ' 的证书（宽松），中间人可读到激活码和 EID。设置已恢复为标准，下次下载会正常校验',
          '⚠ This download does not verify ' + host + ' (relaxed): a man in the middle could read the activation code and EID. The setting is back to standard for the next download'));
        return true;
      }, function () {
        // 设置没能落盘：不能继续宣称“下次下载会正常校验”，取消本次下载
        show(t('⚠ 无法把证书校验设置恢复为标准，已取消本次下载', '⚠ Could not restore certificate verification to standard; the download was cancelled'));
        throw fail(t('设置保存失败：无法把证书校验恢复为标准，已取消下载', 'Could not save the setting: certificate verification could not be restored, download cancelled'));
      });
    }
    if (laxSession && laxSession.host === host && Date.now() < laxSession.until) return Promise.resolve(true);
    laxSession = null;
    return Promise.resolve(false);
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
  // 网站使用 fetch；发往 eSIM 接口的 XHR（将来的版本）也以同样方式阻止
  var origOpen = XMLHttpRequest.prototype.open, origSend = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function (m, url) {
    var u = parse(url);
    var own = isOwnOrigin(u);
    this.__beeLogger = own && LOGGER.test(u.pathname) && blockLogger() ? u.pathname : null;
    this.__beeBlocked = own && !LOGGER.test(u.pathname) && (EXACT.test(u.pathname) || SUSPICIOUS.test(u.pathname)) ? u.pathname : null;
    return origOpen.apply(this, arguments);
  };
  // navigator.sendBeacon 是发出即不管的（没有响应，不能像 fetch/XHR 那样拒绝）：网站目前没有把它
  // 用于 logger/ES9+ 路径，但为防将来的版本使用，同样阻止——sendBeacon 返回布尔值，
  // 所以“阻止”就是“未发送”（false）。
  if (navigator.sendBeacon) {
    var origSendBeacon = navigator.sendBeacon.bind(navigator);
    navigator.sendBeacon = function (url, data) {
      var u = parse(url);
      if (isOwnOrigin(u) && LOGGER.test(u.pathname) && blockLogger()) { loggerBlocked(u.pathname, 'sendBeacon'); return false; }
      if (isOwnOrigin(u) && (EXACT.test(u.pathname) || SUSPICIOUS.test(u.pathname)) && !LOGGER.test(u.pathname)) { log('已阻止 sendBeacon eSIM 请求：' + u.pathname); return false; }
      return origSendBeacon(url, data);
    };
  }
  // 被阻止的 XHR 不能同步 throw（调用方的 onerror / onloadend 等异步错误链路会断掉）：
  // 像真实的网络错误一样，异步以 readyState=4 / status=0 派发 error 与 loadend
  function failXhrAsync(xhr) {
    setTimeout(function () {
      try { Object.defineProperty(xhr, 'readyState', { value: 4, configurable: true }); } catch (e) { }
      try { Object.defineProperty(xhr, 'status', { value: 0, configurable: true }); } catch (e) { }
      try { Object.defineProperty(xhr, 'responseText', { value: '', configurable: true }); } catch (e) { }
      function ev(type) {
        try { return new ProgressEvent(type); } catch (e) { try { return new Event(type); } catch (e2) { return null; } }
      }
      try { xhr.dispatchEvent(ev('error')); } catch (e) { }
      try { xhr.dispatchEvent(ev('loadend')); } catch (e) { }
    }, 0);
  }
  XMLHttpRequest.prototype.send = function () {
    if (this.__beeLogger || this.__beeBlocked) {
      if (this.__beeLogger) loggerBlocked(this.__beeLogger, 'XHR');
      else {
        log('已阻止 XHR eSIM 请求：' + this.__beeBlocked);
        toast(t('eSIM 直连插件已阻止一个未知的 eSIM 请求，请关闭插件后重试', 'An unknown eSIM request was blocked by the direct-download plugin'));
      }
      failXhrAsync(this);
      return;
    }
    return origSend.apply(this, arguments);
  };
  App.es9Direct = { envelope: envelope, active: true };
  log('已启用：网页的 ES9+ 请求将直连 SM-DP+ 服务器（证书校验：' + (relaxed() ? '宽松，下一次下载后恢复' : '标准') +
    '；阻止上传安装日志：' + (S().block_logger !== false ? '是' : '否') + '）');
})();
