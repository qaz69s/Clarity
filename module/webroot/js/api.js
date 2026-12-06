/* api.js — bridge to module scripts via KernelSU/APatch WebUI JS API (ksu.exec).
   All scripts provide machine-readable (--json) output. Local-only, offline. */
(function (w) {
  'use strict';

  var MOD = '/data/adb/modules/mihomo-tun';
  var SCRIPTS = MOD + '/scripts';

  // KernelSU/APatch native bridge: ksu.exec(cmd, optionsJSON, callbackName)
  // callbackName MUST be the NAME of a global function (string), called as
  // window[name](errno, stdout, stderr). Wrap into a Promise with a timeout.
  var seq = 0;
  function execRaw(cmd, timeoutMs) {
    return new Promise(function (resolve, reject) {
      if (!(w.ksu && typeof w.ksu.exec === 'function')) return reject(new Error('NO_KSU_API'));
      var name = '__ksu_cb_' + Date.now() + '_' + (seq++);
      var done = false;
      var t = setTimeout(function () {
        if (done) return; done = true; delete w[name];
        reject(new Error('TIMEOUT'));
      }, timeoutMs || 20000);
      w[name] = function (errno, stdout, stderr) {
        if (done) return; done = true; clearTimeout(t); delete w[name];
        resolve({ errno: errno, stdout: stdout || '', stderr: stderr || '' });
      };
      try {
        w.ksu.exec(cmd, '{}', name);
      } catch (e) {
        done = true; clearTimeout(t); delete w[name]; reject(e);
      }
    });
  }

  // plain `sh` (busybox may not be on PATH inside the WebUI process)
  function sh(cmd) { return 'sh ' + cmd; }
  // POSIX single-quote an argument: SSIDs / URLs may contain $ ` " \ spaces
  function q(v) { return "'" + String(v == null ? '' : v).replace(/'/g, "'\\''") + "'"; }

  // Clarity App: controller requests go through a same-origin native proxy (/__ctl/host:port/...)
  // so the WebView never hits CORS / mixed-content / private-network blocks.
  var NATIVE_CTL = !!(w.ksu && typeof w.ksu.moduleInfo === 'function' && location.host === 'appassets.androidplatform.net');
  function ctlBase(hostport) { return NATIVE_CTL ? location.origin + '/__ctl/' + hostport : 'http://' + hostport; }

  function parseJSON(stdout) {
    if (!stdout) return null;
    var s = stdout.trim();
    // tolerate trailing text; take first {...} or [...] block
    var m = s.match(/[\[{][\s\S]*[\]}]/);
    if (!m) return null;
    try { return JSON.parse(m[0]); } catch (e) { return null; }
  }

  // --- throttle: at most 2 scripts at once; identical read calls share one run ---
  var rawExec = execRaw, running = 0, queue = [], inflight = {}, cache = {};
  function pump() {
    while (running < 4 && queue.length) {
      var j = queue.shift(); running++;
      rawExec(j.cmd, j.t).then(j.res, j.rej).then(function () { running--; pump(); }, function () { running--; pump(); });
    }
  }
  function qexec(cmd, t, prio) {
    return new Promise(function (res, rej) {
      var j = { cmd: cmd, t: t, res: res, rej: rej };
      if (prio) queue.unshift(j); else queue.push(j);
      pump();
    });
  }
  // read-only call: dedupe concurrent identical commands + cache for ttl ms
  var stale = {};   // last value per command, kept across writes
  // 冷启动（App 被系统回收后重开）时先用上次的结果秒开页面，后台再刷新
  try { stale = JSON.parse(localStorage.getItem('clarity.stale') || '{}') || {}; } catch (e) { stale = {}; }
  var staleT = null;
  function persistStale() {
    if (staleT) return;
    staleT = setTimeout(function () {
      staleT = null;
      try {
        var o = {}, n = 0;
        Object.keys(stale).forEach(function (k) {
          var v = stale[k]; var len = v && v.stdout ? v.stdout.length : 0;
          if (len < 120000 && n + len < 600000 && !/\btail\b|logcat|\.log\b/.test(k)) { o[k] = v; n += len; }
        });
        localStorage.setItem('clarity.stale', JSON.stringify(o));
      } catch (e) {}
    }, 800);
  }
  var gen = 0;       // bumped on every write: results started before a write are discarded
  function fetchRead(cmd, t) {
    if (inflight[cmd]) return inflight[cmd];
    var g = gen;
    var p = qexec(cmd, t).then(function (v) {
      delete inflight[cmd];
      if (g === gen) { stale[cmd] = v; cache[cmd] = { at: Date.now(), v: v }; persistStale(); }
      return v;
    }, function (e) { delete inflight[cmd]; throw e; });
    inflight[cmd] = p; return p;
  }
  // fresh=true bypasses cache/stale (used right after start/stop so the UI never shows the old state)
  function rexec(cmd, ttl, t, fresh) {
    var c = cache[cmd];
    if (!fresh && c && Date.now() - c.at < ttl) return Promise.resolve(c.v);
    if (!fresh && stale[cmd]) {
      // serve last known value immediately, refresh in background
      fetchRead(cmd, t).catch(function () {});
      return Promise.resolve(stale[cmd]);
    }
    return fetchRead(cmd, t);
  }
  // writes: high priority, invalidate cache AND stale values (otherwise the next
  // status read after stop/start returned the pre-write state)
  // stale values are kept so pages still paint instantly after a write; callers
  // that must not show the pre-write state pass fresh=true (status after start/stop)
  var exec = function (cmd, t) { cache = {}; inflight = {}; gen++; return qexec(cmd, t, true); };
  // long writes (restart / mode switch) run outside the 2-slot queue so page reads never wait behind them
  var execLong = function (cmd, t) { cache = {}; inflight = {}; gen++; return execRaw(cmd, t); };
  // uncached reads (logs, editor) — must not wipe the status cache
  var rx = function (cmd, t) { return qexec(cmd, t, true); };

  var api = {
    available: function () { return !!(w.ksu && w.ksu.exec); },

    status: function (fresh) {
      return rexec(sh(SCRIPTS + '/core.sh status --json'), 1500, 20000, fresh).then(function (o) {
        var s = parseJSON(o.stdout) || { running: false, state: 'unknown', config_valid: false };
        api.statusCache = s;
        try { localStorage.setItem('clarity.status', JSON.stringify(s)); } catch (e) {}
        return s;
      });
    },
    start: function () { return exec(sh(SCRIPTS + '/core.sh start --manual'), 90000); },
    stop: function () { return exec(sh(SCRIPTS + '/core.sh stop'), 30000); },
    restart: function () { return exec(sh(SCRIPTS + '/core.sh restart'), 90000); },

    // live=true: read SSID even when smart is off (smart page needs the current Wi-Fi)
    smartStatus: function (live, fresh) {
      return rexec(sh(SCRIPTS + '/smart.sh status --json' + (live ? ' --live' : '')), 4000, 20000, fresh).then(function (o) {
        return parseJSON(o.stdout) || {};
      });
    },
    smartSet: function (kvObj) {
      var parts = Object.keys(kvObj).map(function (k) { return q(k + '=' + kvObj[k]); });
      return exec(sh(SCRIPTS + '/smart.sh set ' + parts.join(' ')), 60000).then(function (o) {
        if (o.errno) throw new Error(o.stderr || ('errno ' + o.errno));
        return parseJSON(o.stdout) || { status: 'ok' };
      });
    },
    ssidList: function () {
      return rx(sh(SCRIPTS + '/smart.sh ssid list --json')).then(function (o) {
        return parseJSON(o.stdout) || [];
      });
    },
    ssidAdd: function (name) {
      var arg = name ? q(name) + ' ' : '';
      return exec(sh(SCRIPTS + '/smart.sh ssid add ' + arg + '--json')).then(function (o) { return parseJSON(o.stdout); });
    },
    ssidRemove: function (name) {
      return exec(sh(SCRIPTS + '/smart.sh ssid remove ' + q(name) + ' --json')).then(function (o) { return parseJSON(o.stdout); });
    },

    logTail: function (since, level) {
      // (not cached: incremental)
      var c = SCRIPTS + '/log.sh tail --since ' + (since || 0) + ' --level ' + (level || 'all') + ' --json';
      return rx(sh(c)).then(function (o) { return parseJSON(o.stdout) || { offset: since || 0, lines: [] }; });
    },
    logClear: function () { return exec(sh(SCRIPTS + '/log.sh clear --json')); },

    diagExport: function () {
      return exec(sh(SCRIPTS + '/diag.sh --export')).then(function (o) { return parseJSON(o.stdout) || {}; });
    },

    configRead: function () {
      return rx(sh(SCRIPTS + '/config.sh read'), 30000).then(function (o) { return o.stdout || ''; });
    },
    // v1.7.3: one exec stages the file in webroot, then fetch() reads it natively.
    // Falls back to cat through ksu.exec when the WebUI cannot fetch it.
    // -> {text, md5}
    configLoad: function (path) {
      var arg = path ? ' ' + q(path) : '';
      return rx(sh(SCRIPTS + '/config.sh stage' + arg), 15000).then(function (o) {
        var m = parseJSON(o.stdout) || {};
        var viaExec = function () {
          return rx(path ? ('cat ' + q(path)) : sh(SCRIPTS + '/config.sh read'), 60000).then(function (r) { return { text: r.stdout || '', md5: m.md5 || '' }; });
        };
        if (!m.web || typeof fetch !== 'function') return viaExec();
        var ctl = w.AbortController ? new AbortController() : null;
        var t = setTimeout(function () { if (ctl) ctl.abort(); }, 5000);
        return fetch(m.web + '?t=' + Date.now(), { cache: 'no-store', signal: ctl ? ctl.signal : undefined }).then(function (r) {
          clearTimeout(t);
          if (!r.ok) throw new Error('HTTP ' + r.status);
          return r.text();
        }).then(function (txt) {
          // sanity: size must match, otherwise use the slow path
          if (m.size && new Blob([txt]).size !== m.size) throw new Error('size mismatch');
          return { text: txt, md5: m.md5 || '' };
        }).catch(function () { clearTimeout(t); return viaExec(); })
          .then(function (res) { rx(sh(SCRIPTS + '/config.sh unstage'), 8000).catch(function () {}); return res; });
      });
    },
    configMd5: function () {
      return rx(sh(SCRIPTS + '/config.sh md5')).then(function (o) { return (o.stdout || '').trim(); });
    },
    configSave: function (content, expectMd5) {
      // 1) base64-encode in JS, 2) append chunks to a temp file, 3) decode to a plain file, 4) save --file
      var b64 = w.btoa(unescape(encodeURIComponent(content)));
      var dir = '/data/adb/mihomo-tun/run';
      var tmp = dir + '/edit.b64', out = dir + '/edit.yaml';
      var chunks = [];
      // ~96 KB per call (single argv string limit is 128 KB): a 1 MB config is ~14 calls instead of ~55
      for (var i = 0; i < b64.length; i += 98000) chunks.push(b64.slice(i, i + 98000));
      var p = exec('mkdir -p ' + dir + ' && : > ' + tmp);
      chunks.forEach(function (c) {
        p = p.then(function (o) {
          if (o && o.errno) throw new Error('写入临时文件失败: ' + (o.stderr || o.errno));
          return exec("echo '" + c + "' >> " + tmp);
        });
      });
      return p.then(function () {
        // decoder fallbacks: base64 / toybox base64 / busybox base64 / openssl
        var dec = '(base64 -d ' + tmp + ' || toybox base64 -d ' + tmp + ' || busybox base64 -d ' + tmp + ' || /data/adb/ksu/bin/busybox base64 -d ' + tmp + ' || /data/adb/magisk/busybox base64 -d ' + tmp + ') > ' + out + ' 2>/dev/null';
        return exec(dec + '; rm -f ' + tmp + '; [ -s ' + out + ' ] && echo DECODED_OK || echo DECODE_FAIL', 30000);
      }).then(function (o) {
        if ((o.stdout || '').indexOf('DECODED_OK') < 0) {
          return { status: 'error', message: '手机上没有可用的 base64 解码命令，无法传输配置内容' };
        }
        return exec('sh ' + SCRIPTS + '/config.sh save --file ' + out + (expectMd5 ? ' --expect-md5 ' + expectMd5 : ''), 120000)
          .then(function (r) {
            return parseJSON(r.stdout) || { status: 'error', error: (r.stderr || r.stdout || '无输出').slice(-800) };
          });
      });
    },
    configFetch: function (url) {
      return exec(sh(SCRIPTS + '/config.sh fetch ' + q(url)), 100000).then(function (o) {
        return parseJSON(o.stdout) || { status: 'error', message: (o.stderr || '无输出').slice(-300) };
      });
    },
    configReadFile: function (path) {
      return api.configLoad(path).then(function (r) { return r.text; });
    },
    configBackups: function () {
      return rx(sh(SCRIPTS + '/config.sh backups --json')).then(function (o) { return parseJSON(o.stdout) || []; });
    },
    configRestore: function (id) {
      return exec(sh(SCRIPTS + '/config.sh restore ' + q(id) + ' --json'), 120000).then(function (o) { return parseJSON(o.stdout); });
    },

    panelOpen: function () {
      return rx(sh(SCRIPTS + '/panel.sh open --json')).then(function (o) { return parseJSON(o.stdout); });
    },
    panelUpdate: function () {
      return exec(sh(SCRIPTS + '/panel.sh update --json')).then(function (o) { return parseJSON(o.stdout); });
    },

    coreInfo: function () {
      return rexec(sh(SCRIPTS + '/update.sh info --json'), 5000).then(function (o) { return parseJSON(o.stdout) || { installed: false }; });
    },
    updateCore: function () {
      return exec(sh(SCRIPTS + '/update.sh core --json'), 180000).then(function (o) { return parseJSON(o.stdout); });
    },
    updateGeodata: function () {
      return exec(sh(SCRIPTS + '/update.sh geodata --json'), 180000).then(function (o) { return parseJSON(o.stdout); });
    },

    // ---- mode page: one round-trip per load / action (v1.7.2) ----
    modeCache: null,
    uiMode: function () {
      return rx(sh(SCRIPTS + '/ui.sh mode'), 20000).then(function (o) {
        var d = parseJSON(o.stdout); if (d) { api.modeCache = d; try { localStorage.setItem('clarity.mode', JSON.stringify(d)); } catch (e) {} }
        return d || api.modeCache || {};
      });
    },
    uiSet: function (kvObj, applyHow) {
      var parts = Object.keys(kvObj).map(function (k) { return q(k + '=' + kvObj[k]); });
      return execLong(sh(SCRIPTS + '/ui.sh set ' + parts.join(' ') + (applyHow ? ' --apply ' + applyHow : '')), 90000).then(function (o) {
        var d = parseJSON(o.stdout); if (d) api.modeCache = d; return d || {};
      });
    },
    uiSwitch: function (mode) {
      return execLong(sh(SCRIPTS + '/ui.sh switch ' + q(mode)), 90000).then(function (o) {
        var d = parseJSON(o.stdout); if (d) api.modeCache = d; return d || {};
      });
    },

    // ---- proxy mode (v1.7.0) ----
    proxyCheck: function () {
      return rx(sh(SCRIPTS + '/proxy.sh check --json'), 20000).then(function (o) { return parseJSON(o.stdout) || { ok: false, message: '无法读取模式检查结果' }; });
    },
    proxyStatus: function () {
      return rexec(sh(SCRIPTS + '/proxy.sh status --json'), 3000).then(function (o) { return parseJSON(o.stdout) || {}; });
    },
    proxyReload: function () {
      return exec(sh(SCRIPTS + '/proxy.sh reload --json'), 60000).then(function (o) { return parseJSON(o.stdout) || { status: 'ok' }; });
    },
    selfTest: function () {
      return rx(sh(SCRIPTS + '/selftest.sh'), 20000).then(function (o) { return parseJSON(o.stdout) || []; });
    },
    overrideDiff: function () {
      return rx(sh(SCRIPTS + '/override.sh diff'), 15000).then(function (o) { return o.stdout || ''; });
    },
    appsList: function () {
      return rx(sh(SCRIPTS + '/proxy.sh apps list --json'), 30000).then(function (o) { return parseJSON(o.stdout) || []; });
    },
    appsSave: function (pkgs) {
      return exec(sh(SCRIPTS + '/proxy.sh apps save ' + pkgs.map(q).join(' ') + ' --json'), 30000).then(function (o) { return parseJSON(o.stdout) || {}; });
    },
    // traffic totals: direct fetch to the controller, shell fallback (curl / busybox wget)
    traffic: function (st) {
      var useShell = function () {
        return rx(sh(SCRIPTS + '/core.sh traffic'), 6000).then(function (o) { return parseJSON(o.stdout) || {}; });
      };
      if (!st || !st.controller || api._noFetch) return useShell();
      var url = ctlBase(String(st.controller).replace(/^0\.0\.0\.0/, '127.0.0.1').replace(/^\[::\]/, '127.0.0.1').replace(/^:/, '127.0.0.1:')) + '/connections';
      var hdr = st.secret ? { Authorization: 'Bearer ' + st.secret } : {};
      var ctl = w.AbortController ? new AbortController() : null;
      var t = setTimeout(function () { if (ctl) ctl.abort(); }, 2500);
      return fetch(url, { headers: hdr, signal: ctl ? ctl.signal : undefined, cache: 'no-store' }).then(function (r) {
        clearTimeout(t);
        if (!r.ok) throw new Error('HTTP ' + r.status);
        return r.json();
      }).then(function (j) {
        return { down: j.downloadTotal || 0, up: j.uploadTotal || 0, conns: (j.connections || []).length };
      }).catch(function () { clearTimeout(t); api._noFetch = true; return useShell(); });
    },

    // ---- core controller, Clash REST API (v1.8.0: 节点 / 连接 / 订阅) ----
    // fetch() straight to the controller (127.0.0.1 counts as a secure origin, so the
    // https WebUI may call it); ctl.sh through ksu.exec is the fallback.
    ctl: null,
    ctlInfo: function (fresh) {
      if (api.ctl && !fresh) return Promise.resolve(api.ctl);
      // 冷启动：先用上次保存的控制器地址，不等状态脚本
      if (!fresh && !api._ctlRestored) {
        api._ctlRestored = true;
        try {
          var sv = JSON.parse(localStorage.getItem('clarity.ctl') || 'null');
          if (sv && sv.raw) {
            api.ctl = { base: ctlBase(sv.raw), raw: sv.raw, secret: sv.secret || '', running: true };
            setTimeout(function () { api.ctlInfo(true).catch(function () {}); }, 0);
            return Promise.resolve(api.ctl);
          }
        } catch (e) {}
      }
      return api.status(fresh).then(function (s) {
        if (!s || !s.controller) throw new Error('未配置 external-controller');
        var a = String(s.controller).replace(/^0\.0\.0\.0/, '127.0.0.1').replace(/^\[::\]/, '127.0.0.1').replace(/^:/, '127.0.0.1:');
        api.ctl = { base: ctlBase(a), raw: a, secret: s.secret || '', running: !!s.running };
        try { localStorage.setItem('clarity.ctl', JSON.stringify({ raw: a, secret: s.secret || '' })); } catch (e) {}
        return api.ctl;
      });
    },
    // transport: 'fetch' (WebView talks to the controller) or 'shell' (ctl.sh via ksu.exec).
    // Decided once by a 2.5 s probe instead of letting every poll wait for a timeout;
    // in shell mode the probe is retried every 60 s. Identical GETs share one request.
    ctlMode: (function () { try { return localStorage.getItem('clarity.ctlMode') === 'fetch' ? 'fetch' : null; } catch (e) { return null; } })(),
    _mcInflight: {},
    ctlProbe: function () {
      if (api._probeP) return api._probeP;
      api._probeP = api.ctlInfo().then(function (c) {
        if (typeof fetch !== 'function') return 'shell';
        var ctl = w.AbortController ? new AbortController() : null;
        var t = setTimeout(function () { if (ctl) ctl.abort(); }, 2500);
        var hdr = c.secret ? { Authorization: 'Bearer ' + c.secret } : {};
        return fetch(c.base + '/version', { headers: hdr, cache: 'no-store', signal: ctl ? ctl.signal : undefined })
          .then(function (r) { clearTimeout(t); return r.status === 401 ? 'fetch' : (r.ok ? 'fetch' : 'shell'); },
                function () { clearTimeout(t); return 'shell'; });
      }).then(function (m) {
        api.ctlMode = m;
        try { localStorage.setItem('clarity.ctlMode', m); } catch (e) {}
        if (m === 'shell') setTimeout(function () { api._probeP = null; }, 60000);
        return m;
      }, function (e) { api._probeP = null; throw e; });
      return api._probeP;
    },
    mc: function (method, path, body, tmo) {
      method = method || 'GET';
      var key = method === 'GET' ? path : null;
      if (key && api._mcInflight[key]) return api._mcInflight[key];
      var viaShell = function () {
        var c = (api.ctl ? 'CTL_ADDR=' + q(api.ctl.raw || api.ctl.base.replace(/^https?:\/\//, '')) + ' CTL_SECRET=' + q(api.ctl.secret || '') + ' ' : '') + sh(SCRIPTS + '/ctl.sh ' + method + ' ' + q(path) + (body != null ? ' ' + q(JSON.stringify(body)) : ''));
        return (method === 'GET' ? rx(c, tmo || 15000) : exec(c, tmo || 30000)).then(function (o) {
          var out = (o.stdout || '').trim();
          var j = out ? parseJSON(out) : {};
          if (o.errno) throw new Error((j && j.message) || out.slice(0, 120) || ('控制器请求失败（' + o.errno + '）'));
          if (j == null) throw new Error(out.slice(0, 120));
          return j;
        });
      };
      var viaFetch = function (c) {
        var ctl = w.AbortController ? new AbortController() : null;
        var t = setTimeout(function () { if (ctl) ctl.abort(); }, tmo || 8000);
        var hdr = {};
        if (c.secret) hdr.Authorization = 'Bearer ' + c.secret;
        if (body != null) hdr['Content-Type'] = 'application/json';
        if (body != null && NATIVE_CTL) hdr['X-Clarity-Body'] = encodeURIComponent(JSON.stringify(body));
        return fetch(c.base + path, { method: method, headers: hdr, body: body != null ? JSON.stringify(body) : undefined, cache: 'no-store', signal: ctl ? ctl.signal : undefined })
          .then(function (r) {
            clearTimeout(t);
            return r.text().then(function (txt) {
              var j = null; try { j = txt ? JSON.parse(txt) : {}; } catch (e) { j = { message: txt }; }
              if (!r.ok) { var er = new Error((j && j.message) || ('HTTP ' + r.status)); er.http = r.status; throw er; }
              return j;
            });
          }, function (e) {
            clearTimeout(t);
            if (e && e.name === 'AbortError') throw new Error('请求超时');
            // transport broke: fall back to the shell for this and later calls
            api.ctlMode = 'shell'; api._probeP = null;
            setTimeout(function () { api._probeP = null; }, 60000);
            return viaShell();
          });
      };
      if (api.ctlMode === 'shell' && !api._probeP) api.ctlProbe().catch(function () {});
      var p = api.ctlInfo().then(function (c) {
        return (api.ctlMode ? Promise.resolve(api.ctlMode) : api.ctlProbe()).then(function (m) {
          return m === 'fetch' ? viaFetch(c) : viaShell();
        });
      });
      if (key) {
        api._mcInflight[key] = p;
        var clr = function () { delete api._mcInflight[key]; };
        p.then(clr, clr);
      }
      return p;
    },
    // poll interval for live views: shell transport costs one su call per request
    pollMs: function (fast) { return api.ctlMode === 'shell' ? Math.max(fast * 2, 3000) : fast; },
    TEST_URL: 'https://www.gstatic.com/generate_204',
    // ---- v2.1 缓存：节点 / 配置 / 订阅的上一次结果，内存 + localStorage，界面先画缓存再刷新 ----
    _cache: {},
    cached: function (k) {
      if (api._cache[k]) return api._cache[k];
      try { var v = JSON.parse(localStorage.getItem('clarity.c.' + k) || 'null'); if (v) api._cache[k] = v; return v; } catch (e) { return null; }
    },
    _keep: function (k, p, slim) {
      return p.then(function (j) {
        if (j && typeof j === 'object') {
          api._cache[k] = j;
          clearTimeout(api['_ct' + k]);
          api['_ct' + k] = setTimeout(function () {
            try { localStorage.setItem('clarity.c.' + k, JSON.stringify(slim ? slim(j) : j)); } catch (e) {}
          }, 400);
        }
        return j;
      });
    },
    proxies: function () {
      // 存盘只留每个节点最后一条测速记录，体积小、解析快
      return api._keep('proxies', api.mc('GET', '/proxies'), function (j) {
        var o = {}, P = (j && j.proxies) || {};
        Object.keys(P).forEach(function (n) {
          var x = P[n], c = {}; for (var k in x) if (k !== 'history' && k !== 'extra') c[k] = x[k];
          if (x.history && x.history.length) c.history = [x.history[x.history.length - 1]];
          if (x.extra) { c.extra = {}; Object.keys(x.extra).forEach(function (u) { var hi = x.extra[u] && x.extra[u].history; c.extra[u] = { history: hi && hi.length ? [hi[hi.length - 1]] : [] }; }); }
          o[n] = c;
        });
        return { proxies: o };
      });
    },
    selectProxy: function (group, name) { return api.mc('PUT', '/proxies/' + encodeURIComponent(group), { name: name }); },
    groupDelay: function (group, url) {
      return api.mc('GET', '/group/' + encodeURIComponent(group) + '/delay?url=' + encodeURIComponent(url || api.TEST_URL) + '&timeout=5000', null, 30000);
    },
    proxyDelay: function (name, url) {
      return api.mc('GET', '/proxies/' + encodeURIComponent(name) + '/delay?url=' + encodeURIComponent(url || api.TEST_URL) + '&timeout=5000', null, 12000);
    },
    // /memory is a stream ({"inuse":..,"oslimit":..} per second): read the first value and stop.
    // Only over fetch; the shell path would block on the stream.
    memory: function () {
      return api.ctlInfo().then(function (c) {
        return (api.ctlMode ? Promise.resolve(api.ctlMode) : api.ctlProbe()).then(function (m) {
          if (m !== 'fetch' || !w.AbortController) return null;
          var ctl = new AbortController(), t = setTimeout(function () { ctl.abort(); }, 2500);
          var hdr = c.secret ? { Authorization: 'Bearer ' + c.secret } : {};
          return fetch(c.base + '/memory', { headers: hdr, cache: 'no-store', signal: ctl.signal }).then(function (r) {
            if (!r.ok || !r.body || !r.body.getReader) { clearTimeout(t); ctl.abort(); return null; }
            var rd = r.body.getReader(), buf = '', dec = new TextDecoder();
            var pump = function () {
              return rd.read().then(function (x) {
                if (x.done) return null;
                buf += dec.decode(x.value, { stream: true });
                var lines = buf.split('\n');
                for (var i = 0; i < lines.length; i++) {
                  var j = null; try { j = JSON.parse(lines[i]); } catch (e) {}
                  if (j && j.inuse > 0) return j.inuse;   // the first sample may be 0
                }
                return pump();
              });
            };
            return pump().then(function (v) { clearTimeout(t); try { ctl.abort(); } catch (e) {} return v; });
          }).catch(function () { clearTimeout(t); return null; });
        });
      }).catch(function () { return null; });
    },
    // proxy-group icon via the module (curl / busybox wget) when the WebView can't load it
    iconData: function (url) {
      return exec(sh(SCRIPTS + '/icon.sh ' + q(url)), 15000).then(function (o) {
        var b = (o.stdout || '').replace(/\s+/g, '');
        if (o.errno || b.length < 16) throw new Error('icon');
        var mime = /^iVBOR/.test(b) ? 'image/png' : /^\/9j\//.test(b) ? 'image/jpeg' : /^UklGR/.test(b) ? 'image/webp' :
          /^R0lGOD/.test(b) ? 'image/gif' : /^(PHN2Zy|PD94|PCFET0)/.test(b) ? 'image/svg+xml' : /^AAAB/.test(b) ? 'image/x-icon' : '';
        if (!mime) throw new Error('icon');
        return 'data:' + mime + ';base64,' + b;
      });
    },
    connections: function () { return api.mc('GET', '/connections', null, 4000); },
    closeConn: function (id) { return api.mc('DELETE', '/connections/' + encodeURIComponent(id)); },
    closeAll: function () { return api.mc('DELETE', '/connections'); },
    configs: function () { return api._keep('configs', api.mc('GET', '/configs')); },
    setRunMode: function (m) { return api.mc('PATCH', '/configs', { mode: m }); },
    providers: function () {
      return api._keep('providers', api.mc('GET', '/providers/proxies'), function (j) {
        var o = {}, pv = (j && j.providers) || {};
        Object.keys(pv).forEach(function (k) { var x = pv[k] || {}, c = {}; for (var f in x) if (f !== 'proxies') c[f] = x[f];
          c.proxies = (x.proxies || []).map(function (n) { var m = {}; for (var f2 in n) if (f2 !== 'history' && f2 !== 'extra') m[f2] = n[f2]; return m; }); o[k] = c; });
        return { providers: o };
      });
    },
    updateProvider: function (name) { return api.mc('PUT', '/providers/proxies/' + encodeURIComponent(name), null, 60000); },

    // settings.ini read: parse via a tiny inline reader
    readSettings: function () {
      return rexec('cat /data/adb/mihomo-tun/settings.ini', 3000).then(function (o) {
        var obj = {};
        (o.stdout || '').split('\n').forEach(function (ln) {
          var m = ln.match(/^\s*([A-Z_]+)=([^#]*)/);
          if (m) obj[m[1]] = m[2].trim();
        });
        return obj;
      });
    },
    writeSetting: function (k, v) {
      return api.smartSet((function () { var o = {}; o[k] = v; return o; })());
    },
    openUrl: function (url) {
      try {
        if (w.ksu && typeof w.ksu.toast === 'function') { /* noop */ }
      } catch (e) {}
      // Prefer launching a browser via am; fall back to window.open.
      return rx('am start -a android.intent.action.VIEW -d ' + q(url))
        .catch(function () { w.open(url, '_blank'); });
    }
  };

  try { api.modeCache = JSON.parse(localStorage.getItem('clarity.mode') || 'null'); } catch (e) {}
  try { api.statusCache = JSON.parse(localStorage.getItem('clarity.status') || 'null'); } catch (e) {}
  w.API = api;
  // warm the cache right at startup so the first page paints from data, not skeletons
  // opening the WebUI also revives the smart daemon if it died (no-op when smart is off)
  setTimeout(function () { rx(sh(SCRIPTS + '/smart.sh ensure'), 15000).catch(function () {}); api.status(); api.readSettings(); api.coreInfo(); }, 0);
})(window);
