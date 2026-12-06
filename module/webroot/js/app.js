/* app.js — SPA shell: hash router, nav, toast, bottom sheet, power-save, motion tiers.
   Views live in js/views/*.js and expose window.Views[name] = { render(el), mount(el), unmount() }. */
(function (w, d) {
  'use strict';

  var app = d.getElementById('app');
  var nav = d.getElementById('nav');
  var navLinks = Array.prototype.slice.call(d.querySelectorAll('.nav button[data-route]'));
  var ROUTES = ['home', 'proxies', 'conns', 'settings', 'mode', 'smart', 'more', 'log', 'editor'];
  var SUB = { mode: 1, smart: 1, more: 1, log: 1, editor: 1 };
  var current = null;

  // ---------- motion tier (开/精简/关 + reduced-motion + dropped-frame guard) ----
  var Motion = {
    tier: 'full', // full | lite | off
    apply: function () {
      d.body.classList.remove('motion-off', 'motion-lite', 'reduce-motion');
      var reduce = w.matchMedia && w.matchMedia('(prefers-reduced-motion: reduce)').matches;
      if (this.tier === 'off' || (reduce && this.tier === 'full')) {
        d.body.classList.add(reduce ? 'reduce-motion' : 'motion-off');
        if (this.tier === 'off') d.body.classList.add('motion-off');
      } else if (this.tier === 'lite') {
        d.body.classList.add('motion-lite');
      }
    },
    set: function (t) { this.tier = t; try { localStorage.setItem('motionTier', t); } catch (e) {} this.apply(); }
  };
  try { Motion.tier = localStorage.getItem('motionTier') || 'full'; } catch (e) {}
  Motion.apply();
  w.Motion = Motion;

  // ---------- theme (跟随系统 / 明亮 / 深色) ----------------------------------------
  var Theme = {
    mode: 'system', // system | light | dark
    mq: w.matchMedia ? w.matchMedia('(prefers-color-scheme: light)') : null,
    resolved: function () {
      if (this.mode === 'light' || this.mode === 'dark') return this.mode;
      return (this.mq && this.mq.matches) ? 'light' : 'dark';
    },
    apply: function () {
      var root = d.documentElement;
      if (this.accent && this.accent !== 'green') root.setAttribute('data-accent', this.accent);
      else root.removeAttribute('data-accent');
      if (this.mode === 'light' || this.mode === 'dark') root.setAttribute('data-theme', this.mode);
      else root.removeAttribute('data-theme');
      var meta = d.querySelector('meta[name="theme-color"]');
      if (!meta) { meta = d.createElement('meta'); meta.name = 'theme-color'; d.head.appendChild(meta); }
      meta.content = this.resolved() === 'light' ? '#FFF8E7' : '#17150F';
    },
    set: function (m) { this.mode = m; try { localStorage.setItem('theme', m); } catch (e) {} this.apply(); },
    accent: 'green',
    ACCENTS: [['green', '#4ADE9B', '翠绿'], ['blue', '#60A5FA', '天蓝'], ['cyan', '#2DD4BF', '青碧'], ['purple', '#A78BFA', '雾紫'], ['pink', '#F472B6', '樱粉'], ['orange', '#FB923C', '橘橙'], ['gold', '#FACC15', '琥珀']],
    setAccent: function (a) { this.accent = a; try { localStorage.setItem('accent', a); } catch (e) {} this.apply(); }
  };
  try { Theme.mode = localStorage.getItem('theme') || 'system'; } catch (e) {}
  try { Theme.accent = localStorage.getItem('accent') || 'green'; } catch (e) {}
  Theme.apply();
  if (Theme.mq) {
    var onScheme = function () { if (Theme.mode === 'system') Theme.apply(); };
    if (Theme.mq.addEventListener) Theme.mq.addEventListener('change', onScheme);
    else if (Theme.mq.addListener) Theme.mq.addListener(onScheme);
  }
  w.Theme = Theme;

  // dropped-frame guard: if 10 consecutive frames exceed 24ms, downgrade to lite.
  (function frameGuard() {
    var last = performance.now(), bad = 0, startT = last;
    function tick(now) {
      var dt = now - last; last = now;
      if (now - startT > 800) { if (dt > 24) { bad++; } else { bad = 0; } }
      if (bad >= 10 && Motion.tier === 'full') { Motion.set('lite'); toast('检测到渲染卡顿，已切换为精简动画', 'warn'); }
      if (!d.hidden && now - startT < 4000) requestAnimationFrame(tick);
    }
    requestAnimationFrame(tick);
  })();

  // ---------- page visibility (power save): pause polling + looping anims --------
  var Visibility = { visible: !d.hidden, cbs: [] };
  d.addEventListener('visibilitychange', function () {
    Visibility.visible = !d.hidden;
    Visibility.cbs.forEach(function (cb) { cb(Visibility.visible); });
  });
  w.onVisible = function (cb) { Visibility.cbs.push(cb); return function () { Visibility.cbs = Visibility.cbs.filter(function (x) { return x !== cb; }); }; };
  w.isVisible = function () { return Visibility.visible; };

  // ---------- toast -------------------------------------------------------------
  var toastRoot = d.getElementById('toast-root');
  function toast(msg, kind, ms) {
    var t = d.createElement('div');
    t.className = 'toast ' + (kind || 'ok') + ' in';
    t.textContent = msg;
    toastRoot.appendChild(t);
    var life = ms || 3000;
    setTimeout(function () {
      t.classList.remove('in'); t.classList.add('out');
      setTimeout(function () { t.remove(); }, 220);
    }, life);
  }
  w.toast = toast;

  // ---------- bottom sheet ------------------------------------------------------
  var sheetRoot = d.getElementById('sheet-root');
  function sheet(contentEl) {
    var mask = d.createElement('div'); mask.className = 'sheet-mask';
    var s = d.createElement('div'); s.className = 'sheet';
    s.appendChild(contentEl);
    sheetRoot.appendChild(mask); sheetRoot.appendChild(s);
    requestAnimationFrame(function () { mask.classList.add('show'); s.classList.add('show'); });
    var closed = false;
    function close() {
      if (closed) return; closed = true;
      mask.classList.remove('show'); s.classList.remove('show');
      setTimeout(function () { mask.remove(); s.remove(); }, 300);
    }
    mask.addEventListener('click', close);
    return { close: close, el: s };
  }
  w.sheet = sheet;

  // ---------- small DOM helpers -------------------------------------------------
  w.h = function (tag, attrs, children) {
    var e = d.createElement(tag);
    if (attrs) Object.keys(attrs).forEach(function (k) {
      if (k === 'class') e.className = attrs[k];
      else if (k === 'html') e.innerHTML = attrs[k];
      else if (k.indexOf('on') === 0 && typeof attrs[k] === 'function') e.addEventListener(k.slice(2), attrs[k]);
      else e.setAttribute(k, attrs[k]);
    });
    (children || []).forEach(function (c) {
      if (c == null) return;
      e.appendChild(typeof c === 'string' ? d.createTextNode(c) : c);
    });
    return e;
  };
  // stagger-animate direct children cards (max 6)
  w.staggerCards = function (container) {
    if (Motion.tier === 'off') return;
    var cards = container.querySelectorAll('.card');
    for (var i = 0; i < cards.length && i < 4; i++) {
      cards[i].classList.add('animate');
      cards[i].style.animationDelay = (i * 30) + 'ms';
    }
  };

  // ---------- router ------------------------------------------------------------
  function routeName() {
    var hash = (location.hash || '#/home').replace(/^#\//, '');
    hash = hash.split('/')[0];
    return ROUTES.indexOf(hash) >= 0 ? hash : 'home';
  }

  function setNavActive(name) {
    var idx = 0;
    navLinks.forEach(function (a, i) {
      var r = a.getAttribute('data-route');
      var on = (r === name) || (SUB[name] && r === 'settings');
      if (on && !a.classList.contains('active')) { a.classList.remove('bump'); void a.offsetWidth; a.classList.add('bump'); }
      if (on) a.classList.add('active'); else a.classList.remove('active', 'bump');
      a.setAttribute('aria-current', on ? 'page' : 'false');
    });
    void nav.offsetHeight;
  }

  function render() {
    var name = routeName();
    if (current && current.unmount) { try { current.unmount(); } catch (e) {} }
    var view = (w.Views && w.Views[name]) || (w.Views && w.Views.home);
    app.innerHTML = '';
    var wrap = w.h('div', { class: 'view' });
    // direction of page transition by route order
    var order = ROUTES.indexOf(name);
    wrap.style.setProperty('--page-dir', (order >= (current && current._order || 0)) ? '12px' : '-12px');
    app.appendChild(wrap);
    current = view;
    current._order = order;
    setNavActive(name);
    if (view && view.render) { try { view.render(wrap); } catch (e) { wrap.appendChild(w.h('div', { class: 'error-state' }, ['页面出错：' + (e && e.message || e)])); } }
    // scroll to top
    w.scrollTo(0, 0);
  }

  navLinks.forEach(function (b) {
    b.addEventListener('click', function (e) {
      e.preventDefault();
      var r = '#/' + b.getAttribute('data-route');
      if (location.hash !== r) location.hash = r;
    });
  });
  w.addEventListener('hashchange', render);

  // ---------- boot: API availability gate --------------------------------------
  function boot() {
    if (!(w.API && w.API.available && w.API.available())) {
      app.innerHTML = '';
      app.appendChild(w.h('div', { class: 'view' }, [
        w.h('div', { class: 'top' }, [w.h('h1', {}, ['Clarity'])]),
        w.h('div', { class: 'error-state' }, [
          w.h('div', {}, ['无法访问模块脚本接口（ksu.exec）']),
          w.h('div', { class: 'small mt8' }, ['需要 root 环境。'])
        ])
      ]));
      return;
    }
    if (!location.hash) location.hash = '#/home';
    render();
  }

  // edge-to-edge guard: if the manager draws the page under the status/gesture bars but
  // provides no inset values, ask it to stop doing edge-to-edge so nothing is hidden.
  function insetGuard() {
    try {
      var p = d.createElement('div');
      p.style.cssText = 'position:absolute;visibility:hidden;padding-top:var(--inset-top);padding-bottom:var(--inset-bottom)';
      d.body.appendChild(p);
      var cs = getComputedStyle(p), top = parseFloat(cs.paddingTop) || 0, bot = parseFloat(cs.paddingBottom) || 0;
      p.remove();
      if (top > 0 || bot > 0) return;
      if (w.ksu && typeof w.ksu.enableEdgeToEdge === 'function') { w.ksu.enableEdgeToEdge(false); return; }
      // page fills the whole screen (drawn under the status / gesture bars) but no insets
      // were provided: reserve typical bar heights so the title and nav stay visible
      if (w.innerHeight >= (w.screen && w.screen.height || 0) - 4) {
        d.documentElement.style.setProperty('--inset-top', '30px');
        d.documentElement.style.setProperty('--inset-bottom', '18px');
      }
    } catch (e) {}
  }
  if (d.readyState === 'complete') setTimeout(insetGuard, 400);
  else w.addEventListener('load', function () { setTimeout(insetGuard, 400); });

  if (d.readyState === 'complete' || d.readyState === 'interactive') boot();
  else d.addEventListener('DOMContentLoaded', boot);

})(window, document);
