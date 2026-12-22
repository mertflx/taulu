// Merkezi durum. Kaynaklar (mock, ileride Home Assistant / Spotify) buraya yama gönderir.
import { EventEmitter } from 'node:events';
import { computeOffset, effectiveOutput } from './settings.js';

const MODES = ['home', 'music', 'art'];

const bus = new EventEmitter();

const state = {
  mode: 'home',          // etkin mod (auto + zorlanan birleşimi)
  forcedMode: null,      // kullanıcı zorladıysa
  indoor: { temp: null, humidity: null },
  weather: { temp: null, condition: '' },
  devices: [],
  pc: { online: false },
  usage: { claude: { configured: false, ok: false }, codex: { configured: false, ok: false } },
  music: {
    source: 'none', isPlaying: false, trackId: null,
    title: '', artist: '', album: '', coverUrl: null,
    durationMs: 0, progressMs: 0, sampledAt: Date.now(),
    device: null, output: 'direct', offsetMs: 0,
    lyrics: null, lyricsStatus: 'none', videoId: null
  },
  updatedAt: Date.now()
};

let lastAutoMode = 'home';
setTimeout(function () { recomputeMusic(); }, 0);

function computeAuto() {
  return state.music.isPlaying ? 'music' : 'home';
}

function recompute() {
  const auto = computeAuto();
  // Otomatik mod değişince zorlamayı bırak (kullanıcı seçimi bir sonraki otomatik olaya kadar geçerli)
  if (auto !== lastAutoMode) {
    lastAutoMode = auto;
    state.forcedMode = null;
  }
  state.mode = state.forcedMode || auto;
}

// output + offsetMs ayarlardan türetilir
function recomputeMusic() {
  state.music.output = effectiveOutput();
  state.music.offsetMs = computeOffset(state.music);
}

export function getState() {
  return state;
}

// SSE / API için: serverNow eklenmiş kopya (state'te saklanmaz)
export function serialize() {
  return Object.assign({}, state, { serverNow: Date.now() });
}

// Ayarlar değişince çağrılır
export function refreshMusic() {
  recomputeMusic();
  state.updatedAt = Date.now();
  bus.emit('change', state);
}

export function patch(p) {
  if (p.indoor) state.indoor = Object.assign({}, state.indoor, p.indoor);
  if (p.weather) state.weather = Object.assign({}, state.weather, p.weather);
  if (p.devices) state.devices = p.devices;
  if (p.pc) state.pc = Object.assign({}, state.pc, p.pc);
  if (p.usage) state.usage = Object.assign({}, state.usage, p.usage);
  if (p.music) {
    state.music = Object.assign({}, state.music, p.music);
    recomputeMusic();
  }
  recompute();
  state.updatedAt = Date.now();
  bus.emit('change', state);
}

export function setMode(mode) {
  if (MODES.indexOf(mode) === -1) return false;
  state.forcedMode = mode;
  recompute();
  state.updatedAt = Date.now();
  bus.emit('change', state);
  return true;
}

export function onChange(fn) {
  bus.on('change', fn);
  return function () { bus.off('change', fn); };
}
