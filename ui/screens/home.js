// Mali-450 için: yalnızca olay tabanlı değişiklikler, DOM'a sadece değişince yazılır, sürekli animasyon yok.
import { hhmm, trDateShort, esc, fmt1, setText, setHtml } from '../util.js';
import { icon, wmoIcon, conditionIcon } from '../icons.js';
import { createSalon } from '../salon.js';

const STALE_MS = 3 * 3600 * 1000;
const DEV_TYPE_TR = {
  computer: 'Bilgisayar',
  tv: 'Televizyon',
  stb: 'Televizyon',
  castvideo: 'Televizyon',
  smartphone: 'Telefon',
  tablet: 'Tablet',
  speaker: 'Hoparlör',
  castaudio: 'Hoparlör',
  audiodongle: 'Hoparlör',
  avr: 'Ses Sistemi',
  gameconsole: 'Konsol',
  automobile: 'Araç',
  smartwatch: 'Saat',
  wearable: 'Saat'
};
let root, api, salon, visible = false;
let elClock, elDate, elWxIco, elWxTemp, elWxCond, elWxPlace, elHours, elSky, elOrb, elSkyLabel;
let elInTemp, elInHum, elInAir, elInSrc, elInDev, elChips;
let elPc, elPcBody, elUsage, elUsageBody;
let elMusic, elNpLive, elNpCover, elNpTitle, elNpArtist, elNpFill, elNpCur, elNpDur, elNpPill;
let devSig = '', dg = [], clockReady = false, lastMin = -1;
let weather = {}, lastSkyKey = '';
let m = null, skew = 0, haveSkew = false, recvAt = Date.now(), npTimer = 0, npKey = '', coverKey = '';
let lastUsage = null;

function pmColor(v) { return v <= 12 ? '#8deac1' : v <= 35 ? '#f2cf3a' : v <= 55 ? '#f28a2e' : '#ec2913'; }
function pmWord(v) { return v <= 12 ? 'İyi' : v <= 35 ? 'Orta' : v <= 55 ? 'Hassas' : 'Kötü'; }
function temp0(v) { const r = Math.round(v); return (r < 0 ? '−' + (-r) : '' + r) + '°'; }
function thermColor(t) { return t == null ? '' : t < 60 ? '#8deac1' : t < 75 ? '#f2cf3a' : t < 85 ? '#f28a2e' : '#ec2913'; }
function pctColor(p) { return p < 60 ? '' : p < 85 ? '#f2cf3a' : '#ec2913'; }
function fmtReset(ts, nowMs) {
  if (!ts) return '';
  const diff = ts - nowMs;
  if (diff <= 0) return 'yenileniyor';
  const mins = Math.ceil(diff / 60000);
  if (mins < 60) return mins + ' dk';
  const hrs = Math.floor(mins / 60), rem = mins % 60;
  if (hrs < 24) return hrs + 's' + (rem ? ' ' + rem + 'dk' : '');
  const d = new Date(ts);
  const days = ['Paz', 'Pzt', 'Sal', 'Çar', 'Per', 'Cum', 'Cmt'];
  return days[d.getDay()] + ' ' + hhmm(d);
}
function fmtExpiryDays(ts, nowMs) {
  if (!ts) return '';
  const diff = ts - nowMs;
  if (diff <= 0) return 'süresi doldu';
  const hrs = Math.ceil(diff / 3600000);
  if (hrs < 24) return hrs + ' saat kaldı';
  const days = Math.floor(diff / 86400000);
  return days + ' gün kaldı';
}

