import { hhmm, fmt1, setText, setHtml } from '../util.js';

const FALLBACK = [
  'linear-gradient(135deg,#1b2735 0%,#ec2913 100%)',
  'linear-gradient(160deg,#0f2027 0%,#2c5364 55%,#f26d5e 100%)',
  'linear-gradient(120deg,#232526 0%,#414345 50%,#ec2913 100%)'
];
const INTERVAL_MS = 120000;
let root, layers = [], items = [], idx = -1, front = 0, timer = null, infoOn = false;
let elInfo, elArt, elClock, elMeta, btnToggle, loaded = false, reqSeq = 0;

function resolveUrl(u) {
  return /^(https?:|\/)/.test(u) ? u : 'art/' + u;
}
function normalizeItem(entry) {
  if (typeof entry === 'string') {
    const isGrad = entry.indexOf('gradient') !== -1;
    return { src: isGrad ? entry : resolveUrl(entry), title: '', artist: '', year: '' };
  }
  if (entry && typeof entry === 'object' && entry.file) {
    return {
      src: resolveUrl(entry.file),
      title: entry.title || '',
      artist: entry.artist || '',
      year: entry.year || ''
    };
  }
  return null;
}
function apply(layer, src) {
  layer.style.backgroundImage = src.indexOf('gradient') !== -1 ? src : 'url("' + src + '")';
}
function updateCaption(item) {
  if (!elArt) return;
  elArt.textContent = '';
  if (!item || !item.title) return;
  const t = document.createElement('div');
  t.className = 'ai-title';
  t.textContent = item.title;
  elArt.appendChild(t);
  const sub = [item.artist, item.year].filter(Boolean).join(' · ');
  if (sub) {
    const a = document.createElement('div');
    a.className = 'ai-artist';
    a.textContent = sub;
    elArt.appendChild(a);
  }
}
function commitSlide(item) {
  const nb = 1 - front;
  apply(layers[nb], item.src);
  layers[nb].classList.add('show');
  layers[front].classList.remove('show');
  front = nb;
  updateCaption(item);
}
function showSlide(targetIdx) {
  if (!items.length) return;
  idx = ((targetIdx % items.length) + items.length) % items.length;
  const item = items[idx];
  const seq = ++reqSeq;
  if (item.src.indexOf('gradient') !== -1) {
    commitSlide(item);
    return;
  }
  const img = new Image();
  img.onload = function () {
    const done = function () { if (seq === reqSeq) commitSlide(item); };
    if (img.decode) img.decode().then(done, done);
    else done();
  };
  img.onerror = function () {
    if (seq === reqSeq) commitSlide(item);
  };
  img.src = item.src;
}
function step(delta) {
  if (!items.length) return;
  showSlide(idx < 0 ? 0 : idx + delta);
}
function resetTimer() {
  if (timer) clearInterval(timer);
  timer = setInterval(function () { step(1); }, INTERVAL_MS);
}

export default {
  id: 'art',
  init(el) {
    root = el;
    root.innerHTML =
      '<div class="art-stage"><div class="art-slide"></div><div class="art-slide"></div></div>' +
      '<div class="art-info hide" id="a-info"><div class="ai-art" id="a-art"></div><div class="ai-clock" id="a-clock">--:--</div><div class="ai-meta" id="a-meta"></div></div>' +
      '<div class="art-controls">' +
        '<button class="btn" id="a-prev" data-focus="1">Önceki</button>' +
        '<button class="btn" id="a-next" data-focus="1">Sonraki</button>' +
        '<button class="btn" id="a-btn" data-focus="1">Bilgi: Kapalı</button>' +
      '</div>';
    layers = Array.prototype.slice.call(root.querySelectorAll('.art-slide'));
    elInfo = root.querySelector('#a-info');
    elArt = root.querySelector('#a-art');
    elClock = root.querySelector('#a-clock');
    elMeta = root.querySelector('#a-meta');
    btnToggle = root.querySelector('#a-btn');
    root.querySelector('#a-prev').addEventListener('click', function () { step(-1); resetTimer(); });
    root.querySelector('#a-next').addEventListener('click', function () { step(1); resetTimer(); });
    btnToggle.addEventListener('click', function () {
      infoOn = !infoOn;
      elInfo.classList.toggle('hide', !infoOn);
      btnToggle.textContent = 'Bilgi: ' + (infoOn ? 'Açık' : 'Kapalı');
    });
  },
  show() {
    if (!loaded) {
      loaded = true;
      fetch('art/index.json', { cache: 'no-store' }).then(function (r) { return r.json(); }).then(function (list) {
        items = Array.isArray(list) ? list.map(normalizeItem).filter(Boolean) : [];
      }).catch(function () { items = []; }).then(function () {
        if (!items.length) items = FALLBACK.map(normalizeItem);
        showSlide(0);
      });
    } else if (items.length && idx < 0) {
      showSlide(0);
    }
    resetTimer();
  },
  hide() { if (timer) { clearInterval(timer); timer = null; } },
  tick(now) { if (elClock) setText(elClock, hhmm(now)); },
  update(s) {
    setHtml(elMeta, fmt1(s.indoor.temp) + '°C<br>Nem %' + (s.indoor.humidity == null ? '--' : s.indoor.humidity));
  }
};

