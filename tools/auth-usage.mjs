#!/usr/bin/env node
/**
 * Taulu — Mi Box için bağımsız Claude & Codex OAuth kurulumu (tek seferlik).
 *
 * PC'deki ~/.claude/.credentials.json ve ~/.codex/auth.json dosyalarına DOKUNMAZ.
 * Tarayıcıda Mi Box'a özel taze OAuth oturumları açar, refresh token'ları doğrudan
 * Mi Box'a gönderir. Böylece PC kapalıyken de Mi Box kendi başına kotaları yeniler
 * ve PC oturumlarıyla çakışma (refresh token rotation) yaşanmaz.
 *
 * Kullanım:
 *   node tools/auth-usage.mjs --tv http://192.168.1.50:8787 --key <pushKey>
 *   node tools/auth-usage.mjs --only claude --key <pushKey>
 *   node tools/auth-usage.mjs --only codex  --key <pushKey>
 */

import http from 'node:http';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import readline from 'node:readline/promises';
import { execFile } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const CLAUDE_CLIENT_ID = '9d1c250a-e61b-44d9-88ed-5944d1962f5e';
const CLAUDE_AUTH_URL = 'https://claude.ai/oauth/authorize';
const CLAUDE_TOKEN_URL = 'https://platform.claude.com/v1/oauth/token';
const CLAUDE_REDIRECT = 'https://platform.claude.com/oauth/code/callback';
const CLAUDE_SCOPES = 'user:profile user:inference';
const CLAUDE_UA = 'claude-cli/2.1.329 (external, cli)';

const CODEX_CLIENT_ID = 'app_EMoamEEZ73f0CkXaXp7hrann';
const CODEX_AUTH_URL = 'https://auth.openai.com/oauth/authorize';
const CODEX_TOKEN_URL = 'https://auth.openai.com/oauth/token';
const CODEX_PORT = 1455;
const CODEX_REDIRECT = `http://localhost:${CODEX_PORT}/auth/callback`;

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rl = readline.createInterface({ input: process.stdin, output: process.stdout });

function b64url(buf) {
  return buf.toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}
function pkce() {
  const verifier = b64url(crypto.randomBytes(32));
  const challenge = b64url(crypto.createHash('sha256').update(verifier).digest());
  const state = b64url(crypto.randomBytes(24));
  return { verifier, challenge, state };
}
function openBrowser(url) {
  if (process.platform === 'win32') {
    // cmd.exe /c start '&' karakterini komut ayırıcı olarak böldüğü için doğrudan Start-Process kullan
    execFile('powershell.exe', ['-NoProfile', '-WindowStyle', 'Hidden', '-Command', `Start-Process '${url.replace(/'/g, "''")}'`], () => {});
  } else if (process.platform === 'darwin') {
    execFile('open', [url], () => {});
  } else {
    execFile('xdg-open', [url], () => {});
  }
}
function decodeJwt(jwt) {
  try {
    const p = String(jwt || '').split('.')[1];
    if (!p) return null;
    return JSON.parse(Buffer.from(p.replace(/-/g, '+').replace(/_/g, '/'), 'base64').toString('utf8'));
  } catch { return null; }
}
function parseArgs(argv) {
  const out = { tv: process.env.TAULU_TV_URL || 'http://192.168.1.50:8787', key: process.env.TAULU_PUSH_KEY || '', only: '' };
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === '--tv' && argv[i + 1]) out.tv = argv[++i];
    else if (argv[i] === '--key' && argv[i + 1]) out.key = argv[++i];
    else if (argv[i] === '--only' && argv[i + 1]) out.only = argv[++i].toLowerCase();
  }
  // pc-agent/publish/config.json varsa varsayılan tv/key'i oradan al
  if (!out.key) {
    const cfgCandidates = [
      path.resolve(__dirname, '..', 'pc-agent', 'publish', 'config.json'),
      path.resolve(__dirname, '..', 'pc-agent', 'config.json')
    ];
    for (const c of cfgCandidates) {
      if (fs.existsSync(c)) {
        try {
          const j = JSON.parse(fs.readFileSync(c, 'utf8').replace(/^\uFEFF/, ''));
          if (j.tvUrl && out.tv === 'http://192.168.1.50:8787') out.tv = j.tvUrl;
          if (j.pushKey) { out.key = j.pushKey; break; }
        } catch {}
      }
    }
  }
  return out;
}

