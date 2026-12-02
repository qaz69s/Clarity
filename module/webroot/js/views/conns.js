/* views/conns.js — 连接: 按分流筛选，显示规则、出口与应用 (v1.8.0) */
(function (w, d) {
  'use strict';
  w.Views = w.Views || {};
  var alive = false, timer = null;
  var MAX = 150;

  function render(root) {
    var UI = w.UI, h = w.h;
    alive = true;
    var paused = false, q = '', cat = 'all', prev = {}, list = [], speeds = {}, stopped = false;

    var pauseBtn = UI.ib('pause', function () {
      paused = !paused; pauseBtn.setIcon(paused ? 'play' : 'pause');
      pauseBtn.setAttribute('aria-label', paused ? '继续刷新' : '暂停刷新');
      pauseBtn.classList.toggle('on', paused);
      if (!paused) poll();
    }, '暂停刷新');
    var killBtn = UI.ib('x', function () {
      if (!list.length) return;
      UI.confirmSheet('断开全部连接', '将断开当前 ' + list.length + ' 个连接，应用会自动重新建立连接。', '全部断开', function () {
        w.API.closeAll().then(function () { w.toast('已断开全部连接', 'ok'); poll(); }, function (e) { w.toast('操作失败：' + (e && e.message || e), 'err'); });
      }, true);
    }, '断开全部连接', 'danger');
    root.appendChild(UI.topBar('连接', [pauseBtn, killBtn]));

    var inp = h('input', { class: 'search-inp', type: 'search', placeholder: '搜索域名、IP、进程', autocomplete: 'off' });
    var sb = h('div', { class: 'search' }); sb.innerHTML = UI.icon('search', 2); sb.appendChild(inp);
    inp.addEventListener('input', function () { q = inp.value.trim().toLowerCase(); paint(); });
    root.appendChild(sb);

    var chipEls = {};
    var chips = h('div', { class: 'fchips' });
    [['all', '全部'], ['proxy', '代理'], ['direct', '直连'], ['reject', '拦截']].forEach(function (c) {
      var b = h('button', { class: 'fchip', 'aria-selected': c[0] === cat ? 'true' : 'false' }, [c[1]]);
      b.addEventListener('click', function () { cat = c[0]; Object.keys(chipEls).forEach(function (k) { chipEls[k].setAttribute('aria-selected', k === cat ? 'true' : 'false'); }); paint(); });
      chipEls[c[0]] = b; chips.appendChild(b);
    });
    root.appendChild(chips);
    var body = h('div', { class: 'clist' }, [h('div', { class: 'skeleton-block', style: 'height:220px' })]);
    root.appendChild(body);

    function kind(c) {
      var ch = c.chains || [], out = ch[0] || '';
      if (/^REJECT/.test(out)) return 'reject';
      if (out === 'DIRECT') return 'direct';
      return 'proxy';
    }
    function host(c) { var m = c.metadata || {}; return m.host || m.sniffHost || ((m.destinationIP || '?') + (m.destinationPort ? ':' + m.destinationPort : '')); }
    function proc(c) {
      var m = c.metadata || {};
      if (m.process) return m.process;
      if (m.processPath) return String(m.processPath).split('/').pop();
      return m.uid != null && m.uid !== '' ? ('uid ' + m.uid) : '';
    }
    function ruleText(c) { return c.rule ? (c.rule + (c.rulePayload ? ',' + c.rulePayload : '')) : ''; }

    var firstPaint = true, busyPoll = false, lastTouch = 0, cards = {}, emptyEl = null, moreEl = null;
    root.addEventListener('touchstart', function () { lastTouch = Date.now(); }, { passive: true });

    function poll() {
      if (!alive || paused || busyPoll || !w.isVisible()) return;
      busyPoll = true;
      w.API.connections().then(function (r) {
        busyPoll = false; stopped = false;
        var now = Date.now(), cur = {};
        list = (r && r.connections) || [];
        list.forEach(function (c) {
          var p = prev[c.id];
          speeds[c.id] = p ? Math.max(0, (c.download - p.dn) / ((now - p.at) / 1000)) : 0;
          cur[c.id] = { dn: c.download || 0, at: now };
        });
        Object.keys(speeds).forEach(function (k) { if (!cur[k]) delete speeds[k]; });
        prev = cur;
        paint();
      }, function (e) {
        w.API.status().then(function (s) {
          busyPoll = false;
          if (!s.running) { stopped = true; list = []; paint(); return; }
          showMsg('无法读取连接：' + ((e && e.message) || e));
        }, function () { busyPoll = false; showMsg('无法读取连接：' + ((e && e.message) || e)); });
      });
    }

    function showMsg(t) {
      Object.keys(cards).forEach(function (k) { cards[k].remove(); }); cards = {};
      if (moreEl) { moreEl.remove(); moreEl = null; }
      if (!emptyEl) { emptyEl = h('div', { class: 'empty' }); }
      emptyEl.textContent = t;
      if (!emptyEl.parentNode) { body.innerHTML = ''; body.appendChild(emptyEl); }
    }

    function makeCard(c) {
      var el = h('button', { class: 'conn' + (firstPaint ? '' : ' new'), type: 'button' }, [
        h('div', { class: 'c-top' }, [h('b'), h('span', { class: 'cspd' })]),
        h('div', { class: 'c-meta' })
      ]);
      el._c = c;
      el.addEventListener('click', function () { detail(el._c); });
      return el;
    }
    function fillCard(el, c) {
      el._c = c;
      var ch = c.chains || [], k = kind(c), tag = ch[ch.length - 1] || '', exit = ch[0] || '';
      var hb = el.firstChild.firstChild, sp = el.firstChild.lastChild, meta = el.lastChild;
      var ht = host(c); if (hb.textContent !== ht) hb.textContent = ht;
      var st = k === 'reject' ? '已拦截' : (function () { var x = UI.fmtSpeed(speeds[c.id] || 0); return '↓ ' + x[0] + ' ' + x[1]; })();
      if (sp.textContent !== st) sp.textContent = st;
      var bits = [];
      if (exit && exit !== tag) bits.push(exit);
      if (ruleText(c)) bits.push(ruleText(c));
      if (proc(c)) bits.push(proc(c));
      var sig = k + '|' + tag + '|' + bits.join('|');
      if (el._sig !== sig) {
        el._sig = sig; meta.innerHTML = '';
        meta.appendChild(h('span', { class: 'tg ' + k }, [k === 'reject' ? 'REJECT' : tag]));
        bits.forEach(function (t, i) { meta.appendChild(h('span', { class: 'mb' }, [(i ? '· ' : '') + t])); });
      }
    }

    function paint() {
      if (!alive) return;
      var cnt = { all: list.length, proxy: 0, direct: 0, reject: 0 };
      list.forEach(function (c) { cnt[kind(c)]++; });
      var LAB = { all: '全部', proxy: '代理', direct: '直连', reject: '拦截' };
      Object.keys(chipEls).forEach(function (k) { var t = LAB[k] + ' ' + cnt[k]; if (chipEls[k].textContent !== t) chipEls[k].textContent = t; });
      if (stopped) { showMsg('内核未运行。'); return; }
      var rows = list.filter(function (c) {
        if (cat !== 'all' && kind(c) !== cat) return false;
        if (!q) return true;
        var m = c.metadata || {};
        return [host(c), m.destinationIP, m.sourceIP, proc(c), m.processPath, ruleText(c), (c.chains || []).join(' ')].join(' ').toLowerCase().indexOf(q) >= 0;
      });
      if (!rows.length) { showMsg(list.length ? '没有匹配的连接' : '暂无活动连接'); return; }
      if (emptyEl && emptyEl.parentNode) emptyEl.remove();
      var touching = Date.now() - lastTouch < 1500;
      // while the finger is on the list keep the order (no jumping under a tap)
      if (touching) {
        var pos = {}; Array.prototype.forEach.call(body.children, function (el, i) { if (el._c) pos[el._c.id] = i; });
        rows.sort(function (a, b) { return (pos[a.id] == null ? 1e9 : pos[a.id]) - (pos[b.id] == null ? 1e9 : pos[b.id]); });
      } else {
        rows.sort(function (a, b) { return (speeds[b.id] || 0) - (speeds[a.id] || 0) || String(b.start).localeCompare(String(a.start)); });
      }
      var shown = rows.slice(0, MAX), keep = {};
      shown.forEach(function (c, i) {
        var el = cards[c.id] || (cards[c.id] = makeCard(c));
        fillCard(el, c); keep[c.id] = 1;
        if (body.children[i] !== el) body.insertBefore(el, body.children[i] || null);
      });
      Object.keys(cards).forEach(function (k) { if (!keep[k]) { cards[k].remove(); delete cards[k]; } });
      firstPaint = false;
      if (rows.length > MAX) {
        if (!moreEl) moreEl = h('div', { class: 'small', style: 'text-align:center;padding:8px' });
        moreEl.textContent = '仅显示前 ' + MAX + ' 条，可用搜索缩小范围';
        body.appendChild(moreEl);
      } else if (moreEl) { moreEl.remove(); moreEl = null; }
      Array.prototype.slice.call(body.children).forEach(function (el) { if (!el._c && el !== moreEl) el.remove(); });
    }

    function detail(c) {
      var m = c.metadata || {}, ch = (c.chains || []).slice().reverse();
      var rows = [
        ['目标', host(c) + (m.host && m.destinationIP ? '（' + m.destinationIP + ':' + m.destinationPort + '）' : '')],
        ['来源', (m.sourceIP || '—') + (m.sourcePort ? ':' + m.sourcePort : '')],
        ['类型', [m.type, m.network].filter(Boolean).join(' · ')],
        ['规则', ruleText(c) || '—'],
        ['链路', ch.join(' › ') || '—'],
        ['应用', proc(c) || '—'],
        ['流量', '↑ ' + w.UI.fmtBytes(c.upload) + '  ↓ ' + w.UI.fmtBytes(c.download)],
        ['开始', c.start ? new Date(c.start).toLocaleTimeString('zh-CN', { hour12: false }) : '—']
      ];
      var box = h('div', {}, [h('h3', {}, ['连接详情'])]);
      box.appendChild(UI.grp(rows.map(function (r) { return UI.li({ k: r[0], v: r[1] }); })));
      var b = h('button', { class: 'btn danger block mt12' }, ['断开此连接']);
      box.appendChild(b);
      var s = w.sheet(box);
      b.addEventListener('click', function () {
        s.close();
        w.API.closeConn(c.id).then(function () { w.toast('已断开', 'ok'); poll(); }, function (e) { w.toast('操作失败：' + (e && e.message || e), 'err'); });
      });
    }

    poll();
    (function loop() { timer = setTimeout(function () { poll(); if (alive) loop(); }, w.API.pollMs(1500)); })();
  }

  function unmount() { alive = false; if (timer) { clearTimeout(timer); timer = null; } }
  w.Views.conns = { render: render, unmount: unmount };
})(window, document);
