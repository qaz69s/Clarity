/* ui.js — shared building blocks for the views (方案 B). Depends on app.js helpers (w.h, w.sheet). */
(function (w, d) {
  'use strict';
  var h = function () { return w.h.apply(null, arguments); };

  var ICONS = {
    power: '<path d="M12 3v9"/><path d="M6.4 6.4a8 8 0 1 0 11.2 0"/>',
    tun: '<rect x="4" y="6" width="16" height="12" rx="3"/><path d="M8 10h8M8 14h5"/>',
    tproxy: '<path d="M4 7h13l-3-3"/><path d="M20 17H7l3 3"/>',
    redirect: '<path d="M4 12h14"/><path d="M14 7l5 5-5 5"/>',
    mixed: '<circle cx="8.5" cy="12" r="4.5"/><circle cx="15.5" cy="12" r="4.5"/>',
    wifi: '<path d="M5 12.5a7 7 0 0 1 14 0"/><path d="M2 9.5a11 11 0 0 1 20 0"/><circle cx="12" cy="18" r="1.4"/>',
    cell: '<path d="M6 18v-3M10 18v-6M14 18V9M18 18V6"/>',
    off: '<path d="M4 4l16 16"/><path d="M8.5 12.5a5 5 0 0 1 6.9-.4M5 9.5A10 10 0 0 1 9 7.3M19 9.5a10 10 0 0 0-5.5-2.9"/><circle cx="12" cy="18" r="1.4"/>',
    info: '<circle cx="12" cy="12" r="9"/><path d="M12 11v5M12 8h.01"/>',
    warn: '<path d="M12 4l9 16H3z"/><path d="M12 10v4M12 17h.01"/>',
    check: '<path d="M5 12l5 5 9-10"/>',
    x: '<path d="M6 6l12 12M18 6L6 18"/>',
    back: '<path d="M15 5l-7 7 7 7"/>',
    doc: '<path d="M7 3h7l5 5v13H7z"/><path d="M14 3v5h5"/><path d="M10 13h6M10 17h6"/>',
    refresh: '<path d="M20 12a8 8 0 1 1-2.3-5.7"/><path d="M20 4v5h-5"/>',
    search: '<circle cx="11" cy="11" r="6.5"/><path d="M20 20l-4.2-4.2"/>',
    filter: '<path d="M4 7h16M7 12h10M10 17h4"/>',
    pause: '<path d="M9 6v12M15 6v12"/>',
    play: '<path d="M8 5.5v13l10-6.5z"/>',
    plus: '<path d="M12 5v14M5 12h14"/>',
    bolt: '<path d="M13 3L5 13.5h6L10 21l8-10.5h-6z"/>',
    home: '<path d="M3.5 11L12 4l8.5 7"/><path d="M6 9.5V20h12V9.5"/>',
    globe: '<circle cx="12" cy="12" r="8.5"/><path d="M3.5 12h17M12 3.5c2.5 2.6 3.6 5.4 3.6 8.5s-1.1 5.9-3.6 8.5c-2.5-2.6-3.6-5.4-3.6-8.5s1.1-5.9 3.6-8.5z"/>',
    swap: '<path d="M5 8h13l-3.5-3.5"/><path d="M19 16H6l3.5 3.5"/>',
    gear: '<circle cx="12" cy="12" r="3.2"/><path d="M12 2.5v2.6M12 18.9v2.6M2.5 12h2.6M18.9 12h2.6M5.3 5.3l1.8 1.8M16.9 16.9l1.8 1.8M18.7 5.3l-1.8 1.8M7.1 16.9l-1.8 1.8"/>'
  };
  function icon(name, sw) {
    return '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="' + (sw || 2) + '" stroke-linecap="round" stroke-linejoin="round">' + (ICONS[name] || '') + '</svg>';
  }

  // page header: title + optional right element; back=true shows a back link to #/settings
  function top(title, right, back) {
    var kids = [];
    if (back) {
      var b = h('button', { class: 'back', 'aria-label': '返回', html: icon('back') });
      b.addEventListener('click', function () { if (history.length > 1) history.back(); else location.hash = '#/settings'; });
      kids.push(h('div', { style: 'display:flex;align-items:center;gap:2px;min-width:0' }, [b, h('h1', {}, [title])]));
    } else kids.push(h('h1', {}, [title]));
    if (right) kids.push(right);
    return h('div', { class: 'top' }, kids);
  }

  function sec(title, linkText, onLink) {
    var kids = [h('h2', {}, [title])];
    if (linkText) { var a = h('button', { class: 'link' }, [linkText]); a.addEventListener('click', onLink); kids.push(a); }
    return h('div', { class: 'sec' }, kids);
  }

  function note(text, kind) {
    return h('div', { class: 'note' + (kind ? ' ' + kind : '') }, [
      h('span', { html: icon(kind === 'warn' || kind === 'err' ? 'warn' : 'info') }), h('span', {}, [text])
    ]);
  }

  // switch: onToggle(newValue, el) may return a Promise; on rejection the switch rolls back
  function sw(checked, onToggle, label) {
    var s = h('div', { class: 'switch', role: 'switch', 'aria-checked': checked ? 'true' : 'false', tabindex: '0', 'aria-label': label || '' }, [h('div', { class: 'knob' })]);
    function t(e) {
      if (e) e.stopPropagation();
      if (s.getAttribute('aria-disabled') === 'true') return;
      var nv = s.getAttribute('aria-checked') !== 'true';
      s.setAttribute('aria-checked', nv ? 'true' : 'false');
      var r = onToggle(nv, s);
      if (r && r.then) {
        s.setAttribute('aria-disabled', 'true');
        r.then(function () { s.removeAttribute('aria-disabled'); }, function (err) {
          s.removeAttribute('aria-disabled');
          s.setAttribute('aria-checked', nv ? 'false' : 'true');
          w.toast('设置未保存：' + (err && err.message || err), 'err');
        });
      }
    }
    s.addEventListener('click', t);
    s.addEventListener('keydown', function (e) { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); t(); } });
    return s;
  }

  // segmented control: opts [[value,label]...]
  function seg(opts, val, onChange, label) {
    var el = h('div', { class: 'seg', role: 'tablist', 'aria-label': label || '' });
    opts.forEach(function (o) {
      var b = h('button', { role: 'tab', 'aria-selected': o[0] === val ? 'true' : 'false' }, [o[1]]);
      b.addEventListener('click', function () {
        if (b.getAttribute('aria-selected') === 'true') return;
        el.querySelectorAll('button').forEach(function (x) { x.setAttribute('aria-selected', x === b ? 'true' : 'false'); });
        onChange(o[0]);
      });
      el.appendChild(b);
    });
    // one indicator glides between options instead of each button flipping its background
    var ind = h('i', { class: 'seg-ind', 'aria-hidden': 'true' });
    el.insertBefore(ind, el.firstChild);
    el.classList.add('glide');
    ind.style.width = 'calc((100% - 8px - ' + (opts.length - 1) * 2 + 'px) / ' + opts.length + ')';
    function place(noAnim) {
      var idx = -1;
      el.querySelectorAll('button').forEach(function (x, i) { if (x.getAttribute('aria-selected') === 'true') idx = i; });
      if (noAnim) ind.style.transition = 'none';
      ind.style.opacity = idx < 0 ? '0' : '1';
      ind.style.transform = 'translateX(calc(' + Math.max(idx, 0) + ' * (100% + 2px)))';
      if (noAnim) { void ind.offsetWidth; ind.style.transition = ''; }
    }
    el.addEventListener('click', function () { place(); });
    el.select = function (v) {
      el.querySelectorAll('button').forEach(function (x, i) { x.setAttribute('aria-selected', opts[i][0] === v ? 'true' : 'false'); });
      place();
    };
    place(true);
    return el;
  }

  // list row. o: {k, small, v, mono, right(el), onClick, chev}
  function li(o) {
    var kEl = h('div', { class: 'k' }, [o.k]);
    if (o.small) kEl.appendChild(h('small', {}, [o.small]));
    var kids = [kEl];
    if (o.right) kids.push(o.right);
    else if (o.v != null || o.onClick) {
      var v = h('span', { class: 'v' + (o.mono ? ' mono' : '') + (o.tone ? ' tone-' + o.tone : '') }, [o.v == null ? '' : String(o.v)]);
      if (o.onClick && o.chev !== false) v.appendChild(h('span', { class: 'chev' }, ['›']));
      kids.push(v);
    }
    var row = h(o.onClick ? 'button' : 'div', { class: 'li' + (o.onClick ? ' tap' : ''), type: o.onClick ? 'button' : null }, kids);
    if (!o.onClick) row.removeAttribute('type');
    if (o.onClick) row.addEventListener('click', o.onClick);
    row.setV = function (t) { var x = row.querySelector('.v'); if (x) x.firstChild.textContent = t; };
    return row;
  }
  function grp(rows) { return h('div', { class: 'grp' }, rows); }

  // option picker sheet: opts [[value,label,desc]]
  function pick(title, opts, val, onPick, desc) {
    var box = h('div', {}, [h('h3', {}, [title])]);
    if (desc) box.appendChild(h('div', { class: 'small' }, [desc]));
    var s;
    opts.forEach(function (o) {
      var lab = h('span', {}, [o[1]]);
      if (o[2]) lab.appendChild(h('small', {}, [o[2]]));
      var b = h('button', { class: 'opt', 'aria-selected': o[0] === val ? 'true' : 'false' }, [lab, h('span', { class: 'ok-ic', html: icon('check', 2.4) })]);
      b.querySelector('.ok-ic svg').setAttribute('width', '18'); b.querySelector('.ok-ic svg').setAttribute('height', '18');
      b.addEventListener('click', function () { s.close(); if (o[0] !== val) onPick(o[0]); });
      box.appendChild(b);
    });
    s = w.sheet(box);
    return s;
  }

  // numeric input sheet
  function numberSheet(title, val, min, max, unit, onSave, desc) {
    var inp = h('input', { class: 'inp', type: 'number', inputmode: 'numeric', min: '' + min, max: '' + max, value: '' + val, style: 'width:100%' });
    var btn = h('button', { class: 'btn primary block mt12' }, ['保存']);
    var box = h('div', {}, [h('h3', {}, [title]), desc ? h('div', { class: 'small' }, [desc]) : null, inp,
      h('div', { class: 'small mt8' }, ['范围 ' + min + '–' + max + (unit ? ' ' + unit : '')]), btn]);
    var s = w.sheet(box);
    btn.addEventListener('click', function () {
      var n = parseInt(inp.value, 10);
      if (isNaN(n) || n < min || n > max) { w.toast('请输入 ' + min + '–' + max + ' 之间的整数', 'warn'); return; }
      s.close(); onSave(n);
    });
    setTimeout(function () { try { inp.focus(); } catch (e) {} }, 300);
    return s;
  }

  function confirmSheet(title, desc, okText, onOk, danger) {
    var ok = h('button', { class: 'btn ' + (danger ? 'danger' : 'primary') + ' grow' }, [okText || '确定']);
    var no = h('button', { class: 'btn ghost grow' }, ['取消']);
    var s = w.sheet(h('div', {}, [h('h3', {}, [title]), h('div', { class: 'small' }, [desc]), h('div', { class: 'gap8 mt12' }, [no, ok])]));
    no.addEventListener('click', function () { s.close(); });
    ok.addEventListener('click', function () { s.close(); onOk(); });
  }

  function fmtBytes(n) {
    n = Number(n) || 0;
    if (n < 1024) return n.toFixed(0) + ' B';
    if (n < 1048576) return (n / 1024).toFixed(n < 10240 ? 1 : 0) + ' KB';
    if (n < 1073741824) return (n / 1048576).toFixed(2) + ' MB';
    return (n / 1073741824).toFixed(2) + ' GB';
  }
  function fmtUptime(s) {
    s = parseInt(s || 0, 10);
    if (s < 60) return s + ' 秒';
    var dd = Math.floor(s / 86400), hh = Math.floor((s % 86400) / 3600), m = Math.floor((s % 3600) / 60);
    if (dd) return dd + ' 天 ' + hh + ' 小时';
    if (hh) return hh + ' 小时 ' + m + ' 分';
    return m + ' 分钟';
  }

  var MODES = {
    tun: { name: 'TUN', desc: 'TCP + UDP 经虚拟网卡', long: 'TUN 网卡 + 策略路由，TCP / UDP 全接管。需 /dev/net/tun。' },
    tproxy: { name: 'TPROXY', desc: 'TCP + UDP 透明代理', long: 'iptables TPROXY 转发 TCP / UDP。需 xt_TPROXY。' },
    redirect: { name: 'REDIRECT', desc: '仅 TCP，UDP 直连', long: '仅转发 TCP，UDP 直连。兼容性最好。' },
    mixed: { name: '混合', desc: 'TCP 走 REDIRECT，UDP 走 TUN', long: 'TCP 走 REDIRECT，UDP 走 TUN。适合无 TPROXY 的内核。' }
  };

  // round icon button for page headers
  function ib(name, onClick, label, cls) {
    var b = h('button', { class: 'ib' + (cls ? ' ' + cls : ''), type: 'button', 'aria-label': label || name, html: icon(name, 2) });
    if (onClick) b.addEventListener('click', onClick);
    b.setIcon = function (n) { b.innerHTML = icon(n, 2); };
    return b;
  }
  // header with a row of icon buttons on the right
  function topBar(title, btns, back) {
    return top(title, btns && btns.length ? h('div', { class: 'ibs' }, btns) : null, back);
  }
  // latency colour: ok < 150 ms, warn < 400 ms, fail = timeout / 0
  function delayTone(ms) { ms = Number(ms) || 0; return ms <= 0 ? 'fail' : ms < 150 ? 'ok' : ms < 400 ? 'warn' : 'fail'; }
  function delayText(ms) { ms = Number(ms) || 0; return ms <= 0 ? '超时' : ms + ' ms'; }
  function fmtSpeed(n) {
    n = Number(n) || 0;
    if (n < 1024) return [n.toFixed(0), 'B/s'];
    if (n < 1048576) return [(n / 1024).toFixed(n < 102400 ? 1 : 0), 'KB/s'];
    return [(n / 1048576).toFixed(n < 104857600 ? 1 : 0), 'MB/s'];
  }
  var PTYPE = { Hysteria2: 'Hy2', Hysteria: 'Hy', Shadowsocks: 'SS', ShadowsocksR: 'SSR', Vless: 'VLESS', Vmess: 'VMess', Trojan: 'Trojan',
    Tuic: 'TUIC', WireGuard: 'WireGuard', Socks5: 'SOCKS5', Http: 'HTTP', Snell: 'Snell', AnyTLS: 'AnyTLS', Ssh: 'SSH', Mieru: 'Mieru',
    Direct: 'DIRECT', Reject: 'REJECT', RejectDrop: 'REJECT', Pass: 'PASS', Compatible: 'COMPATIBLE' };
  function ptype(t) { return PTYPE[t] || t || ''; }
  var GROUP_T = { Selector: 1, URLTest: 1, Fallback: 1, LoadBalance: 1, Relay: 1 };
  function isGroup(p) { return !!(p && GROUP_T[p.type]); }
  // region code for an exit badge, from the node name
  var REG = [[/香港|港|\bHK\b|Hong ?Kong|🇭🇰/i, 'HK'], [/台湾|台灣|台|\bTW\b|Taiwan|🇹🇼/i, 'TW'], [/日本|东京|大阪|\bJP\b|Japan|Tokyo|🇯🇵/i, 'JP'],
    [/新加坡|狮城|\bSG\b|Singapore|🇸🇬/i, 'SG'], [/美国|美國|洛杉矶|硅谷|\bUS\b|United States|America|🇺🇸/i, 'US'], [/韩国|韓國|首尔|\bKR\b|Korea|🇰🇷/i, 'KR'],
    [/英国|伦敦|\bUK\b|\bGB\b|London|Britain|🇬🇧/i, 'UK'], [/德国|\bDE\b|Germany|🇩🇪/i, 'DE'], [/法国|\bFR\b|France|🇫🇷/i, 'FR'],
    [/加拿大|\bCA\b|Canada|🇨🇦/i, 'CA'], [/澳大利亚|澳洲|\bAU\b|Australia|🇦🇺/i, 'AU'], [/俄罗斯|\bRU\b|Russia|🇷🇺/i, 'RU'], [/印度|\bIN\b|India|🇮🇳/i, 'IN']];
  function region(name, type) {
    if (type === 'Direct' || name === 'DIRECT') return '直';
    for (var i = 0; i < REG.length; i++) if (REG[i][0].test(name || '')) return REG[i][1];
    return (String(name || '?').replace(/[^A-Za-z0-9\u4e00-\u9fa5]/g, '').slice(0, 2) || '?').toUpperCase();
  }
  // display name without emoji (flags etc.); the real name is still used for API calls
  var EMO = /[\u{1F1E6}-\u{1F1FF}\u{1F300}-\u{1FAFF}\u{2600}-\u{27BF}\u{2B00}-\u{2BFF}\u{FE0F}\u{200D}\u{20E3}\u{E0020}-\u{E007F}]/gu;
  function dname(n) {
    var s = String(n == null ? '' : n), t = s.replace(EMO, '').replace(/\s{2,}/g, ' ').trim();
    return t || s;
  }
  function ago(ts) {
    var t = Date.parse(ts || ''); if (!t) return '';
    var s = Math.max(0, (Date.now() - t) / 1000);
    if (s < 90) return '刚刚更新';
    if (s < 3600) return Math.round(s / 60) + ' 分钟前更新';
    if (s < 86400) return Math.round(s / 3600) + ' 小时前更新';
    if (s < 172800) return '昨天更新';
    return Math.round(s / 86400) + ' 天前更新';
  }

  w.UI = { ib: ib, topBar: topBar, delayTone: delayTone, delayText: delayText, fmtSpeed: fmtSpeed, ptype: ptype, isGroup: isGroup, region: region, dname: dname, ago: ago, icon: icon, top: top, sec: sec, note: note, sw: sw, seg: seg, li: li, grp: grp, pick: pick, numberSheet: numberSheet, confirmSheet: confirmSheet, fmtBytes: fmtBytes, fmtUptime: fmtUptime, MODES: MODES };
})(window, document);
