import home from './screens/home.js';
import music from './screens/music.js';
import art from './screens/art.js';
import settings from './screens/settings.js';

const screenEl = document.getElementById('screen');
const TABS = ['home', 'music', 'art', 'settings'];
const screens = { home: home, music: music, art: art, settings: settings };

let state = null, lastServerMode = null, current = null;
let connected = false, es = null, pollTimer = null, navTimer = null;

// ---- Ölçekleme
function fit() {
  const s = Math.min(window.innerWidth / 1920, window.innerHeight / 1080);
  screenEl.style.transform = 'scale(' + s + ')';
}
window.addEventListener('resize', fit);
fit();

// ?debug → viewport ölçülerini göster (TV tarayıcılarında ölçek sorunlarını teşhis için)
if (location.search.indexOf('debug') !== -1) {
  const dbg = document.createElement('div');
  dbg.style.cssText = 'position:fixed;left:8px;bottom:8px;z-index:9999;background:#ec2913;color:#fff;font:600 16px monospace;padding:6px 10px;border-radius:8px';
  document.body.appendChild(dbg);
  const upd = function () {
    const vv = window.visualViewport;
    dbg.textContent = 'inner ' + window.innerWidth + 'x' + window.innerHeight +
      ' | doc ' + document.documentElement.clientWidth + 'x' + document.documentElement.clientHeight +
      ' | dpr ' + window.devicePixelRatio +
      (vv ? ' | vv ' + Math.round(vv.width) + 'x' + Math.round(vv.height) + ' s' + vv.scale.toFixed(2) : '') +
      ' | ' + screenEl.style.transform;
  };
  upd(); setInterval(upd, 1000);
}

// ---- API
function forceMode(mode) {
  fetch('/api/mode', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ mode: mode }) })
    .catch(function () {});
}

// ---- Görünümler
function setView(name) {
  if (name === current) return;
  if (current && screens[current].hide) screens[current].hide();
  current = name;
  TABS.forEach(function (t) {
    document.getElementById('view-' + t).classList.toggle('active', t === name);
  });
  if (screens[name].show) screens[name].show();
  const a = document.activeElement;
  if (a && a !== document.body && a.blur) a.blur();
  wakeUi();
}

// ---- Arayüz otomatik gizleme (Tablo'da 5 sn, Müzik'te 4 sn sonra gizlenir)
function wakeUi() {
  screenEl.classList.remove('idle-ui');
  document.getElementById('view-art').classList.remove('ui-hidden');
  document.getElementById('view-music').classList.remove('ui-hidden');
  clearTimeout(navTimer);
  if (current === 'art' || current === 'music') {
    navTimer = setTimeout(function () {
      document.getElementById('view-' + current).classList.add('ui-hidden');
      if (current === 'music') screenEl.classList.add('idle-ui');
      const a = document.activeElement;
      if (a && a.blur) a.blur();
    }, current === 'music' ? 4000 : 5000);
  }
}

// ---- Cihaz bildirimleri: Apple Home'dan gelen değişiklik hangi ekranda olursak olalım görünsün
const toastBox = document.createElement('div');
toastBox.className = 'toasts';
screenEl.appendChild(toastBox);
let lastDevSig = null; // id -> "on|brightness"; null = ilk durum (bildirim yok)
function devSig(list) {
  const m = {};
  (list || []).forEach(function (d) { m[d.id] = (d.on ? 1 : 0) + '|' + (d.brightness == null ? '' : d.brightness); });
  return m;
}
function toast(d) {
  const t = document.createElement('div');
  t.className = 'toast' + (d.on ? ' on' : '');
  const what = d.on ? (d.brightness != null && d.type === 'light' ? 'Açık · %' + d.brightness : 'Açıldı') : 'Kapandı';
  t.innerHTML = '<span class="tdot"></span><span class="tname"></span><span class="tsub"></span>';
  t.querySelector('.tname').textContent = d.name || d.id;
  t.querySelector('.tsub').textContent = (d.room ? d.room + ' · ' : '') + what;
  toastBox.appendChild(t);
  while (toastBox.children.length > 3) toastBox.removeChild(toastBox.firstChild);
  requestAnimationFrame(function () { t.classList.add('show'); });
  setTimeout(function () { t.classList.remove('show'); setTimeout(function () { t.remove(); }, 400); }, 5000);
}
function notifyDevices(list) {
  const now = devSig(list);
  if (lastDevSig) {
    (list || []).forEach(function (d) { if (lastDevSig[d.id] !== now[d.id]) toast(d); });
  }
  lastDevSig = now;
}

