// Müzik ekranı: Apple Music tarzı tam ekran "Şimdi çalıyor" + senkron sözler.
// Konum hesabı docs/music-contract.md ile birebir: position = progressMs + (serverT - sampledAt) - offsetMs
import { esc, mmss } from '../util.js';
import { icon } from '../icons.js';

const WIN = 12;            // aktif satırın çevresinde sınıfı güncellenen pencere
const LYR_Y = 1080 * 0.35; // aktif satır ekranın %35'inde dursun
const PILL_MS = 6500;
const OUT_CYCLE = [null, 'airplay', 'direct'];

let root, elTitle, elArtist, elFill, elCur, elRem, elTrack, elIdle, elLabel, elPill, elVideo;
let cvs = [], curCv = 0, bgSlots = [], curSlot = -1;
let m = null, skew = 0, haveSkew = false, recvAt = Date.now();
let trackKey = null, coverKey = '__none__';
let lines = [], synced = true, lyrStatus = 'none', lyrKey = '', lineEls = [], lineCls = [], curIdx = -2;
let raf = 0, lastUi = 0, lastCur = '', lastRem = '', lastTitle = null, lastArtist = null, lastDur = -1;
// kalibrasyon + mikrofon eşitleme
let pillOpen = false, pillTimer = 0, optOffset = null, optUntil = 0, ovr = null, calRow = 0;
let syncRunning = false, syncPhase = 'idle', syncMsg = '', syncLevel = 0, syncProgress = 0;
let syncPollTimer = 0, pendingPermRetry = false;
// "Aesthetic" tasarımı (3th Spotify / AestheticsLyrics "album-and-lines"): kapak renginden ışık hüzmesi + 3 satır söz
const STYLE_KEY = 'taulu.musicStyle';
// YouTube klibi: arka plan sahnesi (3th Spotify'daki Canvas görünümü gibi efektli)
const VIDEO_KEY = 'taulu.musicVideo';
let mvPoster = null, mvListenTimer = 0, mvHeard = false, mvLastSeek = 0, mvHideTimer = 0, mvEverShown = false;
let videoOn = true, mv = null, mvFrame = null, mvIframe = null, mvId = null, mvTried = [], mvState = -1, mvTime = 0,
  mvTimeAt = 0, mvShownTimer = 0, mvLastSync = 0, mvVisible = false, mvKey = '', visibleView = false;
let mstyle = 'aes', aesLayers = [], aesCur = 0, aesBgKey = '', aesRows = [], aesIdx = -2, aesWords = [], aesTimes = [], aesSung = -2;

// ---- Zaman / konum
function noteServerNow(sn) {
  if (typeof sn !== 'number') return;
  const s = sn - Date.now();
  if (!haveSkew || Math.abs(s - skew) > 1000) { skew = s; haveSkew = true; } // büyük sıçrama: sıfırla
  else skew += (s - skew) * 0.2;                                             // kayan ortalama
}
function effOffset() {
  if (optOffset != null && Date.now() < optUntil) return optOffset;
  return (m && typeof m.offsetMs === 'number') ? m.offsetMs : 0;
}
function position() {
  if (!m) return 0;
  const dur = m.durationMs || 0;
  let p = m.progressMs || 0;
  if (m.isPlaying) {
    const elapsed = typeof m.sampledAt === 'number' ? (Date.now() + skew) - m.sampledAt : Date.now() - recvAt;
    p += elapsed;
  }
  p -= effOffset();
  return Math.max(0, dur ? Math.min(dur, p) : p);
}

// ---- Renk çıkarma (küçük canvas piksellerinden)
function palette(data) {
  const bins = [];
  for (let i = 0; i < 12; i++) bins.push({ w: 0, r: 0, g: 0, b: 0 });
  let ar = 0, ag = 0, ab = 0, n = 0;
  for (let i = 0; i < data.length; i += 4) {
    const r = data[i], g = data[i + 1], b = data[i + 2];
    ar += r; ag += g; ab += b; n++;
    const mx = Math.max(r, g, b), mn = Math.min(r, g, b), d = mx - mn;
    const v = mx / 255, s = mx ? d / mx : 0;
    let h = 0;
    if (d) {
      if (mx === r) h = ((g - b) / d + 6) % 6; else if (mx === g) h = (b - r) / d + 2; else h = (r - g) / d + 4;
    }
    const w = s * v + 0.02, bi = Math.min(11, Math.floor(h * 2));
    const B = bins[bi]; B.w += w; B.r += r * w; B.g += g * w; B.b += b * w;
  }
  const avg = [ar / n, ag / n, ab / n];
  const top = bins.filter(function (x) { return x.w > 0.05; }).sort(function (a, b) { return b.w - a.w; }).slice(0, 3)
    .map(function (x) { return [x.r / x.w, x.g / x.w, x.b / x.w]; });
  while (top.length < 3) top.push(avg);
  return top.map(function (c) {
    const lum = 0.299 * c[0] + 0.587 * c[1] + 0.114 * c[2];
    const k = lum < 110 ? 0.35 : 0.1; // koyu renkleri biraz aç
    return 'rgb(' + c.map(function (v) { return Math.round(v + (255 - v) * k); }).join(',') + ')';
  });
}
function setColors(cols) {
  root.style.setProperty('--c1', cols[0]);
  root.style.setProperty('--c2', cols[1]);
  root.style.setProperty('--c3', cols[2]);
  const hl = pickHighlight(cols), h0 = toHsl(rgbOf(cols[0]));
  const fellBack = hl[0] === 228 && hl[1] === 107 && hl[2] === 121;
  // Soluk ama renkli kapak: vurgu da kapağın tonundan gelsin (yalnızca tamamen gri kapakta varsayılan pembe)
  if (fellBack && h0[1] >= 0.08) root.style.setProperty('--hl', hsl(h0[0], 0.8, 0.7));
  else setHighlight(hl);
  aesBackground(cols);
}

