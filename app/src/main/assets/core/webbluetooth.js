/*
 * BeeSIM offline app – Web Bluetooth polyfill for Android WebView.
 * Android System WebView (Chromium) does NOT implement navigator.bluetooth,
 * so this script re-implements the subset of the Web Bluetooth API used by
 * beeesim.com/ble on top of the native bridge `window.BeeBLE` (BleBridge.java).
 * Requires core/bridge.js (window.BeeApp).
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

  // ---------------------------------------------------------------- UUID helpers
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
  // services that Chrome never exposes to web pages (Web Bluetooth GATT blocklist)
  var BLOCKED = [0x1800, 0x1801, 0x1812, 0x00060000, 0xfffd, 0xfde2].map(canonical);
  BLOCKED.push('00001530-1212-efde-1523-785feabcd123', 'f000ffc0-0451-4000-b000-000000000000');

  // ---------------------------------------------------------------- bytes helpers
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
  function fire(target, type) {
    var ev = new Event(type, { bubbles: true });
    target.dispatchEvent(ev);
    var h = target['on' + type];
    if (typeof h === 'function') { try { h.call(target, ev); } catch (e) { console.error(e); } }
  }

  // ---------------------------------------------------------------- classes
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
    var want = service === undefined ? null : uuid(service);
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
    this.device = device; this.uuid = info.uuid; this.isPrimary = !!info.isPrimary; this._inst = info.instance; this._chars = null;
  }
  BluetoothRemoteGATTService.prototype._characteristics = function () {
    var self = this;
    if (!this.device.gatt.connected) return Promise.reject(domErr('NetworkError', 'GATT Server is disconnected.'));
    if (this._chars) return Promise.resolve(this._chars);
    return call('getCharacteristics', [this.device.id, this.uuid, this._inst]).then(function (list) {
      self._chars = list.map(function (c) {
        var key = self.device.id + '|' + self.uuid + '|' + self._inst + '|' + c.uuid + '|' + c.instance;
        var ch = chars[key] || new BluetoothRemoteGATTCharacteristic(self, c);
        chars[key] = ch;
        return ch;
      });
      return self._chars;
    });
  };
  BluetoothRemoteGATTService.prototype.getCharacteristics = function (characteristic) {
    var want = characteristic === undefined ? null : uuid(characteristic);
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
    return call('read', this._args()).then(function (v) {
      self.value = dv(v); fire(self, 'characteristicvaluechanged'); return self.value;
    }, function (e) { throw domErr(e.name || 'NetworkError', e.message); });
  };
  CP._write = function (value, mode) {
    try { this._check(); var bytes = toBytes(value); } catch (e) { return Promise.reject(e); }
    if (bytes.length > 512) return Promise.reject(domErr('InvalidModificationError', 'Value can\'t exceed 512 bytes.'));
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
    return call('stopNotify', this._args()).then(function () { return self; }, function () { return self; });
  };
  CP.getDescriptor = CP.getDescriptors = function () {
    return Promise.reject(domErr('NotFoundError', 'No Descriptors found in Characteristic.'));
  };

  // ---------------------------------------------------------------- navigator.bluetooth
  function normalizeOptions(o) {
    o = o || {};
    var out = { acceptAllDevices: !!o.acceptAllDevices, filters: [], optionalServices: [] };
    if (!out.acceptAllDevices && !(o.filters && o.filters.length))
      throw new TypeError('Failed to execute \'requestDevice\' on \'Bluetooth\': Either \'filters\' should be present or \'acceptAllDevices\' should be true, but not both.');
    (o.filters || []).forEach(function (f) {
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
    // the ble-chooser plugin renders a custom picker; otherwise the native dialog is used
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
    return Promise.resolve(Object.keys(devices).map(function (k) { return devices[k]; }));
  };
  bluetooth.onavailabilitychanged = null;
  Object.defineProperty(navigator, 'bluetooth', { value: bluetooth, configurable: true, enumerable: true });
  window.BluetoothDevice = BluetoothDevice;
  window.BluetoothRemoteGATTServer = BluetoothRemoteGATTServer;
  window.BluetoothRemoteGATTService = BluetoothRemoteGATTService;
  window.BluetoothRemoteGATTCharacteristic = BluetoothRemoteGATTCharacteristic;
  window.BluetoothUUID = {
    canonicalUUID: canonical, getService: uuid, getCharacteristic: uuid, getDescriptor: uuid
  };

  // ---------------------------------------------------------------- native -> js events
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
