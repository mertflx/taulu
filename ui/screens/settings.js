// Ayarlar: Coral seçenek listesi stili (bölüm başlığı + satırlar: etiket solda, değer/kontrol sağda)
import { esc, setHtml, setText } from '../util.js';
import { icon } from '../icons.js';

let root, elMode, elConn, elAir, elSpot, elPlace, elPc, elClaude, elCodex, elMic, elSyncLbl, elSyncBtn, elSyncBox;
let themeModal, elThemeBtn, elThemeDot, elThemeName, themeModalOpen = false;
let airConfigured = false, airOnline = false, purifierIp = '';
let outOverride = null, visible = false, syncRunning = false, syncPollTimer = 0, pendingPermRetry = false, lastPhase = '';

function opt(label, valueHtml, id) {
  return '<div class="opt"><span class="ol">' + label + '</span><span class="ov"' + (id ? ' id="' + id + '"' : '') + '>' + (valueHtml || '') + '</span></div>';
}
function showAir() {
  setHtml(elAir, airOnline ? '<span class="pill-ok">Çevrimiçi</span>' : '<span class="pill-no">' + (airConfigured ? 'Çevrimdışı' : 'Yapılandırılmadı') + '</span>');
}
function getJson(url) {
  return fetch(url, { cache: 'no-store' }).then(function (r) { return r.ok ? r.json() : null; }).catch(function () { return null; });
}
function postJson(url, body) {
  return fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body || {}) })
    .then(function (r) { return r.json().catch(function () { return null; }); })
    .catch(function () { return null; });
}

function syncTarget() {
  return outOverride === 'direct' ? 'direct' : 'airplay';
}

function updateOutputButtons() {
  const bs = root.querySelectorAll('[data-output]');
  const cur = outOverride || '';
  for (let i = 0; i < bs.length; i++) {
    bs[i].classList.toggle('on', bs[i].getAttribute('data-output') === cur);
  }
  const tgtLabel = syncTarget() === 'direct' ? 'Doğrudan' : 'HomePod';
  setText(elSyncLbl, tgtLabel + ' eşitleme');
  if (!syncRunning) {
    setHtml(elSyncBtn, icon('mic', 20) + '<span style="margin-left:10px">Mikrofonla eşitle (' + tgtLabel + ')</span>');
    elSyncBtn.classList.remove('on');
  } else {
    setText(elSyncBtn, 'İptal et');
    elSyncBtn.classList.add('on');
  }
}

function renderSyncStatus(st) {
  if (!st) return;
  syncRunning = !!st.running;
  updateOutputButtons();

  const mic = st.mic || {};
  if (!st.hasPermission) {
    setHtml(elMic, '<span class="pill-no">İzin gerekli</span>');
  } else if (mic.available) {
    const tag = mic.isRemote ? 'Kumanda mikrofonu' : 'Hazır';
    setHtml(elMic, '<span class="pill-ok">' + esc(mic.name || tag) + '</span><span>&nbsp;·&nbsp;Hazır</span>');
  } else {
    setHtml(elMic, '<span class="pill-no">' + esc(mic.name || 'Mikrofon yok') + '</span>');
  }

  const ph = st.phase || 'idle';
  const msg = st.message || '';
  if (syncRunning || ph === 'done' || ph === 'error') {
    const level = ph === 'listening' ? Math.max(0.04, Math.min(1, st.micLevel || 0)) : Math.max(0.04, Math.min(1, st.progress || 0));
    const barCls = ph === 'error' ? 'sync-meter err' : (ph === 'done' ? 'sync-meter ok' : 'sync-meter');
    const msgCls = ph === 'error' ? 'sync-msg err' : (ph === 'done' ? 'sync-msg ok' : 'sync-msg');
    setHtml(elSyncBox,
      '<div class="sync-box">' +
        '<div class="' + barCls + '"><i style="transform:scaleX(' + level.toFixed(3) + ')"></i></div>' +
        '<div class="' + msgCls + '">' + esc(msg) + '</div>' +
      '</div>');
  } else if (msg) {
    setHtml(elSyncBox, '<div class="set-hint">' + esc(msg) + '</div>');
  } else {
    setHtml(elSyncBox, '<div class="set-hint">Müzik ekranında OK tuşuyla veya kumanda mikrofonuyla ayarla.</div>');
  }

  if (lastPhase !== ph && ph === 'done') {
    loadSettingsOnly();
  }
  lastPhase = ph;

  if (syncRunning && visible) schedulePoll();
  else stopPoll();
}