// ---- Aesthetic: vurgu rengi = paletteki en doygun renk (yeterince parlak)
function rgbOf(s) {
  const mt = /(\d+)\D+(\d+)\D+(\d+)/.exec(s || '');
  if (mt) return [+mt[1], +mt[2], +mt[3]];
  const h = /^#([0-9a-f]{6})$/i.exec(s || '');
  if (h) { const n = parseInt(h[1], 16); return [n >> 16, (n >> 8) & 255, n & 255]; }
  return [228, 107, 121];
}
function pickHighlight(cols) {
  let best = null, bestS = -1;
  for (let i = 0; i < cols.length; i++) {
    const c = rgbOf(cols[i]), mx = Math.max(c[0], c[1], c[2]), mn = Math.min(c[0], c[1], c[2]);
    const s = mx ? (mx - mn) / mx : 0;
    if (s > bestS) { bestS = s; best = c; }
  }
  if (!best || bestS < 0.18) return [228, 107, 121]; // gri kapak: tasarımın varsayılan pembe-kırmızısı
  // Koyu kapaklarda söz vurgusu okunur kalsın: en parlak kanalı ~230'a çek
  const mx = Math.max(best[0], best[1], best[2]), k = mx < 200 ? 230 / Math.max(1, mx) : 1;
  return best.map(function (v) { return Math.min(255, Math.round(v * k)); });
}
function setHighlight(c) {
  root.style.setProperty('--hl', 'rgb(' + c.join(',') + ')');
}

// ---- Aesthetic arka plan: tamamen kapağın renklerinden. Işık kapağın arkasından yayılır (kapak ekrana ışık
// saçıyormuş gibi), ikinci renk sağ altta hafif bir yansıma; zemin kapağın baskın tonuyla boyanmış neredeyse siyah.
// Renkler HSL'de kontrol edilir: ton kapaktan, açıklık/doygunluk sabit aralıkta (çamurlu/aşırı parlak olmasın).
function toHsl(c) {
  const r = c[0] / 255, g = c[1] / 255, b = c[2] / 255;
  const mx = Math.max(r, g, b), mn = Math.min(r, g, b), l = (mx + mn) / 2;
  let h = 0, s = 0;
  if (mx !== mn) {
    const d = mx - mn;
    s = l > 0.5 ? d / (2 - mx - mn) : d / (mx + mn);
    if (mx === r) h = ((g - b) / d + (g < b ? 6 : 0)) * 60;
    else if (mx === g) h = ((b - r) / d + 2) * 60;
    else h = ((r - g) / d + 4) * 60;
  }
  return [h, s, l];
}
function hsl(h, s, l, a) {
  return 'hsla(' + Math.round(h) + ',' + Math.round(s * 100) + '%,' + Math.round(l * 100) + '%,' + (a == null ? 1 : a) + ')';
}
function aesBackground(cols) {
  const a = toHsl(rgbOf(cols[0])), b = toHsl(rgbOf(cols[1] || cols[0]));
  const grayA = a[1] < 0.14, grayB = b[1] < 0.14;
  // Gri/siyah-beyaz kapak: nötr, hafif sıcak bir ışık (pembe/mor değil)
  const h1 = grayA ? 30 : a[0], s1 = grayA ? 0.06 : Math.min(0.78, Math.max(0.5, a[1]));
  const h2 = grayB ? h1 : b[0], s2 = grayB ? s1 : Math.min(0.68, Math.max(0.32, b[1]));
  const base = hsl(h1, Math.min(s1, 0.35), 0.045);
  root.style.setProperty('--mv-base', hsl(h1, Math.min(s1, 0.35), 0.06));
  root.style.setProperty('--mv-tint', hsl(h1, s1, 0.32, 0.38));
  const bg =
    // ana ışık: kapağın arkası (kapak merkezi ≈ 414,440)
    'radial-gradient(ellipse 1150px 900px at 414px 440px, ' + hsl(h1, s1, 0.34, 1) + ' 0%, ' +
      hsl(h1, s1, 0.25, 0.62) + ' 34%, ' + hsl(h1, s1, 0.12, 0) + ' 72%), ' +
    // ikinci renk: sağ alttan zayıf yansıma
    'radial-gradient(ellipse 1000px 700px at 1640px 980px, ' + hsl(h2, s2, 0.20, 0.55) + ' 0%, ' + hsl(h2, s2, 0.12, 0) + ' 70%), ' +
    // kenar karartma (vinyet)
    'radial-gradient(ellipse 1500px 1000px at 50% 50%, rgba(0,0,0,0) 55%, rgba(0,0,0,.55) 100%), ' + base;
  if (bg === aesBgKey || !aesLayers.length) return;
  aesBgKey = bg;
  // Gradyanlar geçiş yapamaz: iki katman arasında opaklıkla çapraz geçiş
  const next = aesLayers[1 - aesCur], cur = aesLayers[aesCur];
  next.style.background = bg;
  next.classList.add('on'); cur.classList.remove('on');
  aesCur = 1 - aesCur;
}
const DEFAULT_COLS = ['#f26d5e', '#ec2913', '#7a1a10'];

