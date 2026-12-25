import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { getState, patch, setMode, onChange, serialize, refreshMusic } from './state.js';
import { createMockSource } from './sources/mock.js';
import { createSpotifySource, authUrl, handleCallback, status as spotifyStatus } from './sources/spotify.js';
import * as settings from './settings.js';
import { checkAccess, isLoopback, keyCookie } from './access.js';

// .env (proje kökü) varsa yükle
const ENV_FILE = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '.env');
if (fs.existsSync(ENV_FILE)) process.loadEnvFile(ENV_FILE);

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const UI_DIR = path.resolve(__dirname, '..', 'ui');
const PORT = Number(process.env.PORT) || 8787;
const HOST = process.env.HOST || '127.0.0.1';
// Yerel olmayan istekler için anahtar; tanımlı değilse her açılışta yeniden üretilir
const KEY = process.env.TAULU_KEY || crypto.randomBytes(16).toString('hex');

const TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.webp': 'image/webp',
  '.gif': 'image/gif',
  '.ico': 'image/x-icon',
  '.woff2': 'font/woff2'
};
const NO_CACHE = ['.html', '.js', '.mjs', '.css', '.json'];

// Kaynaklar: { start(onUpdate), stop() } — ileride Home Assistant / Spotify eklenir
const hasSpotify = !!process.env.SPOTIFY_CLIENT_ID;
const sources = [createMockSource({ music: !hasSpotify })];
if (hasSpotify) sources.push(createSpotifySource());
sources.forEach(function (s) { s.start(patch); });

const clients = new Set();

function sendJson(res, code, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(code, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store'
  });
  res.end(body);
}

function readBody(req) {
  return new Promise(function (resolve, reject) {
    let data = '';
    req.on('data', function (c) {
      data += c;
      if (data.length > 1e5) { reject(new Error('too large')); req.destroy(); }
    });
    req.on('end', function () { resolve(data); });
    req.on('error', reject);
  });
}