// ---- Durum
function applyState(s) {
  state = s;
  notifyDevices(s.devices);
  if (s.mode !== lastServerMode) {
    lastServerMode = s.mode;
    setView(s.mode); // otomatik olay: elle seçimin üzerine yazar
  }
  TABS.forEach(function (t) { if (screens[t].update) screens[t].update(s, { connected: connected }); });
}
function setConn(v) {
  connected = v;
  if (state) screens.settings.update(state, { connected: connected });
}
function poll() {
  fetch('/api/state', { cache: 'no-store' }).then(function (r) {
    if (!r.ok) throw new Error('HTTP ' + r.status);
    return r.json();
  })
    .then(function (s) { setConn(true); applyState(s); })
    .catch(function () { setConn(false); });
}
function startPolling() {
  if (pollTimer) return;
  poll();
  pollTimer = setInterval(poll, 5000);
}
function connect() {
  if (!window.EventSource) { startPolling(); return; }
  es = new EventSource('/api/events');
  es.addEventListener('state', function (e) {
    if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
    setConn(true);
    try { applyState(JSON.parse(e.data)); } catch (err) {}
  });
  es.onerror = function () {
    setConn(false);
    startPolling(); // EventSource kendi yeniden bağlanır; bu arada 5 sn'lik yoklama
  };
}

// ---- Uzaktan kumanda: uzamsal odak
function candidates() {
  const modal = screenEl.querySelector('.modal.open');
  if (modal) return Array.prototype.slice.call(modal.querySelectorAll('[data-focus]'));
  const list = [];
  const view = document.getElementById('view-' + current);
  if (!view) return list;
  const els = view.querySelectorAll('[data-focus]');
  for (let i = 0; i < els.length; i++) {
    if (els[i].hidden || els[i].closest('[hidden], .ui-hidden')) continue;
    list.push(els[i]);
  }
  return list;
}
function center(r) { return { x: r.left + r.width / 2, y: r.top + r.height / 2 }; }
function moveFocus(dir) {
  const cur = document.activeElement && document.activeElement.hasAttribute && document.activeElement.hasAttribute('data-focus') ? document.activeElement : null;
  const list = candidates();
  if (!list.length) return;
  if (!cur) {
    list[0].focus();
    return;
  }
  const cr = cur.getBoundingClientRect(), cc = center(cr);
  let best = null, bestScore = Infinity;
  list.forEach(function (el) {
    if (el === cur) return;
    const r = el.getBoundingClientRect(), c = center(r);
    const dx = c.x - cc.x, dy = c.y - cc.y;
    let main, cross;
    if (dir === 'left') { if (dx >= -1) return; main = -dx; cross = Math.abs(dy); }
    else if (dir === 'right') { if (dx <= 1) return; main = dx; cross = Math.abs(dy); }
    else if (dir === 'up') { if (dy >= -1) return; main = -dy; cross = Math.abs(dx); }
    else { if (dy <= 1) return; main = dy; cross = Math.abs(dx); }
    const score = main + cross * 2.5;
    if (score < bestScore) { bestScore = score; best = el; }
  });
  if (best) best.focus();
}
document.addEventListener('focusin', function (e) { if (e.target.classList) e.target.classList.add('focus-ring'); });
document.addEventListener('focusout', function (e) { if (e.target.classList) e.target.classList.remove('focus-ring'); });

document.addEventListener('keydown', function (e) {
  const k = e.key, code = e.keyCode;
  if (current === 'music' && music.onKey && music.onKey(e)) { e.preventDefault(); return; }
  if (current === 'settings' && settings.onKey && settings.onKey(e)) { e.preventDefault(); return; }
  if (k === 'Backspace' || k === 'Escape' || k === 'GoBack' || code === 4 || code === 27 || code === 8) {
    e.preventDefault(); setView('home'); return;
  }
  if (k === 'ContextMenu' || code === 93) {
    e.preventDefault(); setView(current === 'settings' ? 'home' : 'settings'); return;
  }
  if (k >= '1' && k <= '4') { setView(TABS[Number(k) - 1]); return; }
  const viewArt = document.getElementById('view-art');
  const wasArtHidden = current === 'art' && viewArt.classList.contains('ui-hidden');
  wakeUi();
  if (wasArtHidden) { e.preventDefault(); return; }
  if (k === 'ArrowLeft' || code === 37) { e.preventDefault(); moveFocus('left'); }
  else if (k === 'ArrowRight' || code === 39) { e.preventDefault(); moveFocus('right'); }
  else if (k === 'ArrowUp' || code === 38) { e.preventDefault(); moveFocus('up'); }
  else if (k === 'ArrowDown' || code === 40) { e.preventDefault(); moveFocus('down'); }
  else if (k === 'Enter' || code === 13 || code === 23) {
    const a = document.activeElement;
    if (a && a.hasAttribute && a.hasAttribute('data-focus')) { e.preventDefault(); a.click(); }
  }
});

window.addEventListener('taulu-navigate', function (e) {
  const v = e && e.detail && e.detail.view;
  if (!v || !screens[v]) return;
  if (v === current) { wakeUi(); return; }
  setView(v);
});

// ---- Başlat
TABS.forEach(function (t) {
  const s = screens[t];
  s.init(document.getElementById('view-' + t), { forceMode: forceMode, setView: setView });
});
function tick() {
  const now = new Date();
  home.tick(now); art.tick(now);
}
setInterval(tick, 1000); tick();
setConn(false);
setView('home');
connect();