// ---- Zaman / gökyüzü
function toMinutes(v, fallback) {
  if (v == null || v === '') return fallback;
  let d = null;
  if (typeof v === 'number') d = new Date(v < 1e11 ? v * 1000 : v);
  else if (/^\d{1,2}:\d{2}$/.test(v)) { const p = v.split(':'); return Number(p[0]) * 60 + Number(p[1]); }
  else { const ms = Date.parse(v); if (!isNaN(ms)) d = new Date(ms); }
  return d ? d.getHours() * 60 + d.getMinutes() : fallback;
}
function skyState(now) {
  const sr = toMinutes(weather.sunrise, 7 * 60), ss = toMinutes(weather.sunset, 19 * 60);
  const t = now.getHours() * 60 + now.getMinutes() + now.getSeconds() / 60;
  let phase;
  if (t >= sr - 45 && t < sr + 45) phase = 'dawn';
  else if (t >= sr + 45 && t < ss - 45) phase = 'day';
  else if (t >= ss - 45 && t < ss + 45) phase = 'dusk';
  else phase = 'night';
  const isDay = t >= sr && t < ss;
  const progress = isDay ? (t - sr) / (ss - sr) : ((t - ss + 1440) % 1440) / (1440 - ss + sr);
  return { phase, isDay, progress, sr, ss };
}

// USNO: 6 Ocak 2000 yeni ayından itibaren ortalama sinodik ay ile yaklaşık evre.
function moonPath(now) {
  const cycles = (now - Date.UTC(2000, 0, 6, 18, 14)) / (29.53059 * 86400000);
  const angle = (cycles % 1) * Math.PI * 2;
  const side = angle < Math.PI ? 1 : 0;
  const cos = Math.cos(angle);
  const inner = cos < 0 ? side : 1 - side;
  return 'M18 1 A17 17 0 0 ' + side + ' 18 35 A' + (17 * Math.abs(cos)).toFixed(2) + ' 17 0 0 ' + inner + ' 18 1Z';
}

function paintSky(now, st) {
  if (root.dataset.phase !== st.phase) root.dataset.phase = st.phase;
  // Gece yayı, gün batımından gün doğumuna kadar geçen süreyi gösterir.
  const x = 22 + 196 * st.progress;
  const y = 64 - 144 * st.progress * (1 - st.progress);
  const pos = 'translate(' + (x - 18).toFixed(1) + 'px,' + (y - 18).toFixed(1) + 'px)';
  if (elOrb.style.transform !== pos) elOrb.style.transform = pos;
  const type = st.isDay ? 'sun' : 'moon';
  if (elSky.dataset.orb !== type) elSky.dataset.orb = type;
  setHtml(elOrb, st.isDay ? '' : '<svg viewBox="0 0 36 36"><path fill="#fff9df" d="' + moonPath(now) + '"/></svg>');
  const next = st.isDay ? st.ss : st.sr;
  const label = st.isDay ? 'Gün batımı' : 'Gün doğumu';
  const known = st.isDay ? weather.sunset : weather.sunrise;
  setText(elSkyLabel, known ? label + '  ' + hhmm(new Date(2000, 0, 1, 0, next)) : (st.isDay ? 'Gündüz' : 'Gece'));
}
function setClock(str) {
  for (let i = 0; i < 5; i++) {
    const c = str.charAt(i), e = dg[i];
    if (e.textContent === c) continue;
    e.textContent = c;
    if (clockReady) { e.classList.remove('roll'); void e.offsetWidth; e.classList.add('roll'); }
  }
  clockReady = true;
}

// ---- Hava durumu
function hourlyRow(now) {
  const list = Array.isArray(weather.hourly) ? weather.hourly : [];
  const t0 = now.getTime();
  const next = list.filter(function (h) { return h && typeof h.t === 'number' && h.t > t0; }).slice(0, 6);
  if (!next.length) return '';
  return next.map(function (h) {
    const hh = new Date(h.t);
    return '<div class="hr"><span class="hr-t">' + hhmm(hh) + '</span>' +
      icon(wmoIcon(h.code, h.isDay !== false && h.isDay !== 0), 30) +
      '<span class="hr-v">' + (h.temp == null ? '--' : temp0(h.temp)) + '</span></div>';
  }).join('');
}
function paintWeather(now) {
  const w = weather;
  const st = skyState(now);
  const skyKey = [Math.floor(now.getTime() / 60000), w.sunrise, w.sunset].join('|');
  if (skyKey !== lastSkyKey) {
    paintSky(now, st);
    lastSkyKey = skyKey;
  }
  const day = (w.sunrise && w.sunset) || w.isDay == null ? st.isDay : !!w.isDay;
  const ic = w.code != null ? wmoIcon(w.code, day) : conditionIcon(w.condition, day);
  setHtml(elWxIco, icon(ic, 64));
  setText(elWxTemp, w.temp == null ? '--°' : temp0(w.temp));
  setText(elWxCond, w.condition || '');
  const hl = w.high != null && w.low != null ? '  ·  \u2191' + Math.round(w.high) + '° \u2193' + Math.round(w.low) + '°' : '';
  setText(elWxPlace, (w.place || '') + hl);
  const hrs = hourlyRow(now);
  setHtml(elHours, hrs);
  elHours.hidden = !hrs;
}

