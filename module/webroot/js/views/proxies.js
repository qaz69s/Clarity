/* views/proxies.js — 节点: 策略组卡片、延迟着色、一键测速 (v1.8.0) */
(function (w, d) {
  'use strict';
  w.Views = w.Views || {};
  var alive = false, timer = null;

  function pref(k, v) {
    try { if (v === undefined) return localStorage.getItem('clarity.px.' + k); localStorage.setItem('clarity.px.' + k, v); } catch (e) {}
    return null;
  }

  // ---- group icons ---------------------------------------------------------------
  // Loaded once per URL and kept for the session: rows are rebuilt on every refresh, and
  // a fresh <img> each time showed a broken-image frame before falling back (flicker).
  // An <img> is inserted only after it decoded; until then the row shows the initial.
  // When the WebView can't load the URL, the module downloads it (icon.sh) and the
  // result is kept in localStorage as a data URL.
  var ICON = {};   // url -> { st: 'load'|'ok'|'fail', src, boxes: [] }
  var iconQ = [], iconBusy = false;
  function iconLS(url, v) {
    var k = 'clarity.icon.' + url;
    try { if (v === undefined) return localStorage.getItem(k); if (v.length < 120000) localStorage.setItem(k, v); } catch (e) {}
    return null;
  }
  function iconSet(bx, src, fade) {
    var img = document.createElement('img');
    img.alt = ''; img.decoding = 'async'; img.referrerPolicy = 'no-referrer'; img.src = src;
    bx.innerHTML = ''; bx.classList.remove('txt'); bx.classList.toggle('in', !!fade);
    bx.appendChild(img);
  }
  function iconApply(rec) {
    rec.boxes.forEach(function (bx) { if (bx.isConnected) iconSet(bx, rec.src, true); });
    rec.boxes = [];
  }
  function iconShell() {
    if (iconBusy || !iconQ.length) return;
    iconBusy = true;
    var url = iconQ.shift(), rec = ICON[url];
    window.API.iconData(url).then(function (data) {
      iconLS(url, data); rec.src = data;
      return iconDecode(data).then(function () { rec.st = 'ok'; iconApply(rec); });
    }).catch(function () { rec.st = 'fail'; rec.boxes = []; try { localStorage.setItem('clarity.icon.' + url, 'fail:' + Date.now()); } catch (e) {} })
      .then(function () { iconBusy = false; iconShell(); });
  }
  function iconDecode(src) {
    return new Promise(function (ok, no) {
      var im = new Image();
      im.onload = function () { (im.decode ? im.decode() : Promise.resolve()).then(ok, ok); };
      im.onerror = no;
      im.referrerPolicy = 'no-referrer';
      im.src = src;
    });
  }
  function iconFor(url, box) {
    var rec = ICON[url];
    if (!rec) {
      rec = ICON[url] = { st: 'load', src: url, boxes: [] };
      var saved = iconLS(url);
      if (saved && /^fail:/.test(saved) && Date.now() - Number(saved.slice(5)) < 86400000) { rec.st = 'fail'; }
      else {
        var first = saved && /^data:/.test(saved) ? saved : url;
        rec.src = first;
        iconDecode(first).then(function () { rec.st = 'ok'; iconApply(rec); }, function () {
          if (/^data:/.test(first) && first !== url) { rec.src = url; }
          if (/^https?:/.test(url)) { iconQ.push(url); iconShell(); } else { rec.st = 'fail'; rec.boxes = []; }
        });
      }
    }
    if (rec.st === 'ok') iconSet(box, rec.src, false);
    else if (rec.st === 'load') rec.boxes.push(box);
  }

  function render(root) {
    var UI = w.UI, h = w.h;
    alive = true;
    var q = '', sort = pref('sort') || 'default', hideTo = pref('hideTo') === '1';
    var searchBox = h('div', { class: 'search hidden' });
    var inp = h('input', { class: 'search-inp', type: 'search', placeholder: '搜索节点', autocomplete: 'off' });
    searchBox.innerHTML = UI.icon('search', 2); searchBox.appendChild(inp);
    inp.addEventListener('input', function () { q = inp.value.trim().toLowerCase(); paint(); });

    var boltBtn = UI.ib('bolt', function () { testAll(false); }, '测速');
    boltBtn.classList.add('bolt-btn');
    var topEl = UI.topBar('节点', [
      boltBtn,
      UI.ib('search', function () { searchBox.classList.toggle('hidden'); if (!searchBox.classList.contains('hidden')) inp.focus(); else { inp.value = ''; q = ''; paint(); } }, '搜索'),
      UI.ib('filter', openFilter, '排序与筛选')
    ]);
    // 标题上方一行小字：节点数 · 上次测速
    var subLine = h('small', { class: 't-sub' }, ['\u00a0']);
    var h1 = topEl.querySelector('h1');
    var tw = h('div', { class: 't-wrap' }, [subLine]); h1.parentNode.insertBefore(tw, h1); tw.appendChild(h1);
    root.appendChild(topEl);
    root.appendChild(searchBox);
    var body = h('div', {}, [h('div', { class: 'skeleton-block', style: 'height:280px' })]);
    root.appendChild(body);

    var P = {}, groups = [], open = pref('open'), testing = false, mode = 'rule';
    var D = {};          // delays measured in this session: name -> ms (0 = timeout)
    var pending = '';      // node being switched to
    var order = {};        // frozen node order per group: delays never reshuffle a list on screen
    var SILENT_KEY = 'clarity.px.lastTest';
    function silentMin() { var v = pref('silent'); return v == null ? 10 : Number(v) || 0; }   // 0 = off
    var lastTouch = 0;
    root.addEventListener('touchstart', function () { lastTouch = Date.now(); }, { passive: true });

    function load() {
      return Promise.all([w.API.proxies(), w.API.configs().catch(function () { return {}; }), w.API.providers().catch(function () { return {}; })]).catch(function (e) {
        // controller unreachable: tell "core stopped" apart from a transport problem
        return w.API.status().then(function (s) { if (!s.running) throw { stopped: true }; throw e; });
      }).then(function (r) { apply(r); }, function (e) {
        if (hadCache && !(e && e.stopped)) { w.toast('节点刷新失败：' + ((e && e.message) || e), 'error'); return; }
        fail(e);
      });
    }
    var hadCache = false;
    function apply(r) {
        P = (r[0] && r[0].proxies) || {};
        // nodes from proxy-providers are not always listed in /proxies: merge them
        var pv = (r[2] && r[2].providers) || {};
        Object.keys(pv).forEach(function (k) {
          ((pv[k] && pv[k].proxies) || []).forEach(function (x) { if (x && x.name && !P[x.name]) P[x.name] = x; });
        });
        mode = String((r[1] && r[1].mode) || 'rule').toLowerCase();
        var order = (P.GLOBAL && P.GLOBAL.all) || Object.keys(P);
        groups = order.filter(function (n) { return UI.isGroup(P[n]) && !(P[n].hidden); });
        if (mode === 'global' && P.GLOBAL) groups.unshift('GLOBAL');
        if (open === null || (open && (!P[open] || groups.indexOf(open) < 0))) {
          open = groups.filter(function (g) { return P[g].type === 'Selector'; })[0] || groups[0] || '';
        }
        paint();
    }
    function fail(e) {
        body.innerHTML = '';
        if (e && e.stopped) body.appendChild(h('div', { class: 'empty' }, ['内核未运行']));
        else {
          var b = h('button', { class: 'btn ghost' }, ['重试']); b.addEventListener('click', load);
          body.appendChild(h('div', { class: 'error-state' }, [h('div', {}, ['无法读取节点：' + ((e && e.message) || e)]),
            h('div', { class: 'small mt8' }, ['请检查 external-controller。']), b]));
        }
    }

    // newest measurement: this session's test, else mihomo history (default URL),
    // else extra[testUrl] (groups with their own url keep results there)
    function srvDelay(p, url) {
      var best = null, bt = '';
      var take = function (hi) { if (hi && hi.length) { var x = hi[hi.length - 1]; if (best == null || String(x.time || '') > bt) { best = x.delay; bt = String(x.time || ''); } } };
      if (url && p.extra && p.extra[url]) take(p.extra[url].history);
      take(p.history);
      if (best == null && p.extra) Object.keys(p.extra).forEach(function (k) { take(p.extra[k] && p.extra[k].history); });
      return best;
    }
    function delayOf(name, depth, url) {
      var p = P[name]; if (!p) return D[name] != null ? D[name] : null;
      if (UI.isGroup(p) && (depth || 0) < 8) return p.now ? delayOf(p.now, (depth || 0) + 1, p.testUrl || url) : null;
      if (p.type === 'Direct') return -1;
      if (D[name] != null) return D[name];
      return srvDelay(p, url);
    }
    function pill(dl, cls) {
      if (dl === -1) return h('span', { class: 'dpill ok ' + (cls || '') }, ['直连']);
      if (dl == null) return h('span', { class: 'dpill none ' + (cls || '') }, ['—']);
      return h('span', { class: 'dpill ' + UI.delayTone(dl) + ' ' + (cls || '') }, [UI.delayText(dl)]);
    }

    function members(g) {
      if (order[g]) return order[g].filter(function (n) { return P[g] && (P[g].all || []).indexOf(n) >= 0; });
      var list = (P[g] && P[g].all || []).slice();
      if (q) list = list.filter(function (n) { return n.toLowerCase().indexOf(q) >= 0; });
      if (hideTo) list = list.filter(function (n) { var x = delayOf(n, 0, P[g].testUrl); return x == null || x !== 0; });
      if (sort === 'delay') list.sort(function (a, b) {
        var x = delayOf(a, 0, P[g].testUrl), y = delayOf(b, 0, P[g].testUrl);
        x = x == null ? 1e6 : x <= 0 && x !== -1 ? 1e7 : x; y = y == null ? 1e6 : y <= 0 && y !== -1 ? 1e7 : y;
        return x - y;
      });
      else if (sort === 'name') list.sort(function (a, b) { return a.localeCompare(b, 'zh'); });
      if (!q) order[g] = list;
      return list;
    }

    // accordion: groups keep their config order; the open one shows its nodes in place.
    // Nothing reorders and the page never jumps to the top.
    var justOpened = '';
    var shown = {};   // last delay text per node, to fade in fresh values only
    function nodeCard(g, n, gurl) {
      var p = P[n] || { name: n }, dl = delayOf(n, 0, gurl);
      var tone = dl === -1 ? 'ok' : dl == null ? 'none' : UI.delayTone(dl);
      var rg = UI.isGroup(p) ? '' : UI.region(n, p.type);
      var c = h('button', { class: 'node' + (n === P[g].now ? ' on' : '') + (n === pending ? ' pending' : ''), type: 'button' }, [
        h('div', { class: 'n-top' }, [
          h('span', { class: 'nflag' + (rg ? ' f-' + (/^[A-Z]{2}$/.test(rg) ? rg : 'X') : ' f-G') }, [rg || String(n).replace(/[^\w\u4e00-\u9fa5]/g, '').charAt(0).toUpperCase() || '?']),
          h('b', {}, [n]),
          h('i', { class: 'radio', 'aria-hidden': 'true' })
        ]),
        h('div', { class: 'n-foot' }, [h('span', {}, [UI.isGroup(p) ? p.type : UI.ptype(p.type)]),
          (function () {
            var txt = dl === -1 ? '直连' : dl == null ? '—' : dl <= 0 ? '超时' : String(dl);
            var fresh = shown[n] !== undefined && shown[n] !== txt;
            shown[n] = txt;
            return h('span', { class: 'd ' + tone + (fresh ? ' fresh' : '') }, [txt]);
          })()])
      ]);
      c._name = n;
      c.addEventListener('click', function () { pickNode(g, n, c); });
      return c;
    }
    function paintSub() {
      var n = 0;
      Object.keys(P).forEach(function (k) { var p = P[k]; if (p && !UI.isGroup(p) && p.type !== 'Direct' && !/^(Reject|Pass|Compatible)/.test(p.type)) n++; });
      var t = 0; try { t = Number(localStorage.getItem(SILENT_KEY)) || 0; } catch (e) {}
      var s = n + ' 个节点';
      if (t) { var m = Math.floor((Date.now() - t) / 60000); s += ' · ' + (m < 1 ? '刚刚测速' : m < 60 ? m + ' 分钟前测速' : m < 1440 ? Math.floor(m / 60) + ' 小时前测速' : Math.floor(m / 1440) + ' 天前测速'); }
      subLine.textContent = s;
    }
    function paint() {
      if (!alive) return;
      paintSub();
      if (!groups.length) { body.innerHTML = ''; body.appendChild(h('div', { class: 'empty' }, ['配置中没有策略组。'])); return; }
      var card = h('div', { class: 'card2 glist acc' });
      groups.forEach(function (x) {
        var p = P[x];
        var isOpen = x === open;
        if (q && !isOpen && x.toLowerCase().indexOf(q) < 0 && !members(x).length) return;
        var dl = delayOf(x);
        var right = dl === -1 ? h('span', { class: 'dpill ok' }, ['直连']) : pill(dl);
        right.classList.add('gpill');
        var row = h('button', { class: 'grow-row' + (isOpen ? ' open' : ''), type: 'button' }, [
          gicon(x, p),
          h('div', { class: 'grow' }, [h('b', {}, [x]), h('small', {}, [p.type + ' · ' + (UI.isGroup(p) ? (p.now || '—') : '')])]),
          right,
          h('span', { class: 'chev' }, ['›'])
        ]);
        row._group = x;
        row.addEventListener('click', function () { toggle(x, row); });
        var sec = h('div', { class: 'gsec' + (isOpen ? ' open' : '') }, [row]);
        if (isOpen) {
          var grid = h('div', { class: 'ngrid' });
          if (justOpened === x) { grid._enter = 1; row.classList.add('turn'); }
          var list = members(x), gurl = p.testUrl || '';
          list.forEach(function (n) { grid.appendChild(nodeCard(x, n, gurl)); });
          if (!list.length) grid.appendChild(h('div', { class: 'empty', style: 'grid-column:1/-1;padding:12px' }, [q ? '没有匹配的节点' : '没有节点']));
          sec.appendChild(grid);
        }
        card.appendChild(sec);
      });
      justOpened = '';
      body.innerHTML = '';
      body.appendChild(card);
    }
    // Expand / collapse without animating height (height re-lays out the list every frame,
    // which stutters on WebView). The DOM changes at once, then every section header is
    // slid from its old position to the new one with transforms only (FLIP); sections
    // carry the card background, so the ones moving down cover the grid as it is revealed.
    function secTops() {
      var m = {};
      Array.prototype.forEach.call(body.querySelectorAll('.gsec'), function (sc) { m[sc.firstChild._group] = sc.getBoundingClientRect().top; });
      return m;
    }
    function toggle(x, row) {
      var anim = !!(row.animate && !(w.Motion && w.Motion.tier === 'off'));
      var before = row.getBoundingClientRect().top;
      var tops = anim ? secTops() : null;
      open = open === x ? '' : x; justOpened = open;
      pref('open', open);
      paint();
      var nr = null;
      Array.prototype.some.call(body.querySelectorAll('.grow-row'), function (r) { if (r._group === x) { nr = r; return true; } return false; });
      if (!nr) return;
      // keep the tapped header under the finger
      var after = nr.getBoundingClientRect().top;
      if (Math.abs(after - before) > 1) w.scrollBy(0, after - before);
      if (!open) nr.classList.add('unturn');
      if (anim) {
        var E = 'cubic-bezier(.22,1,.36,1)';
        Array.prototype.forEach.call(body.querySelectorAll('.gsec'), function (sc) {
          var g0 = sc.firstChild._group, old = tops[g0];
          if (old == null) return;
          var dy = old - sc.getBoundingClientRect().top;
          if (Math.abs(dy) < 1) return;
          sc.animate([{ transform: 'translate3d(0,' + dy + 'px,0)' }, { transform: 'none' }], { duration: 300, easing: E });
        });
        var eg = nr.parentNode.querySelector('.ngrid');
        if (eg) eg.animate([{ opacity: 0, transform: 'translate3d(0,-8px,0)' }, { opacity: 1, transform: 'none' }], { duration: 260, delay: 30, easing: E, fill: 'backwards' });
      }
      if (open) {
        var sec = nr.parentNode, rb = sec.getBoundingClientRect(), vh = w.innerHeight - 90;
        if (rb.bottom > vh) setTimeout(function () { w.scrollBy({ top: Math.min(rb.bottom - vh, rb.top - 70), behavior: 'smooth' }); }, 120);
      }
    }

    function markCards(g) {
      Array.prototype.forEach.call(body.querySelectorAll('.gsec.open .node'), function (c) {
        c.classList.toggle('on', c._name === P[g].now);
        c.classList.toggle('pending', c._name === pending);
      });
      Array.prototype.forEach.call(body.querySelectorAll('.grow-row'), function (r) {
        if (r._group === g) { var sm = r.querySelector('small'); if (sm) sm.textContent = P[g].type + ' · ' + (P[g].now || '—'); }
      });
    }
    function pickNode(g, n) {
      var grp = P[g];
      if (!grp || n === grp.now || pending) return;
      if (grp.type !== 'Selector') { w.toast(grp.type + ' 由内核自动选择，不能手动指定节点', 'warn'); return; }
      var prev = grp.now; grp.now = n; pending = n; markCards(g);
      w.API.selectProxy(g, n).then(function () {
        pending = ''; markCards(g);
        // existing connections keep their old route; close the ones through this group
        w.API.connections().then(function (r) {
          ((r && r.connections) || []).forEach(function (c) {
            if ((c.chains || []).indexOf(g) >= 0) w.API.closeConn(c.id).catch(function () {});
          });
        }).catch(function () {});
        load();
      }, function (e) { pending = ''; grp.now = prev; markCards(g); w.toast('切换失败：' + (e && e.message || e), 'err', 4000); });
    }

    // group icon from the config (proxy-groups[].icon); initial letter when missing or broken
    function gicon(name, p) {
      var box = h('span', { class: 'gicon txt' }, [(String(name).replace(/[^\w\u4e00-\u9fa5]/g, '').charAt(0) || '?').toUpperCase()]);
      var src = p && p.icon;
      if (src && /^(https?:|data:image\/)/.test(src)) iconFor(src, box);
      return box;
    }

    // update delay numbers in place (no repaint, no reorder)
    function refreshDelays() {
      Array.prototype.forEach.call(body.querySelectorAll('.gsec'), function (sc) {
        var g = sc.firstChild._group, gurl = P[g] && P[g].testUrl || '';
        var pl = sc.querySelector('.gpill');
        if (pl) {
          var dl = delayOf(g), txt = dl === -1 ? '直连' : dl == null ? '—' : UI.delayText(dl);
          if (pl.textContent !== txt) { pl.textContent = txt; pl.className = 'dpill gpill fresh ' + (dl === -1 ? 'ok' : dl == null ? 'none' : UI.delayTone(dl)); }
        }
        Array.prototype.forEach.call(sc.querySelectorAll('.node'), function (c) {
          var n = c._name, dl = delayOf(n, 0, gurl);
          var txt = dl === -1 ? '直连' : dl == null ? '—' : dl <= 0 ? '超时' : String(dl);
          var sp = c.querySelector('.n-foot .d');
          if (sp && sp.textContent !== txt) { sp.textContent = txt; sp.className = 'd fresh ' + (dl === -1 ? 'ok' : dl == null ? 'none' : UI.delayTone(dl)); shown[n] = txt; }
        });
      });
    }

    // test every group (one request per distinct member set), two at a time
    function testAll(quiet) {
      if (testing || !groups.length) return;
      testing = true; boltBtn.classList.add('busy');
      var seen = {}, jobs = [];
      groups.forEach(function (g) {
        var p = P[g]; if (!p || g === 'GLOBAL') return;
        var key = (p.testUrl || '') + '|' + (p.all || []).slice().sort().join('\u0001');
        if (seen[key]) return; seen[key] = 1; jobs.push(g);
      });
      var ok = 0, fail = 0, done = 0;
      var next = function () {
        if (!alive || !jobs.length) return Promise.resolve();
        var g = jobs.shift();
        return w.API.groupDelay(g, P[g].testUrl).then(function (res) {
          (P[g].all || []).forEach(function (n) {
            var p = P[n]; if (p && (UI.isGroup(p) || p.type === 'Direct' || /^Reject/.test(p.type))) return;
            D[n] = res && res[n] ? res[n] : 0;
          });
        }, function () { fail++; }).then(function () { done++; if (alive) refreshDelays(); return next(); });
      };
      Promise.all([next(), next()]).then(function () {
        testing = false; boltBtn.classList.remove('busy');
        try { localStorage.setItem(SILENT_KEY, String(Date.now())); } catch (e) {}
        Object.keys(D).forEach(function (n) { if (D[n] > 0) ok++; });
        if (alive) paintSub();
        if (!quiet && alive) w.toast(fail && fail === done ? '测速失败，检查控制器' : '测速完成：' + ok + ' 个节点可用', fail === done ? 'err' : 'ok', 1800);
      });
    }
    function silentDue() {
      var m = silentMin(); if (!m) return false;
      var t = 0; try { t = Number(localStorage.getItem(SILENT_KEY)) || 0; } catch (e) {}
      return Date.now() - t > m * 60000;
    }

    function openFilter() {
      var box = h('div', {}, [h('h3', {}, ['排序与筛选'])]);
      var seg = UI.seg([['default', '默认'], ['delay', '延迟'], ['name', '名称']], sort, function (v) { sort = v; pref('sort', v); order = {}; paint(); }, '排序');
      box.appendChild(h('div', { class: 'small', style: 'margin:4px 0 8px' }, ['排序']));
      box.appendChild(seg);
      box.appendChild(h('div', { style: 'height:12px' }));
      box.appendChild(UI.grp([UI.li({ k: '隐藏超时节点', right: UI.sw(hideTo, function (v) { hideTo = v; pref('hideTo', v ? '1' : '0'); order = {}; paint(); }, '隐藏超时节点') })]));
      box.appendChild(h('div', { class: 'small', style: 'margin:14px 0 8px' }, ['进入本页时静默测速']));
      var cur = String(silentMin());
      box.appendChild(UI.seg([['0', '关闭'], ['5', '5 分钟'], ['10', '10 分钟'], ['30', '30 分钟']], cur, function (v) { pref('silent', v); }, '静默测速间隔'));
      w.sheet(box);
    }

    // 先用缓存把列表画出来（切页 / 冷启动都不等控制器），随后 load() 用新数据替换
    (function () {
      var cp = w.API.cached('proxies');
      if (cp && cp.proxies && Object.keys(cp.proxies).length) {
        hadCache = true;
        try { apply([cp, w.API.cached('configs') || {}, w.API.cached('providers') || {}]); } catch (e) { hadCache = false; }
      }
    })();
    load().then(function () { if (silentDue()) setTimeout(function () { testAll(true); }, 600); });
    // background refresh, skipped while the user is touching the list
    timer = setInterval(function () {
      if (!alive || !w.isVisible() || testing || pending || Date.now() - lastTouch < 4000) return;
      if (silentDue()) testAll(true); else load();
    }, 30000);
  }

  function unmount() { alive = false; if (timer) { clearInterval(timer); timer = null; } }
  w.Views.proxies = { render: render, unmount: unmount };
})(window, document);
