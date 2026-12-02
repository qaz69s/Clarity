/* views/mode.js — 代理模式: TUN / TPROXY / REDIRECT / 混合 (TUN 路由由模块设置), 端口(取自配置), 流量范围, 分应用, 高级 */
(function (w, d) {
  'use strict';
  w.Views = w.Views || {};

  var S = {}, P = {}, running = false, appsCount = 0;

  function render(root) {
    var UI = w.UI, h = w.h;
    var pill = h('span', { class: 'pill' }, ['读取中']);
    root.appendChild(UI.top('代理模式', pill, true));
    var body = h('div', {}); root.appendChild(body);
    var busy = '', seq = 0, chain = Promise.resolve();

    function take(d) {
      if (!d || !d.settings) return false;
      S = d.settings || {}; P = d.proxy || {}; running = !!(d.core && d.core.running); appsCount = d.apps_count || 0;
      return true;
    }
    function chkOf() { return P && P.ok === false ? { ok: false, message: P.message } : { ok: true }; }

    // paint immediately from the last snapshot, then refresh in the background
    if (take(w.API.modeCache)) paint(chkOf());
    else body.appendChild(h('div', { class: 'skeleton-block' }, []));
    w.API.uiMode().then(function (d) {
      if (busy) return;              // an action already returned fresher data
      if (take(d)) paint(chkOf());
    }, function (e) {
      if (!w.API.modeCache) { body.innerHTML = ''; body.appendChild(h('div', { class: 'error-state' }, ['加载失败：' + (e && e.message || e)])); }
    });

    function curMode() { var m = S.PROXY_MODE || 'tproxy'; return UI.MODES[m] ? m : 'tproxy'; }

    function paintPill(chk) {
      var m = curMode();
      if (busy) { pill.textContent = busy; pill.className = 'pill busy'; return; }
      if (chk && chk.ok === false) { pill.textContent = '配置不匹配'; pill.className = 'pill warn'; }
      else if (!running) { pill.textContent = '未运行'; pill.className = 'pill'; }
      else if (P.active) { pill.textContent = '规则已生效'; pill.className = 'pill ok'; }
      else { pill.textContent = '规则未生效'; pill.className = 'pill err'; }
    }

    // Run one action: update the page at once (optimistic), then do the work in
    // ONE script call; actions are serialized so a fast double tap can't race.
    function act(label, optimistic, call, okMsg) {
      var my = ++seq;
      optimistic();
      busy = label; paint(); 
      chain = chain.then(function () { return call(); }).then(function (d) {
        if (my !== seq) return;      // a newer action will repaint
        busy = '';
        take(d); paint(chkOf());
        if (d && d.apply_error) w.toast(d.apply_error, 'err', 6000);
        else if (P.ok === false) w.toast('配置不满足该模式要求，详见页面提示', 'warn');
        else if (okMsg) w.toast(typeof okMsg === 'function' ? okMsg() : okMsg, 'ok');
      }, function (e) {
        if (my === seq) { busy = ''; paint(); }
        w.toast('操作失败：' + (e && e.message || e), 'err');
      });
      return chain;
    }

    // how: '' = save only, 'reload' = re-apply iptables rules, 'restart' = runtime config changed
    function save(kv, how) {
      if (how === true) how = 'reload';
      if (how === 'reload' && !running) how = '';
      if (how === 'restart' && !running) how = '';
      return act(how === 'restart' ? '正在重启…' : (how ? '应用中…' : '保存中…'),
        function () { Object.keys(kv).forEach(function (k) { S[k] = String(kv[k]); }); },
        function () { return w.API.uiSet(kv, how); },
        function () { return running ? '已应用' : '已保存，重启后生效'; });
    }
    var lastChk = null;
    function paint(chk) {
      if (chk === undefined) chk = lastChk; else lastChk = chk;
      var y = w.scrollY;
      body.innerHTML = '';
      var m = curMode();
      paintPill(chk);

      body.appendChild(UI.seg([['tun', 'TUN'], ['tproxy', 'TPROXY'], ['redirect', 'REDIRECT'], ['mixed', '混合']], m, function (v) {
        if (v === curMode()) return;
        var wasRunning = running;
        act(wasRunning ? '切换中…' : '保存中…', function () { S.PROXY_MODE = v; },
          function () { return w.API.uiSwitch(v); },
          function () { return running ? ('已切换到 ' + UI.MODES[v].name + ' 模式') : (wasRunning ? '切换后内核未能启动，请查看日志' : ('已切换到 ' + UI.MODES[v].name + ' 模式，重启后生效')); });
      }, '代理模式'));

      body.appendChild(UI.note(UI.MODES[m].long));
      if (chk && chk.ok === false && chk.message) body.appendChild(UI.note(chk.message, 'warn'));

      // ---- runtime config ----
      var ov = S.CONFIG_OVERRIDE !== 'off';
      var DNSM = [['config', '沿用配置', '使用 config.yaml 中的 enhanced-mode'], ['fake-ip', 'Fake-IP', '返回虚拟地址，解析快、规则匹配稳定'], ['redir-host', '真实 IP', '返回真实解析结果，自动启用域名嗅探（sniffer）']];
      var dnsLabel = function (v) { return (DNSM.filter(function (x) { return x[0] === v; })[0] || DNSM[0])[1]; };
      body.appendChild(UI.sec('运行配置'));
      var ovRows = [
        UI.li({ k: '按模式调整配置', small: '生成运行副本，不改原文件', right: UI.sw(ov, function (v) { return save({ CONFIG_OVERRIDE: v ? 'on' : 'off' }, 'restart'); }, '按模式调整配置') })
      ];
      if (ov) {
        ovRows.push(UI.li({ k: 'DNS 模式', v: dnsLabel(S.DNS_MODE || 'config'), onClick: function () {
          UI.pick('DNS 模式', DNSM, S.DNS_MODE || 'config', function (v) { save({ DNS_MODE: v }, 'restart'); });
        } }));
        ovRows.push(UI.li({ k: '查看调整内容', small: '与 config.yaml 的差异', v: '', onClick: showDiff }));
      }
      body.appendChild(UI.grp(ovRows));

      // ---- inbound ports ----
      body.appendChild(UI.sec('入站端口'));
      var rows = [];
      var portRow = function (label, key, cur, def) {
        if (!cur && ov) cur = String(S[key] || def);   // override fills it in; shown before the core reports back
        return UI.li({ k: label, small: ov ? '未设置时用模块默认值' : '取自 config.yaml', v: cur ? cur : '未设置', mono: !!cur,
          onClick: ov ? function () {
            UI.numberSheet(label, S[key] || def, 1024, 65535, '', function (n) { save((function () { var o = {}; o[key] = n; return o; })(), 'restart'); },
              '以 config.yaml 为准。');
          } : null });
      };
      if (m === 'tproxy') rows.push(portRow('tproxy-port', 'TPROXY_PORT', P.tproxy_port, 7893));
      if (m === 'redirect' || m === 'mixed') rows.push(portRow('redir-port', 'REDIR_PORT', P.redir_port, 7892));
      if (m === 'tun' || m === 'mixed') rows.push(UI.li({ k: 'TUN 网卡', small: ov ? 'auto-route 关闭，由模块接管路由' : '取自 config.yaml 的 tun.device', v: S.TUN_DEVICE || 'clarity0', mono: true }));
      rows.push(UI.li({ k: 'DNS 监听', small: 'dns.listen', v: P.dns_port ? (':' + P.dns_port) : '未设置', mono: !!P.dns_port }));
      body.appendChild(UI.grp(rows));


      // ---- self test ----
      body.appendChild(UI.grp([UI.li({ k: '连通性自检', small: '端口 · 规则 · 路由 · 命中', v: '', onClick: runSelftest })]));

      // ---- traffic scope ----
      body.appendChild(UI.sec('流量范围'));
      var scope = [];
      scope.push.apply(scope, [
        UI.li({ k: 'DNS 劫持', small: P.dns_port ? ('将 53 端口查询重定向至 :' + P.dns_port) : '需在 config.yaml 设置 dns.listen', right: UI.sw(S.DNS_HIJACK !== 'off', function (v) { return save({ DNS_HIJACK: v ? 'on' : 'off' }, true); }, 'DNS 劫持') }),
        UI.li({ k: '代理 IPv6', small: '关闭时 IPv6 流量直连；开启后入站端口对局域网开放', right: UI.sw(S.PROXY_IPV6 === 'on', function (v) { return save({ PROXY_IPV6: v ? 'on' : 'off' }, ov ? 'restart' : true); }, '代理 IPv6') }),
        UI.li({ k: '局域网直连', small: '私有 / 保留地址直连', right: UI.sw(S.BYPASS_LAN !== 'off', function (v) { return save({ BYPASS_LAN: v ? 'on' : 'off' }, true); }, '局域网直连') }),
        UI.li({ k: '代理共享网络', small: '热点 · USB · 蓝牙', right: UI.sw(S.PROXY_HOTSPOT === 'on', function (v) { return save({ PROXY_HOTSPOT: v ? 'on' : 'off' }, ov ? 'restart' : true); }, '代理共享网络') })
      ]);
      if (S.PROXY_IPV6 !== 'on') scope.push(UI.li({ k: '阻止 IPv6 绕过', small: '阻断公网 IPv6，回落 IPv4', right: UI.sw(S.IPV6_BLOCK !== 'off', function (v) { return save({ IPV6_BLOCK: v ? 'on' : 'off' }, true); }, '阻止 IPv6 绕过') }));
      if (m === 'redirect') scope.push(UI.li({ k: '阻止 QUIC', small: '阻断 UDP 443，回落 TCP 走代理', right: UI.sw(S.QUIC_BLOCK !== 'off', function (v) { return save({ QUIC_BLOCK: v ? 'on' : 'off' }, true); }, '阻止 QUIC') }));
      body.appendChild(UI.grp(scope));

      // ---- per-app ----
      var appSec = UI.sec('分应用代理');
      body.appendChild(appSec);
      var APPM = { off: '全部应用', blacklist: '黑名单', whitelist: '白名单' };
      var appRow = UI.li({ k: '代理范围', v: APPM[S.APP_MODE || 'off'] || '全部应用', onClick: function () {
        UI.pick('代理范围', [['off', '全部应用', '全部应用走代理'], ['blacklist', '黑名单', '名单内直连，其余走代理'], ['whitelist', '白名单', '仅名单内走代理']], S.APP_MODE || 'off', function (v) {
          save({ APP_MODE: v }, true);
        });
      } });
      var listRow = UI.li({ k: '应用名单', small: '按包名匹配，含所有用户', v: appsCount + ' 个应用', onClick: openApps });
      body.appendChild(UI.grp(S.APP_MODE && S.APP_MODE !== 'off' ? [appRow, listRow] : [appRow]));
      // 从「设置 › 分应用代理」进入时直接定位到本节
      if (w.__focus && w.__focus.k === 'apps' && Date.now() - w.__focus.t < 4000) {
        setTimeout(function () {
          try { appSec.scrollIntoView({ block: 'start', behavior: 'smooth' }); } catch (e) { appSec.scrollIntoView(true); }
        }, 80);
      }

      // ---- advanced ----
      body.appendChild(UI.sec('高级'));
      var adv = [];
      if (m !== 'redirect') {
        adv.push(UI.li({ k: '路由标记 fwmark', v: S.FWMARK || '0x20', mono: true, onClick: function () { editMark(); } }));
        adv.push(UI.li({ k: '策略路由表', v: S.ROUTE_TABLE || '2024', mono: true, onClick: function () {
          UI.numberSheet('策略路由表', S.ROUTE_TABLE || 2024, 100, 65000, '', function (n) { save({ ROUTE_TABLE: n }, true); }, '请避免与系统已用的路由表编号冲突。');
        } }));
      }
      adv.push(UI.li({ k: '内核运行组', small: '跳过内核自身流量，防回环', v: 'GID ' + (S.CORE_GID || '3005'), mono: true }));
      adv.push(UI.li({ k: 'routing-mark', small: '取自 config.yaml，一般无需设置', v: P.routing_mark || '未设置', mono: true }));
      body.appendChild(UI.grp(adv));
      if (y) w.scrollTo(0, y);
    }

    function runSelftest() {
      var box = h('div', { class: 'mt12' }, [h('div', { class: 'empty' }, ['正在检查…'])]);
      w.sheet(h('div', {}, [h('h3', {}, ['连通性自检']), h('div', { class: 'small' }, ['只读，不改动配置。']), box]));
      w.API.selfTest().then(function (list) {
        box.innerHTML = '';
        if (!list || !list.length) { box.appendChild(h('div', { class: 'empty' }, ['未获得结果'])); return; }
        var LV = { ok: '正常', warn: '注意', fail: '异常', info: '' };
        box.appendChild(UI.grp(list.map(function (it) {
          return UI.li({ k: it.k, small: it.v, v: LV[it.lv] || '', tone: it.lv });
        })));
      }, function (e) { box.innerHTML = ''; box.appendChild(h('div', { class: 'empty' }, ['检查失败：' + (e && e.message || e)])); });
    }

    function showDiff() {
      var pre = h('pre', { class: 'log', style: 'height:auto;max-height:55vh;margin-top:8px;white-space:pre-wrap' }, ['正在生成…']);
      w.sheet(h('div', {}, [h('h3', {}, ['运行配置调整']), h('div', { class: 'small' }, ['「+」运行副本新增，「-」原配置被替换。']), pre]));
      w.API.overrideDiff().then(function (t) {
        var lines = String(t || '').split('\n').filter(function (l) { return /^[+-]/.test(l) && !/^(\+\+\+|---)/.test(l); });
        pre.textContent = lines.length ? lines.join('\n') : '无需调整，与 config.yaml 一致。';
      }, function (e) { pre.textContent = '读取失败：' + (e && e.message || e); });
    }

    function editMark() {
      var inp = h('input', { class: 'inp', value: S.FWMARK || '0x20', style: 'width:100%', autocapitalize: 'off' });
      var btn = h('button', { class: 'btn primary block mt12' }, ['保存']);
      var s = w.sheet(h('div', {}, [h('h3', {}, ['路由标记 fwmark']), h('div', { class: 'small' }, ['十六进制或十进制，不可与 routing-mark 相同。']), inp, btn]));
      btn.addEventListener('click', function () {
        var v = (inp.value || '').trim();
        if (!/^(0x[0-9a-fA-F]{1,8}|[0-9]{1,10})$/.test(v)) { w.toast('格式不正确', 'warn'); return; }
        if (P.routing_mark && String(Number(v)) === String(Number(P.routing_mark))) { w.toast('不能与 routing-mark 相同', 'warn'); return; }
        s.close(); save({ FWMARK: v }, true);
      });
    }

    function openApps() {
      var list = h('div', {}, [h('div', { class: 'empty' }, ['正在读取已安装应用…'])]);
      var filter = h('input', { class: 'inp', placeholder: '搜索包名', style: 'width:100%;margin:6px 0 4px', autocapitalize: 'off' });
      var saveBtn = h('button', { class: 'btn primary block mt12' }, ['保存名单']);
      var s = w.sheet(h('div', {}, [h('h3', {}, ['应用名单']), h('div', { class: 'small' }, [S.APP_MODE === 'whitelist' ? '仅勾选的应用走代理。' : '勾选的应用直连。']), filter, list, saveBtn]));
      var apps = [];
      function draw() {
        var q = (filter.value || '').trim().toLowerCase();
        list.innerHTML = '';
        var shown = apps.filter(function (a) { return !q || a.pkg.toLowerCase().indexOf(q) >= 0; })
          .sort(function (a, b) { return (b.sel - a.sel) || (a.pkg < b.pkg ? -1 : 1); }).slice(0, 300);
        if (!shown.length) { list.appendChild(h('div', { class: 'empty' }, ['没有匹配的应用'])); return; }
        shown.forEach(function (a) {
          list.appendChild(h('div', { class: 'list-item' }, [h('div', { class: 'mono', style: 'font-size:13px' }, [a.pkg]),
            w.UI.sw(a.sel, function (v) { a.sel = v; }, a.pkg)]));
        });
      }
      filter.addEventListener('input', draw);
      w.API.appsList().then(function (a) { apps = (a || []).map(function (x) { return { pkg: x.pkg, sel: !!x.sel }; }); draw(); },
        function (e) { list.innerHTML = ''; list.appendChild(h('div', { class: 'empty' }, ['读取失败：' + (e && e.message || e)])); });
      saveBtn.addEventListener('click', function () {
        var sel = apps.filter(function (a) { return a.sel; }).map(function (a) { return a.pkg; });
        saveBtn.setAttribute('disabled', 'disabled');
        w.API.appsSave(sel).then(function () {
          s.close(); appsCount = sel.length;
          if (running) return save({}, 'reload');
          paint(); w.toast('名单已保存（' + sel.length + ' 个应用）', 'ok');
        }, function (e) { saveBtn.removeAttribute('disabled'); w.toast('保存失败：' + (e && e.message || e), 'err'); });
      });
    }
  }

  w.Views.mode = { render: render };
})(window, document);