// ---- Işıklar ve diğer cihazlar
const LIGHT_ORDER = ['salon', 'salon-isik', 'lambader', 'masa'];
function lightIcon(id) {
  if (id === 'lambader') return 'floorLamp';
  if (id === 'masa') return 'deskLamp';
  return id === 'salon' || id === 'salon-isik' ? 'pendant' : 'bulb';
}
function lightLabel(d) { return d.id === 'salon' || d.id === 'salon-isik' ? 'Salon' : (d.name || d.id); }
function paintLights(devs) {
  const lights = devs.filter(function (d) { return d.type === 'light'; });
  [['salon', 'Salon'], ['lambader', 'Lambader'], ['masa', 'Masa']].forEach(function (p) {
    if (!lights.some(function (d) { return d.id === p[0] || (p[0] === 'salon' && d.id === 'salon-isik'); })) lights.push({ id: p[0], name: p[1], unknown: true });
  });
  lights.sort(function (a, b) {
    const ia = LIGHT_ORDER.indexOf(a.id), ib = LIGHT_ORDER.indexOf(b.id);
    return (ia < 0 ? 99 : ia) - (ib < 0 ? 99 : ib);
  });
  setHtml(elChips, lights.map(function (d) {
    const br = d.on && d.brightness != null ? ' %' + Math.round(d.brightness) : '';
    return '<div class="chip' + (d.on ? ' on' : '') + '"><span class="chip-ico">' + icon(lightIcon(d.id), 46) + '</span>' +
      '<span class="chip-tx"><span class="chip-n">' + esc(lightLabel(d)) + '</span><span class="chip-s">' + (d.unknown ? 'Bekleniyor' : d.on ? 'Açık' + esc(br) : 'Kapalı') + '</span></span></div>';
  }).join(''));
  const other = devs.filter(function (d) { return d.type !== 'light'; });
  setHtml(elInDev, other.map(function (d) {
    return '<span class="dchip' + (d.on ? ' on' : '') + '">' + icon(d.type === 'outlet' ? 'plug' : 'bulb', 22) +
      '<span>' + esc(d.name || d.id) + ' · ' + (d.on ? 'Açık' : 'Kapalı') + '</span></span>';
  }).join(''));
}

// ---- Ev içi
function paintIndoor(s) {
  const ind = s.indoor || {};
  if (ind.temp == null) {
    setText(elInTemp, '--°');
    setText(elInSrc, 'Veri bekleniyor');
  } else {
    setText(elInTemp, fmt1(ind.temp) + '°');
    const stale = ind.updatedAt && (s.serverNow || Date.now()) - ind.updatedAt > STALE_MS;
    if (stale) setText(elInSrc, 'Son güncelleme ' + hhmm(new Date(ind.updatedAt)));
    else setText(elInSrc, ind.source === 'purifier' ? '' : 'Apple Home');
  }
  setText(elInHum, ind.humidity == null ? '--' : '%' + ind.humidity);
}