// ---- Arka plan: küçük canvas'ı büyüterek bulanıklık (CSS blur yok)
// Yumuşak bulanıklık: önce çok küçüğe (12x7) indir, sonra kademeli büyüt (bilinear geçişler ≈ gauss).
// Karartma ve doygunluk piksellere bir kez işlenir; CSS filter kullanılmaz (Mali-450'de her karede GPU geçişi demek).
const BG_W = 96, BG_H = 54;
function scratch(w, h) { const c = document.createElement('canvas'); c.width = w; c.height = h; return c; }
function paintBg(img) {
  const next = (curSlot + 1) % 2, slot = bgSlots[next];
  const iw = img.naturalWidth || 64, ih = img.naturalHeight || 64;
  const crops = [[0, 0, iw, ih], [iw * 0.25, ih * 0.1, iw * 0.6, ih * 0.7]];
  let cols = null;
  for (let k = 0; k < slot.cv.length; k++) {
    const cr = crops[k];
    // Palet için orta boy örnek
    if (k === 0) {
      const p = scratch(32, 18), pc = p.getContext('2d');
      pc.drawImage(img, cr[0], cr[1], cr[2], cr[3], 0, 0, 32, 18);
      try { cols = palette(pc.getImageData(0, 0, 32, 18).data); } catch (e) { cols = null; }
    }
    const a = scratch(12, 7), ac = a.getContext('2d');
    ac.imageSmoothingQuality = 'high';
    ac.drawImage(img, cr[0], cr[1], cr[2], cr[3], 0, 0, 12, 7);
    const b = scratch(24, 14), bc = b.getContext('2d');
    bc.imageSmoothingQuality = 'high';
    bc.drawImage(a, 0, 0, 24, 14);
    const c = slot.cv[k]; c.width = BG_W; c.height = BG_H;
    const ctx = c.getContext('2d');
    ctx.imageSmoothingQuality = 'high';
    ctx.filter = 'saturate(1.25)';
    ctx.drawImage(b, 0, 0, BG_W, BG_H);
    ctx.filter = 'none';
    ctx.fillStyle = 'rgba(0,0,0,.36)';
    ctx.fillRect(0, 0, BG_W, BG_H);
  }
  const old = bgSlots[curSlot];
  slot.el.classList.add('on');
  if (old) old.el.classList.remove('on');
  curSlot = next;
  setColors(cols || DEFAULT_COLS);
}
function clearBg() {
  const old = bgSlots[curSlot];
  if (old) old.el.classList.remove('on');
  curSlot = -1;
  setColors(DEFAULT_COLS);
}
function setCover(url) {
  coverKey = url;
  const next = cvs[1 - curCv], cur = cvs[curCv];
  if (!url) {
    cur.classList.remove('on'); next.classList.remove('on'); clearBg(); return;
  }
  const img = new Image();
  img.crossOrigin = 'anonymous';
  img.onload = function () {
    if (coverKey !== url) return;
    next.style.backgroundImage = 'url("' + url + '")';
    next.classList.add('on'); cur.classList.remove('on'); curCv = 1 - curCv;
    paintBg(img);
  };
  img.onerror = function () {
    if (coverKey !== url) return;
    next.style.backgroundImage = 'url("' + url + '")';
    next.classList.add('on'); cur.classList.remove('on'); curCv = 1 - curCv;
    clearBg();
  };
  img.src = url;
}

// ---- Sözler
function normLyrics(mm) {
  let ly = mm.lyrics, status = mm.lyricsStatus;
  if (Array.isArray(ly)) ly = { synced: true, lines: ly }; // eski biçim
  const arr = ly && Array.isArray(ly.lines) ? ly.lines : [];
  if (!status) status = arr.length ? 'ok' : 'none';
  return { arr: arr, synced: !ly || ly.synced !== false, status: status };
}
function buildLyrics() {
  curIdx = -2; lineEls = []; lineCls = [];
  aesIdx = -2; aesSung = -2;
  root.classList.toggle('aes-plain', !synced && lines.length > 0);
  elTrack.style.transition = 'none';
  elTrack.style.transform = 'translateY(' + LYR_Y + 'px)';
  elTrack.className = 'lyr-track' + (synced ? '' : ' plain');
  let h = '';
  for (let i = 0; i < lines.length; i++) {
    const t = lines[i].line;
    if (!t) h += '<div class="lyr gap">♪ ♪ ♪</div>';
    else h += '<div class="lyr">' + esc(t) + '</div>';
  }
  elTrack.innerHTML = h + '<div class="lyr-pad"></div>';
  lineEls = Array.prototype.slice.call(elTrack.children, 0, lines.length);
  for (let i = 0; i < lineEls.length; i++) lineCls[i] = lineEls[i].className;
  void elTrack.offsetHeight;
  elTrack.style.transition = '';
  if (!synced) elTrack.style.transition = 'transform .5s linear';
}
function findIdx(p) {
  let lo = 0, hi = lines.length - 1, r = -1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (lines[mid].t <= p) { r = mid; lo = mid + 1; } else hi = mid - 1;
  }
  return r;
}
function setActive(idx) {
  const prev = curIdx < -1 ? idx : curIdx;
  const a = Math.max(0, Math.min(prev, idx) - WIN - 1), b = Math.min(lineEls.length - 1, Math.max(prev, idx) + WIN + 1);
  for (let i = a; i <= b; i++) {
    const base = lineEls[i].classList.contains('gap') ? 'lyr gap' : 'lyr';
    const c = base + (i === idx ? ' cur' : (i < idx ? ' past' : ''));
    if (c !== lineCls[i]) { lineEls[i].className = c; lineCls[i] = c; }
  }
  curIdx = idx;
  const el = lineEls[Math.max(idx, 0)];
  if (el) elTrack.style.transform = 'translateY(' + Math.round(LYR_Y - el.offsetTop) + 'px)';
}

