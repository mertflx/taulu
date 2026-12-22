export const DAYS = ['Pazar', 'Pazartesi', 'Salı', 'Çarşamba', 'Perşembe', 'Cuma', 'Cumartesi'];
export const MONTHS = ['Ocak', 'Şubat', 'Mart', 'Nisan', 'Mayıs', 'Haziran', 'Temmuz', 'Ağustos', 'Eylül', 'Ekim', 'Kasım', 'Aralık'];

export function pad(n) { return n < 10 ? '0' + n : '' + n; }
export function hhmm(d) { return pad(d.getHours()) + ':' + pad(d.getMinutes()); }
export function trDate(d) { return d.getDate() + ' ' + MONTHS[d.getMonth()] + ' ' + d.getFullYear() + ', ' + DAYS[d.getDay()]; }
export function trDateShort(d) { return d.getDate() + ' ' + MONTHS[d.getMonth()] + ' ' + DAYS[d.getDay()]; }
export function mmss(ms) {
  const s = Math.max(0, Math.floor(ms / 1000));
  return Math.floor(s / 60) + ':' + pad(s % 60);
}
export function esc(s) {
  return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
    return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
  });
}
export function fmt1(n) { return n == null ? '--' : (Math.round(n * 10) / 10).toFixed(1).replace('.', ','); }

// DOM'a yalnızca değer değişince yaz (boşta gereksiz yeniden çizimi önler)
export function setText(el, v) { v = String(v); if (el._t !== v) { el._t = v; el.textContent = v; } }
export function setHtml(el, v) { if (el._h !== v) { el._h = v; el.innerHTML = v; } }