// ---- Hava temizleyici (Ev içi kartında nemin altında, filtresiz)
function paintAir(s) {
  const air = s.air;
  if (!air || !air.online || air.pm25 == null) {
    setHtml(elInAir,
      '<span class="in-tl">' + icon('wind', 24) + '<span>Hava</span></span>' +
      '<span class="in-air-off">' + (air ? 'Çevrimdışı' : 'Bağlı değil') + '</span>');
    return;
  }
  const v = air.pm25;
  setHtml(elInAir,
    '<span class="in-tl">' + icon('wind', 24) + '<span>Hava</span></span>' +
    '<span class="in-air-val">' +
      '<span class="in-air-v">' + v + '</span>' +
      '<span class="in-air-u">µg/m³</span>' +
      '<span class="in-air-q" style="color:' + pmColor(v) + '">' + pmWord(v) + '</span>' +
      (air.on === false ? '<span class="in-air-m">Kapalı</span>' : '') +
    '</span>');
}

// ---- PC telemetrisi (yalnızca PC açıkken görünür)
function pcRow(label, pct, sub, temp, barColor) {
  const p = pct == null ? 0 : Math.max(0, Math.min(100, Math.round(pct)));
  const tc = thermColor(temp);
  const bc = barColor || pctColor(p);
  return '<div class="sys-m">' +
    '<div class="sys-mh"><span class="sys-mn">' + label + '</span>' +
      (sub ? '<span class="sys-ms">' + esc(sub) + '</span>' : '') +
      '<span class="sys-mv">' +
        (pct == null ? '' : '<b>%' + p + '</b>') +
        (temp == null ? '' : '<span class="sys-tp"' + (tc ? ' style="color:' + tc + '"' : '') + '>' + Math.round(temp) + '°C</span>') +
      '</span></div>' +
    '<div class="sys-bar"><i style="transform:scaleX(' + (p / 100).toFixed(3) + ')' + (bc ? ';background:' + bc : '') + '"></i></div>' +
  '</div>';
}
function paintPc(s) {
  const pc = s.pc;
  const on = !!(pc && pc.online);
  elPc.hidden = !on;
  if (!on) return;
  const cpu = pc.cpu || {}, mem = pc.memory || {}, gpu = pc.gpu;
  const host = pc.host ? '<span class="lbl-r pc-live"><i class="pc-dot"></i>' + esc(pc.host) + '</span>' : '<span class="lbl-r pc-live"><i class="pc-dot"></i>Açık</span>';
  const memSub = mem.usedGb != null && mem.totalGb != null ? fmt1(mem.usedGb) + ' / ' + Math.round(mem.totalGb) + ' GB' : '';
  const gpuSub = gpu && gpu.vramUsedGb != null && gpu.vramTotalGb != null ? fmt1(gpu.vramUsedGb) + ' / ' + Math.round(gpu.vramTotalGb) + ' GB' : '';
  let html = '<div class="lbl"><span>Bilgisayar</span>' + host + '</div><div class="pc-rows">';
  html += pcRow('CPU', cpu.percent, cpu.name && cpu.name.length <= 20 ? cpu.name : '', cpu.temp);
  html += pcRow('RAM', mem.percent, memSub, null);
  if (gpu && (gpu.percent != null || gpu.temp != null)) {
    html += pcRow('GPU', gpu.percent, gpuSub, gpu.temp);
  }
  html += '</div>';
  setHtml(elPcBody, html);
}