// ---- Ana güncelleme (SSE durumu)
function apply(s) {
  const nm = s.music || {};
  noteServerNow(s.serverNow);
  m = nm; recvAt = Date.now();

  const key = nm.trackId || ((nm.title || '') + '|' + (nm.artist || ''));
  if (key !== trackKey) { trackKey = key; optOffset = null; }
  if ((nm.coverUrl || null) !== coverKey) setCover(nm.coverUrl || null);

  const title = nm.title || 'Müzik yok';
  const artist = (nm.artist || '') + (nm.album ? ' · ' + nm.album : '');
  if (title !== lastTitle) { elTitle.textContent = title; lastTitle = title; }
  if (artist !== lastArtist) { elArtist.textContent = artist; lastArtist = artist; }
  if ((nm.durationMs || 0) !== lastDur) lastDur = nm.durationMs || 0;

  const idle = !nm.title && !nm.isPlaying;
  root.classList.toggle('idle', idle);
  elIdle.style.display = idle ? 'block' : 'none';

  const ly = normLyrics(nm);
  const k = key + '|' + ly.status + '|' + ly.arr.length + '|' + ly.synced;
  if (k !== lyrKey) {
    lyrKey = k; lines = ly.arr; synced = ly.synced; lyrStatus = ly.status;
    buildLyrics();
    root.classList.toggle('nolyr', lyrStatus === 'none' || (lyrStatus === 'ok' && !lines.length));
    root.classList.toggle('lyr-loading', lyrStatus === 'loading');
    elLabel.style.display = (lyrStatus === 'ok' && lines.length && !synced) ? 'block' : 'none';
  }
  syncVideoTrack(nm);
  if (pillOpen) renderPill();
}

// ---- Arka plan hareketi: ~12 fps yeterli (70–90 sn'lik yavaş salınım), Mali-450'yi 60 fps tam ekran
// yeniden çizimden kurtarır.
const BG_FRAME_MS = 83;
let lastBg = 0;
function sway(t, period, a, b) { return a + (b - a) * (0.5 - 0.5 * Math.cos(2 * Math.PI * t / period)); }
function moveBg(now) {
  const t = now / 1000;
  const t1 = 'translate3d(' + sway(t, 140, -40, 40).toFixed(1) + 'px,' + sway(t, 140, -20, 30).toFixed(1) + 'px,0) rotate(' +
    sway(t, 140, -5, 5).toFixed(2) + 'deg) scale(' + sway(t, 140, 1.05, 1.2).toFixed(3) + ')';
  const t2 = 'translate3d(' + sway(t, 180, 50, -50).toFixed(1) + 'px,' + sway(t, 180, 30, -30).toFixed(1) + 'px,0) rotate(' +
    sway(t, 180, 6, -6).toFixed(2) + 'deg) scale(' + sway(t, 180, 1.25, 1.08).toFixed(3) + ')';
  for (let i = 0; i < bgSlots.length; i++) {
    if (!bgSlots[i].el.classList.contains('on')) continue;
    bgSlots[i].cv[0].style.transform = t1;
    bgSlots[i].cv[1].style.transform = t2;
  }
}

// ---- Aesthetic: önceki / aktif / sonraki satır; aktif satırda söylenen kelimeler vurgu rengine döner.
// LRCLIB çoğunlukla yalnızca satır zamanı verir: kelime zamanları satır süresine harf sayısıyla dağıtılır.
function lineText(i) {
  const l = lines[i];
  if (!l) return '';
  return l.line ? l.line : '♪';
}
function aesFill(idx) {
  aesIdx = idx; aesSung = -2;
  aesRows[0].textContent = lineText(idx - 1);
  aesRows[2].textContent = lineText(idx + 1);
  const cur = aesRows[1];
  aesWords = []; aesTimes = [];
  const l = lines[idx];
  if (!l) { cur.textContent = ''; return; }
  const words = (l.line || '♪').split(/\s+/).filter(Boolean);
  const t0 = l.t, next = lines[idx + 1] ? lines[idx + 1].t : t0 + 4000;
  const span = Math.max(400, Math.min(next - t0, 7000) * 0.9);
  let total = 0;
  for (let i = 0; i < words.length; i++) total += words[i].length + 1;
  let acc = 0;
  const frag = document.createDocumentFragment();
  for (let i = 0; i < words.length; i++) {
    aesTimes.push(t0 + span * acc / total);
    acc += words[i].length + 1;
    const sp = document.createElement('span');
    sp.textContent = words[i];
    if (i) frag.appendChild(document.createTextNode(' '));
    frag.appendChild(sp);
    aesWords.push(sp);
  }
  cur.textContent = '';
  cur.appendChild(frag);
  // Satır değişim animasyonu (yalnızca transform/opacity)
  for (let r = 0; r < 3; r++) { aesRows[r].classList.remove('in'); }
  void cur.offsetWidth;
  for (let r = 0; r < 3; r++) { aesRows[r].classList.add('in'); }
}
function aesFrame(p) {
  const idx = findIdx(p);
  if (idx !== aesIdx) aesFill(idx);
  let w = aesTimes.length - 1;
  while (w >= 0 && aesTimes[w] > p) w--;
  if (w === aesSung) return;
  aesSung = w;
  for (let i = 0; i < aesWords.length; i++) {
    const on = i <= w;
    if (aesWords[i].classList.contains('sung') !== on) aesWords[i].classList.toggle('sung', on);
  }
}
function applyStyle(v) {
  mstyle = v === 'classic' ? 'classic' : 'aes';
  root.classList.toggle('st-aes', mstyle === 'aes');
  aesIdx = -2; aesSung = -2; curIdx = -2;
}

