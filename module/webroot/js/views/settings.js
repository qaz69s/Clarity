/* views/settings.js — 订阅与设置: 流量/到期一目了然，代理方式集中 (v1.8.0) */
(function (w, d) {
  'use strict';
  w.Views = w.Views || {};
  var alive = false;

  var DNSM = { config: '沿用配置', 'fake-ip': 'fake-ip', 'redir-host': 'redir-host' };
  var MODE_SHORT = { tun: 'TUN', tproxy: 'TPROXY', redirect: 'REDIRECT', mixed: '混合' };

  function render(root) {
    var UI = w.UI, h = w.h;
    alive = true;
    root.appendChild(UI.topBar('订阅与设置', [UI.ib('plus', importSheet, '导入订阅配置')]));
    var subBox = h('div', {}, [h('div', { class: 'skeleton-block', style: 'height:92px' })]);
    root.appendChild(subBox);
    var body = h('div', {});
    root.appendChild(body);

    var S = {}, running = false, appsCount = 0;

    // ---------------- subscriptions (proxy-providers) ----------------
    function loadSubs() {
      w.API.status().then(function (s) {
        running = !!s.running;
        if (!running) { subBox.innerHTML = ''; subBox.appendChild(UI.note('内核未运行')); return; }
        return Promise.all([w.API.providers(), w.API.proxies().catch(function () { return {}; })]).then(function (r) {
          paintSubs((r[0] && r[0].providers) || {}, (r[1] && r[1].proxies) || {});
        });
      }).catch(function (e) {
        subBox.innerHTML = '';
        subBox.appendChild(UI.note('无法读取订阅：' + ((e && e.message) || e), 'warn'));
      });
    }

    function exitNode(P) {
      var all = (P.GLOBAL && P.GLOBAL.all) || [], cur = null, n = 0;
      for (var i = 0; i < all.length && !cur; i++) if (P[all[i]] && P[all[i]].type === 'Selector') cur = all[i];
      while (cur && UI.isGroup(P[cur]) && n++ < 12) cur = P[cur].now;
      return cur;
    }

    function paintSubs(prov, P) {
      if (!alive) return;
      subBox.innerHTML = '';
      var ex = exitNode(P);
      var names = Object.keys(prov).filter(function (k) {
        var p = prov[k]; return p && p.vehicleType !== 'Compatible' && k !== 'default';
      });
      if (!names.length) {
        subBox.appendChild(h('div', { class: 'card2 sub muted' }, [h('b', {}, ['未使用订阅']),
          h('div', { class: 'small' }, ['未配置 proxy-providers，点 + 导入订阅。'])]));
        return;
      }
      names.forEach(function (k) {
        var p = prov[k], info = p.subscriptionInfo || null;
        var inUse = ex && (p.proxies || []).some(function (x) { return x.name === ex; });
        var kids = [h('div', { class: 'sub-h' }, [h('b', {}, [k]), h('span', { class: 'badge2 ' + (inUse ? 'ok' : '') }, [inUse ? '使用中' : '待机'])])];
        var right = [];
        if (info && info.Expire) right.push(new Date(info.Expire * 1000).toISOString().slice(0, 10) + ' 到期');
        else if (info) right.push('长期');
        var ag = UI.ago(p.updatedAt); if (ag) right.push(ag);
        if (info && info.Total) {
          var used = (info.Upload || 0) + (info.Download || 0), pct = Math.min(100, used / info.Total * 100);
          kids.push(h('div', { class: 'bar' }, [h('i', { style: 'width:' + pct.toFixed(1) + '%' + (pct > 90 ? ';background:var(--error)' : '') })]));
          kids.push(h('div', { class: 'sub-f' }, [h('span', {}, ['已用 ' + gb(used) + ' / ' + gb(info.Total)]), h('span', {}, [right.join(' · ')])]));
        } else {
          kids.push(h('div', { class: 'sub-f' }, [h('span', {}, [(p.proxies || []).length + ' 个节点' + (p.vehicleType === 'HTTP' ? '' : ' · 本地')]), h('span', {}, [right.join(' · ')])]));
        }
        var card = h('button', { class: 'card2 sub', type: 'button' }, kids);
        card.addEventListener('click', function () { subSheet(k, p); });
        subBox.appendChild(card);
      });
    }
    function gb(n) {
      n = Number(n) || 0;
      if (n >= 1073741824) { var g = n / 1073741824; return (g >= 100 ? g.toFixed(0) : g.toFixed(g >= 10 ? 1 : 2).replace(/\.?0+$/, '')) + ' GB'; }
      return UI.fmtBytes(n);
    }
    function subSheet(name, p) {
      var box = h('div', {}, [h('h3', {}, [name]), h('div', { class: 'small' }, [(p.proxies || []).length + ' 个节点 · ' + (p.vehicleType === 'HTTP' ? '远程订阅' : '本地文件') + (p.updatedAt ? ' · ' + UI.ago(p.updatedAt) : '')])]);
      var b = h('button', { class: 'btn primary block mt12' }, ['立即更新订阅']);
      if (p.vehicleType !== 'HTTP') b.setAttribute('disabled', 'disabled');
      box.appendChild(b);
      var s = w.sheet(box);
      b.addEventListener('click', function () {
        b.setAttribute('disabled', 'disabled'); b.innerHTML = ''; b.appendChild(h('span', { class: 'mini-spin' })); b.appendChild(d.createTextNode('正在更新'));
        w.API.updateProvider(name).then(function () { s.close(); w.toast('订阅已更新', 'ok'); loadSubs(); },
          function (e) { b.removeAttribute('disabled'); b.textContent = '重试'; w.toast('更新失败：' + (e && e.message || e), 'err', 5000); });
      });
    }

    function importSheet() {
      var inp = h('input', { class: 'inp', type: 'url', placeholder: 'https://…', style: 'width:100%' });
      var btn = h('button', { class: 'btn primary block mt12' }, ['下载并替换配置']);
      var box = h('div', {}, [h('h3', {}, ['导入订阅配置']), h('div', { class: 'small' }, ['下载 Clash / mihomo 配置替换 config.yaml，校验后自动备份，可回滚。']), inp, btn]);
      var s = w.sheet(box);
      btn.addEventListener('click', function () {
        var u = inp.value.trim();
        if (!/^https?:\/\//i.test(u)) { w.toast('请输入 http(s) 链接', 'warn'); return; }
        btn.setAttribute('disabled', 'disabled'); btn.innerHTML = ''; btn.appendChild(h('span', { class: 'mini-spin' })); btn.appendChild(d.createTextNode('正在下载'));
        w.API.configFetch(u).then(function (r) {
          var ok = r && r.status === 'ok';
          btn.removeAttribute('disabled'); btn.textContent = ok ? '完成' : '重试';
          w.toast(ok ? '配置已更新，重启内核后生效' : ((r && r.message) || '导入失败'), ok ? 'ok' : 'err', 5000);
          if (ok) s.close();
        }, function (e) { btn.removeAttribute('disabled'); btn.textContent = '重试'; w.toast('导入失败：' + (e && e.message || e), 'err'); });
      });
      setTimeout(function () { try { inp.focus(); } catch (e) {} }, 300);
    }

    // ---------------- proxy & module settings ----------------
    function save(kv, restart) {
      return w.API.uiSet(kv, restart && running ? 'restart' : null).then(function (r) {
        if (r && r.settings) S = r.settings; else Object.keys(kv).forEach(function (k) { S[k] = String(kv[k]); });
        if (r && r.apply_error) { w.toast(r.apply_error, 'err', 6000); }
        else if (restart && running) w.toast('已保存，内核已重启', 'ok');
        return r;
      });
    }

    function paint() {
      if (!alive) return;
      body.innerHTML = '';
      var mode = MODE_SHORT[S.PROXY_MODE] ? S.PROXY_MODE : 'tproxy', ipt = true;
      body.appendChild(UI.sec('代理方式'));
      var dnsRow = UI.li({ k: '透明代理模式', small: 'TUN / TPROXY / REDIRECT / 混合', v: MODE_SHORT[mode] || mode, onClick: function () { location.hash = '#/mode'; } });
      var dRow = UI.li({ k: 'DNS 模式', small: 'dns.enhanced-mode', v: DNSM[S.DNS_MODE || 'config'] || S.DNS_MODE, onClick: function () {
        UI.pick('DNS 模式', [['config', '沿用配置', '使用 config.yaml 中的设置'], ['fake-ip', 'fake-ip', '返回虚拟地址，响应最快'], ['redir-host', 'redir-host', '返回真实 IP，自动补充域名嗅探']],
          S.DNS_MODE || 'config', function (v) { dRow.setV(DNSM[v]); save({ DNS_MODE: v }, true).catch(function (e) { dRow.setV(DNSM[S.DNS_MODE || 'config']); w.toast('保存失败：' + (e && e.message || e), 'err'); }); });
      } });
      var rows = [dnsRow, dRow];
      if (ipt) rows.push(UI.li({ k: '代理 IPv6', small: S.PROXY_IPV6 === 'on' ? 'IPv6 流量经过代理' : '关闭时阻断，防绕过',
        right: UI.sw(S.PROXY_IPV6 === 'on', function (v) { return save({ PROXY_IPV6: v ? 'on' : 'off' }, true); }, '代理 IPv6') }));
      var APPM = { off: '未启用 · 全部走代理', blacklist: '黑名单 · 已排除 ' + appsCount + ' 个应用', whitelist: '白名单 · 仅 ' + appsCount + ' 个应用经过代理' };
      if (ipt) rows.push(UI.li({ k: '分应用代理', small: APPM[S.APP_MODE || 'off'] || APPM.off, v: '', onClick: function () { w.__focus = { k: 'apps', t: Date.now() }; location.hash = '#/mode'; } }));
      body.appendChild(UI.grp(rows));

      body.appendChild(UI.sec('模块'));
      var SMD = { stop_on_match: '名单内停止，其余启动', start_on_match: '仅名单内启动' };
      body.appendChild(UI.grp([
        UI.li({ k: '开机自启', small: 'service.sh 启动内核', right: UI.sw(S.ENABLE !== '0', function (v) { return save({ ENABLE: v ? '1' : '0' }); }, '开机自启') }),
        UI.li({ k: 'Wi‑Fi 智能启停', small: S.SMART === 'on' ? (SMD[S.SMART_MODE] || '已启用') : '按 Wi‑Fi 名单启停', v: S.SMART === 'on' ? '已启用' : '未启用', onClick: function () { location.hash = '#/smart'; } }),
        UI.li({ k: '编辑 config.yaml', small: '保存前校验，自动备份', v: '', onClick: function () { location.hash = '#/editor'; } }),
        UI.li({ k: '日志与诊断', small: '运行日志、连通性自检、导出诊断', v: '', onClick: function () { location.hash = '#/log'; } }),
        UI.li({ k: '通用设置', small: '外观 · 守护 · 内核 · 面板', v: '', onClick: function () { location.hash = '#/more'; } })
      ]));
      body.appendChild(h('div', { style: 'height:8px' }));
    }

    if (w.API.modeCache && w.API.modeCache.settings) { S = w.API.modeCache.settings; appsCount = w.API.modeCache.apps_count || 0; running = !!(w.API.modeCache.core && w.API.modeCache.core.running); paint(); }
    w.API.uiMode().then(function (r) {
      if (!alive || !r) return;
      S = r.settings || S; appsCount = r.apps_count || 0; running = !!(r.core && r.core.running);
      paint();
    }, function (e) { if (!body.firstChild) body.appendChild(h('div', { class: 'error-state' }, ['加载失败：' + (e && e.message || e)])); });
    loadSubs();
  }

  function unmount() { alive = false; }
  w.Views.settings = { render: render, unmount: unmount };
})(window, document);
