import test from 'node:test';
import assert from 'node:assert/strict';
import { checkAccess, isLocal, keyCookie } from './access.js';

const KEY = 'a1b2c3d4e5f60718a1b2c3d4e5f60718';
const LAN = '192.168.1.50';

function check(target, opts) {
  const o = opts || {};
  return checkAccess({
    method: o.method || 'GET',
    remoteAddress: o.from || LAN,
    headers: Object.assign({ host: '192.168.1.20:8787' }, o.headers)
  }, new URL(target, 'http://localhost'), KEY);
}
const local = { from: '127.0.0.1', headers: { host: '127.0.0.1:8787' } };

test('yerel istek: döngü adresi ve döngü Host birlikte gerekir', function () {
  ['127.0.0.1:8787', 'localhost', '[::1]:8787'].forEach(function (h) {
    assert.equal(isLocal('127.0.0.1', h), true, h);
  });
  assert.equal(isLocal('::1', 'localhost:8787'), true);
  assert.equal(isLocal('::ffff:127.0.0.1', 'localhost'), true);
  assert.equal(isLocal(LAN, 'localhost'), false);
  ['evil.example:8787', '127.0.0.1.evil.example', 'localhost.evil.example', undefined].forEach(function (h) {
    assert.equal(isLocal('127.0.0.1', h), false, String(h));
  });
});

test('yerel istek anahtarsız geçer, DNS rebinding geçmez', function () {
  assert.equal(check('/api/state', local), 'allow');
  assert.equal(check('/', local), 'allow');
  assert.equal(check('/api/state', { from: '127.0.0.1', headers: { host: 'evil.example' } }), 'key');
});

test('yerel olmayan istekte anahtar: sorgu, başlık veya çerez', function () {
  assert.equal(check('/api/state'), 'key');
  assert.equal(check('/auth/spotify'), 'key');
  assert.equal(check('/api/state?k=yanlis'), 'key');
  assert.equal(check('/api/state?k='), 'key');
  assert.equal(check('/api/state?k=' + KEY), 'allow');
  assert.equal(check('/api/events', { headers: { 'x-taulu-key': KEY } }), 'allow');
  assert.equal(check('/api/mode', { method: 'POST', headers: { cookie: 'a=1; taulu_key=' + KEY } }), 'allow');
  assert.equal(check('/api/state', { headers: { cookie: 'taulu_key=%E0%A4%A; x; =;' } }), 'key');
});

test('yabancı Origin yerelden bile reddedilir', function () {
  const from = function (origin, host) { return { from: '127.0.0.1', headers: { host: host || '127.0.0.1:8787', origin: origin } }; };
  assert.equal(check('/api/state', from('http://evil.example')), 'cross-origin');
  assert.equal(check('/api/state', from('null')), 'cross-origin');
  assert.equal(check('/api/health', from('http://127.0.0.1:9999')), 'cross-origin');
  assert.equal(check('/auth/spotify?k=' + KEY, { headers: { origin: 'http://evil.example' } }), 'cross-origin');
  assert.equal(check('/api/state', from('http://127.0.0.1:8787')), 'allow');
  assert.equal(check('/api/state', from('http://localhost', 'localhost:80')), 'allow');
});

test('sağlık ucu ve statik dosyalar açık', function () {
  assert.equal(check('/api/health'), 'allow');
  assert.equal(check('/api/health', { method: 'POST' }), 'key');
  assert.equal(check('/app.js'), 'allow');
});

test('ana sayfa: anahtarla yönlendirme, çerezle açılış, yoksa 403', function () {
  ['/', '/index.html', '/%69ndex.html', '/INDEX.HTML', '/x/..%2findex.html'].forEach(function (p) {
    assert.equal(check(p), 'page', p);
  });
  assert.equal(check('/?k=yanlis'), 'page');
  assert.equal(check('/?k=' + KEY), 'redirect');
  assert.equal(check('/index.html?k=' + KEY), 'allow');
  assert.equal(check('/', { headers: { cookie: 'taulu_key=' + KEY } }), 'allow');
  assert.equal(keyCookie(KEY), 'taulu_key=' + KEY + '; Path=/; HttpOnly; SameSite=Strict; Max-Age=31536000');
});
