// Spotify kaynağı: OAuth PKCE (client secret yok) + oynatma durumu yoklaması.
// Yalnızca `music` yaması üretir.
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { DATA_DIR } from '../settings.js';
import { getLyrics } from '../lyrics.js';

const TOKEN_FILE = path.join(DATA_DIR, 'spotify-token.json');
const SCOPES = 'user-read-playback-state user-read-currently-playing';
const POLL_PLAYING = 1000;
const POLL_IDLE = 4000;
const RESYNC_MS = 5000;
const SEEK_TOLERANCE = 1500;

const pending = new Map(); // state -> { verifier, at }

function clientId() { return process.env.SPOTIFY_CLIENT_ID || ''; }
function baseUrl() { return (process.env.PUBLIC_BASE_URL || 'http://127.0.0.1:' + (process.env.PORT || 8787)).replace(/\/+$/, ''); }
function redirectUri() { return baseUrl() + '/auth/spotify/callback'; }
const b64url = function (buf) { return buf.toString('base64url'); };

// ---- Token deposu ----
let token = null; // { access_token, refresh_token, expires_at }
let user = null;
let unauthorized = false;
let refreshing = null;

function loadToken() {
  try { token = JSON.parse(fs.readFileSync(TOKEN_FILE, 'utf8')); } catch (e) { token = null; }
}
function saveToken() {
  fs.mkdirSync(DATA_DIR, { recursive: true });
  const tmp = TOKEN_FILE + '.tmp';
  fs.writeFileSync(tmp, JSON.stringify(token));
  fs.renameSync(tmp, TOKEN_FILE);
}

async function tokenRequest(params) {
  const r = await fetch('https://accounts.spotify.com/api/token', {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams(params).toString(),
    signal: AbortSignal.timeout(10000)
  });
  const j = await r.json().catch(function () { return {}; });
  if (!r.ok) { const e = new Error('spotify token ' + r.status + ' ' + (j.error || '')); e.status = r.status; throw e; }
  return j;
}

function applyTokenResponse(j) {
  token = {
    access_token: j.access_token,
    refresh_token: j.refresh_token || (token && token.refresh_token),
    expires_at: Date.now() + (j.expires_in || 3600) * 1000
  };
  saveToken();
  unauthorized = false;
}

async function refreshToken() {
  if (!token || !token.refresh_token) throw Object.assign(new Error('no refresh token'), { status: 400 });
  if (refreshing) return refreshing;
  refreshing = tokenRequest({ grant_type: 'refresh_token', refresh_token: token.refresh_token, client_id: clientId() })
    .then(applyTokenResponse)
    .finally(function () { refreshing = null; });
  return refreshing;
}

async function accessToken() {
  if (!token) return null;
  if (Date.now() > token.expires_at - 60000) await refreshToken();
  return token.access_token;
}

// ---- Dışa açılan yardımcılar ----
export function authUrl() {
  const verifier = b64url(crypto.randomBytes(48));
  const challenge = b64url(crypto.createHash('sha256').update(verifier).digest());
  const state = b64url(crypto.randomBytes(16));
  pending.forEach(function (v, k) { if (Date.now() - v.at > 600000) pending.delete(k); });
  pending.set(state, { verifier: verifier, at: Date.now() });
  const q = new URLSearchParams({
    client_id: clientId(),
    response_type: 'code',
    redirect_uri: redirectUri(),
    scope: SCOPES,
    code_challenge_method: 'S256',
    code_challenge: challenge,
    state: state
  });
  return 'https://accounts.spotify.com/authorize?' + q.toString();
}

let pollNow = function () {};

export async function handleCallback(code, state) {
  const p = pending.get(state);
  if (!p) throw new Error('Geçersiz veya süresi dolmuş state');
  pending.delete(state);
  const j = await tokenRequest({
    grant_type: 'authorization_code',
    code: code,
    redirect_uri: redirectUri(),
    client_id: clientId(),
    code_verifier: p.verifier
  });
  applyTokenResponse(j);
  fetchUser();
  pollNow();
}

async function fetchUser() {
  try {
    const t = await accessToken();
    const r = await fetch('https://api.spotify.com/v1/me', { headers: { Authorization: 'Bearer ' + t }, signal: AbortSignal.timeout(8000) });
    if (r.ok) { const j = await r.json(); user = j.display_name || j.id || null; }
  } catch (e) { /* önemsiz */ }
}

export function status() {
  return { configured: !!clientId(), authorized: !!token && !unauthorized, user: user };
}