// ---- YouTube klibi (sessiz) — konum şarkıya göre; YouTube iframe API'si postMessage ile (harici betik yok)
// Videolu arka plan kapalı (Mi Box S'te klip oynatmak ekranı kastırıyordu). Kod duruyor; açmak için true yap.
const VIDEO_FEATURE = false;
function videoWanted() { return VIDEO_FEATURE && videoOn && mstyle === 'aes' && visibleView; }
function ytCmd(func, args) {
  if (!mvIframe || !mvIframe.contentWindow) return;
  try { mvIframe.contentWindow.postMessage(JSON.stringify({ event: 'command', func: func, args: args || [], id: 1, channel: 'widget' }), '*'); } catch (e) {}
}
function setVideoVisible(v) {
  if (mvVisible === v) return;
  mvVisible = v;
  console.log('[mv] ' + (v ? 'görünür' : 'gizli') + ' id=' + mvId);
  root.classList.toggle('mv-live', v);
  updateCinematic();
}
// Sinematik sahne: klip oynarken ya da klip yüklenirken/yetişmezken kapak "klip gibi" gösterilir
// (tam ekran, karartılmış, yavaş Ken Burns). Klip yoksa (videoStatus 'none') normal kapak düzeni.
let mvPosterUrl = null;
function updateCinematic() {
  const nm = m || {};
  const want = videoWanted() && !!nm.title && !root.classList.contains('idle') &&
    (mvVisible || nm.videoStatus === 'loading' || (nm.videoStatus === 'ok' && !!mvIframe) || (!!nm.videoId && !!mvIframe));
  root.classList.toggle('has-video', want);
  const url = nm.coverUrl || null;
  if (want && url !== mvPosterUrl && mvPoster) {
    mvPosterUrl = url;
    mvPoster.style.backgroundImage = url ? 'url("' + url + '")' : 'none';
    // her şarkıda hareketi baştan başlat
    mvPoster.classList.remove('kb'); void mvPoster.offsetWidth; mvPoster.classList.add('kb');
  }
}
function stopListening() { clearInterval(mvListenTimer); mvListenTimer = 0; }
function destroyVideo() {
  clearTimeout(mvShownTimer); mvShownTimer = 0;
  clearTimeout(mvHideTimer); mvHideTimer = 0;
  stopListening();
  setVideoVisible(false);
  if (mvIframe) { try { mvIframe.src = 'about:blank'; } catch (e) {} mvIframe.remove(); }
  mvIframe = null; mvId = null; mvState = -1;
}
function loadVideo(id) {
  destroyVideo();
  mvId = id; mvTried.push(id);
  // Yükleme birkaç saniye sürer: biraz önden başlat ki açılışta hemen sarmak gerekmesin
  const start = Math.max(0, Math.floor(position() / 1000) + 3);
  mvEverShown = false;
  const f = document.createElement('iframe');
  f.className = 'mv-iframe';
  f.setAttribute('allow', 'autoplay; encrypted-media');
  f.setAttribute('referrerpolicy', 'strict-origin-when-cross-origin');
  f.setAttribute('tabindex', '-1');
  f.src = 'https://www.youtube-nocookie.com/embed/' + encodeURIComponent(id) +
    '?autoplay=1&mute=1&controls=0&disablekb=1&fs=0&iv_load_policy=3&modestbranding=1&playsinline=1&rel=0' +
    '&enablejsapi=1&start=' + start + '&origin=' + encodeURIComponent(location.origin);
  mvHeard = false;
  f.onload = function () {
    // YouTube iframe API'si gibi: oynatıcı cevap verene kadar "dinliyorum"u tekrarla (tek mesaj, oynatıcı
    // henüz hazır değilse kayboluyor ve klip hiç başlamıyordu). En fazla ~20 sn.
    let n = 0;
    stopListening();
    const ping = function () {
      if (mvIframe !== f || mvHeard || ++n > 66) { stopListening(); return; }
      try { f.contentWindow.postMessage(JSON.stringify({ event: 'listening', id: 1, channel: 'widget' }), '*'); } catch (e) {}
    };
    ping();
    mvListenTimer = setInterval(ping, 300);
  };
  mvFrame.appendChild(f);
  mvIframe = f;
}
function nextCandidate() {
  const list = (m && m.videoCandidates) || [];
  for (let i = 0; i < list.length; i++) if (mvTried.indexOf(list[i]) < 0) return list[i];
  return null;
}
function syncVideoTrack(nm) {
  const key = (nm.trackId || '') + '|' + (nm.videoId || '');
  const want = videoWanted() && !!nm.videoId;
  if (!want) { if (mvIframe) destroyVideo(); mvKey = ''; updateCinematic(); return; }
  if (key !== mvKey) { mvKey = key; mvTried = []; loadVideo(nm.videoId); }
  updateCinematic();
}
function onYtMessage(e) {
  if (!mvIframe || e.source !== mvIframe.contentWindow) return;
  let d;
  try { d = typeof e.data === 'string' ? JSON.parse(e.data) : e.data; } catch (err) { return; }
  if (!d) return;
  if (!mvHeard) {
    mvHeard = true; stopListening();
  }
  if (d.event === 'onError' || d.event === 'onReady') console.log('[mv] ' + d.event + ' ' + JSON.stringify(d.info) + ' id=' + mvId);
  if (d.event === 'onError') {
    const nx = nextCandidate();
    if (nx) loadVideo(nx); else { destroyVideo(); updateCinematic(); } // yerleştirme kapalı vb.: sinematik kapakta kal
    return;
  }
  const info = d.info;
  const prevState = mvState;
  if (d.event === 'onStateChange' && typeof info === 'number') mvState = info;
  if ((d.event === 'infoDelivery' || d.event === 'initialDelivery') && info && typeof info === 'object') {
    if (typeof info.playerState === 'number') mvState = info.playerState;
    if (typeof info.currentTime === 'number') { mvTime = info.currentTime; mvTimeAt = performance.now(); }
  }
  if (mvState !== prevState) console.log('[mv] durum ' + prevState + ' -> ' + mvState + ' id=' + mvId);
  // Video YALNIZCA kesintisiz oynarken görünür. Oynamaya başlayınca kısa bir süre bekle (ilk açılışta YouTube'un
  // başlık/logo katmanı geçsin), oynamayı bırakınca (takılma, duraklama, bitiş) hemen sinematik kapağa dön:
  // YouTube'un dönen yükleme simgesi ve oynat/duraklat simgeleri böylece hiç görünmez.
  if (mvState === 1) {
    clearTimeout(mvHideTimer); mvHideTimer = 0;
    if (!mvVisible && !mvShownTimer) {
      mvShownTimer = setTimeout(function () {
        mvShownTimer = 0;
        if (mvIframe && mvState === 1) { mvEverShown = true; setVideoVisible(true); }
      }, mvEverShown ? 700 : 1800);
    }
  } else {
    clearTimeout(mvShownTimer); mvShownTimer = 0;
    if (mvVisible && !mvHideTimer) {
      // kısa takılmaları (< 0.35 sn) yut, gerisinde gizle
      mvHideTimer = setTimeout(function () { mvHideTimer = 0; if (mvState !== 1) setVideoVisible(false); }, mvState === 3 ? 350 : 0);
    }
  }
}
function videoTick(p) {
  if (!m) return;
  const now0 = performance.now();
  if (!m.isPlaying) {
    // Önce gizle, bir sonraki turda (gizlendikten sonra) duraklat: duraklatma simgesi görünmez
    if (mvVisible) setVideoVisible(false);
    else if (mvState === 1 || mvState === 3) ytCmd('pauseVideo');
    return;
  }
  if ((mvState === 2 || mvState === 5 || mvState === -1) && now0 - mvLastSeek > 3000) {
    // devam: şarkının konumuna sarıp oynat (görünür olması oynama oturunca)
    mvLastSeek = now0;
    ytCmd('seekTo', [p / 1000 + 0.6, true]);
    ytCmd('playVideo');
    return;
  }
  if (mvState !== 1 || !mvTimeAt) return;
  // Yalnızca belirgin kaymada ve en fazla 12 sn'de bir sar: sık sarma yeni arabelleğe yol açıp döngüye giriyordu.
  // Biraz önden sar (+0.8 sn) ki sarma sonrası yükleme süresinde geride kalmasın.
  const now = performance.now(), vt = mvTime + (now - mvTimeAt) / 1000, st = p / 1000;
  if (Math.abs(vt - st) > 3 && now - mvLastSeek > 12000) {
    mvLastSeek = now;
    console.log('[mv] sar ' + vt.toFixed(1) + ' -> ' + st.toFixed(1));
    ytCmd('seekTo', [st + 0.8, true]);
  }
}
function applyVideoSetting(v) {
  videoOn = v !== 'off';
  if (m) syncVideoTrack(m);
}

