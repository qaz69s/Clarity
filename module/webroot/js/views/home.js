/* views/home.js — 概览: 一键开关、运行模式、实时速率、当前出口 (v1.8.0) */
(function (w, d) {
  'use strict';
  w.Views = w.Views || {};

  var MODE_LABEL = { tun: 'TUN', tproxy: 'TPROXY', redirect: 'REDIRECT', mixed: '混合' };
  var N = 60;
  var WEEK = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'];
  // '1.72 GB' -> 1.72<small>GB</small>
  function setNU(el, str) { var m = String(str).match(/^([\d.]+)\s*(.*)$/); if (!m) { el.textContent = str; return; } el.textContent = m[1]; if (m[2]) el.appendChild(document.createElement('small')).textContent = m[2]; }
  var timer = null, offVis = null, alive = false;

  function guard(sec) {
    sec = parseInt(sec || 0, 10);
    var dd = Math.floor(sec / 86400), hh = Math.floor((sec % 86400) / 3600), mm = Math.floor((sec % 3600) / 60);
    if (dd) return dd + '天 ' + hh + '时';
    if (hh) return hh + '时 ' + mm + '分';
    return Math.max(mm, 0) + '分';
  }

  function clock(sec) {
    sec = Math.max(0, Math.floor(sec || 0));
    var dd = Math.floor(sec / 86400), hh = Math.floor((sec % 86400) / 3600), mm = Math.floor((sec % 3600) / 60), ss = sec % 60;
    var p = function (n) { return (n < 10 ? '0' : '') + n; };
    return (dd ? dd + 'd ' : '') + p(hh) + ':' + p(mm) + ':' + p(ss);
  }

  // smooth path through points (Catmull-Rom -> cubic Bézier)
  function smooth(pts) {
    if (!pts.length) return '';
    var s = 'M' + pts[0][0].toFixed(1) + ',' + pts[0][1].toFixed(1);
    for (var i = 0; i < pts.length - 1; i++) {
      var p0 = pts[i - 1] || pts[i], p1 = pts[i], p2 = pts[i + 1], p3 = pts[i + 2] || p2;
      s += 'C' + (p1[0] + (p2[0] - p0[0]) / 6).toFixed(1) + ',' + (p1[1] + (p2[1] - p0[1]) / 6).toFixed(1) + ' ' +
        (p2[0] - (p3[0] - p1[0]) / 6).toFixed(1) + ',' + (p2[1] - (p3[1] - p1[1]) / 6).toFixed(1) + ' ' + p2[0].toFixed(1) + ',' + p2[1].toFixed(1);
    }
    return s;
  }

  function render(root) {
    var UI = w.UI, h = w.h;
    alive = true;
    var topEl = UI.topBar('Clarity', [
      UI.ib('doc', function () { location.hash = '#/log'; }, '运行日志'),
      UI.ib('refresh', function () { tick(true); loadExit(); }, '刷新')
    ]);
    // 标题上方一行小字：星期 · 运行时长（随 tick 更新）
    var upLine = h('small', { class: 't-sub' }, [WEEK[new Date().getDay()]]);
    var h1 = topEl.querySelector('h1');
    var tw = h('div', { class: 't-wrap' }, [upLine]); h1.parentNode.insertBefore(tw, h1); tw.appendChild(h1);
    root.appendChild(topEl);

    var coreBox = h('div', { class: 'hidden' });
    root.appendChild(coreBox);

    // ---- bento: 电源块（左，占两行）+ 流量 + 连接·内存 ----
    var stLine = h('span', {}, ['—']);
    var big = h('div', { class: 'h-big' }, ['—']);
    var hint = h('div', { class: 'h-hint' }, ['']);
    var power = UI.sw(false, function (v) { return toggle(v); }, '启动或停止代理');
    power.classList.add('h-sw');
    var tv = { tr: h('b', {}, ['—']), cn: h('span', {}, ['—']), mem: h('small', {}, ['']) };
    var hero = h('div', { class: 'hero2 off' }, [
      h('div', { class: 'h-st' }, [h('i'), stLine]), power, h('div', {}, [big, hint])
    ]);
    hero.addEventListener('click', function (e) { if (e.target === hero || e.target === big || e.target === hint) power.click(); });
    var bento = h('div', { class: 'bento' }, [
      hero,
      h('div', { class: 'bt' }, [h('span', { class: 'bt-l' }, ['本次流量']), tv.tr]),
      h('div', { class: 'bt' }, [h('span', { class: 'bt-l' }, ['连接 · 内存']), h('b', {}, [tv.cn, tv.mem])])
    ]);
    root.appendChild(bento);
    var errNote = h('div', { class: 'hidden' });
    root.appendChild(errNote);

    // ---- realtime speed: 大数字 + 迷你柱状图 ----
    var upN = h('b', { class: 'c-up' }, ['—']), upU = h('small', {}, ['']);
    var dnN = h('b', { class: 'c-dn' }, ['—']), dnU = h('small', {}, ['']);
    var BARS = 14, bars = [];
    var barBox = h('div', { class: 'bars', 'aria-hidden': 'true' });
    for (var bi = 0; bi < BARS; bi++) { var bar = h('i'); bars.push(bar); barBox.appendChild(bar); }
    var spdCard = h('div', { class: 'card2 spd' }, [
      h('div', { class: 'spd-l' }, [
        h('div', { class: 'c2-head' }, [h('span', {}, ['实时速率'])]),
        h('div', { class: 'dn' }, [dnN, dnU, h('small', {}, [' ↓'])]),
        h('div', { class: 'up' }, [h('small', {}, ['↑ ']), upN, upU])
      ]),
      barBox
    ]);
    root.appendChild(spdCard);

    // ---- outbound mode (core) ----
    var runMode = null;
    var modeSeg = UI.seg([['rule', '规则'], ['global', '全局'], ['direct', '直连']], '', function (v) { setRunMode(v); }, '出站模式');
    modeSeg.classList.add('seg-card');
    root.appendChild(h('div', { class: 'card2 modes-card' }, [h('div', { class: 'c2-head' }, [h('span', {}, ['出站模式'])]), modeSeg]));

    // ---- current exit ----
    var exBadge = h('div', { class: 'cc' }, ['—']);
    var exName = h('b', {}, ['—']);
    var exPath = h('small', {}, ['']);
    var exDelay = h('span', { class: 'dpill hidden' }, ['']);
    var exitCard = h('div', { class: 'card2 exit-card' }, [
      h('div', { class: 'c2-head' }, [h('span', {}, ['当前出口']), (function () {
        var a = h('button', { class: 'link' }, ['切换']); a.addEventListener('click', function () { location.hash = '#/proxies'; }); return a;
      })()]),
      h('div', { class: 'exit' }, [exBadge, h('div', { class: 'grow' }, [exName, exPath]), exDelay])
    ]);
    root.appendChild(exitCard);
    var meta = h('div', { class: 'h-meta' }, ['']);
    root.appendChild(meta);

    // ---------------- state ----------------
    var st = {}, running = false, busy = false, last = null;
    // 速率历史跨页面保留：切回概览时柱状图和数字接着上次画，不从零开始
    var keep = w.API._homeKeep || (w.API._homeKeep = { upS: [], dnS: [], last: null, tr: '', cn: '', up: null, dn: null });
    if (keep.upS.length !== N) { keep.upS = []; keep.dnS = []; for (var i = 0; i < N; i++) { keep.upS.push(0); keep.dnS.push(0); } }
    var upS = keep.upS, dnS = keep.dnS;
    last = keep.last && Date.now() - keep.last.at < 15000 ? keep.last : null;

    var memV = 0, memAt = 0;
    function fmtMem(b) { return UI.fmtBytes(b).replace(/\.\d+ MB/, ' MB'); }
    function memTick() {
      if (!running || Date.now() - memAt < 5000) return;
      memAt = Date.now();
      w.API.memory().then(function (v) { if (v && alive && running) { memV = v; tv.mem.textContent = ' / ' + fmtMem(v); } });
    }
    function paint(s) {
      st = s || {};
      running = !!st.running;
      if (busy) return;
      hero.classList.toggle('off', !running);
      power.setAttribute('aria-checked', running ? 'true' : 'false');
      var ml = MODE_LABEL[st.mode] || MODE_LABEL.tproxy;
      if (running) {
        if (!memV && st.rss) tv.mem.textContent = ' / ' + fmtMem(st.rss * 1024);
        stLine.textContent = ml + ' · 运行中';
        big.textContent = '已连接'; hint.textContent = '点按断开';
        upLine.textContent = WEEK[new Date().getDay()] + ' · 已运行 ' + guard(st.uptime);
      } else {
        stLine.textContent = ml + ' · ' + (st.state === 'paused_by_smart' ? '已暂停' : st.state === 'disabled' ? '已停用' : '未运行');
        big.textContent = st.state === 'paused_by_smart' ? '智能暂停' : st.state === 'disabled' ? '已停用' : '未连接'; hint.textContent = '点按连接';
        upLine.textContent = WEEK[new Date().getDay()] + ' · 未运行';
        tv.tr.textContent = '—'; tv.cn.textContent = '—'; tv.mem.textContent = ''; last = null;
      }
      var ver = st.version && st.version !== 'not installed' ? ('Concord ' + String(st.version).replace(/^v?/, 'v')) : '内核未安装';
      meta.textContent = running ? (ver + ' · PID ' + st.pid) : ver;
      modeSeg.classList.toggle('dis', !running);
      exitCard.classList.toggle('dis', !running);
      if (!running) { exName.textContent = '未连接'; exPath.textContent = ''; exBadge.textContent = '—'; exDelay.className = 'dpill hidden'; }
      errNote.innerHTML = '';
      if (!running && st.last_error) { errNote.className = 'mt12'; errNote.appendChild(UI.note(st.last_error, 'err')); }
      else errNote.className = 'hidden';
    }

    function setBusy(text) {
      busy = !!text;
      if (text) { big.textContent = text; hint.textContent = '请稍候'; hero.classList.add('busy'); } else hero.classList.remove('busy');
    }

    function toggle(on) {
      if (busy) return Promise.reject(new Error('操作进行中'));
      setBusy(on ? '正在启动' : '正在停止');
      var p = on ? w.API.start().then(function () { return waitReady(20); }) : w.API.stop().then(function () { return w.API.status(true); });
      return p.then(function (s) {
        setBusy(null); paint(s); w.API.ctl = null;
        if (on) {
          if (s.running) { w.toast('已启动', 'ok'); loadExit(); }
          else w.toast(s.last_error || '启动失败，见日志', 'err', 5000);
        } else w.toast(s.running ? '停止失败，见日志' : '已停止', s.running ? 'err' : 'ok');
      }, function (e) { setBusy(null); tick(true); throw e; });
    }

    function waitReady(max) {
      var n = 0;
      return new Promise(function (res) {
        (function loop() {
          w.API.status(true).then(function (s) {
            if (s.running || s.last_error || n >= max || !alive) return res(s);
            n++; setTimeout(loop, 1000);
          }, function () { if (n >= max || !alive) return res({}); n++; setTimeout(loop, 1000); });
        })();
      });
    }

    function setRunMode(m) {
      if (!running) { modeSeg.select(runMode || ''); return; }
      var prev = runMode; runMode = m;
      w.API.setRunMode(m).then(function () { loadExit(); }, function (e) {
        runMode = prev; modeSeg.select(prev || ''); w.toast('切换失败：' + (e && e.message || e), 'err');
      });
    }

    function loadExit() {
      if (!running) return;
      Promise.all([w.API.configs(), w.API.proxies(), w.API.providers().catch(function () { return {}; })]).then(applyExit, function (e) {
        if (!alive || exShown) return;
        exName.textContent = '无法读取'; exPath.textContent = (e && e.message) || '控制器不可用'; exBadge.textContent = '!';
      });
    }
    var exShown = false;
    function applyExit(r) {
        if (!alive) return;
        exShown = true;
        var cfg = r[0] || {}, P = (r[1] && r[1].proxies) || {};
        var pv = (r[2] && r[2].providers) || {};
        Object.keys(pv).forEach(function (k) { ((pv[k] && pv[k].proxies) || []).forEach(function (x) { if (x && x.name && !P[x.name]) P[x.name] = x; }); });
        runMode = String(cfg.mode || 'rule').toLowerCase();
        modeSeg.select(runMode);
        var start;
        if (runMode === 'direct') start = 'DIRECT';
        else if (runMode === 'global') start = 'GLOBAL';
        else {
          var all = (P.GLOBAL && P.GLOBAL.all) || Object.keys(P);
          // the conventional main group first, then the first Selector
          ['Proxy', 'PROXY', 'Proxies', '节点选择', '🚀 节点选择', '代理'].forEach(function (k) { if (!start && P[k] && UI.isGroup(P[k])) start = k; });
          for (var i = 0; i < all.length && !start; i++) if (P[all[i]] && P[all[i]].type === 'Selector') start = all[i];
          for (i = 0; i < all.length && !start; i++) if (UI.isGroup(P[all[i]])) start = all[i];
        }
        var path = [], cur = start, guardN = 0;
        while (cur && UI.isGroup(P[cur]) && guardN++ < 12) { path.push(cur); cur = P[cur].now; }
        var node = P[cur] || { name: cur || 'DIRECT', type: 'Direct' };
        exName.textContent = UI.dname(node.name || cur || '—');
        exBadge.textContent = UI.region(node.name, node.type);
        exPath.textContent = (path.length ? path.map(UI.dname).join(' › ') + ' · ' : '') + UI.ptype(node.type);
        var dl = null, bt = '';
        var take = function (hi) { if (hi && hi.length) { var x = hi[hi.length - 1]; if (dl == null || String(x.time || '') > bt) { dl = x.delay; bt = String(x.time || ''); } } };
        take(node.history);
        if (node.extra) Object.keys(node.extra).forEach(function (k) { take(node.extra[k] && node.extra[k].history); });
        if (node.type === 'Direct') { exDelay.className = 'dpill ok'; exDelay.textContent = '直连'; }
        else if (dl == null) exDelay.className = 'dpill hidden';
        else { exDelay.className = 'dpill ' + UI.delayTone(dl); exDelay.textContent = UI.delayText(dl); }
    }

    // mini bars: the newest BARS samples of download speed; heights glide with transform only
    function drawChart() {
      var mx = 1024, off = N - BARS;
      for (var i = off; i < N; i++) if (dnS[i] > mx) mx = dnS[i];
      for (i = 0; i < BARS; i++) bars[i].style.transform = 'scaleY(' + Math.max(0.08, dnS[off + i] / mx).toFixed(3) + ')';
    }

    var trBusy = false, trFail = 0;
    function traffic() {
      if (!running || busy || trBusy || !w.isVisible()) return;
      trBusy = true;
      w.API.connections().then(function (c) {
        trBusy = false; trFail = 0;
        if (!running || !alive || !c) return;
        var now = Date.now(), dn = c.downloadTotal || 0, up = c.uploadTotal || 0;
        if (last && now > last.at) {
          var dt = (now - last.at) / 1000, sd = Math.max(0, dn - last.dn) / dt, su = Math.max(0, up - last.up) / dt;
          upS.push(su); upS.shift(); dnS.push(sd); dnS.shift();
          var a = UI.fmtSpeed(su), b = UI.fmtSpeed(sd);
          upN.textContent = a[0]; upU.textContent = ' ' + a[1]; dnN.textContent = b[0]; dnU.textContent = ' ' + b[1];
          drawChart(true);
        }
        last = keep.last = { at: now, dn: dn, up: up };
        keep.tr = UI.fmtBytes(dn + up); keep.cn = String((c.connections || []).length);
        keep.dn = [dnN.textContent, dnU.textContent]; keep.up = [upN.textContent, upU.textContent];
        setNU(tv.tr, keep.tr);
        tv.cn.textContent = keep.cn;
        var mem = memV || c.memory || (st && st.rss ? st.rss * 1024 : 0);
        tv.mem.textContent = mem ? ' / ' + fmtMem(mem) : '';
        memTick();
      }, function (e) {
        trBusy = false;
        if (++trFail >= 2 && running) { exName.textContent = '无法连接控制器'; exPath.textContent = (e && e.message) || ''; exBadge.textContent = '!'; }
      });
    }

    function paintCore() {
      w.API.coreInfo().then(function (ci) {
        if (ci && ci.installed) { coreBox.className = 'hidden'; return; }
        coreBox.className = ''; coreBox.innerHTML = '';
        var btn = h('button', { class: 'btn primary block mt8' }, ['下载内核']);
        btn.addEventListener('click', function () {
          btn.setAttribute('disabled', 'disabled');
          btn.innerHTML = ''; btn.appendChild(h('span', { class: 'mini-spin' })); btn.appendChild(d.createTextNode('下载中（≤3 分钟）'));
          w.API.updateCore().then(function (r) {
            btn.removeAttribute('disabled');
            if (r && r.status === 'ok') { w.toast('内核已安装', 'ok'); paintCore(); tick(true); }
            else { btn.textContent = '重新下载'; w.toast('下载失败，检查 CORE_URL / CORE_REPO / GH_PROXY', 'err', 5000); }
          }, function (e) { btn.removeAttribute('disabled'); btn.textContent = '重新下载'; w.toast('下载超时：' + e.message, 'err'); });
        });
        coreBox.appendChild(UI.note('未安装 Concord 内核。在 settings.ini 设置 CORE_URL / CORE_REPO，或放置 bin/concord。'));
        coreBox.appendChild(btn); coreBox.appendChild(h('div', { style: 'height:14px' }));
      }, function () {});
    }

    var n = 0, wasRunning = false, stAt = 0;
    function tick(fresh) {
      if (!alive) return;
      // status is a su call: every 10 s; the uptime ticks locally in between
      if (!busy && (fresh || Date.now() - stAt > 10000)) { stAt = Date.now(); w.API.status(fresh).then(function (s) {
        if (busy || !alive) return;
        s._at = Date.now();
        paint(s);
        if (running && !wasRunning) { showCached(); loadExit(); }
        wasRunning = running;
      }, function (e) { stLine.textContent = '状态未知'; meta.textContent = '无法执行模块脚本：' + (e && e.message || e); }); }
      else if (running && !busy && st._at) upLine.textContent = WEEK[new Date().getDay()] + ' · 已运行 ' + guard((st.uptime || 0) + (Date.now() - st._at) / 1000);
      if (n % 20 === 19) loadExit();
      n++;
      traffic();
    }

    if (w.API.statusCache) paint(w.API.statusCache);
    // 上次的数字和出口先画出来，再等控制器
    var cachedShown = false;
    function showCached() {
      if (cachedShown || !running) return;
      cachedShown = true;
      if (keep.tr && keep.last && Date.now() - keep.last.at < 60000) {
        setNU(tv.tr, keep.tr); tv.cn.textContent = keep.cn;
        if (keep.dn) { dnN.textContent = keep.dn[0]; dnU.textContent = keep.dn[1]; upN.textContent = keep.up[0]; upU.textContent = keep.up[1]; }
      }
      var cc = w.API.cached('configs'), cp = w.API.cached('proxies');
      if (cc && cp && !exShown) try { applyExit([cc, cp, w.API.cached('providers') || {}]); } catch (e) {}
    }
    showCached();
    memTick();
    drawChart();
    paintCore();
    tick(true);
    stopPoll();
    (function loop() { timer = setTimeout(function () { if (w.isVisible()) tick(); if (alive) loop(); }, w.API.pollMs(1000)); })();
    offVis = w.onVisible(function (v) { if (v) tick(true); });
  }

  function stopPoll() { if (timer) { clearTimeout(timer); timer = null; } if (offVis) { offVis(); offVis = null; } }
  function unmount() { alive = false; stopPoll(); }

  w.Views.home = { render: render, unmount: unmount };
})(window, document);
