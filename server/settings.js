// Kalıcı ayarlar: data/settings.json (gecikme + çıkış zorlaması)
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
export const DATA_DIR = path.resolve(__dirname, '..', 'data');
const FILE = path.join(DATA_DIR, 'settings.json');

function defaults() {
  return { latency: { directMs: 0, airplayMs: 2000, devices: {} }, outputOverride: null };
}

function clamp(n) {
  n = Number(n);
  if (!Number.isFinite(n)) return 0;
  return Math.max(-1000, Math.min(5000, Math.round(n)));
}

let settings = load();

function load() {
  const d = defaults();
  try {
    const j = JSON.parse(fs.readFileSync(FILE, 'utf8'));
    if (j && j.latency) {
      if (Number.isFinite(j.latency.directMs)) d.latency.directMs = clamp(j.latency.directMs);
      if (Number.isFinite(j.latency.airplayMs)) d.latency.airplayMs = clamp(j.latency.airplayMs);
      if (j.latency.devices && typeof j.latency.devices === 'object') {
        Object.keys(j.latency.devices).forEach(function (k) { d.latency.devices[k] = clamp(j.latency.devices[k]); });
      }
    }
    if (j && (j.outputOverride === 'direct' || j.outputOverride === 'airplay')) d.outputOverride = j.outputOverride;
  } catch (e) { /* dosya yok / bozuk: varsayılan */ }
  return d;
}

function save() {
  fs.mkdirSync(DATA_DIR, { recursive: true });
  const tmp = FILE + '.tmp';
  fs.writeFileSync(tmp, JSON.stringify(settings, null, 2));
  fs.renameSync(tmp, FILE);
}

export function getSettings() { return settings; }

// output: 'direct' | 'airplay' (etkin çıkış)
export function effectiveOutput() { return settings.outputOverride || 'direct'; }

export function computeOffset(music) {
  const output = (music && music.output) || effectiveOutput();
  const base = output === 'airplay' ? settings.latency.airplayMs : settings.latency.directMs;
  const dev = music && music.device && music.device.name ? (settings.latency.devices[music.device.name] || 0) : 0;
  return base + dev;
}

export function adjustLatency(output, adjustMs) {
  const key = output === 'airplay' ? 'airplayMs' : 'directMs';
  settings.latency[key] = clamp(settings.latency[key] + Number(adjustMs || 0));
  save();
  return settings;
}

export function setLatency(output, ms) {
  const key = output === 'airplay' ? 'airplayMs' : 'directMs';
  settings.latency[key] = clamp(ms);
  save();
  return settings;
}

export function setOutputOverride(v) {
  settings.outputOverride = (v === 'direct' || v === 'airplay') ? v : null;
  save();
  return settings;
}

export { clamp };
