// Erişim kuralı (Java tarafıyla aynı). Yan etkisi yoktur, test edilebilir.
import crypto from 'node:crypto';
import path from 'node:path';

const COOKIE = 'taulu_key';
const LOCAL_HOST = /^(127\.0\.0\.1|localhost|\[::1\])(:\d+)?$/i;

export function isLoopback(addr) {
  return /^(::ffff:)?127\./.test(addr || '') || addr === '::1';
}

// Host denetimi DNS rebinding'i engeller
export function isLocal(remoteAddress, host) {
  return isLoopback(remoteAddress) && LOCAL_HOST.test(host || '');
}

function crossOrigin(origin, host) {
  if (origin === undefined) return false;
  try {
    const o = new URL(origin);
    // varsayılan port (80/443) iki tarafta da aynı biçime gelsin
    return o.host !== new URL(o.protocol + '//' + host).host;
  } catch (e) { return true; } // "null" veya bozuk Origin
}

function sameKey(given, key) {
  if (!given || !key) return false;
  const hash = function (s) { return crypto.createHash('sha256').update(String(s)).digest(); };
  return crypto.timingSafeEqual(hash(given), hash(key));
}

function cookieKeys(header) {
  return String(header || '').split(';').map(function (part) {
    const i = part.indexOf('=');
    if (i < 0 || part.slice(0, i).trim() !== COOKIE) return '';
    try { return decodeURIComponent(part.slice(i + 1).trim()); } catch (e) { return ''; }
  });
}

export function keyCookie(key) {
  return COOKIE + '=' + encodeURIComponent(key) + '; Path=/; HttpOnly; SameSite=Strict; Max-Age=31536000';
}

// Kodlanmış ya da farklı yazılmış yollar da (/%69ndex.html, /INDEX.HTML) ana sayfa sayılır
function isIndex(pathname) {
  let p;
  try { p = decodeURIComponent(pathname); } catch (e) { return false; }
  p = path.posix.normalize(p.replace(/\\/g, '/')).toLowerCase().replace(/[. ]+$/, '');
  return p === '' || p === '/' || p === '/index.html';
}

// Sonuç: 'allow' | 'cross-origin' | 'key' | 'page' | 'redirect'
// req: { method, headers, remoteAddress }, url: URL
export function checkAccess(req, url, key) {
  const headers = req.headers;
  const p = url.pathname;
  const api = p.indexOf('/api/') === 0 || p.indexOf('/auth/') === 0;
  if (api && crossOrigin(headers.origin, headers.host)) return 'cross-origin';
  if (isLocal(req.remoteAddress, headers.host)) return 'allow';

  const query = url.searchParams.get('k');
  const authorized = [query, headers['x-taulu-key']].concat(cookieKeys(headers.cookie))
    .some(function (k) { return sameKey(k, key); });

  if (api) return authorized || (p === '/api/health' && req.method === 'GET') ? 'allow' : 'key';
  if (!isIndex(p)) return 'allow';
  if (p === '/' && sameKey(query, key)) return 'redirect';
  return authorized ? 'allow' : 'page';
}
