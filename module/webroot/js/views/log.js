/* views/log.js — 日志与诊断: 筛选、增量日志(自动跟随/回到底部)、导出诊断、清空 */
(function (w, d) {
  'use strict';
  w.Views = w.Views || {};

  var POLL = 3000;
  var timer = null, offVis = null, offset = 0, level = 'all', atBottom = true, logEl = null, backBtn = null;

  function render(root) {
    var UI = w.UI, h = w.h;
    offset = 0; atBottom = true;
    var exp = h('button', { class: 'pill', style: 'border:0;color:var(--primary)' }, ['导出诊断']);
    exp.addEventListener('click', exportDiag);
    root.appendChild(UI.top('日志', exp, true));

    var chips = h('div', { class: 'chips' });
    [['all', '全部'], ['module', '模块'], ['core', '内核'], ['warn', '警告及错误']].forEach(function (o) {
      var c = h('button', { class: 'chip', 'aria-selected': o[0] === level ? 'true' : 'false' }, [o[1]]);
      c.addEventListener('click', function () {
        level = o[0]; offset = 0; logEl.innerHTML = '';
        chips.querySelectorAll('.chip').forEach(function (x) { x.setAttribute('aria-selected', x === c ? 'true' : 'false'); });
        pull();
      });
      chips.appendChild(c);
    });
    root.appendChild(chips);

    logEl = h('div', { class: 'log' });
    logEl.addEventListener('scroll', function () {
      atBottom = logEl.scrollTop + logEl.clientHeight >= logEl.scrollHeight - 8;
      backBtn.style.display = atBottom ? 'none' : 'inline-flex';
    }, { passive: true });
    root.appendChild(logEl);

    var clr = h('button', { class: 'btn ghost block mt12' }, ['清空日志']);
    clr.addEventListener('click', function () {
      UI.confirmSheet('清空日志？', '将删除当前日志文件中的全部内容，已导出的诊断包不受影响。', '清空', function () {
        w.API.logClear().then(function () { logEl.innerHTML = ''; offset = 0; w.toast('日志已清空', 'ok'); });
      }, true);
    });
    root.appendChild(clr);

    backBtn = h('button', { class: 'btn primary scroll-bottom', style: 'display:none' }, ['回到底部']);
    backBtn.addEventListener('click', function () { logEl.scrollTop = logEl.scrollHeight; atBottom = true; backBtn.style.display = 'none'; });
    root.appendChild(backBtn);

    pull();
    stopPoll();
    timer = setInterval(pull, POLL);
    offVis = w.onVisible(function (v) { if (v) pull(); });
  }

  var MOD_RE = /^\d{4}-\d{2}-\d{2} [\d:]{8} \[(INFO|WARN|ERROR)\]/;
  function classify(line) {
    if (/\[ERROR\]|level=(error|fatal)/i.test(line)) return 'error';
    if (/\[WARN\]|level=warn/i.test(line)) return 'warn';
    if (MOD_RE.test(line)) return 'mod';
    return '';
  }

  function pull() {
    if (!w.isVisible() || !logEl || !logEl.isConnected) return;
    var want = level;
    w.API.logTail(offset, level).then(function (res) {
      if (!res || want !== level) return;
      if (res.offset < offset) logEl.innerHTML = '';
      offset = res.offset;
      var frag = d.createDocumentFragment();
      (res.lines || []).forEach(function (ln) { frag.appendChild(w.h('div', { class: 'line ' + classify(ln) }, [ln])); });
      logEl.appendChild(frag);
      while (logEl.childNodes.length > 400) logEl.removeChild(logEl.firstChild);
      if (!logEl.childNodes.length) logEl.appendChild(w.h('div', { class: 'empty' }, ['暂无日志']));
      else { var e = logEl.querySelector('.empty'); if (e && logEl.childNodes.length > 1) e.remove(); }
      if (atBottom) logEl.scrollTop = logEl.scrollHeight;
    }, function () {});
  }

  function exportDiag() {
    w.toast('正在生成诊断信息…', 'ok');
    w.API.diagExport().then(function (r) {
      if (r && r.file) w.toast('诊断信息已导出至 ' + r.file + '（已隐去密钥与订阅链接）', 'ok', 6000);
      else w.toast('导出失败', 'err');
    }, function () { w.toast('导出超时', 'err'); });
  }

  function stopPoll() { if (timer) { clearInterval(timer); timer = null; } if (offVis) { offVis(); offVis = null; } }

  w.Views.log = { render: render, unmount: stopPoll };
})(window, document);