function schedulePoll() {
  clearTimeout(syncPollTimer);
  syncPollTimer = setTimeout(function () {
    if (!visible) return;
    getJson('/api/sync/status').then(function (st) {
      if (visible && st) renderSyncStatus(st);
    });
  }, 200);
}

function stopPoll() {
  clearTimeout(syncPollTimer);
  syncPollTimer = 0;
}

function loadSettingsOnly() {
  Promise.all([getJson('/api/settings'), getJson('/api/health')]).then(function (r) {
    const st = r[0], h = r[1], box = root.querySelector('#s-home');
    airConfigured = !!(st && st.purifier && st.purifier.token);
    purifierIp = st && st.purifier && st.purifier.ip ? st.purifier.ip : '';
    outOverride = (st && (st.outputOverride === 'airplay' || st.outputOverride === 'direct')) ? st.outputOverride : null;
    updateOutputButtons();
    showAir();
    const l = st && st.latency;
    setHtml(root.querySelector('#s-lat'),
      l ? opt('Doğrudan (PC / telefon)', (l.directMs || 0) + ' ms') + opt('AirPlay (HomePod)', (l.airplayMs || 0) + ' ms') : opt('Gecikme', '<span class="pill-no">Bilgi yok</span>'));
    if (!st || !st.pushKey) {
      box.innerHTML = '<div class="opt"><span class="ov"><span class="pill-no">Anahtar gizli</span></span></div><div class="set-hint">Anahtar yalnızca TV\'nin kendisinde görünür.</div>';
      return;
    }
    const site = 'http://' + ((h && h.lanIp) || location.hostname) + ':8787/';
    const base = site + 'api/home/';
    const k = encodeURIComponent(st.pushKey);
    const u = function (label, url) { return '<div class="url"><div class="ul">' + label + '</div><code>' + esc(url) + '</code></div>'; };
    box.innerHTML =
      u('Ev içi', base + 'indoor?k=' + k + '&temp=…&humidity=…') +
      u('Cihaz', base + 'device?k=' + k + '&name=…&room=…&type=light&on=1&brightness=…') +
      u('Cihaz sil', base + 'device/remove?k=' + k + '&id=…') +
      u('Test', base + 'ping?k=' + k) +
      u('Başka cihazdan aç', site + '?k=' + k) +
      '<div class="set-hint">Kestirmeler → URL İçeriğini Al ile kullan (GET ya da POST).' + (purifierIp ? ' Hava temizleyici: ' + esc(purifierIp) : '') + '</div>';
  });
}