function sendHtml(res, code, title, body) {
  res.writeHead(code, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' });
  res.end('<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>' + esc(title) +
    '</title><body style="font:16px system-ui;max-width:560px;margin:10vh auto;padding:0 16px"><h2>' + esc(title) + '</h2>' + body + '</body>');
}
function esc(s) { return String(s).replace(/[&<>"]/g, function (c) { return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]; }); }
function redirectUriForHelp() {
  return (process.env.PUBLIC_BASE_URL || 'http://127.0.0.1:' + PORT).replace(/\/+$/, '') + '/auth/spotify/callback';
}
async function readJson(req, res) {
  try { return JSON.parse(await readBody(req) || '{}') || {}; }
  catch (e) { sendJson(res, 400, { ok: false, error: 'invalid json' }); return null; }
}

// Kapak görseli vekili (yalnızca i.scdn.co), küçük bellek önbelleği
const artCache = new Map();
async function serveArt(res, u) {
  if (u.indexOf('https://i.scdn.co/') !== 0) return sendJson(res, 400, { ok: false, error: 'only i.scdn.co allowed' });
  let hit = artCache.get(u);
  if (!hit) {
    let r;
    try { r = await fetch(u, { signal: AbortSignal.timeout(10000) }); } catch (e) { return sendJson(res, 502, { ok: false, error: 'upstream error' }); }
    if (!r.ok) return sendJson(res, 502, { ok: false, error: 'upstream ' + r.status });
    hit = { type: r.headers.get('content-type') || 'image/jpeg', buf: Buffer.from(await r.arrayBuffer()) };
    artCache.set(u, hit);
    if (artCache.size > 20) artCache.delete(artCache.keys().next().value);
  }
  res.writeHead(200, { 'Content-Type': hit.type, 'Content-Length': hit.buf.length, 'Cache-Control': 'max-age=86400' });
  res.end(hit.buf);
}

onChange(function (state) {
  const msg = 'event: state\ndata: ' + JSON.stringify(serialize()) + '\n\n';
  clients.forEach(function (res) { res.write(msg); });
});

setInterval(function () {
  clients.forEach(function (res) { res.write(': ping\n\n'); });
}, 25000).unref();

function serveStatic(req, res, pathname) {
  let rel;
  try { rel = decodeURIComponent(pathname); } catch (e) { rel = null; }
  if (rel === null || rel.indexOf('\0') !== -1) { res.writeHead(400); return res.end('Bad Request'); }
  if (rel === '/') rel = '/index.html';
  const file = path.normalize(path.join(UI_DIR, rel));
  if (file.indexOf(UI_DIR + path.sep) !== 0) { res.writeHead(403); return res.end('Forbidden'); }
  fs.stat(file, function (err, st) {
    if (err || !st.isFile()) { res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' }); return res.end('Bulunamadı'); }
    const ext = path.extname(file).toLowerCase();
    const headers = { 'Content-Type': TYPES[ext] || 'application/octet-stream', 'Content-Length': st.size };
    if (NO_CACHE.indexOf(ext) !== -1) headers['Cache-Control'] = 'no-store, no-cache, must-revalidate';
    res.writeHead(200, headers);
    if (req.method === 'HEAD') return res.end();
    fs.createReadStream(file).pipe(res);
  });
}

const server = http.createServer(async function (req, res) {
  let url;
  try { url = new URL(req.url, 'http://localhost'); } catch (e) { res.writeHead(400); return res.end('Bad Request'); }
  const p = url.pathname;

  try {
    const access = checkAccess({ method: req.method, headers: req.headers, remoteAddress: req.socket.remoteAddress }, url, KEY);
    if (access === 'cross-origin') return sendJson(res, 403, { ok: false, error: 'cross-origin' });
    if (access === 'key') return sendJson(res, 403, { ok: false, error: 'key required' });
    if (access === 'page') return sendHtml(res, 403, 'Anahtar gerekli',
      '<p>Adresin sonuna <code>?k=ANAHTAR</code> eklenmeli. Anahtar TV\'de Ayarlar ekranında yazar.</p>');
    if (access === 'redirect') {
      res.writeHead(302, { Location: '/', 'Set-Cookie': keyCookie(KEY), 'Cache-Control': 'no-store' });
      return res.end();
    }

    if (p === '/api/health' && req.method === 'GET') return sendJson(res, 200, { ok: true });
    if (p === '/api/state' && req.method === 'GET') return sendJson(res, 200, serialize());

    if (p === '/api/events' && req.method === 'GET') {
      res.writeHead(200, {
        'Content-Type': 'text/event-stream; charset=utf-8',
        'Cache-Control': 'no-cache, no-transform',
        'Connection': 'keep-alive',
        'X-Accel-Buffering': 'no'
      });
      res.write('retry: 3000\n\n');
      res.write('event: state\ndata: ' + JSON.stringify(serialize()) + '\n\n');
      clients.add(res);
      req.on('close', function () { clients.delete(res); });
      return;
    }

    if (p === '/api/mode' && req.method === 'POST') {
      let body = {};
      try { body = JSON.parse(await readBody(req) || '{}'); } catch (e) { return sendJson(res, 400, { ok: false, error: 'invalid json' }); }
      if (!setMode(body.mode)) return sendJson(res, 400, { ok: false, error: 'invalid mode' });
      return sendJson(res, 200, { ok: true, mode: getState().mode });
    }

    if (p === '/auth/spotify' && req.method === 'GET') {
      if (!process.env.SPOTIFY_CLIENT_ID) return sendHtml(res, 500, 'Spotify yapılandırılmadı',
        '<p><code>.env</code> dosyasına <code>SPOTIFY_CLIENT_ID=...</code> satırını ekleyip sunucuyu yeniden başlat.</p>' +
        '<p>Spotify Developer Dashboard\'da uygulamanın Redirect URI alanına şunu ekle:<br><code>' + esc(redirectUriForHelp()) + '</code></p>');
      res.writeHead(302, { Location: authUrl(), 'Cache-Control': 'no-store' });
      return res.end();
    }

    if (p === '/auth/spotify/callback' && req.method === 'GET') {
      const err = url.searchParams.get('error');
      if (err) return sendHtml(res, 400, 'Spotify yetkilendirme reddedildi', '<p>' + esc(err) + '</p>');
      try {
        await handleCallback(url.searchParams.get('code') || '', url.searchParams.get('state') || '');
      } catch (e) {
        return sendHtml(res, 400, 'Spotify bağlantısı başarısız', '<p>' + esc(e.message) + '</p><p><a href="/auth/spotify">Tekrar dene</a></p>');
      }
      return sendHtml(res, 200, 'Spotify bağlandı', '<p>Spotify bağlandı, bu sekmeyi kapatabilirsin.</p>');
    }

    if (p === '/api/spotify/status' && req.method === 'GET') return sendJson(res, 200, spotifyStatus());
    if (p === '/api/settings' && req.method === 'GET') return sendJson(res, 200, settings.getSettings());

    if (p === '/api/latency' && req.method === 'POST') {
      const body = await readJson(req, res); if (!body) return;
      const out = getState().music.output === 'airplay' ? 'airplay' : 'direct';
      if (body.setMs !== undefined) {
        if (!Number.isFinite(Number(body.setMs))) return sendJson(res, 400, { ok: false, error: 'invalid setMs' });
        settings.setLatency(out, body.setMs);
      } else if (body.adjustMs !== undefined) {
        if (!Number.isFinite(Number(body.adjustMs))) return sendJson(res, 400, { ok: false, error: 'invalid adjustMs' });
        settings.adjustLatency(out, body.adjustMs);
      } else return sendJson(res, 400, { ok: false, error: 'adjustMs or setMs required' });
      refreshMusic();
      return sendJson(res, 200, { ok: true, settings: settings.getSettings(), offsetMs: getState().music.offsetMs });
    }

    if (p === '/api/output' && req.method === 'POST') {
      const body = await readJson(req, res); if (!body) return;
      const v = body.output;
      if (v !== null && v !== 'direct' && v !== 'airplay') return sendJson(res, 400, { ok: false, error: 'invalid output' });
      settings.setOutputOverride(v);
      refreshMusic();
      return sendJson(res, 200, { ok: true, output: getState().music.output, offsetMs: getState().music.offsetMs });
    }

    if (p === '/api/sync/status' && req.method === 'GET') {
      return sendJson(res, 200, {
        ok: true, running: false, phase: 'idle', target: getState().music.output === 'airplay' ? 'airplay' : 'direct',
        message: '', progress: 0, micLevel: 0, hasPermission: true,
        mic: { available: false, isRemote: false, name: 'Mock (PC dev)', deviceId: -1 },
        lastResult: null
      });
    }
    if ((p === '/api/sync/start' || p === '/api/sync/cancel') && req.method === 'POST') {
      return sendJson(res, 200, { ok: false, message: 'Mikrofon eşitleme yalnızca Mi Box uygulamasında çalışır.' });
    }

    if (p === '/api/art' && req.method === 'GET') return serveArt(res, url.searchParams.get('u') || '');

    if (p.indexOf('/api/') === 0) return sendJson(res, 404, { ok: false, error: 'not found' });

    if (req.method !== 'GET' && req.method !== 'HEAD') { res.writeHead(405); return res.end(); }
    serveStatic(req, res, p);
  } catch (e) {
    console.error(e);
    if (!res.headersSent) sendJson(res, 500, { ok: false, error: 'server error' });
    else res.end();
  }
});

server.listen(PORT, HOST, function () {
  console.log('Taulu hazır, port ' + PORT);
  if (isLoopback(HOST) || HOST === 'localhost') {
    console.log('  Yerel : http://' + (HOST.indexOf(':') === -1 ? HOST : '[' + HOST + ']') + ':' + PORT);
    console.log('  Ağdaki cihazlara açmak için HOST=0.0.0.0 kullan.');
    return;
  }
  const lan = function (ip, name) {
    console.log('  LAN   : http://' + ip + ':' + PORT + '/?k=' + encodeURIComponent(KEY) + (name ? '  (' + name + ')' : ''));
  };
  if (HOST !== '0.0.0.0' && HOST !== '::') return lan(HOST.indexOf(':') === -1 ? HOST : '[' + HOST + ']');
  console.log('  Yerel : http://localhost:' + PORT);
  const nets = os.networkInterfaces();
  Object.keys(nets).forEach(function (k) {
    nets[k].forEach(function (n) {
      if (n.family === 'IPv4' && !n.internal) lan(n.address, k);
    });
  });
});

function shutdown() {
  sources.forEach(function (s) { s.stop(); });
  clients.forEach(function (r) { r.end(); });
  server.close(function () { process.exit(0); });
  setTimeout(function () { process.exit(0); }, 500).unref();
}
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