// ---- Claude & Codex kullanım kotaları (PC kapalıyken de canlı)
function usageBar(label, win, accent, nowMs) {
  if (!win || win.percent == null) return '';
  const p = Math.max(0, Math.min(100, Math.round(win.percent)));
  const rst = win.resetsAt ? fmtReset(win.resetsAt, nowMs) : '';
  const col = p >= 90 ? '#ec2913' : p >= 75 ? '#f28a2e' : accent;
  return '<div class="u-row">' +
    '<div class="u-rh"><span class="u-rl">' + label + '</span>' +
      (rst ? '<span class="u-rr">· ' + esc(rst) + '</span>' : '') +
      '<span class="u-rv">%' + p + '</span></div>' +
    '<div class="sys-bar"><i style="transform:scaleX(' + (p / 100).toFixed(3) + ');background:' + col + '"></i></div>' +
  '</div>';
}
function usageResetRow(rc, accent, nowMs) {
  if (!rc || rc.available == null) return '';
  const n = Math.max(0, Math.round(rc.available));
  if (n <= 0) {
    return '<div class="u-rst none">' + icon('refresh', 17) + '<span>Reset hakkı yok</span></div>';
  }
  const exp = rc.expiresAt ? fmtExpiryDays(rc.expiresAt, nowMs) : '';
  const soon = rc.expiresAt && (rc.expiresAt - nowMs) < 3 * 86400000;
  return '<div class="u-rst">' +
    '<span class="u-rst-l" style="color:' + accent + '">' + icon('refresh', 17) + '<span>' + n + ' reset hakkı</span></span>' +
    (exp ? '<span class="u-rst-e' + (soon ? ' soon' : '') + '">' + esc(exp) + '</span>' : '') +
  '</div>';
}
function usageProviderBlock(title, accent, d, nowMs) {
  const plan = d && d.plan ? '<span class="u-plan">' + esc(d.plan.toUpperCase()) + '</span>' : '';
  const hasData = d && (d.fiveHour || d.sevenDay);
  let body;
  if (hasData) {
    body = usageBar('5 saat', d.fiveHour, accent, nowMs) +
      usageBar('7 gün', d.sevenDay, accent, nowMs) +
      usageResetRow(d.resetCredits, accent, nowMs);
    if (d.error) body += '<div class="u-err">' + esc(d.error) + '</div>';
  } else if (d && d.configured) {
    body = '<div class="u-empty">' + esc(d.error || 'Yükleniyor…') + '</div>';
  } else {
    body = '<div class="u-empty">Bağlı değil</div>';
  }
  return '<div class="u-prov">' +
    '<div class="u-ph"><img class="u-logo" src="' + title.toLowerCase() + '-color.svg" alt=""><span class="u-pn">' + title + '</span>' + plan + '</div>' +
    body +
  '</div>';
}
function paintUsage(u) {
  lastUsage = u || {};
  const nowMs = Date.now() + skew;
  const cl = lastUsage.claude || null, cx = lastUsage.codex || null;
  const upd = Math.max((cl && cl.updatedAt) || 0, (cx && cx.updatedAt) || 0);
  const sub = upd ? '<span class="lbl-r">' + hhmm(new Date(upd)) + '</span>' : '';
  const html =
    '<div class="lbl"><span>Kullanım</span>' + sub + '</div>' +
    '<div class="u-grid">' +
      usageProviderBlock('Claude', '#ff996e', cl, nowMs) +
      usageProviderBlock('Codex', '#72caff', cx, nowMs) +
    '</div>';
  setHtml(elUsageBody, html);
}