function load() {
  getJson('/api/spotify/status').then(function (st) {
    const hint = root.querySelector('#s-spot-hint');
    if (!st) { setHtml(elSpot, '<span class="pill-no">Durum alınamadı</span>'); hint.textContent = 'Sunucu henüz hazır değil.'; return; }
    if (st.authorized && st.rateLimitedUntil) {
      const mins = Math.max(1, Math.round((st.rateLimitedUntil - Date.now()) / 60000));
      const left = mins >= 90 ? '~' + Math.round(mins / 60) + ' sa' : mins + ' dk';
      setHtml(elSpot, '<span class="pill-no">Spotify sınırladı</span><span>&nbsp;·&nbsp;' + left + '</span>');
      hint.textContent = 'Spotify API geçici olarak kısıtlı; şarkı bilgisi HomePod üzerinden alınıyor.';
    } else if (st.authorized) {
      setHtml(elSpot, '<span class="pill-ok">Bağlı</span>' + (st.user ? '<span>&nbsp;·&nbsp;' + esc(st.user) + '</span>' : ''));
      hint.textContent = '';
    } else {
      setHtml(elSpot, '<span class="pill-no">' + (st.configured === false ? 'Yapılandırılmadı' : 'Bağlı değil') + '</span>');
      hint.textContent = 'TV tarayıcısında (TV Bro) http://127.0.0.1:8787/auth/spotify adresini aç.';
    }
  });
  getJson('/api/homepod/status').then(function (st) {
    const el = root.querySelector('#s-hp');
    if (!st) { setHtml(el, '<span class="pill-no">—</span>'); return; }
    const ok = /^bağlı/.test(st.status || '');
    setHtml(el, '<span class="' + (ok ? 'pill-ok' : 'pill-no') + '">' + (ok ? 'Bağlı' : esc(st.status || 'Bağlı değil')) + '</span>');
  });
  loadSettingsOnly();
  getJson('/api/sync/status').then(function (st) { if (st) renderSyncStatus(st); });
}

function musicStyle() {
  try { return localStorage.getItem('taulu.musicStyle') || 'aes'; } catch (e) { return 'aes'; }
}
function updateStyleButtons() {
  const bs = root.querySelectorAll('[data-mstyle]'), cur = musicStyle();
  for (let i = 0; i < bs.length; i++) bs[i].classList.toggle('on', bs[i].getAttribute('data-mstyle') === cur);
  let vv = 'on';
  try { vv = localStorage.getItem('taulu.musicVideo') || 'on'; } catch (e) {}
  const vb = root.querySelectorAll('[data-mvideo]');
  for (let i = 0; i < vb.length; i++) vb[i].classList.toggle('on', vb[i].getAttribute('data-mvideo') === vv);
}
function setMusicStyle(v) {
  try { localStorage.setItem('taulu.musicStyle', v); } catch (e) {}
  window.dispatchEvent(new CustomEvent('taulu-music-style', { detail: v }));
  updateStyleButtons();
}