// ---- Kare döngüsü
function frame() {
  raf = requestAnimationFrame(frame);
  if (!m) return;
  const p = position();
  const aes = mstyle === 'aes';
  if (synced && lines.length) {
    if (aes) aesFrame(p);
    else {
      const idx = findIdx(p);
      if (idx !== curIdx) setActive(idx);
    }
  }
  const now = performance.now();
  if (!aes && now - lastBg >= BG_FRAME_MS) { lastBg = now; moveBg(now); }
  if (mvIframe && now - mvLastSync >= 1000) { mvLastSync = now; videoTick(p); }
  if (now - lastUi < 250) return;
  lastUi = now;
  const dur = m.durationMs || 0;
  elFill.style.transform = 'scaleX(' + (dur ? Math.min(1, p / dur) : 0).toFixed(4) + ')';
  const c = mmss(p), r = '-' + mmss(Math.max(0, dur - p));
  if (c !== lastCur) { elCur.textContent = c; lastCur = c; }
  if (r !== lastRem) { elRem.textContent = r; lastRem = r; }
  if (!synced && lines.length) {
    const max = Math.max(0, elTrack.scrollHeight - 700);
    elTrack.style.transform = 'translateY(' + Math.round(120 - (dur ? p / dur : 0) * max) + 'px)';
  }
}

// ---- Kalibrasyon hapı + Mikrofon eşitleme
function post(url, body) {
  return fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body || {}) })
    .then(function (r) { return r.json().catch(function () { return null; }); })
    .catch(function () { return null; });
}
function outLabel() {
  if (ovr === 'airplay') return 'HomePod (AirPlay)';
  if (ovr === 'direct') return 'Doğrudan';
  const eff = (m && m.output === 'airplay') ? 'AirPlay' : 'Doğrudan';
  return 'Otomatik (' + eff + ')';
}
function syncTarget() {
  if (ovr === 'airplay' || ovr === 'direct') return ovr;
  return (m && m.output === 'airplay') ? 'airplay' : 'direct';
}
function renderPill() {
  const off = effOffset();
  const sign = off >= 0 ? '+' : '−';
  const secStr = sign + (Math.abs(off) / 1000).toFixed(2) + ' sn';
  const syncHtml = syncRunning
    ? '<span class="cal-action stop">İptal et</span>'
    : '<span class="cal-action">' + icon('mic', 20) + '<span>Mikrofonla eşitle (7 sn)</span></span>';

  let statusHtml = '';
  if (syncRunning || syncMsg) {
    const lvl = syncPhase === 'listening' ? Math.max(0.04, Math.min(1, syncLevel)) : Math.max(0.04, Math.min(1, syncProgress));
    const barCls = syncPhase === 'error' ? 'sync-meter err' : (syncPhase === 'done' ? 'sync-meter ok' : 'sync-meter');
    const msgCls = syncPhase === 'error' ? 'sync-msg err' : (syncPhase === 'done' ? 'sync-msg ok' : 'sync-msg');
    statusHtml =
      '<div class="sync-box">' +
        ((syncRunning || syncPhase === 'done' || syncPhase === 'error')
          ? '<div class="' + barCls + '"><i style="transform:scaleX(' + lvl.toFixed(3) + ')"></i></div>' : '') +
        '<div class="' + msgCls + '">' + esc(syncMsg) + '</div>' +
      '</div>';
  }

  elPill.innerHTML =
    '<div class="cal-rows">' +
      '<div class="cal-row' + (calRow === 0 ? ' sel' : '') + '"><span class="cal-lbl">Gecikme</span><span class="cal-val">◀  ' + secStr + '  ▶</span></div>' +
      '<div class="cal-row' + (calRow === 1 ? ' sel' : '') + '"><span class="cal-lbl">Çıkış</span><span class="cal-val">◀  ' + esc(outLabel()) + '  ▶</span></div>' +
      '<div class="cal-row' + (calRow === 2 ? ' sel' : '') + '"><span class="cal-lbl">Mikrofon</span><span class="cal-val">' + syncHtml + '</span></div>' +
    '</div>' +
    statusHtml +
    '<div class="pill-hint">▲ ▼ satır seç · ◀ ▶ ayarla · OK eşitle/kapat · Geri çıkış</div>';
}