// ---- Şimdi çalıyor
function noteServerNow(sn) {
  if (typeof sn !== 'number') return;
  const d = sn - Date.now();
  if (!haveSkew || Math.abs(d - skew) > 1000) { skew = d; haveSkew = true; } else skew += (d - skew) * 0.2;
}
function position() {
  if (!m) return 0;
  const dur = m.durationMs || 0;
  let p = m.progressMs || 0;
  if (m.isPlaying) p += typeof m.sampledAt === 'number' ? (Date.now() + skew) - m.sampledAt : Date.now() - recvAt;
  p -= typeof m.offsetMs === 'number' ? m.offsetMs : 0;
  return Math.max(0, dur ? Math.min(dur, p) : p);
}
function mmss(ms) {
  const s = Math.max(0, Math.floor(ms / 1000));
  return Math.floor(s / 60) + ':' + (s % 60 < 10 ? '0' : '') + (s % 60);
}
function paintProgress() {
  if (!m) return;
  const dur = m.durationMs || 0, p = position();
  elNpFill.style.transform = 'scaleX(' + (dur ? Math.min(1, p / dur) : 0).toFixed(3) + ')';
  setText(elNpCur, mmss(p));
  setText(elNpDur, mmss(dur));
}
function syncNpTimer() {
  const need = visible && m && m.isPlaying && (m.title || m.isPlaying);
  if (need && !npTimer) npTimer = setInterval(paintProgress, 1000);
  else if (!need && npTimer) { clearInterval(npTimer); npTimer = 0; }
}
function setNpCover(url) {
  coverKey = url || '';
  elNpCover.style.backgroundImage = url ? 'url("' + url + '")' : '';
}
function musicDeviceLabel(s, nm) {
  if ((s.airplay && s.airplay.active) || nm.output === 'airplay') return 'HomePod';
  const dev = nm.device;
  if (!dev) return '';
  const name = (dev.name || '').trim();
  const type = (dev.type || '').toLowerCase();
  if (/homepod/i.test(name)) return 'HomePod';
  if (DEV_TYPE_TR[type]) return DEV_TYPE_TR[type];
  if (/tv|mi ?box|chromecast|apple ?tv|bravia|webos|tizen/i.test(name)) return 'Televizyon';
  if (/desktop|laptop|macbook|imac|\bpc\b|windows|web player|chrome|edge|firefox/i.test(name)) return 'Bilgisayar';
  if (/iphone|phone|pixel|galaxy|redmi|xiaomi/i.test(name)) return 'Telefon';
  if (/ipad|tablet/i.test(name)) return 'Tablet';
  return '';
}
function paintMusic(s) {
  const nm = s.music || {};
  noteServerNow(s.serverNow);
  m = nm; recvAt = Date.now();
  const live = !!(nm.title || nm.isPlaying);
  elMusic.hidden = !live;
  elMusic.classList.toggle('live', live);
  if (live) {
    const key = nm.trackId || (nm.title + '|' + nm.artist);
    if (key !== npKey) { npKey = key; }
    if ((nm.coverUrl || '') !== coverKey) setNpCover(nm.coverUrl || null);
    setText(elNpTitle, nm.title || 'Müzik');
    setText(elNpArtist, nm.artist || '');
    const ap = (s.airplay && s.airplay.active) || nm.output === 'airplay';
    const pill = musicDeviceLabel(s, nm);
    setHtml(elNpPill, pill ? '<span class="np-pill">' + (ap ? icon('airplay', 18) : icon('music', 18)) + '<span>' + esc(pill) + '</span></span>' : '');
    paintProgress();
  } else if (coverKey) setNpCover(null);
  syncNpTimer();
}

