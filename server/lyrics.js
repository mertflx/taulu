// LRCLIB'den şarkı sözü getirir (senkronlu LRC öncelikli). Bellek LRU(50) + disk önbelleği.
import fs from 'node:fs';
import path from 'node:path';
import { DATA_DIR } from './settings.js';

const UA = 'Taulu/0.1 (home dashboard)';
const LYRICS_DIR = path.join(DATA_DIR, 'lyrics');
const LRU_MAX = 50;
const lru = new Map(); // trackId -> { lyrics } (null = söz yok)

function lruGet(id) {
  if (!lru.has(id)) return undefined;
  const v = lru.get(id);
  lru.delete(id); lru.set(id, v);
  return v;
}
function lruSet(id, v) {
  lru.delete(id); lru.set(id, v);
  if (lru.size > LRU_MAX) lru.delete(lru.keys().next().value);
}

// "[mm:ss.xx] metin" satırlarını ayrıştırır; birden çok zaman damgası olabilir, meta etiketler atlanır
export function parseLrc(text) {
  const out = [];
  String(text || '').split(/\r?\n/).forEach(function (raw) {
    const re = /\[(\d+):(\d{1,2})(?:[.:](\d{1,3}))?\]/g;
    const stamps = [];
    let m, last = 0;
    while ((m = re.exec(raw)) !== null && m.index === last) {
      const frac = m[3] ? Number((m[3] + '00').slice(0, 3)) : 0;
      stamps.push(Number(m[1]) * 60000 + Number(m[2]) * 1000 + frac);
      last = re.lastIndex;
    }
    if (!stamps.length) return; // [ar:..] [ti:..] gibi meta veya zaman damgasız satır
    const line = raw.slice(last).trim();
    stamps.forEach(function (t) { out.push({ t: t, line: line }); });
  });
  out.sort(function (a, b) { return a.t - b.t; });
  return out;
}

function fromRecord(rec) {
  if (!rec) return null;
  if (rec.syncedLyrics) {
    const lines = parseLrc(rec.syncedLyrics);
    if (lines.length) return { synced: true, lines: lines, source: 'lrclib' };
  }
  if (rec.plainLyrics) {
    const lines = String(rec.plainLyrics).split(/\r?\n/).map(function (l) { return { t: 0, line: l.trim() }; });
    if (lines.some(function (l) { return l.line; })) return { synced: false, lines: lines, source: 'lrclib' };
  }
  return null;
}

async function getJson(url) {
  const r = await fetch(url, { headers: { 'User-Agent': UA }, signal: AbortSignal.timeout(8000) });
  if (r.status === 404) return null;
  if (!r.ok) throw new Error('lrclib ' + r.status);
  return r.json();
}

async function fetchRemote(t) {
  const artist = String(t.artist || '').split(',')[0].trim();
  const q = new URLSearchParams({ track_name: t.title || '', artist_name: artist });
  const dur = Math.round((t.durationMs || 0) / 1000);
  const g = new URLSearchParams(q);
  if (t.album) g.set('album_name', t.album);
  if (dur) g.set('duration', String(dur));
  let rec = await getJson('https://lrclib.net/api/get?' + g.toString());
  let res = fromRecord(rec);
  if (res) return res;
  const list = await getJson('https://lrclib.net/api/search?' + q.toString());
  if (Array.isArray(list)) {
    const ok = list.filter(function (r) { return r.syncedLyrics && (!dur || Math.abs((r.duration || 0) - dur) <= 3); });
    if (ok.length) return fromRecord(ok[0]);
    const plain = list.find(function (r) { return r.plainLyrics && (!dur || Math.abs((r.duration || 0) - dur) <= 3); });
    if (plain) return fromRecord(plain);
  }
  return null;
}

// t: { trackId, title, artist, album, durationMs } -> lyrics objesi | null. Ağ hatasında fırlatır.
export async function getLyrics(t) {
  const id = t.trackId;
  if (id) {
    const c = lruGet(id);
    if (c !== undefined) return c.lyrics;
    try {
      const j = JSON.parse(fs.readFileSync(path.join(LYRICS_DIR, id.replace(/[^\w-]/g, '_') + '.json'), 'utf8'));
      lruSet(id, { lyrics: j.lyrics || null });
      return j.lyrics || null;
    } catch (e) { /* disk önbelleği yok */ }
  }
  const lyrics = await fetchRemote(t);
  if (id) {
    lruSet(id, { lyrics: lyrics });
    try {
      fs.mkdirSync(LYRICS_DIR, { recursive: true });
      fs.writeFileSync(path.join(LYRICS_DIR, id.replace(/[^\w-]/g, '_') + '.json'), JSON.stringify({ lyrics: lyrics }));
    } catch (e) { /* yoksay */ }
  }
  return lyrics;
}
