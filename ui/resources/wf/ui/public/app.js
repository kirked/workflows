(function () {
  'use strict';
  var key = 'wf-utc';

  function stored() {
    try { return localStorage.getItem(key) === 'true'; } catch (e) { return false; }
  }
  var utc = stored();

  function pad(n) { return String(n).padStart(2, '0'); }

  function format(d) {
    var p = utc
      ? [d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate(), d.getUTCHours(), d.getUTCMinutes(), d.getUTCSeconds()]
      : [d.getFullYear(), d.getMonth(), d.getDate(), d.getHours(), d.getMinutes(), d.getSeconds()];
    return p[0] + '-' + pad(p[1] + 1) + '-' + pad(p[2]) + ' ' +
      pad(p[3]) + ':' + pad(p[4]) + ':' + pad(p[5]) + (utc ? ' UTC' : '');
  }

  function times() {
    document.querySelectorAll('time[data-time]').forEach(function (el) {
      var d = new Date(el.getAttribute('datetime'));
      if (isNaN(d)) return;
      el.textContent = format(d);
      el.title = d.toISOString().replace('T', ' ').replace(/(\.\d+)?Z$/, ' UTC');
    });
  }

  function toggles() {
    document.querySelectorAll('[data-utc-toggle]').forEach(function (b) {
      b.hidden = false;
      b.setAttribute('aria-pressed', String(utc));
    });
  }

  document.addEventListener('click', function (e) {
    if (e.target.closest('[data-utc-toggle]')) {
      utc = !utc;
      try { localStorage.setItem(key, String(utc)); } catch (err) { /* private mode */ }
      toggles();
      times();
    }
    document.querySelectorAll('details.menu[open]').forEach(function (m) {
      if (!m.contains(e.target)) m.open = false;
    });
  });

  document.addEventListener('keydown', function (e) {
    if (e.key !== 'Escape') return;
    document.querySelectorAll('details.menu[open]').forEach(function (m) {
      m.open = false;
      m.querySelector('summary').focus();
    });
  });

  // an open menu must not cover the element that takes focus
  document.addEventListener('focusin', function (e) {
    document.querySelectorAll('details.menu[open]').forEach(function (m) {
      if (!m.contains(e.target)) m.open = false;
    });
  });

  // nothing is polled for a tab nobody sees
  document.addEventListener('htmx:config:request', function (e) {
    if (document.hidden && e.target.closest && e.target.closest('[data-poll]') === e.target) e.preventDefault();
  });

  // a fragment keeps the address of its first page for the theme form to return to
  document.addEventListener('submit', function (e) {
    var back = e.target.querySelector('input[name="return"]');
    if (back) back.value = location.pathname + location.search;
  });

  // diagrams: the view box is the pan and zoom; kept by definition across swaps
  var views = {};

  function diagramOf(el) { return el && el.closest ? el.closest('svg[data-diagram]') : null; }
  function boxOf(svg) { return svg.getAttribute('viewBox').split(' ').map(Number); }

  function show(svg, box) {
    views[svg.dataset.diagram] = box.join(' ');
    svg.setAttribute('viewBox', views[svg.dataset.diagram]);
  }

  // factor below 1 zooms in; (fx, fy) is the point that stays, as fractions of the view
  function zoom(svg, factor, fx, fy) {
    var b = boxOf(svg), full = svg.dataset.box.split(' ').map(Number);
    var w = Math.min(Math.max(b[2] * factor, full[2] / 8), full[2] * 2);
    var h = w * b[3] / b[2];
    show(svg, [b[0] + (b[2] - w) * fx, b[1] + (b[3] - h) * fy, w, h]);
  }

  // dx, dy in screen pixels
  function pan(svg, dx, dy) {
    var b = boxOf(svg), r = svg.getBoundingClientRect();
    var scale = Math.max(b[2] / r.width, b[3] / r.height);
    show(svg, [b[0] - dx * scale, b[1] - dy * scale, b[2], b[3]]);
  }

  function fit(svg) {
    delete views[svg.dataset.diagram];
    svg.setAttribute('viewBox', svg.dataset.box);
  }

  function restore() {
    document.querySelectorAll('svg[data-diagram]').forEach(function (svg) {
      var box = views[svg.dataset.diagram];
      if (box) svg.setAttribute('viewBox', box);
    });
  }

  document.addEventListener('click', function (e) {
    var b = e.target.closest('[data-zoom]');
    if (!b) return;
    var svg = b.closest('figure').querySelector('svg[data-diagram]');
    if (b.dataset.zoom === 'fit') fit(svg);
    else zoom(svg, b.dataset.zoom === 'in' ? 0.8 : 1.25, 0.5, 0.5);
  });

  // picking in a diagram sets the controls of the list that stands for it
  function announce(text) { document.getElementById('announce').textContent = text; }

  function controls(id, kind) {
    return Array.prototype.filter.call(document.querySelectorAll('[data-pick="' + kind + '"]'),
      function (c) { return c.dataset.element === id; });
  }

  function paint() {
    document.querySelectorAll('.d-pick').forEach(function (r) {
      var id = r.dataset.element, said = [];
      var start = controls(id, 'start').map(function (c) { return c.value; }).join('');
      var cancel = controls(id, 'cancel').filter(function (c) { return c.checked; }).length;
      r.classList.toggle('is-start', !!start);
      r.classList.toggle('is-cancel', !!cancel);
      if (start) said.push('start ' + start + ' it');
      if (cancel) said.push('cancel ' + cancel);
      r.setAttribute('tabindex', '0');
      r.setAttribute('role', 'button');
      r.setAttribute('aria-pressed', String(said.length > 0));
      r.setAttribute('aria-label', [r.dataset.name].concat(said).join(', '));
    });
    document.querySelectorAll('.pick-modes').forEach(function (f) { f.hidden = false; });
  }

  function pick(rect) {
    var mode = rect.closest('figure').querySelector('.pick-modes input:checked').value;
    var id = rect.dataset.element, name = rect.dataset.name;
    if (mode === 'cancel') {
      var boxes = controls(id, 'cancel');
      var on = boxes.some(function (c) { return !c.checked; });
      boxes.forEach(function (c) { c.checked = on; });
      announce(!boxes.length ? 'No open step at ' + name
        : (on ? 'Cancel ' : 'Keep ') + name + (boxes.length > 1 ? ', ' + boxes.length + ' instances' : ''));
    } else {
      var select = controls(id, 'start')[0];
      if (!select) return;
      select.value = select.value === mode ? '' : mode;
      announce(select.value ? 'Start ' + mode + ' ' + name : 'Do not start at ' + name);
    }
    paint();
  }

  var pressed = null;
  document.addEventListener('pointerdown', function (e) {
    pressed = { x: e.clientX, y: e.clientY };
  });
  document.addEventListener('click', function (e) {
    var rect = e.target.closest('.d-pick');
    // a drag pans the diagram and picks nothing
    if (!rect || (pressed && Math.hypot(e.clientX - pressed.x, e.clientY - pressed.y) > 5)) return;
    pick(rect);
  });
  document.addEventListener('change', function (e) {
    if (e.target.dataset.pick) paint();
  });
  document.addEventListener('keydown', function (e) {
    if (!e.target.classList.contains('d-pick') || (e.key !== 'Enter' && e.key !== ' ')) return;
    e.preventDefault();
    pressed = null;
    pick(e.target);
  });

  document.addEventListener('keydown', function (e) {
    var svg = diagramOf(e.target);
    if (!svg || e.ctrlKey || e.metaKey || e.altKey) return;
    var moves = { ArrowLeft: [40, 0], ArrowRight: [-40, 0], ArrowUp: [0, 40], ArrowDown: [0, -40] };
    if (moves[e.key]) pan(svg, moves[e.key][0], moves[e.key][1]);
    else if (e.key === '+' || e.key === '=') zoom(svg, 0.8, 0.5, 0.5);
    else if (e.key === '-') zoom(svg, 1.25, 0.5, 0.5);
    else if (e.key === '0') fit(svg);
    else return;
    e.preventDefault();
  });

  // the wheel scrolls the page unless ctrl or cmd is held (also a trackpad pinch)
  document.addEventListener('wheel', function (e) {
    var svg = diagramOf(e.target);
    if (!svg || !(e.ctrlKey || e.metaKey)) return;
    var r = svg.getBoundingClientRect();
    zoom(svg, Math.exp(e.deltaY / 200), (e.clientX - r.left) / r.width, (e.clientY - r.top) / r.height);
    e.preventDefault();
  }, { passive: false });

  var pointers = {};

  function spread() {
    var p = Object.keys(pointers).map(function (k) { return pointers[k]; });
    return p.length < 2 ? 0 : Math.hypot(p[0].x - p[1].x, p[0].y - p[1].y);
  }

  document.addEventListener('pointerdown', function (e) {
    var svg = diagramOf(e.target);
    if (!svg || e.button !== 0) return;
    pointers[e.pointerId] = { x: e.clientX, y: e.clientY };
  });

  document.addEventListener('pointermove', function (e) {
    var last = pointers[e.pointerId], svg = diagramOf(e.target);
    if (!last || !svg) return;
    var before = spread();
    pointers[e.pointerId] = { x: e.clientX, y: e.clientY };
    var after = spread();
    if (before && after) zoom(svg, before / after, 0.5, 0.5);
    else if (!before) pan(svg, e.clientX - last.x, e.clientY - last.y);
  });

  ['pointerup', 'pointercancel'].forEach(function (type) {
    document.addEventListener(type, function (e) { delete pointers[e.pointerId]; });
  });

  var followed = false;
  document.addEventListener('htmx:before:request', function (e) {
    var source = e.detail.ctx.sourceElement;
    if (source && source.tagName === 'A') followed = true;
  });

  // a swapped fragment announces itself through data-announce
  document.addEventListener('htmx:after:settle', function (e) {
    times();
    restore();
    paint();
    // a link the swap removed (last page) must not leave the focus on nothing
    if (followed && document.activeElement === document.body) {
      document.getElementById('main').focus({ preventScroll: true });
    }
    followed = false;
    var said = e.target.closest('[data-announce]');
    if (said) document.getElementById('announce').textContent = said.getAttribute('data-announce');
  });

  toggles();
  times();
  paint();
}());
