// Shared runner for the Act 2 mockups. Each page defines window.STEPS = [[ms, fn], ...].
// Space or R restarts; the stage scales down to fit smaller windows (record at 1920×1080).
(function () {
  function fit() {
    const s = Math.min(innerWidth / 1920, innerHeight / 1080, 1);
    document.documentElement.style.setProperty('--fit', s);
  }
  addEventListener('resize', fit); fit();
  let timers = [];
  function run() {
    timers.forEach(clearTimeout); timers = [];
    if (window.RESET) window.RESET();
    for (const [ms, fn] of window.STEPS) timers.push(setTimeout(fn, ms));
  }
  addEventListener('keydown', e => { if (e.code === 'Space' || e.key === 'r' || e.key === 'R') { e.preventDefault(); run(); } });
  // ?end shows the final frame at once (for stills and checks): every step, no transitions.
  const END = new URLSearchParams(location.search).has('end');
  addEventListener('load', () => {
    if (!END) return setTimeout(run, 400);
    const st = document.createElement('style'); st.textContent = '*{transition:none!important;animation:none!important}';
    document.head.appendChild(st);
    if (window.RESET) window.RESET();
    for (const [, fn] of window.STEPS) fn();
  });
  window.$ = s => document.querySelector(s);
  window.on = s => document.querySelectorAll(s).forEach(el => el.classList.add('on'));
  window.offAll = () => document.querySelectorAll('.t.on,.chip.on').forEach(el => el.classList.remove('on'));
  window.now = (step, text) => { const n = $('.overlay .now'); if (n) n.textContent = step + (text ? ' — ' + text : ''); };
  window.ev = (kind, step, text) => {
    const l = $('.overlay .list'); if (!l) return;
    const d = document.createElement('div'); d.className = 'ev ' + kind;
    d.innerHTML = '<span class="dot"></span><div><span class="st"></span> <span class="tx"></span></div>';
    d.querySelector('.st').textContent = step; d.querySelector('.tx').textContent = text || '';
    l.prepend(d); while (l.children.length > 4) l.lastChild.remove();
  };
})();