const THEME_LIST = [
  { id: '', name: 'Varsayılan', desc: 'Gün boyu değişen atmosfer', swatches: ['#192532', '#27616b', '#ffc589'] },
  { id: 'koi', name: 'Koi', desc: 'Açık krem kâğıt · Japon stili', swatches: ['#efe5d8', '#d83a22', '#2a211c'] },
  { id: 'gece', name: 'Gece', desc: 'Gece yarısı mavisi · Sıcak amber', swatches: ['#0b0f17', '#3a2a1a', '#f2b35b'] },
  { id: 'orman', name: 'Orman', desc: 'Çam yeşili · Adaçayı ve altın', swatches: ['#17241d', '#3f6b52', '#e8c872'] },
  { id: 'alacakaranlik', name: 'Alacakaranlık', desc: 'Mor gökyüzü · Mercan ve şeftali', swatches: ['#1e1830', '#6a4a8c', '#ff9f7a'] }
];
function findTheme(id) {
  for (let i = 0; i < THEME_LIST.length; i++) {
    if (THEME_LIST[i].id === id) return THEME_LIST[i];
  }
  return THEME_LIST[0];
}
function theme() {
  try {
    const t = localStorage.getItem('taulu.theme') || '';
    return findTheme(t).id;
  } catch (e) { return ''; }
}
function updateThemeUI() {
  const cur = theme();
  const meta = findTheme(cur);
  if (elThemeName) setText(elThemeName, meta.name);
  if (elThemeDot) elThemeDot.setAttribute('data-pv', cur || 'default');
  if (themeModal) {
    const cards = themeModal.querySelectorAll('.theme-card[data-theme-opt]');
    for (let i = 0; i < cards.length; i++) {
      const active = cards[i].getAttribute('data-theme-opt') === cur;
      cards[i].classList.toggle('active', active);
      cards[i].setAttribute('aria-pressed', active ? 'true' : 'false');
    }
  }
}
function setTheme(v) {
  try { if (v) localStorage.setItem('taulu.theme', v); else localStorage.removeItem('taulu.theme'); } catch (e) {}
  if (v) document.documentElement.setAttribute('data-theme', v);
  else document.documentElement.removeAttribute('data-theme');
  updateThemeUI();
}
function themePreviewCard(t) {
  const pv = t.id || 'default';
  const swatches = t.swatches.map(function (c) {
    return '<i class="tp-sw" style="background:' + c + '"></i>';
  }).join('');
  return '<button class="theme-card" data-focus="1" data-theme-opt="' + esc(t.id) + '" aria-pressed="false">' +
    '<div class="tp-shot" data-pv="' + pv + '">' +
      '<div class="tp-body">' +
        '<div class="tp-left">' +
          '<div class="tp-time"><span class="tp-clock">21:45</span><span class="tp-date">18 Ara</span></div>' +
          '<div class="tp-salon"><img src="salon/110.webp" alt=""></div>' +
          '<div class="tp-chips">' +
            '<span class="tp-chip on"><i></i><b></b></span>' +
            '<span class="tp-chip"><i></i><b></b></span>' +
            '<span class="tp-chip"><i></i><b></b></span>' +
          '</div>' +
        '</div>' +
        '<div class="tp-right">' +
          '<div class="tp-wx">' +
            '<span class="tp-orb"></span>' +
            '<span class="tp-wx-main">' + icon('moon', 15) + '<span class="tp-temp">14°</span></span>' +
            '<span class="tp-lines"><i></i><i class="short"></i></span>' +
          '</div>' +
          '<div class="tp-sec">' +
            '<span class="tp-lbl"><i></i></span>' +
            '<div class="tp-inrow"><span class="tp-intemp">23.4°</span><span class="tp-lines"><i></i><i class="short"></i></span></div>' +
          '</div>' +
          '<div class="tp-sec">' +
            '<span class="tp-lbl"><i></i></span>' +
            '<div class="tp-bars"><span class="tp-bar"><i></i></span><span class="tp-bar pc"><i></i></span></div>' +
          '</div>' +
        '</div>' +
      '</div>' +
      '<div class="tp-nav">' +
        '<span class="tp-brand">Taulu</span>' +
        '<span class="tp-tabs"><i class="on"></i><i></i><i></i><i></i></span>' +
        (t.id === 'koi' ? '<span class="tp-tag">JAPON STİLİ</span>' : '') +
      '</div>' +
    '</div>' +
    '<div class="tp-meta">' +
      '<div class="tp-row">' +
        '<span class="tp-name">' + esc(t.name) + '</span>' +
        '<span class="tp-swatches">' + swatches + '</span>' +
        '<span class="tp-badge">' + icon('check', 16) + '<span>Aktif</span></span>' +
      '</div>' +
      '<div class="tp-desc">' + esc(t.desc) + '</div>' +
    '</div>' +
  '</button>';
}
function openThemeModal() {
  if (!themeModal) return;
  themeModalOpen = true;
  updateThemeUI();
  themeModal.classList.add('open');
  themeModal.setAttribute('aria-hidden', 'false');
  const target = themeModal.querySelector('.theme-card.active') || themeModal.querySelector('.theme-card');
  if (target) target.focus();
}
function closeThemeModal(restoreFocus) {
  if (!themeModalOpen || !themeModal) return;
  themeModalOpen = false;
  themeModal.classList.remove('open');
  themeModal.setAttribute('aria-hidden', 'true');
  if (restoreFocus && elThemeBtn) elThemeBtn.focus();
}

