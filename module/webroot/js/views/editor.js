/* views/editor.js — 界面6 编辑配置: 行号编辑器、订阅插入、校验、保存(并重启/仅保存)、备份回滚、冲突检测、保存失败错误行抖动 */
(function (w, d) {
  'use strict';
  w.Views = w.Views || {};

  var ta = null, gutter = null, errBar = null, openMd5 = '', saveBtn = null;

  function render(root) {
    root.appendChild(w.UI.top('config.yaml', w.h('span', { class: 'pill' }, ['保存前校验 · 自动备份']), true));

    // toolbar
    root.appendChild(w.h('div', { class: 'gap8 mt8' }, [
      w.h('button', { class: 'btn ghost grow', onclick: importFull }, ['导入配置链接']),
      w.h('button', { class: 'btn ghost grow', onclick: insertSub }, ['添加订阅']),
      w.h('button', { class: 'btn ghost grow', onclick: openBackups }, ['备份/回滚'])
    ]));

    // editor
    gutterInner = w.h('div', {}, ['1']);
    gutter = w.h('div', { class: 'gutter', id: 'gutter', 'aria-hidden': 'true' }, [gutterInner]);
    lastLines = 0;
    ta = w.h('textarea', { spellcheck: 'false', 'aria-label': '配置编辑器', autocapitalize: 'off', autocorrect: 'off', autocomplete: 'off', wrap: 'off' });
    ta.addEventListener('input', syncGutter);
    ta.addEventListener('scroll', onScroll, { passive: true });
    root.appendChild(w.h('div', { class: 'editor-wrap mt8' }, [gutter, w.h('div', { class: 'editor' }, [ta])]));

    errBar = w.h('div', { style: 'display:none' });
    root.appendChild(errBar);

    // save actions
    saveBtn = w.h('button', { class: 'btn primary grow', onclick: function () { save(true); } }, ['保存并重启']);
    root.appendChild(w.h('div', { class: 'gap8 mt12' }, [
      saveBtn,
      w.h('button', { class: 'btn grow', onclick: function () { save(false); } }, ['仅保存'])
    ]));

    // load
    load();
  }

  function load() {
    ta.value = '加载中…'; ta.setAttribute('readonly', 'readonly');
    w.API.configLoad().then(function (r) {
      ta.removeAttribute('readonly');
      ta.value = r.text || '';
      openMd5 = r.md5 || '';
      lastLines = 0; syncGutter();
    }, function (e) {
      ta.value = '读取失败：' + (e && e.message || e) + '\n\n点击此处重试';
      var once = function () { ta.removeEventListener('click', once); load(); };
      ta.addEventListener('click', once);
    });
  }

  var lastLines = 0, gutterInner = null;
  function syncGutter() {
    if (!ta || !gutterInner) return;
    var n = 1, v = ta.value;
    for (var i = 0; i < v.length; i++) if (v.charCodeAt(i) === 10) n++;
    if (n !== lastLines) {
      lastLines = n;
      var parts = new Array(n);
      for (var j = 0; j < n; j++) parts[j] = j + 1;
      gutterInner.textContent = parts.join('\n');
    }
    gutterInner.style.transform = 'translateY(' + (-ta.scrollTop) + 'px)';
    if (v.length > 500 * 1024 && !ta.hasAttribute('readonly')) {
      ta.setAttribute('readonly', 'readonly');
      showErr('文件大于 500KB，已降级为只读预览。请用文本编辑器修改。', false);
    }
  }
  var rafScroll = 0;
  function onScroll() {
    if (rafScroll) return;
    rafScroll = requestAnimationFrame(function () {
      rafScroll = 0;
      gutterInner.style.transform = 'translateY(' + (-ta.scrollTop) + 'px)';
    });
  }

  // display masking helper (non-destructive): we don't alter the buffer, only warn.
  function maskSensitive(txt) { return txt; }

  function insertSub() {
    var name = w.h('input', { placeholder: '名称 (如 my-sub)', style: inp() });
    var url = w.h('input', { placeholder: '订阅链接 URL', style: inp() });
    var interval = w.h('input', { placeholder: '更新间隔秒 (默认 86400)', style: inp() });
    var body = w.h('div', {}, [
      w.h('h3', {}, ['添加订阅 (proxy-providers)']),
      name, url, interval,
      w.h('div', { class: 'small mt8' }, ['点击「插入」只会把片段插入编辑器，由你确认后再保存。']),
      w.h('div', { class: 'gap8 mt12' }, [
        w.h('button', { class: 'btn primary grow', onclick: doInsert }, ['插入']),
        w.h('button', { class: 'btn ghost grow', onclick: function () { sh.close(); } }, ['取消'])
      ])
    ]);
    var sh = w.sheet(body);
    function doInsert() {
      var nm = (name.value || 'my-sub').trim().replace(/[^\w\-\u4e00-\u9fa5]/g, '_');
      var u = (url.value || '').trim();
      if (!/^https?:\/\//i.test(u)) { w.toast('请填写有效的订阅链接（http/https）', 'warn'); return; }
      var iv = parseInt(interval.value || '86400', 10) || 86400;
      var entry =
        '  ' + nm + ':\n' +
        '    type: http\n' +
        '    url: "' + u.replace(/"/g, '\\"') + '"\n' +
        '    interval: ' + iv + '\n' +
        '    path: ./providers/' + nm + '.yaml\n' +
        '    health-check:\n' +
        '      enable: true\n' +
        '      url: https://www.gstatic.com/generate_204\n' +
        '      interval: 300\n';
      var lines = ta.value.split('\n');
      var idx = -1;
      for (var i = 0; i < lines.length; i++) if (/^proxy-providers:\s*(#.*)?$/.test(lines[i])) { idx = i; break; }
      if (idx >= 0) {
        // duplicate name?
        for (var k = idx + 1; k < lines.length && !/^\S/.test(lines[k]); k++) {
          if (lines[k] === '  ' + nm + ':' ) { w.toast('已存在同名订阅：' + nm, 'warn'); return; }
        }
        // insert right after the "proxy-providers:" key (merge, no duplicate key)
        lines.splice(idx + 1, 0, entry.replace(/\n$/, ''));
        ta.value = lines.join('\n');
      } else {
        ta.value = ta.value.replace(/\s*$/, '\n') + '\nproxy-providers:\n' + entry;
      }
      syncGutter(); sh.close();
      w.toast('已插入订阅 ' + nm + '，请在 proxy-groups 中通过 use: [' + nm + '] 引用后保存', 'ok', 5000);
    }
  }
  // import a FULL config from a URL into the editor (not saved until you press save)
  function importFull() {
    var url = w.h('input', { placeholder: '配置文件链接 (http/https)', style: inp() });
    var msg = w.h('div', { class: 'small mt8' }, ['仅把内容载入编辑器，会替换当前编辑内容；确认后再点「保存」才写入。']);
    var go = w.h('button', { class: 'btn primary grow' }, ['拉取']);
    var body = w.h('div', {}, [w.h('h3', {}, ['从链接导入完整配置']), url, msg,
      w.h('div', { class: 'gap8 mt12' }, [go, w.h('button', { class: 'btn ghost grow', onclick: function () { sh.close(); } }, ['取消'])])]);
    var sh = w.sheet(body);
    go.addEventListener('click', function () {
      var u = (url.value || '').trim();
      if (!/^https?:\/\//i.test(u)) { msg.textContent = '请填写有效的 http/https 链接'; return; }
      go.setAttribute('disabled', 'disabled'); go.textContent = '拉取中…'; msg.textContent = '下载并校验中，最长约 1-2 分钟…';
      w.API.configFetch(u).then(function (r) {
        go.removeAttribute('disabled'); go.textContent = '拉取';
        if (!r || r.status !== 'ok') { msg.textContent = (r && r.message) || '拉取失败'; return; }
        return w.API.configReadFile(r.path).then(function (txt) {
          ta.value = txt; syncGutter(); sh.close();
          w.toast(r.valid ? '配置已载入并通过校验，确认无误后保存' : '配置已载入，但未通过校验，请修改后再保存', r.valid ? 'ok' : 'warn', 5000);
        });
      }).catch(function (e) { go.removeAttribute('disabled'); go.textContent = '拉取'; msg.textContent = '出错：' + e.message; });
    });
  }
  function inp() { return 'width:100%;margin-top:10px;height:46px;background:var(--panel-deep);border:1px solid var(--border);border-radius:14px;color:var(--text);padding:0 14px;font-family:var(--font-mono);font-size:14px;outline:none;'; }

  function showErr(msg, shake) {
    errBar.className = 'err-bar';
    errBar.style.display = 'block';
    errBar.textContent = msg;
    if (shake && w.Motion.tier !== 'off') { errBar.classList.add('shake'); setTimeout(function () { errBar.classList.remove('shake'); }, 400); }
    // try to jump to a line number mentioned in the error
    var m = msg.match(/line\s+(\d+)|:(\d+):/i);
    if (m) {
      var ln = parseInt(m[1] || m[2], 10);
      var lines = ta.value.split('\n'); var idx = 0;
      for (var i = 0; i < ln - 1 && i < lines.length; i++) idx += lines[i].length + 1;
      ta.focus(); ta.setSelectionRange(idx, idx + (lines[ln - 1] || '').length);
    }
  }
  function hideErr() { errBar.style.display = 'none'; }

  function save(restart) {
    hideErr();
    var orig = saveBtn.textContent;
    saveBtn.setAttribute('disabled', 'disabled');
    saveBtn.innerHTML = ''; saveBtn.appendChild(w.h('span', { class: 'mini-spin' })); saveBtn.appendChild(d.createTextNode('正在校验'));
    w.API.configSave(ta.value, openMd5).then(function (r) {
      saveBtn.removeAttribute('disabled'); saveBtn.textContent = orig;
      if (!r) { showErr('保存失败：无响应', true); return; }
      if (r.status === 'invalid') { showErr('配置校验失败：\n' + (r.error || ''), true); return; }
      if (r.status === 'conflict') { showErr('配置文件在编辑期间已被其他程序修改，为避免覆盖未执行保存。请重新打开编辑页。', true); return; }
      if (r.status !== 'ok') { showErr('保存失败：' + (r.message || r.error || ''), true); return; }
      // success
      w.API.configMd5().then(function (m) { openMd5 = m; });
      successTick();
      if (!restart) w.toast('配置已保存并通过校验', 'ok');
      if (restart) {
        w.toast('配置已保存，正在重启内核…', 'ok');
        w.API.restart().then(function () {
          return w.API.status(true);
        }).then(function (st) {
          if (st.running) { w.toast('内核已按新配置运行', 'ok'); return; }
          showErr('重启后内核未运行：' + (st.last_error || '请查看日志'), true);
          w.UI.confirmSheet('回滚到保存前的配置？', '新配置已通过校验，但内核未能正常启动。可回滚到最近一次备份（即保存前的版本）并重新启动。', '回滚并重启', autoRollback, true);
        }, function () { showErr('重启超时，请查看日志', true); });
      }
    }).catch(function () {
      saveBtn.removeAttribute('disabled'); saveBtn.textContent = orig; showErr('保存出错', true);
    });
  }

  function autoRollback() {
    w.API.configBackups().then(function (list) {
      if (list && list.length) {
        w.API.configRestore(list[0].id).then(function (r) {
          if (!r || r.status !== 'ok') { w.toast('回滚失败：' + ((r && (r.error || r.message)) || ''), 'err', 5000); return; }
          load();
          hideErr();
          w.API.restart(); w.toast('已回滚到 ' + list[0].id + ' 并重新启动', 'warn', 5000);
        });
      }
    });
  }

  function successTick() {
    if (w.Motion.tier === 'off') return;
    var svg = d.createElement('div');
    svg.innerHTML = '<svg class="check" width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="3" stroke-linecap="round" stroke-linejoin="round"><path d="M5 13l4 4L19 7"/></svg>';
    saveBtn.appendChild(svg.firstChild);
    setTimeout(function () { var c = saveBtn.querySelector('.check'); if (c) c.remove(); }, 800);
  }

  function openBackups() {
    w.API.configBackups().then(function (list) {
      var items = (list || []).map(function (b) {
        return w.h('div', { class: 'list-item' }, [
          w.h('div', {}, [w.h('div', { class: 'mono' }, [b.id]), w.h('div', { class: 'small' }, [(b.time || '') + '  ·  ' + fmtKB(b.size)])]),
          w.h('button', { class: 'btn ghost', onclick: function () { restore(b.id, sh); } }, ['还原'])
        ]);
      });
      if (!items.length) items = [w.h('div', { class: 'empty' }, ['暂无备份'])];
      var body = w.h('div', {}, [w.h('h3', {}, ['备份 / 回滚'])].concat(items));
      var sh = w.sheet(body);
    });
  }
  function restore(id, sh) {
    w.API.configRestore(id).then(function (r) {
      if (r && r.status === 'ok') {
        w.toast('已还原 ' + id, 'ok'); sh.close();
        load();
      } else { w.toast('还原失败：' + ((r && (r.error || r.message)) || ''), 'err', 5000); }
    });
  }
  function fmtKB(b) { b = parseInt(b || 0, 10); return (b / 1024).toFixed(1) + ' KB'; }

  w.Views.editor = { render: render };
})(window, document);
