/* views/smart.js — 智能启停: 总开关、当前网络、命中动作、Wi-Fi 名单、其他网络、防抖 */
(function (w, d) {
  'use strict';
  w.Views = w.Views || {};

  var state = { settings: {}, smart: {}, list: [], loaded: false, detecting: false };

  function render(root) {
    var UI = w.UI, h = w.h;
    var master = h('span', {});
    root.appendChild(UI.top('智能启停', master, true));
    var nowBox = h('div', {}); root.appendChild(nowBox);
    var body = h('div', {}); root.appendChild(body);

    if (state.loaded) paintAll();
    Promise.all([w.API.readSettings(), w.API.ssidList()]).then(function (r) {
      state.settings = r[0] || {}; state.list = r[1] || []; state.loaded = true;
      paintAll();
      state.detecting = true; paintNow();
      w.API.smartStatus(true).then(function (s) { if (s && s.net) { state.smart = s; paintNow(); paintList(); } }, function () {});
      w.API.smartStatus(true, true).then(function (s) { state.smart = s || {}; }, function () {}).then(function () {
        state.detecting = false; if (nowBox.isConnected) { paintNow(); paintList(); }
      });
    }, function (e) {
      if (state.loaded) return;
      body.appendChild(h('div', { class: 'error-state' }, ['加载失败：' + (e && e.message || e)]));
    });

    var listGrp = null;

    function set(kv) {
      return w.API.smartSet(kv).then(function () { Object.keys(kv).forEach(function (k) { state.settings[k] = String(kv[k]); }); });
    }

    function paintAll() {
      master.innerHTML = '';
      master.appendChild(UI.sw(state.settings.SMART === 'on', function (v) {
        return set({ SMART: v ? 'on' : 'off' }).then(function () {
          w.toast(v ? '智能启停已启用' : '智能启停已关闭，已解除规则暂停', 'ok');
          paintNow();
        });
      }, '启用智能启停'));
      paintNow();
      body.innerHTML = '';

      var mode = state.settings.SMART_MODE === 'start_on_match' ? 'start_on_match' : 'stop_on_match';
      body.appendChild(UI.sec('连接名单内 Wi-Fi 时'));
      body.appendChild(UI.seg([['stop_on_match', '暂停代理'], ['start_on_match', '启动代理']], mode, function (v) {
        set({ SMART_MODE: v }).then(function () { w.toast(v === 'stop_on_match' ? '名单内网络将暂停代理' : '仅在名单内网络启动代理', 'ok'); paintAll(); }, function (e) { w.toast('设置失败：' + e.message, 'err'); });
      }, '命中动作'));
      body.appendChild(UI.note(mode === 'stop_on_match' ? '适用于家庭或办公网络已具备代理环境、无需本机代理的场景。' : '仅名单内网络启动代理。'));

      body.appendChild(UI.sec('Wi-Fi 名单', '＋ 添加当前网络', addCurrent));
      listGrp = h('div', { class: 'grp' }); body.appendChild(listGrp);
      paintList();

      body.appendChild(UI.sec('其他网络'));
      var ACT = [['start', '启动代理'], ['stop', '暂停代理'], ['keep', '保持当前状态']];
      var label = function (v) { var f = ACT.filter(function (a) { return a[0] === v; })[0]; return f ? f[1] : '保持当前状态'; };
      var cellRow = UI.li({ k: '移动数据', v: label(state.settings.SMART_ON_CELLULAR || 'start'), onClick: function () {
        UI.pick('使用移动数据时', ACT, state.settings.SMART_ON_CELLULAR || 'start', function (v) { set({ SMART_ON_CELLULAR: v }).then(function () { cellRow.setV(label(v)); }); });
      } });
      var noRow = UI.li({ k: '无网络连接', v: label(state.settings.SMART_ON_NO_NET || 'keep'), onClick: function () {
        UI.pick('无网络连接时', ACT, state.settings.SMART_ON_NO_NET || 'keep', function (v) { set({ SMART_ON_NO_NET: v }).then(function () { noRow.setV(label(v)); }); });
      } });
      var debRow = UI.li({ k: '切换防抖', small: '网络稳定后再执行', v: (state.settings.SMART_DEBOUNCE || '3') + ' 秒', onClick: function () {
        UI.numberSheet('切换防抖', state.settings.SMART_DEBOUNCE || 3, 1, 60, '秒', function (n) { set({ SMART_DEBOUNCE: n }).then(function () { debRow.setV(n + ' 秒'); }); });
      } });
      body.appendChild(UI.grp([cellRow, noRow, debRow]));
      body.appendChild(UI.note('SSID 可被仿冒，勿作安全策略。'));
    }

    function paintNow() {
      nowBox.innerHTML = '';
      var s = state.smart || {}, on = state.settings.SMART === 'on';
      var NET = { wifi: 'Wi-Fi', cellular: '移动数据', none: '无网络连接', unknown: '无法识别网络' };
      var title, desc, ic = 'wifi', tag = null;
      if (state.detecting && !s.net) { title = '正在识别当前网络'; desc = '读取 Wi-Fi 状态通常需要 1–2 秒'; }
      else if (s.net === 'wifi') {
        title = s.ssid || '已连接 Wi-Fi';
        if (!s.ssid) desc = '无法读取 SSID，可手动添加';
        else tag = s.in_list ? h('span', { class: 'tag' }, ['名单内']) : h('span', { class: 'tag a' }, ['名单外']);
      } else { title = NET[s.net] || '网络状态未知'; ic = s.net === 'cellular' ? 'cell' : 'off'; }
      if (!desc) {
        var DEC = { start: '启动代理', stop: '暂停代理', keep: '保持当前状态' };
        desc = !on ? '智能启停未启用' : ('规则判定：' + (DEC[s.would] || '保持当前状态') + (s.reason ? ' · ' + s.reason : ''));
        if (on && s.daemon === false) desc = '守护进程未运行，请重开总开关';
      }
      var t = h('b', {}, [title]); if (tag) { var wrap = h('div', {}, [t, tag]); }
      nowBox.appendChild(h('div', { class: 'now' }, [h('div', { class: 'ic', html: UI.icon(ic) }), h('div', { style: 'min-width:0' }, [tag ? wrap : t, h('p', {}, [desc])])]));
    }

    function paintList() {
      if (!listGrp) return;
      listGrp.innerHTML = '';
      var cur = state.smart.ssid || '';
      state.list.forEach(function (name) {
        var x = h('button', { class: 'x', 'aria-label': '移除 ' + name, html: UI.icon('x') });
        var k = h('div', { class: 'k', style: 'overflow:hidden;text-overflow:ellipsis;white-space:nowrap' }, [name]);
        if (name === cur) k.appendChild(h('span', { class: 'tag a' }, ['当前']));
        var row = h('div', { class: 'li' }, [k, x]);
        x.addEventListener('click', function () {
          row.style.opacity = '.4';
          w.API.ssidRemove(name).then(function () { w.toast('已移除 ' + name, 'ok'); refresh(); }, function () { row.style.opacity = ''; w.toast('移除失败', 'err'); });
        });
        listGrp.appendChild(row);
      });
      var inp = h('input', { class: 'inline', placeholder: '添加 SSID，支持 前缀* / *后缀', autocapitalize: 'off', autocomplete: 'off' });
      var add = h('button', { class: 'act' }, ['添加']);
      function doAdd() {
        var v = (inp.value || '').trim();
        if (!v) { w.toast('请输入 SSID', 'warn'); return; }
        if (state.list.indexOf(v) >= 0) { w.toast('名单中已存在该 SSID', 'warn'); return; }
        w.API.ssidAdd(v).then(function (r) { if (r && r.status === 'ok') { w.toast('已添加 ' + v, 'ok'); refresh(); } else w.toast('添加失败', 'err'); });
      }
      add.addEventListener('click', doAdd);
      inp.addEventListener('keydown', function (e) { if (e.key === 'Enter') doAdd(); });
      listGrp.appendChild(h('div', { class: 'li' }, [inp, add]));
    }

    function addCurrent() {
      var cur = state.smart.ssid;
      if (state.smart.net !== 'wifi') { w.toast('当前未连接 Wi-Fi', 'warn'); return; }
      if (cur && state.list.indexOf(cur) >= 0) { w.toast('当前网络已在名单中', 'warn'); return; }
      w.API.ssidAdd('').then(function (r) {
        if (r && r.status === 'ok') { w.toast('已添加 ' + (r.added || '当前网络'), 'ok'); refresh(); }
        else w.toast((r && r.message) || '无法读取当前 Wi-Fi 名称', 'warn');
      });
    }

    function refresh() {
      Promise.all([w.API.smartStatus(true, true), w.API.ssidList()]).then(function (r) {
        state.smart = r[0] || {}; state.list = r[1] || [];
        if (nowBox.isConnected) { paintNow(); paintList(); }
      });
    }
  }

  w.Views.smart = { render: render };
})(window, document);