let reconnecting = false;
function reconnectAll(btn) {
  if (reconnecting) return;
  reconnecting = true;
  btn.textContent = 'Yenileniyor…';
  // Sunucuda Spotify yoklamasını + sözleri sıfırla, sonra sayfayı (SSE bağlantısıyla birlikte) yeniden yükle.
  Promise.all([postJson('/api/homepod/reconnect', {}), postJson('/api/spotify/reconnect', {})]).then(function (rs) {
    const res = rs[0] || rs[1];
    btn.textContent = res && res.ok ? 'Yenilendi' : 'Sunucu yanıt vermedi';
    setTimeout(function () { location.reload(); }, 1200);
  });
}

function startOrCancelSync() {
  if (syncRunning) {
    postJson('/api/sync/cancel', {}).then(function () {
      getJson('/api/sync/status').then(function (st) { if (st) renderSyncStatus(st); });
    });
    return;
  }
  const tgt = syncTarget();
  setHtml(elSyncBox, '<div class="sync-box"><div class="sync-meter"><i style="transform:scaleX(0.08)"></i></div><div class="sync-msg">Başlatılıyor…</div></div>');
  postJson('/api/sync/start', { target: tgt }).then(function (res) {
    if (!res) {
      setHtml(elSyncBox, '<div class="sync-box"><div class="sync-msg err">Sunucu yanıt vermedi.</div></div>');
      return;
    }
    if (res.needPermission) {
      pendingPermRetry = true;
      setHtml(elSyncBox, '<div class="sync-box"><div class="sync-msg err">' + esc(res.message || 'Mikrofon izni gerekli.') + '</div></div>');
      return;
    }
    if (!res.ok) {
      setHtml(elSyncBox, '<div class="sync-box"><div class="sync-msg err">' + esc(res.message || 'Başlatılamadı.') + '</div></div>');
      return;
    }
    syncRunning = true;
    lastPhase = 'checking';
    updateOutputButtons();
    schedulePoll();
  });
}