// ---- Kaynak ----
export function createSpotifySource() {
  let timer = null;
  let stopped = false;
  let onUpdate = function () {};
  let failures = 0;
  let last = null;          // son yayınlanan özet
  let currentTrackId = null;

  function schedule(ms) {
    if (stopped) return;
    clearTimeout(timer);
    timer = setTimeout(poll, ms);
  }
  pollNow = function () { schedule(0); };

  function mapBody(body, sampledAt) {
    const it = body.item;
    const isEp = it.type === 'episode';
    const imgs = (isEp ? it.images : it.album && it.album.images) || (it.show && it.show.images) || [];
    let best = null;
    imgs.forEach(function (i) { if (!best || (i.width || 0) > (best.width || 0)) best = i; });
    const dev = body.device;
    return {
      source: 'spotify',
      trackId: it.id || it.uri,
      title: it.name || '',
      artist: isEp ? ((it.show && it.show.publisher) || '') : (it.artists || []).map(function (a) { return a.name; }).join(', '),
      album: isEp ? ((it.show && it.show.name) || '') : ((it.album && it.album.name) || ''),
      coverUrl: best ? '/api/art?u=' + encodeURIComponent(best.url) : null,
      durationMs: it.duration_ms || 0,
      isPlaying: !!body.is_playing,
      progressMs: body.progress_ms || 0,
      sampledAt: sampledAt,
      device: dev ? { id: dev.id, name: dev.name, type: dev.type, volume: dev.volume_percent } : null
    };
  }

  function loadLyrics(m) {
    const id = m.trackId;
    getLyrics(m).then(function (lyrics) {
      if (stopped || currentTrackId !== id) return; // yarış: şarkı değişti
      onUpdate({ music: { lyrics: lyrics, lyricsStatus: lyrics ? 'ok' : 'none' } });
    }).catch(function () {
      if (stopped || currentTrackId !== id) return;
      onUpdate({ music: { lyrics: null, lyricsStatus: 'none' } });
    });
  }

  function emit(m, now) {
    const trackChanged = !last || last.trackId !== m.trackId;
    const devKey = m.device ? m.device.id + '|' + m.device.name + '|' + m.device.volume : '';
    let reason = null;
    if (trackChanged) reason = 'track';
    else if (last.isPlaying !== m.isPlaying) reason = 'play';
    else if (last.devKey !== devKey) reason = 'device';
    else {
      const expected = last.progressMs + (last.isPlaying ? m.sampledAt - last.sampledAt : 0);
      if (Math.abs(expected - m.progressMs) > SEEK_TOLERANCE) reason = 'seek';
      else if (m.isPlaying && now - last.emitAt >= RESYNC_MS) reason = 'resync';
    }
    if (!reason) return;
    const p = Object.assign({}, m);
    if (trackChanged) {
      p.lyrics = null;
      p.lyricsStatus = 'loading';
      p.videoId = null;
      currentTrackId = m.trackId;
    }
    onUpdate({ music: p });
    last = { trackId: m.trackId, isPlaying: m.isPlaying, devKey: devKey, progressMs: m.progressMs, sampledAt: m.sampledAt, emitAt: now };
    if (trackChanged) loadLyrics(m);
  }

  function emitIdle() {
    if (last && !last.isPlaying) return;
    if (!last) { onUpdate({ music: { source: 'spotify', isPlaying: false } }); last = { trackId: null, isPlaying: false, devKey: '', progressMs: 0, sampledAt: 0, emitAt: Date.now() }; return; }
    onUpdate({ music: { isPlaying: false } });
    last.isPlaying = false;
  }

  async function poll() {
    if (stopped) return;
    if (!token || unauthorized) { schedule(5000); return; }
    let next = POLL_IDLE;
    try {
      let t = await accessToken();
      let t0 = Date.now();
      let r = await fetch('https://api.spotify.com/v1/me/player?additional_types=episode', {
        headers: { Authorization: 'Bearer ' + t }, signal: AbortSignal.timeout(8000)
      });
      if (r.status === 401) {
        await refreshToken(); // tek deneme; başarısızsa catch'te yetkisiz işaretlenir
        t = token.access_token;
        t0 = Date.now();
        r = await fetch('https://api.spotify.com/v1/me/player?additional_types=episode', {
          headers: { Authorization: 'Bearer ' + t }, signal: AbortSignal.timeout(8000)
        });
        if (r.status === 401) { unauthorized = true; schedule(5000); return; }
      }
      const t1 = Date.now();
      if (r.status === 429) {
        const ra = Number(r.headers.get('retry-after')) || 5;
        schedule(ra * 1000 + 250);
        return;
      }
      failures = 0;
      if (r.status === 204) { emitIdle(); }
      else if (r.ok) {
        const body = await r.json().catch(function () { return null; });
        if (!body || !body.item) emitIdle();
        else {
          const m = mapBody(body, Math.round((t0 + t1) / 2));
          emit(m, t1);
          next = m.isPlaying ? POLL_PLAYING : POLL_IDLE;
        }
      }
    } catch (e) {
      if (e && (e.status === 400 || e.status === 401)) { unauthorized = true; }
      else { failures++; next = Math.min(30000, POLL_IDLE * Math.pow(2, Math.min(failures, 4))); }
    }
    schedule(next);
  }

  return {
    name: 'spotify',
    start(cb) {
      onUpdate = cb;
      stopped = false;
      loadToken();
      if (token) fetchUser();
      schedule(0);
    },
    stop() { stopped = true; clearTimeout(timer); }
  };
}