export default {
  id: 'home',
  init(el, a) {
    root = el; api = a;
    root.innerHTML =
      '<div class="page"><div class="home-grid">' +
        '<section class="salon-card">' +
          '<header class="home-time"><div class="clock-big" id="h-clock"></div><div class="date-big" id="h-date"></div></header>' +
          '<div class="salon-slot"></div>' +
          '<div class="in-dev" id="in-dev"></div>' +
          '<button class="c-music compact" id="h-music" data-focus="1" hidden>' +
            '<div class="np-live" id="np-live">' +
              '<div class="np-cover" id="np-cover">' + icon('music', 32) + '</div>' +
              '<div class="np-info">' +
                '<div class="np-head"><span class="np-title" id="np-title"></span><span id="np-pill"></span></div>' +
                '<div class="np-artist" id="np-artist"></div>' +
                '<div class="np-progrow"><span id="np-cur">0:00</span><div class="np-prog"><i id="np-fill"></i></div><span id="np-dur">0:00</span></div>' +
              '</div>' +
            '</div>' +
          '</button>' +
          '<div class="chips" id="h-chips"></div>' +
        '</section>' +
        '<div class="home-right" id="h-right">' +
          '<section class="weather">' +
            '<div class="sky-track" id="sky-track">' +
              '<svg viewBox="0 0 240 72" aria-hidden="true"><path d="M22 64 Q120 -8 218 64" fill="none" stroke="currentColor" stroke-dasharray="3 5" stroke-width="2"/><path d="M4 64H236" stroke="currentColor"/></svg>' +
              '<span class="sky-orb" id="sky-orb"></span><span id="sky-label"></span>' +
            '</div>' +
            '<div class="wx-now"><span class="wx-ico" id="wx-ico"></span><span class="wx-temp" id="wx-temp">--°</span>' +
            '<span class="wx-meta"><span class="wx-cond" id="wx-cond"></span><span class="wx-place" id="wx-place"></span></span></div>' +
            '<div class="wx-hours" id="wx-hours" hidden></div>' +
          '</section>' +
          '<section class="c-in" id="h-in">' +
            '<div class="lbl"><span>Ev içi</span><span class="lbl-r" id="in-src"></span></div>' +
            '<div class="in-body">' +
              '<div class="in-temp-wrap"><div class="in-temp" id="in-temp">--°</div></div>' +
              '<div class="in-meta">' +
                '<div class="in-tile in-hum">' +
                  '<span class="in-tl">' + icon('droplet', 24) + '<span>Nem</span></span>' +
                  '<span class="in-tv" id="in-hum">--</span>' +
                '</div>' +
                '<div class="in-tile in-air" id="in-air"></div>' +
              '</div>' +
            '</div>' +
          '</section>' +
          '<section class="c-pc" id="h-pc" hidden></section>' +
          '<section class="c-usage" id="h-usage"></section>' +
        '</div>' +
      '</div></div>';
    elClock = root.querySelector('#h-clock');
    elClock.innerHTML = '<span class="dg"></span><span class="dg"></span><span class="dg colon">:</span><span class="dg"></span><span class="dg"></span>';
    dg = Array.prototype.slice.call(elClock.children);
    elDate = root.querySelector('#h-date');
    elWxIco = root.querySelector('#wx-ico'); elWxTemp = root.querySelector('#wx-temp');
    elWxCond = root.querySelector('#wx-cond'); elWxPlace = root.querySelector('#wx-place');
    elSky = root.querySelector('#sky-track');
    elOrb = root.querySelector('#sky-orb');
    elSkyLabel = root.querySelector('#sky-label');
    elHours = root.querySelector('#wx-hours');
    elChips = root.querySelector('#h-chips');
    elInTemp = root.querySelector('#in-temp'); elInHum = root.querySelector('#in-hum');
    elInAir = root.querySelector('#in-air');
    elInSrc = root.querySelector('#in-src'); elInDev = root.querySelector('#in-dev');
    elPc = root.querySelector('#h-pc');
    elPc.innerHTML = '<div class="sys-in" id="pc-in"></div>';
    elPcBody = root.querySelector('#pc-in');
    elUsage = root.querySelector('#h-usage');
    elUsage.innerHTML = '<div class="sys-in" id="usage-in"></div>';
    elUsageBody = root.querySelector('#usage-in');
    elMusic = root.querySelector('#h-music');
    elNpLive = root.querySelector('#np-live');
    elNpCover = root.querySelector('#np-cover'); elNpTitle = root.querySelector('#np-title');
    elNpArtist = root.querySelector('#np-artist'); elNpFill = root.querySelector('#np-fill');
    elNpCur = root.querySelector('#np-cur'); elNpDur = root.querySelector('#np-dur');
    elNpPill = root.querySelector('#np-pill');
    elMusic.addEventListener('click', function () { if (api && api.setView) api.setView('music'); });
    salon = createSalon(root.querySelector('.salon-slot'));
    const now = new Date();
    setClock(hhmm(now));
    setText(elDate, trDateShort(now));
    paintWeather(now);
    paintIndoor({});
    paintLights([]);
    salon.update([]);
    paintAir({});
    paintUsage(null);
  },
  show() { visible = true; salon.show(); syncNpTimer(); paintProgress(); },
  hide() { visible = false; salon.hide(); syncNpTimer(); },
  tick(now) {
    // Saniyelik çağrı: yalnızca dakika değişince bir şey yapılır
    const min = now.getHours() * 60 + now.getMinutes();
    if (min === lastMin) return;
    lastMin = min;
    setClock(hhmm(now));
    setText(elDate, trDateShort(now));
    paintWeather(now);
    if (lastUsage) paintUsage(lastUsage);
  },
  update(s) {
    weather = s.weather || {};
    const now = new Date();
    paintWeather(now);
    paintIndoor(s);
    const devs = s.devices || [];
    paintLights(devs);
    const sig = JSON.stringify(devs);
    if (sig !== devSig) { devSig = sig; salon.update(devs); }
    paintAir(s);
    paintMusic(s);
    paintPc(s);
    paintUsage(s.usage);
  }
};