async function loginClaude() {
  console.log('\n=== 1) Claude (bağımsız Mi Box oturumu) ===');
  const { verifier, challenge, state } = pkce();
  const params = new URLSearchParams({
    code: 'true',
    client_id: CLAUDE_CLIENT_ID,
    response_type: 'code',
    redirect_uri: CLAUDE_REDIRECT,
    scope: CLAUDE_SCOPES,
    code_challenge: challenge,
    code_challenge_method: 'S256',
    state
  });
  const url = `${CLAUDE_AUTH_URL}?${params.toString()}`;
  console.log('Tarayıcı açılıyor. Giriş yapıp ekranda verilen kodu kopyalayın:');
  console.log('  ' + url + '\n');
  openBrowser(url);

  const raw = (await rl.question('Claude kodunu yapıştırın (atlamak için boş Enter): ')).trim();
  if (!raw) { console.log('Claude atlandı.'); return null; }

  const parts = raw.split('#');
  const code = parts[0].trim();
  const returnedState = parts[1] ? parts[1].trim() : state;

  const r = await fetch(CLAUDE_TOKEN_URL, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'Accept': 'application/json', 'User-Agent': CLAUDE_UA },
    body: JSON.stringify({
      grant_type: 'authorization_code',
      code,
      state: returnedState,
      client_id: CLAUDE_CLIENT_ID,
      redirect_uri: CLAUDE_REDIRECT,
      code_verifier: verifier
    })
  });
  const txt = await r.text();
  if (!r.ok) {
    const ra = r.headers.get('retry-after');
    throw new Error(`Claude token değişimi başarısız (${r.status}${ra ? `, retry-after=${ra}` : ''}): ${txt.slice(0, 240)}`);
  }
  const tok = JSON.parse(txt);
  const access = tok.access_token || '';
  const refresh = tok.refresh_token || '';
  if (!access || !refresh) throw new Error('Claude yanıtında access_token veya refresh_token yok.');

  // Doğrula
  let initialUsage = null;
  const vr = await fetch('https://api.anthropic.com/api/oauth/usage', {
    headers: {
      'Authorization': 'Bearer ' + access,
      'anthropic-beta': 'oauth-2025-04-20',
      'User-Agent': CLAUDE_UA,
      'Accept': 'application/json'
    }
  });
  if (vr.ok) {
    const u = await vr.json();
    initialUsage = u;
    console.log(`[ok] Claude doğrulandı: 5s=%${Math.round(u?.five_hour?.utilization ?? 0)}, 7g=%${Math.round(u?.seven_day?.utilization ?? 0)}`);
  } else {
    console.warn(`[uyarı] Claude usage testi HTTP ${vr.status} döndü (token yine de gönderilecek).`);
  }

  return {
    access_token: access,
    refresh_token: refresh,
    expires_at: Date.now() + (Number(tok.expires_in) || 28800) * 1000,
    client_id: CLAUDE_CLIENT_ID,
    ...(initialUsage ? { usage: initialUsage } : {})
  };
}

