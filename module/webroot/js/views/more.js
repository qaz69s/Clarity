/* views/more.js — 通用设置: 外观、启动与守护、内核与配置、控制面板、关于 (原「设置」页) */
(function (w, d) {
  'use strict';
  w.Views = w.Views || {};

  function render(root) {
    var UI = w.UI, h = w.h;
    root.appendChild(UI.top('通用设置', null, true));
    var body = h('div', {}); root.appendChild(body);

    Promise.all([w.API.readSettings(), w.API.status()]).then(function (r) {
      paint(r[0] || {}, r[1] || {});
    }, function (e) {
      body.appendChild(h('div', { class: 'error-state' }, ['加载失败：' + (e && e.message || e)]));
    });

    function set(S, k, v) { return w.API.writeSetting(k, v).then(function () { S[k] = String(v); }); }

    function paint(S, st) {
      // ---- appearance ----
      body.appendChild(UI.sec('外观'));
      body.appendChild(UI.seg([['system', '跟随系统'], ['light', '浅色'], ['dark', '深色']], w.Theme ? w.Theme.mode : 'system', function (v) { if (w.Theme) w.Theme.set(v); }, '主题'));
      if (w.Theme && w.Theme.ACCENTS) {
        var sws = [];
        var acRow = h('div', { class: 'accent-row', role: 'radiogroup', 'aria-label': '强调色' });
        w.Theme.ACCENTS.forEach(function (x) {
          var b = h('button', { class: 'accent-sw' + (w.Theme.accent === x[0] ? ' on' : ''), style: '--c:' + x[1], 'aria-label': x[2], title: x[2], onclick: function () {
            w.Theme.setAccent(x[0]);
            sws.forEach(function (o) { o.classList.toggle('on', o === b); });
          } });
          sws.push(b); acRow.appendChild(b);
        });
        body.appendChild(acRow);
      }
      var MOT = [['full', '标准'], ['lite', '精简'], ['off', '关闭']];
      var motLabel = function (v) { return (MOT.filter(function (x) { return x[0] === v; })[0] || MOT[0])[1]; };
      var motRow = UI.li({ k: '动画效果', small: '系统开启「减少动画」时自动降级', v: motLabel(w.Motion.tier), onClick: function () {
        UI.pick('动画效果', MOT, w.Motion.tier, function (v) { w.Motion.set(v); motRow.setV(motLabel(v)); });
      } });
      body.appendChild(h('div', { style: 'height:10px' }));
      body.appendChild(UI.grp([motRow]));

      // ---- boot & guard ----
      body.appendChild(UI.sec('启动与守护'));
      var delayRow = UI.li({ k: '启动延迟', small: '开机完成后等待的时间', v: (S.BOOT_DELAY || '10') + ' 秒', onClick: function () {
        UI.numberSheet('启动延迟', S.BOOT_DELAY || 10, 0, 120, '秒', function (n) { set(S, 'BOOT_DELAY', n).then(function () { delayRow.setV(n + ' 秒'); }); });
      } });
      var maxRow = UI.li({ k: '重启上限', small: '10 分钟内超过该次数将自动停用', v: (S.WATCHDOG_MAX_RESTART || '3') + ' 次', onClick: function () {
        UI.numberSheet('重启上限', S.WATCHDOG_MAX_RESTART || 3, 1, 10, '次', function (n) { set(S, 'WATCHDOG_MAX_RESTART', n).then(function () { maxRow.setV(n + ' 次'); }); });
      } });
      body.appendChild(UI.grp([
        UI.li({ k: '开机自动启动', right: UI.sw(S.ENABLE !== '0', function (v) { return set(S, 'ENABLE', v ? '1' : '0'); }, '开机自动启动') }),
        delayRow,
        UI.li({ k: '看门狗', small: '内核异常退出后自动拉起', right: UI.sw(S.WATCHDOG !== 'off', function (v) { return set(S, 'WATCHDOG', v ? 'on' : 'off'); }, '看门狗') }),
        maxRow
      ]));
      body.appendChild(UI.note('iptables 模式下，即使关闭看门狗，内核退出时模块仍会自动移除代理规则，避免断网。'));

      // ---- kernel & config ----
      body.appendChild(UI.sec('内核与配置'));
      var verOk = st.version && st.version !== 'not installed';
      var coreRow = UI.li({ k: '内核更新', small: verOk ? ('当前 ' + st.version + ' · ' + (S.CORE_CHANNEL === 'prerelease' ? '预发布通道' : '正式版通道')) : '尚未安装内核', v: '', onClick: function () { runUpdate('core', coreRow); } });
      var geoRow = UI.li({ k: '更新 GeoData', small: 'geoip.dat · geosite.dat · country.mmdb', v: '', onClick: function () { runUpdate('geodata', geoRow); } });
      body.appendChild(UI.grp([
        coreRow, geoRow,
        UI.li({ k: '编辑 config.yaml', small: st.config_valid === true ? '当前配置已通过校验' : (st.config_valid === false ? '当前配置未通过校验' : '将在下次启动时校验'), v: '', onClick: function () { location.hash = '#/editor'; } }),
        UI.li({ k: '日志与诊断', small: '运行日志、诊断信息导出', v: '', onClick: function () { location.hash = '#/log'; } })
      ]));

      // ---- panel ----
      body.appendChild(UI.sec('控制面板'));
      body.appendChild(UI.grp([
        UI.li({ k: '打开在线面板', small: 'Concord 无内置面板，打开 metacubexd 并自动连接控制器', v: '', onClick: function () {
          w.API.panelOpen().then(function (r) { if (r && r.status === 'ok' && r.url) w.API.openUrl(r.url); else w.toast((r && r.message) || '无法打开面板', 'warn'); });
        } })
      ]));

      // ---- about ----
      body.appendChild(UI.sec('关于'));
      body.appendChild(UI.grp([
        UI.li({ k: '外部控制器', v: st.controller || '未配置', mono: !!st.controller }),
        UI.li({ k: '控制器连接', small: '节点、连接页的数据通道', v: w.API.ctlMode === 'fetch' ? '直连' : w.API.ctlMode === 'shell' ? '脚本转发' : '未检测' }),
        UI.li({ k: '数据目录', v: '/data/adb/mihomo-tun', mono: true })
      ]));
      body.appendChild(UI.note('模块不会修改 config.yaml。启用「按模式调整配置」时，内核使用基于它生成的运行副本，仅调整当前模式必需的字段。'));
    }

    function runUpdate(kind, row) {
      var label = kind === 'core' ? '内核' : 'GeoData';
      row.setV('正在更新…');
      row.setAttribute('disabled', 'disabled');
      var p = kind === 'core' ? w.API.updateCore() : w.API.updateGeodata();
      p.then(function (r) {
        row.removeAttribute('disabled'); row.setV('');
        var ok = r && r.status === 'ok';
        w.toast(ok ? (label + '已更新' + (r.message && kind === 'core' ? '：' + r.message.replace(/^core updated:\s*/, '') : '')) : (label + '更新失败：' + ((r && r.message) || '请查看日志')), ok ? 'ok' : 'warn', 5000);
      }, function (e) { row.removeAttribute('disabled'); row.setV(''); w.toast(label + '更新超时：' + (e && e.message || e), 'err', 5000); });
    }
  }

  w.Views.more = { render: render };
})(window, document);