function openPill() {
  pillOpen = true; elPill.classList.add('open'); renderPill(); armPill();
  fetch('/api/settings', { cache: 'no-store' }).then(function (r) { return r.ok ? r.json() : null; })
    .then(function (s) { if (s) { ovr = s.outputOverride || null; if (pillOpen) renderPill(); } }).catch(function () {});
  fetch('/api/sync/status', { cache: 'no-store' }).then(function (r) { return r.ok ? r.json() : null; })
    .then(function (st) { if (st && pillOpen && st.running) applySyncStatus(st); }).catch(function () {});
}
function closePill() {
  pillOpen = false;
  pendingPermRetry = false;
  elPill.classList.remove('open');
  clearTimeout(pillTimer);
  stopSyncPoll();
}
function armPill(customMs) {
  clearTimeout(pillTimer);
  if (syncRunning) return;
  pillTimer = setTimeout(closePill, customMs || PILL_MS);
}
function adjust(d) {
  optOffset = effOffset() + d; optUntil = Date.now() + 2000; // iyimser: SSE'yi bekleme
  post('/api/latency', { adjustMs: d });
  renderPill();
}
function cycleOutput(dir) {
  const i = OUT_CYCLE.indexOf(ovr);
  ovr = OUT_CYCLE[(i + (dir || 1) + OUT_CYCLE.length) % OUT_CYCLE.length];
  optOffset = null;
  post('/api/output', { output: ovr });
  renderPill();
}

function stopSyncPoll() {
  clearTimeout(syncPollTimer);
  syncPollTimer = 0;
}
function scheduleSyncPoll() {
  clearTimeout(syncPollTimer);
  syncPollTimer = setTimeout(function () {
    if (!pillOpen) return;
    fetch('/api/sync/status', { cache: 'no-store' })
      .then(function (r) { return r.ok ? r.json() : null; })
      .then(function (st) { if (st && pillOpen) applySyncStatus(st); })
      .catch(function () { if (syncRunning && pillOpen) scheduleSyncPoll(); });
  }, 200);
}
function applySyncStatus(st) {
  const wasRunning = syncRunning;
  syncRunning = !!st.running;
  syncPhase = st.phase || 'idle';
  syncMsg = st.message || '';
  syncLevel = st.micLevel || 0;
  syncProgress = st.progress || 0;
  if (syncPhase === 'done') optOffset = null;
  renderPill();
  if (syncRunning) {
    clearTimeout(pillTimer);
    scheduleSyncPoll();
  } else {
    stopSyncPoll();
    if (wasRunning || syncPhase === 'done' || syncPhase === 'error') {
      armPill(8000);
    }
  }
}
function startOrCancelSync() {
  if (syncRunning) {
    post('/api/sync/cancel', {}).then(function () {
      syncRunning = false; syncPhase = 'idle'; syncMsg = 'İptal edildi.';
      stopSyncPoll();
      renderPill();
      armPill(4000);
    });
    return;
  }
  syncPhase = 'checking';
  syncMsg = 'Başlatılıyor…';
  syncProgress = 0.08;
  syncLevel = 0;
  renderPill();
  clearTimeout(pillTimer);
  post('/api/sync/start', { target: syncTarget() }).then(function (res) {
    if (!pillOpen) return;
    if (!res) {
      syncPhase = 'error'; syncMsg = 'Sunucu yanıt vermedi.'; renderPill(); armPill(6000); return;
    }
    if (res.needPermission) {
      pendingPermRetry = true;
      syncPhase = 'error'; syncMsg = res.message || 'Mikrofon izni gerekli.'; renderPill(); armPill(10000); return;
    }
    if (!res.ok) {
      syncPhase = 'error'; syncMsg = res.message || 'Başlatılamadı.'; renderPill(); armPill(6000); return;
    }
    syncRunning = true;
    renderPill();
    scheduleSyncPoll();
  });
}

function isEnter(e) { return e.key === 'Enter' || e.keyCode === 13 || e.keyCode === 23; }
function isPlayPause(e) {
  return e.key === 'MediaPlayPause' || e.key === 'MediaPlay' || e.key === 'MediaPause' || e.key === 'p' || e.key === 'P' || e.keyCode === 179 || e.keyCode === 85;
}
function isBack(e) {
  const k = e.key, code = e.keyCode;
  return k === 'Escape' || k === 'Backspace' || k === 'GoBack' || code === 27 || code === 8 || code === 4;
}