export default {
  id: 'settings',
  init(el, api) {
    root = el;
    root.innerHTML =
      '<div class="page"><div class="set-cols">' +
        '<div class="set-col">' +
          '<h2>Bağlantılar</h2>' +
          opt('Sunucu', '', 's-conn') + opt('Spotify', '', 's-spot') + opt('HomePod', '', 's-hp') + opt('Hava temizleyici', '', 's-air') +
          opt('PC Ajanı', '', 's-pc') + opt('Claude', '', 's-claude') + opt('Codex', '', 's-codex') +
          '<div class="set-hint" id="s-spot-hint"></div>' +
          '<div class="opt"><span class="ol">Bağlantıyı yenile</span><span class="ov">' +
          '<button class="btn" data-focus="1" id="s-reconnect">Yenile</button></span></div>' +
          '<div class="set-hint">Şarkı donarsa ya da sözler gelmezse: Spotify bağlantısını ve ekranı yeniler.</div>' +
        '</div>' +
        '<div class="set-col">' +
          '<h2>Konum</h2>' + opt('Hava durumu yeri', '', 's-place') +
          '<h2>Modu zorla</h2>' +
          '<div class="opt"><span class="ol">Şu an: <span id="s-mode">-</span></span><span class="ov btnrow">' +
          '<button class="btn" data-focus="1" data-mode="home">Ev</button>' +
          '<button class="btn" data-focus="1" data-mode="music">Müzik</button>' +
          '<button class="btn" data-focus="1" data-mode="art">Tablo</button></span></div>' +
          '<div class="set-hint">Varsayılan ekran Ev · Tablo yalnızca elle açılır (slayt 2 dk)</div>' +
          '<h2>Müzik tasarımı</h2>' +
          '<div class="opt"><span class="ol">Görünüm</span><span class="ov btnrow">' +
          '<button class="btn" data-focus="1" data-mstyle="aes">Aesthetic</button>' +
          '<button class="btn" data-focus="1" data-mstyle="classic">Klasik</button></span></div>' +
          '<h2>Tema</h2>' +
          '<div class="opt">' +
            '<span class="ol">Ev ekranı teması</span>' +
            '<span class="ov">' +
              '<button class="btn theme-trigger" data-focus="1" id="s-theme-btn">' +
                '<span class="theme-dot" id="s-theme-dot"></span>' +
                '<span id="s-theme-name">Varsayılan</span>' +
                icon('chevronRight', 20) +
              '</button>' +
            '</span>' +
          '</div>' +
          '<div class="set-hint">Temaları önizleyerek seç; Ev ekranının renkleri ve yazı tipi değişir.</div>' +
        '</div>' +
        '<div class="set-col">' +
          '<h2>Ses gecikmesi</h2><div id="s-lat"></div>' +
          '<div class="opt"><span class="ol">Ses çıkışı</span><span class="ov btnrow">' +
          '<button class="btn" data-focus="1" data-output="">Otomatik</button>' +
          '<button class="btn" data-focus="1" data-output="airplay">HomePod</button>' +
          '<button class="btn" data-focus="1" data-output="direct">Doğrudan</button></span></div>' +
          opt('Mikrofon', '<span class="pill-no">Kontrol ediliyor…</span>', 's-mic') +
          '<div class="opt"><span class="ol" id="s-sync-lbl">HomePod eşitleme</span><span class="ov">' +
          '<button class="btn" data-focus="1" id="s-sync-btn">Mikrofonla eşitle</button></span></div>' +
          '<div id="s-sync-box"><div class="set-hint">Müzik ekranında OK tuşuyla veya kumanda mikrofonuyla ayarla.</div></div>' +
          '<h2>Apple Home bağlantısı</h2><div id="s-home">Yükleniyor…</div>' +
        '</div>' +
      '</div></div>';
    elMode = root.querySelector('#s-mode');
    elConn = root.querySelector('#s-conn'); elAir = root.querySelector('#s-air');
    elSpot = root.querySelector('#s-spot'); elPlace = root.querySelector('#s-place');
    elPc = root.querySelector('#s-pc'); elClaude = root.querySelector('#s-claude'); elCodex = root.querySelector('#s-codex');
    elMic = root.querySelector('#s-mic'); elSyncLbl = root.querySelector('#s-sync-lbl');
    elSyncBtn = root.querySelector('#s-sync-btn'); elSyncBox = root.querySelector('#s-sync-box');
    elThemeBtn = root.querySelector('#s-theme-btn');
    elThemeDot = root.querySelector('#s-theme-dot');
    elThemeName = root.querySelector('#s-theme-name');
    themeModal = document.createElement('div');
    themeModal.className = 'modal theme-modal';
    themeModal.id = 'theme-modal';
    themeModal.setAttribute('role', 'dialog');
    themeModal.setAttribute('aria-modal', 'true');
    themeModal.setAttribute('aria-hidden', 'true');
    themeModal.innerHTML =
      '<div class="theme-dialog">' +
        '<div class="tm-head">' +
          '<div><h2>Tema seç</h2><div class="tm-sub">Ev ekranının görünümünü seç — değişiklik hemen uygulanır</div></div>' +
          '<button class="btn tm-close" data-focus="1" id="tm-close">' + icon('x', 20) + '<span>Kapat</span></button>' +
        '</div>' +
        '<div class="tm-grid">' + THEME_LIST.map(themePreviewCard).join('') + '</div>' +
        '<div class="tm-hint">Ok tuşlarıyla gez · OK ile seç · Geri ile kapat</div>' +
      '</div>';
    (document.getElementById('screen') || root).appendChild(themeModal);
    themeModal.addEventListener('click', function (e) {
      if (e.target === themeModal) { closeThemeModal(true); return; }
      const cb = e.target.closest ? e.target.closest('#tm-close') : null;
      if (cb) { closeThemeModal(true); return; }
      const tc = e.target.closest ? e.target.closest('.theme-card[data-theme-opt]') : null;
      if (tc) {
        setTheme(tc.getAttribute('data-theme-opt'));
        closeThemeModal(true);
      }
    });
    updateOutputButtons();
    updateStyleButtons();
    updateThemeUI();
    load();
    root.addEventListener('click', function (e) {
      const mb = e.target.closest ? e.target.closest('[data-mode]') : null;
      if (mb) { api.forceMode(mb.getAttribute('data-mode')); return; }
      const ob = e.target.closest ? e.target.closest('[data-output]') : null;
      if (ob) {
        const val = ob.getAttribute('data-output') || null;
        outOverride = val;
        updateOutputButtons();
        postJson('/api/output', { output: val }).then(loadSettingsOnly);
        return;
      }
      const sb = e.target.closest ? e.target.closest('#s-sync-btn') : null;
      if (sb) { startOrCancelSync(); return; }
      const msb = e.target.closest ? e.target.closest('[data-mstyle]') : null;
      if (msb) { setMusicStyle(msb.getAttribute('data-mstyle')); return; }
      const mvb = e.target.closest ? e.target.closest('[data-mvideo]') : null;
      if (mvb) {
        const v = mvb.getAttribute('data-mvideo');
        try { localStorage.setItem('taulu.musicVideo', v); } catch (err) {}
        window.dispatchEvent(new CustomEvent('taulu-music-video', { detail: v }));
        updateStyleButtons();
        return;
      }
      const tb = e.target.closest ? e.target.closest('#s-theme-btn') : null;
      if (tb) { openThemeModal(); return; }
      const rb = e.target.closest ? e.target.closest('#s-reconnect') : null;
      if (rb) reconnectAll(rb);
    });
    window.addEventListener('taulu-mic-permission', function (e) {
      if (!visible || !pendingPermRetry) return;
      pendingPermRetry = false;
      if (e && e.detail && e.detail.granted) {
        startOrCancelSync();
      } else {
        getJson('/api/sync/status').then(function (st) { if (st) renderSyncStatus(st); });
      }
    });
  },
  show() { visible = true; load(); },
  hide() { visible = false; pendingPermRetry = false; stopPoll(); closeThemeModal(false); },
  onKey(e) {
    if (!themeModalOpen) return false;
    const k = e.key, code = e.keyCode;
    if (k === 'Backspace' || k === 'Escape' || k === 'GoBack' || code === 4 || code === 27 || code === 8) {
      closeThemeModal(true);
      return true;
    }
    if (k >= '1' && k <= '4') return true;
    return false;
  },
  update(s, ctx) {
    setText(elMode, { home: 'Ev', music: 'Müzik', art: 'Tablo' }[s.mode] || s.mode);
    airOnline = !!(s.air && s.air.online);
    showAir();
    setText(elPlace, (s.weather && s.weather.place) || '—');
    setHtml(elConn, ctx.connected ? '<span class="pill-ok">Bağlı</span>' : '<span class="pill-no">Kopuk</span>');
    const pc = s.pc;
    setHtml(elPc, pc && pc.online
      ? '<span class="pill-ok">Çevrimiçi</span>' + (pc.host ? '<span>&nbsp;·&nbsp;' + esc(pc.host) + '</span>' : '')
      : '<span class="pill-no">Çevrimdışı</span>');
    const u = s.usage || {};
    function fmtUsage(d) {
      if (!d || (!d.configured && !d.ok)) return '<span class="pill-no">Bağlı değil</span>';
      if (d.ok) return '<span class="pill-ok">Bağlı</span>' + (d.plan ? '<span>&nbsp;·&nbsp;' + esc(d.plan.toUpperCase()) + '</span>' : '');
      return '<span class="pill-no">' + esc(d.error || 'Hata') + '</span>';
    }
    setHtml(elClaude, fmtUsage(u.claude));
    setHtml(elCodex, fmtUsage(u.codex));
    const bs = root.querySelectorAll('[data-mode]');
    for (let i = 0; i < bs.length; i++) bs[i].classList.toggle('on', bs[i].getAttribute('data-mode') === s.mode);
  }
};
