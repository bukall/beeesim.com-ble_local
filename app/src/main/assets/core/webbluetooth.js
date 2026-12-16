/*
 * BeeSIM 离线 App – 面向 Android WebView 的 Web Bluetooth polyfill。
 * Android System WebView（Chromium）没有实现 navigator.bluetooth，
 * 所以本脚本在原生桥接 `window.BeeBLE`（BleBridge.java）之上重新实现了
 * beeesim.com/ble 用到的 Web Bluetooth API 子集。
 * 依赖 core/bridge.js（window.BeeApp）。
 */
(function () {
  'use strict';
  var App = window.BeeApp;
  if (!App || window.__beeWebBluetooth) return;
  window.__beeWebBluetooth = true;
  var call = App.native.call;
  function domErr(name, msg) {
    try { return new DOMException(msg, name); } catch (e) { var er = new Error(msg); er.name = name; return er; }
  }

  // ---------------------------------------------------------------- UUID 辅助函数
  var BASE = '-0000-1000-8000-00805f9b34fb';
  var NAMES = {
    generic_access: 0x1800, generic_attribute: 0x1801, device_information: 0x180a,
    battery_service: 0x180f, heart_rate: 0x180d, human_interface_device: 0x1812,
    battery_level: 0x2a19, device_name: 0x2a00, client_characteristic_configuration: 0x2902
  };
  function canonical(alias) { return ('00000000' + (alias >>> 0).toString(16)).slice(-8) + BASE; }
  function uuid(u) {
    if (typeof u === 'number') return canonical(u);
    if (typeof u !== 'string') throw new TypeError('Invalid UUID: ' + u);
    var s = u.trim().toLowerCase();
    if (/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(s)) return s;
    if (/^(0x)?[0-9a-f]{4}$/.test(s) || /^(0x)?[0-9a-f]{8}$/.test(s)) return canonical(parseInt(s.replace(/^0x/, ''), 16));
    if (NAMES.hasOwnProperty(s)) return canonical(NAMES[s]);
    throw new TypeError('Invalid Service name: \'' + u + '\'.');
  }
  // Web Bluetooth GATT 黑名单（WebBluetoothCG/registries gatt_blocklist.txt，与 Chrome 相同）
  var BLOCKED = [0x1812, 0x00060000, 0xfffd, 0xfff9, 0xfde2].map(canonical);
  BLOCKED.push('00001530-1212-efde-1523-785feabcd123', 'f000ffc0-0451-4000-b000-000000000000');
  var BLOCKED_CHARS = [0x2a03, 0x2a25].map(canonical);            // "exclude"
  var BLOCKED_CHAR_WRITES = [0x2a02].map(canonical);              // "exclude-writes"

  // ---------------------------------------------------------------- 字节辅助函数
  function toBytes(v) {
    if (v instanceof ArrayBuffer) return new Uint8Array(v);
    if (ArrayBuffer.isView(v)) return new Uint8Array(v.buffer, v.byteOffset, v.byteLength);
    throw new TypeError('Value must be an ArrayBuffer or ArrayBufferView');
  }
  function b64(u8) {
    var s = '';
    for (var i = 0; i < u8.length; i += 0x8000) s += String.fromCharCode.apply(null, u8.subarray(i, i + 0x8000));
    return btoa(s);
  }
  function dv(b) {
    var bin = atob(b || ''), u = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) u[i] = bin.charCodeAt(i);
    return new DataView(u.buffer);
  }
  // 与 Chrome 一样，特征 / server 事件按 特征 -> 服务 -> device -> bluetooth 冒泡；
  // 监听器看到的 event.target 始终是原始对象。
  function parentOf(t) {
    if (t instanceof BluetoothRemoteGATTCharacteristic) return t.service;
    if (t instanceof BluetoothRemoteGATTService) return t.device;
    if (t instanceof BluetoothDevice) return bluetooth;
    return null;
  }
  // （每一层一个 Event，因为这些对象不是 DOM 节点；在任意一层调用 stopPropagation() 会结束冒泡，
  //  stopImmediatePropagation() 还会阻止本层的 on<type> 处理函数。已知限制：原生 dispatchEvent 一次
  //  会调用同一对象上所有 addEventListener 监听器，所以同对象上排在后面的监听器仍会执行——
  //  网站目前每个对象只挂一个监听器。）
  function fire(target, type) {
    var stopped = false;
    for (var cur = target; cur && !stopped; cur = parentOf(cur)) {
      var ev = new Event(type, { bubbles: true, cancelable: false });
      if (cur !== target) { try { Object.defineProperty(ev, 'target', { value: target }); } catch (e) { } }
      var sp = ev.stopPropagation, sip = ev.stopImmediatePropagation, immediate = false;
      ev.stopPropagation = function () { stopped = true; return sp.call(ev); };
      ev.stopImmediatePropagation = function () { stopped = immediate = true; return sip.call(ev); };
      if (typeof cur.dispatchEvent === 'function') cur.dispatchEvent(ev);
      var h = cur['on' + type];
      if (!immediate && typeof h === 'function') { try { h.call(cur, ev); } catch (e) { console.error(e); } }
    }
  }

  // ---------------------------------------------------------------- 类
  var devices = {};      // id -> BluetoothDevice
  var chars = {};        // key -> BluetoothRemoteGATTCharacteristic

  class BluetoothDevice extends EventTarget {
    constructor(id, name) {
      super();
      this.id = id; this.name = name || null;
      this._allowed = {};
      this.gatt = new BluetoothRemoteGATTServer(this);
      this.ongattserverdisconnected = null;
      this.onadvertisementreceived = null;
      this.watchingAdvertisements = false;
    }
  }
  BluetoothDevice.prototype.forget = function () {
    if (this.gatt.connected) this.gatt.disconnect();
    delete devices[this.id];
    return Promise.resolve();
  };
  BluetoothDevice.prototype.watchAdvertisements = function () {
    return Promise.reject(domErr('NotSupportedError', 'watchAdvertisements is not supported.'));
  };

  function BluetoothRemoteGATTServer(device) {
    this.device = device; this.connected = false; this._svc = null; this._connecting = null;
  }
  BluetoothRemoteGATTServer.prototype.connect = function () {
    var self = this;
    if (this.connected) return Promise.resolve(this);
    if (this._connecting) return this._connecting;
    this._connecting = call('connect', [this.device.id]).then(function () {
      self._connecting = null; self.connected = true; self._svc = null; return self;
    }, function (e) { self._connecting = null; throw domErr(e.name || 'NetworkError', e.message); });
    return this._connecting;
  };
  BluetoothRemoteGATTServer.prototype.disconnect = function () {
    var was = this.connected;
    call('disconnect', [this.device.id]).catch(function () {});
    if (was) this._lost();
  };
  BluetoothRemoteGATTServer.prototype._lost = function () {
    if (!this.connected) return;
    this.connected = false; this._svc = null;
    var id = this.device.id;
    Object.keys(chars).forEach(function (k) { if (k.indexOf(id + '|') === 0) delete chars[k]; });
    fire(this.device, 'gattserverdisconnected');
  };
  BluetoothRemoteGATTServer.prototype._services = function () {
    var self = this;
    if (!this.connected) return Promise.reject(domErr('NetworkError', 'GATT Server is disconnected. Cannot retrieve services. (Re)connect first with `device.gatt.connect`.'));
    if (this._svc) return Promise.resolve(this._svc);
    return call('getServices', [this.device.id]).then(function (list) {
      var allowed = self.device._allowed;
      self._svc = list.filter(function (s) {
        return allowed[s.uuid] && BLOCKED.indexOf(s.uuid) < 0;
      }).map(function (s) { return new BluetoothRemoteGATTService(self.device, s); });
      return self._svc;
    });
  };
  BluetoothRemoteGATTServer.prototype.getPrimaryServices = function (service) {
    var want;
    try { want = service === undefined ? null : uuid(service); } catch (e) { return Promise.reject(e); }
    if (want && BLOCKED.indexOf(want) >= 0)
      return Promise.reject(domErr('SecurityError', 'getPrimaryService(s) called with a blocklisted UUID.'));
    if (want && !this.device._allowed[want])
      return Promise.reject(domErr('SecurityError', 'Origin is not allowed to access the service. Tip: Add the service UUID to \'optionalServices\' in requestDevice() options.'));
    return this._services().then(function (all) {
      var r = all.filter(function (s) { return s.isPrimary && (!want || s.uuid === want); });
      if (!r.length) throw domErr('NotFoundError', 'No Services found in device.');
      return r;
    });
  };
  BluetoothRemoteGATTServer.prototype.getPrimaryService = function (service) {
    return this.getPrimaryServices(service).then(function (r) { return r[0]; });
  };

  function BluetoothRemoteGATTService(device, info) {
    this._et = new EventTarget();   // 服务参与事件冒泡（见 fire()）
    this.device = device; this.uuid = info.uuid; this.isPrimary = !!info.isPrimary; this._inst = info.instance; this._chars = null;
  }
  ['addEventListener', 'removeEventListener', 'dispatchEvent'].forEach(function (m) {
    BluetoothRemoteGATTService.prototype[m] = function () { return this._et[m].apply(this._et, arguments); };
  });
  BluetoothRemoteGATTService.prototype._characteristics = function () {
    var self = this;
    if (!this.device.gatt.connected) return Promise.reject(domErr('NetworkError', 'GATT Server is disconnected.'));
    if (this._chars) return Promise.resolve(this._chars);
    return call('getCharacteristics', [this.device.id, this.uuid, this._inst]).then(function (list) {
      self._chars = list.filter(function (c) { return BLOCKED_CHARS.indexOf(c.uuid) < 0; }).map(function (c) {
        var key = self.device.id + '|' + self.uuid + '|' + self._inst + '|' + c.uuid + '|' + c.instance;
        var ch = chars[key] || new BluetoothRemoteGATTCharacteristic(self, c);
        chars[key] = ch;
        return ch;
      });
      return self._chars;
    });
  };
  BluetoothRemoteGATTService.prototype.getCharacteristics = function (characteristic) {
    // 与 Chrome 一样：无效 UUID 返回被拒绝的 promise，而不是同步抛出
    var want;
    try { want = characteristic === undefined ? null : uuid(characteristic); } catch (e) { return Promise.reject(e); }
    if (want && BLOCKED_CHARS.indexOf(want) >= 0)   // Chrome：SecurityError，而不是 NotFoundError
      return Promise.reject(domErr('SecurityError', 'getCharacteristic(s) called with blocklisted UUID.'));
    return this._characteristics().then(function (all) {
      var r = all.filter(function (c) { return !want || c.uuid === want; });
      if (!r.length) throw domErr('NotFoundError', 'No Characteristics matching UUID found in Service.');
      return r;
    });
  };
  BluetoothRemoteGATTService.prototype.getCharacteristic = function (characteristic) {
    return this.getCharacteristics(characteristic).then(function (r) { return r[0]; });
  };
  BluetoothRemoteGATTService.prototype.getIncludedServices = function () {
    return Promise.reject(domErr('NotFoundError', 'No Services found in service.'));
  };
  BluetoothRemoteGATTService.prototype.getIncludedService = BluetoothRemoteGATTService.prototype.getIncludedServices;

  class BluetoothRemoteGATTCharacteristic extends EventTarget {
    constructor(service, info) {
      super();
      this.service = service; this.uuid = info.uuid; this._inst = info.instance;
      this.properties = Object.freeze(info.properties);
      this.value = null; this.oncharacteristicvaluechanged = null;
    }
  }
  var CP = BluetoothRemoteGATTCharacteristic.prototype;
  CP._args = function () { var s = this.service; return [s.device.id, s.uuid, s._inst, this.uuid, this._inst]; };
  CP._check = function () { if (!this.service.device.gatt.connected) throw domErr('NetworkError', 'GATT Server is disconnected. Cannot perform GATT operations. (Re)connect first with `device.gatt.connect`.'); };
  CP.readValue = function () {
    var self = this;
    try { this._check(); } catch (e) { return Promise.reject(e); }
    if (!this.properties.read)
      return Promise.reject(domErr('NotSupportedError', 'GATT operation not permitted.'));
    return call('read', this._args()).then(function (v) {
      self.value = dv(v); fire(self, 'characteristicvaluechanged'); return self.value;
    }, function (e) { throw domErr(e.name || 'NetworkError', e.message); });
  };
  CP._write = function (value, mode) {
    try { this._check(); var bytes = toBytes(value); } catch (e) { return Promise.reject(e); }
    var canWrite = mode === 'response' ? this.properties.write
      : mode === 'noresponse' ? this.properties.writeWithoutResponse
      : this.properties.write || this.properties.writeWithoutResponse;   // 'auto'（已废弃的 writeValue()）
    if (!canWrite) return Promise.reject(domErr('NotSupportedError', 'GATT operation not permitted.'));
    if (bytes.length > 512) return Promise.reject(domErr('InvalidModificationError', 'Value can\'t exceed 512 bytes.'));
    if (BLOCKED_CHAR_WRITES.indexOf(this.uuid) >= 0) return Promise.reject(domErr('SecurityError', 'writeValue() called on blocklisted object.'));
    var self = this, copy = new Uint8Array(bytes);
    return call('write', this._args().concat([b64(copy), mode])).then(function () {
      self.value = new DataView(copy.buffer);
    }, function (e) { throw domErr(e.name || 'NetworkError', e.message); });
  };
  CP.writeValue = function (v) { return this._write(v, 'auto'); };
  CP.writeValueWithResponse = function (v) { return this._write(v, 'response'); };
  CP.writeValueWithoutResponse = function (v) { return this._write(v, 'noresponse'); };
  CP.startNotifications = function () {
    var self = this;
    try { this._check(); } catch (e) { return Promise.reject(e); }
    if (!this.properties.notify && !this.properties.indicate)
      return Promise.reject(domErr('NotSupportedError', 'GATT operation not permitted.'));
    return call('startNotify', this._args()).then(function () { return self; },
      function (e) { throw domErr(e.name || 'NetworkError', e.message); });
  };
  CP.stopNotifications = function () {
    var self = this;
    if (!this.service.device.gatt.connected) return Promise.resolve(this);
    // 这里的真实失败必须像上面的 startNotifications() 一样以拒绝的形式暴露——把它吞掉当成功，
    // 会让调用者以为通知已关闭而实际上没有
    return call('stopNotify', this._args()).then(function () { return self; },
      function (e) { throw domErr(e.name || 'NetworkError', e.message); });
  };
  CP.getDescriptor = CP.getDescriptors = function () {
    return Promise.reject(domErr('NotFoundError', 'No Descriptors found in Characteristic.'));
  };

  // ---------------------------------------------------------------- navigator.bluetooth
  function normalizeOptions(o) {
    o = o || {};
    var out = { acceptAllDevices: !!o.acceptAllDevices, filters: [], optionalServices: [] };
    var hasFilters = !!(o.filters && o.filters.length);
    if (out.acceptAllDevices === hasFilters)   // 两者必须恰好有一个（规范）
      throw new TypeError('Failed to execute \'requestDevice\' on \'Bluetooth\': Either \'filters\' should be present or \'acceptAllDevices\' should be true, but not both.');
    if (o.exclusionFilters !== undefined) {
      // 规范：exclusionFilters 需要 filters 且不能为空（TypeError）；非空的未实现
      if (!hasFilters || !Array.isArray(o.exclusionFilters) || !o.exclusionFilters.length)
        throw new TypeError('Failed to execute \'requestDevice\' on \'Bluetooth\': \'exclusionFilters\' must contain at least one filter and requires \'filters\'.');
      throw domErr('NotSupportedError', 'exclusionFilters are not supported by this app.');
    }
    (o.filters || []).forEach(function (f) {
      // 原生端未实现：直接拒绝，而不是悄悄匹配所有设备
      if (f.manufacturerData || f.serviceData) throw domErr('NotSupportedError', 'manufacturerData / serviceData filters are not supported by this app.');
      if (f.name === undefined && f.namePrefix === undefined && !(f.services && f.services.length))
        throw new TypeError('Failed to execute \'requestDevice\' on \'Bluetooth\': A filter must restrict the devices in some way.');
      var nf = {};
      if (f.name !== undefined) nf.name = String(f.name);
      if (f.namePrefix !== undefined) nf.namePrefix = String(f.namePrefix);
      if (f.services) nf.services = f.services.map(uuid);
      out.filters.push(nf);
    });
    (o.optionalServices || []).forEach(function (s) { out.optionalServices.push(uuid(s)); });
    return out;
  }
  var bluetooth = new EventTarget();
  bluetooth.requestDevice = function (options) {
    var opts;
    try { opts = normalizeOptions(options); } catch (e) { return Promise.reject(e); }
    // ble-chooser 插件会渲染自定义选择框；否则使用原生对话框
    var picker = App.chooser && typeof App.chooser.request === 'function'
      ? App.chooser.request(opts) : call('requestDevice', [opts]);
    return picker.then(function (r) {
      var d = devices[r.id] || (devices[r.id] = new BluetoothDevice(r.id, r.name));
      if (r.name) d.name = r.name;
      opts.optionalServices.forEach(function (s) { d._allowed[s] = true; });
      opts.filters.forEach(function (f) { (f.services || []).forEach(function (s) { d._allowed[s] = true; }); });
      return d;
    }, function (e) { throw domErr(e.name || 'NotFoundError', e.message); });
  };
  bluetooth.getAvailability = function () { return call('availability', []); };
  bluetooth.getDevices = function () {
    // 防御性复制 + 过滤：调用者不能拿到指向内部注册表的活引用（修改返回的数组/元素不能影响
    // `devices`），而且假值/删到一半的条目（forget() 是同步执行的，但将来的改动可能在迭代中途留下空洞）
    // 绝不能作为可用的 BluetoothDevice 交给页面。
    return Promise.resolve(Object.keys(devices).map(function (k) { return devices[k]; }).filter(Boolean));
  };
  bluetooth.onavailabilitychanged = null;
  try {
    Object.defineProperty(navigator, 'bluetooth', { value: bluetooth, configurable: true, enumerable: true });
  } catch (e) {
    // 某些 WebView 版本可能已有不可配置的 navigator.bluetooth（或自带真正的、密封的实现）——
    // 回退到普通赋值能让 polyfill 在那里仍可用，而不是整个 core 脚本因未捕获异常而中止。
    console.error('[BeeApp] navigator.bluetooth defineProperty failed', e);
    try { navigator.bluetooth = bluetooth; } catch (e2) { console.error('[BeeApp] navigator.bluetooth assignment failed too', e2); }
  }
  window.BluetoothDevice = BluetoothDevice;
  window.BluetoothRemoteGATTServer = BluetoothRemoteGATTServer;
  window.BluetoothRemoteGATTService = BluetoothRemoteGATTService;
  window.BluetoothRemoteGATTCharacteristic = BluetoothRemoteGATTCharacteristic;
  window.BluetoothUUID = {
    canonicalUUID: canonical, getService: uuid, getCharacteristic: uuid, getDescriptor: uuid
  };

  // ---------------------------------------------------------------- 原生 -> js 事件
  App.native.on('notify', function (d) {
    var key = d.device + '|' + d.service + '|' + d.serviceInstance + '|' + d.uuid + '|' + d.instance;
    var ch = chars[key];
    if (ch) { ch.value = dv(d.value); fire(ch, 'characteristicvaluechanged'); }
  });
  App.native.on('disconnected', function (d) {
    var dev = devices[d.device];
    if (dev) dev.gatt._lost();
  });
  App.native.on('availability', function (d) {
    var ev = new Event('availabilitychanged'); ev.value = !!d.value;
    bluetooth.dispatchEvent(ev);
    if (typeof bluetooth.onavailabilitychanged === 'function') bluetooth.onavailabilitychanged(ev);
  });
  console.log('[BeeSIM] native Web Bluetooth bridge ready');
})();