export default {
  id: 'music',
  init(el) {
    root = el;
    root.innerHTML =
      '<div class="aes-bg"><div class="aes-l"></div><div class="aes-l"></div><div class="aes-grain"></div></div>' +
      '<div class="mbg" id="m-bg">' +
        '<div class="mbg-slot"><canvas class="mbg-l1"></canvas><canvas class="mbg-l2"></canvas></div>' +
        '<div class="mbg-slot"><canvas class="mbg-l1"></canvas><canvas class="mbg-l2"></canvas></div>' +
        '<div class="mbg-dim"></div>' +
      '</div>' +
      '<!-- KANCA: ileride arka plan müzik videosu (YouTube) buraya gelecek; music.videoId doluyken görünür -->' +
      '<div id="music-video-layer" style="display:none"></div>' +
      '<div class="mv"><div class="mv-stage"><div class="mv-poster"></div><div class="mv-frame"></div><div class="mv-dim"></div></div>' +
        '<div class="mv-fade"></div><div class="mv-bottom"></div><div class="mv-tint"></div></div>' +
      '<div class="music-left">' +
        '<div class="cover"><div class="cv"></div><div class="cv"></div></div>' +
        '<div class="m-title" id="m-title">-</div><div class="m-artist" id="m-artist"></div>' +
        '<div class="prog"><div class="prog-fill" id="m-fill"></div></div>' +
        '<div class="times"><span id="m-cur">0:00</span><span id="m-rem">-0:00</span></div>' +
      '</div>' +
      '<div class="lyrics"><div class="lyr-track" id="m-track"></div></div>' +
      '<div class="aes-lines"><div class="aes-row before"></div><div class="aes-row current"></div><div class="aes-row after"></div></div>' +
      '<div class="lyr-label" id="m-label" style="display:none">Senkronize değil</div>' +
      '<div class="lyr-status" id="m-lstatus">Sözler yükleniyor…</div>' +
      '<div class="m-idle" id="m-idle" style="display:none">Şu an müzik çalmıyor</div>' +
      '<div class="cal-pill" id="m-pill"></div>';
    elTitle = root.querySelector('#m-title');
    elArtist = root.querySelector('#m-artist');
    elFill = root.querySelector('#m-fill');
    elCur = root.querySelector('#m-cur');
    elRem = root.querySelector('#m-rem');
    elTrack = root.querySelector('#m-track');
    elIdle = root.querySelector('#m-idle');
    elLabel = root.querySelector('#m-label');
    elPill = root.querySelector('#m-pill');
    elVideo = root.querySelector('#music-video-layer');
    cvs = Array.prototype.slice.call(root.querySelectorAll('.cv'));
    bgSlots = Array.prototype.slice.call(root.querySelectorAll('.mbg-slot')).map(function (e) {
      return { el: e, cv: Array.prototype.slice.call(e.querySelectorAll('canvas')) };
    });
    mv = root.querySelector('.mv');
    mvFrame = root.querySelector('.mv-frame');
    mvPoster = root.querySelector('.mv-poster');
    let vs = null;
    try { vs = localStorage.getItem(VIDEO_KEY); } catch (e) { vs = null; }
    videoOn = vs !== 'off';
    window.addEventListener('message', onYtMessage);
    window.addEventListener('taulu-music-video', function (e) { applyVideoSetting(e && e.detail); });
    aesLayers = Array.prototype.slice.call(root.querySelectorAll('.aes-l'));
    aesRows = Array.prototype.slice.call(root.querySelectorAll('.aes-row'));
    try { // 256x256 gri gürültü, bir kez
      const g = scratch(256, 256), gc = g.getContext('2d'), id = gc.createImageData(256, 256);
      for (let i = 0; i < id.data.length; i += 4) { const v = (Math.random() * 255) | 0; id.data[i] = id.data[i + 1] = id.data[i + 2] = v; id.data[i + 3] = 255; }
      gc.putImageData(id, 0, 0);
      root.querySelector('.aes-grain').style.backgroundImage = 'url(' + g.toDataURL('image/png') + ')';
    } catch (e) { /* grain isteğe bağlı */ }
    let saved = null;
    try { saved = localStorage.getItem(STYLE_KEY); } catch (e) { saved = null; }
    applyStyle(saved || 'aes');
    window.addEventListener('taulu-music-style', function (e) {
      applyStyle(e && e.detail);
      if (m) syncVideoTrack(m);
      if (mstyle === 'classic' && synced && lines.length) setActive(findIdx(position()));
    });
    setColors(DEFAULT_COLS);

    window.addEventListener('taulu-mic-permission', function (e) {
      if (!pillOpen || !pendingPermRetry) return;
      pendingPermRetry = false;
      if (e && e.detail && e.detail.granted) {
        startOrCancelSync();
      } else {
        syncPhase = 'error'; syncMsg = 'Mikrofon izni reddedildi.'; renderPill(); armPill(5000);
      }
    });
  },
  update(s) { if (s && s.music) apply(s); },
  show() {
    visibleView = true;
    if (m) { mvKey = ''; syncVideoTrack(m); }
    if (!raf) { lastUi = 0; raf = requestAnimationFrame(frame); }
  },
  hide() {
    visibleView = false;
    destroyVideo(); mvKey = ''; // görünmüyorken video çözücüyü serbest bırak
    if (raf) { cancelAnimationFrame(raf); raf = 0; }
    syncMsg = ''; syncPhase = 'idle'; syncRunning = false;
    closePill();
  },
  tick() {},
  get calOpen() { return pillOpen; },
  // Dönüş true ise tuş burada işlendi (app.js odak/sekme hareketini yapmaz)
  onKey(e) {
    const k = e.key, code = e.keyCode;
    if (pillOpen) {
      armPill();
      if (k === 'ArrowUp' || code === 38) {
        calRow = (calRow + 2) % 3;
        renderPill();
      } else if (k === 'ArrowDown' || code === 40) {
        calRow = (calRow + 1) % 3;
        renderPill();
      } else if (k === 'ArrowLeft' || code === 37) {
        if (calRow === 0) adjust(-100);
        else if (calRow === 1) cycleOutput(-1);
      } else if (k === 'ArrowRight' || code === 39) {
        if (calRow === 0) adjust(100);
        else if (calRow === 1) cycleOutput(1);
      } else if (isPlayPause(e)) {
        cycleOutput(1);
      } else if (isEnter(e)) {
        if (calRow === 2) startOrCancelSync();
        else if (calRow === 1) cycleOutput(1);
        else closePill();
      } else if (isBack(e)) {
        if (syncRunning) startOrCancelSync();
        else closePill();
      }
      return true;
    }
    if (isEnter(e) || isPlayPause(e)) { openPill(); return true; }
    return false;
  }
};