async function loginCodex() {
  console.log('\n=== 2) Codex / ChatGPT (bağımsız Mi Box oturumu) ===');
  const go = (await rl.question('Codex için tarayıcı açılsın mı? (E/h) [E]: ')).trim().toLowerCase();
  if (go === 'h' || go === 'n') { console.log('Codex atlandı.'); return null; }

  const { verifier, challenge, state } = pkce();
  const codePromise = new Promise((resolve, reject) => {
    const srv = http.createServer((req, res) => {
      const u = new URL(req.url, `http://localhost:${CODEX_PORT}`);
      if (u.pathname !== '/auth/callback') { res.writeHead(404); res.end(); return; }
      const err = u.searchParams.get('error');
      const code = u.searchParams.get('code');
      const st = u.searchParams.get('state');
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
      if (err || !code) {
        res.end('<h2>Codex girişi başarısız</h2><p>Bu sekmeyi kapatabilirsiniz.</p>');
        srv.close();
        reject(new Error(err || 'Kod alınamadı'));
        return;
      }
      if (st && st !== state) {
        res.end('<h2>Durum uyuşmazlığı</h2>');
        srv.close();
        reject(new Error('OAuth state uyuşmazlığı'));
        return;
      }
      res.end('<h2>Taulu Codex bağlandı</h2><p>Bu sekmeyi kapatabilirsiniz.</p>');
      srv.close();
      resolve(code);
    });
    srv.on('error', reject);
    srv.listen(CODEX_PORT, '127.0.0.1');
    setTimeout(() => { try { srv.close(); } catch {} reject(new Error('Zaman aşımı (3 dk)')); }, 180_000).unref();
  });

  const params = new URLSearchParams({
    response_type: 'code',
    client_id: CODEX_CLIENT_ID,
    redirect_uri: CODEX_REDIRECT,
    scope: 'openid profile email offline_access',
    code_challenge: challenge,
    code_challenge_method: 'S256',
    state,
    id_token_add_organizations: 'true',
    codex_cli_simplified_flow: 'true'
  });
  const url = `${CODEX_AUTH_URL}?${params.toString()}`;
  console.log('Tarayıcı açılıyor, ChatGPT ile giriş yapın...');
  console.log('  ' + url + '\n');
  openBrowser(url);

  const code = await codePromise;
  const form = new URLSearchParams({
    grant_type: 'authorization_code',
    code,
    redirect_uri: CODEX_REDIRECT,
    client_id: CODEX_CLIENT_ID,
    code_verifier: verifier
  });
  const r = await fetch(CODEX_TOKEN_URL, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded', 'Accept': 'application/json', 'User-Agent': 'codex-cli/0.1.0' },
    body: form.toString()
  });
  const txt = await r.text();
  if (!r.ok) throw new Error(`Codex token değişimi başarısız (${r.status}): ${txt.slice(0, 240)}`);
  const tok = JSON.parse(txt);
  const access = tok.access_token || '';
  const refresh = tok.refresh_token || '';
  if (!access || !refresh) throw new Error('Codex yanıtında access_token veya refresh_token yok.');

  const jwt = decodeJwt(tok.id_token || access) || {};
  const accJwt = decodeJwt(access) || {};
  const authClaim = jwt['https://api.openai.com/auth'] || accJwt['https://api.openai.com/auth'] || {};
  const accountId = authClaim.chatgpt_account_id || '';
  const expMs = accJwt.exp ? accJwt.exp * 1000 : Date.now() + (Number(tok.expires_in) || 3600) * 1000;

  // Doğrula
  const headers = { 'Authorization': 'Bearer ' + access, 'User-Agent': 'codex-cli/0.1.0', 'Accept': 'application/json' };
  if (accountId) headers['ChatGPT-Account-Id'] = accountId;
  const vr = await fetch('https://chatgpt.com/backend-api/wham/usage', { headers });
  if (vr.ok) {
    const u = await vr.json();
    const p1 = u?.rate_limit?.primary_window?.used_percent;
    const p2 = u?.rate_limit?.secondary_window?.used_percent;
    console.log(`[ok] Codex doğrulandı (${u?.plan_type || ''}): birincil=%${p1 ?? '?'}, ikincil=%${p2 ?? '?'}`);
  } else {
    console.warn(`[uyarı] Codex usage testi HTTP ${vr.status} döndü (token yine de gönderilecek).`);
  }

  return {
    access_token: access,
    refresh_token: refresh,
    account_id: accountId,
    expires_at: expMs,
    client_id: CODEX_CLIENT_ID
  };
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  const tv = args.tv.replace(/\/+$/, '');
  let key = args.key;
  if (!key) {
    key = (await rl.question(`TV (${tv}) pushKey değeri: `)).trim();
  }
  if (!key) throw new Error('pushKey gerekli.');

  const payload = {};
  if (!args.only || args.only === 'claude') {
    try {
      const cl = await loginClaude();
      if (cl) payload.claude = cl;
    } catch (e) {
      console.error('[uyarı] Claude atlandı:', e.message);
    }
  }
  if (!args.only || args.only === 'codex') {
    try {
      const cx = await loginCodex();
      if (cx) payload.codex = cx;
    } catch (e) {
      console.error('[uyarı] Codex atlandı:', e.message);
    }
  }

  if (!payload.claude && !payload.codex) {
    console.log('\nHiçbir oturum eklenmedi.');
    return;
  }

  console.log(`\nTokenlar Mi Box'a gönderiliyor (${tv})...`);
  const r = await fetch(`${tv}/api/usage/token?k=${encodeURIComponent(key)}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload)
  });
  const txt = await r.text();
  if (!r.ok) throw new Error(`Mi Box gönderimi başarısız (${r.status}): ${txt}`);
  console.log('[ok] Mi Box tokenları kaydetti ve ilk yoklamayı başlattı!');
}

main()
  .catch((e) => { console.error('\nHata:', e.message); process.exitCode = 1; })
  .finally(() => rl.close());
