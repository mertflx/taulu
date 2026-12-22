// Satır içi SVG simgeler: 24 birimlik viewBox, 2.2 çizgi, yuvarlak uçlar, dolgu yok.
const CLOUD = 'M17.5 19H9a7 7 0 1 1 6.7-9h1.8a4.5 4.5 0 0 1 0 9z';
const CLOUD_TOP = 'M20 14.6A4.5 4.5 0 0 0 17.5 6h-1.2A7 7 0 1 0 4 12.9';

const P = {
  pendant: '<path d="M12 2v6M4 16a8 8 0 0 1 16 0H4zm6 3a2 2 0 0 0 4 0"/>',
  floorLamp: '<path d="M8 3h8l3 9H5L8 3zm4 9v9m-4 0h8m0-9v4"/>',
  deskLamp: '<path d="M3 21h10M8 21l-4-9 7-7 3 3m-3 5 8-8 2 10-10-2zm5 3a2 2 0 0 0 3 1"/>',
  thermometer: '<path d="M14 14.8V5a2 2 0 0 0-4 0v9.8a4 4 0 1 0 4 0z"/><path d="M12 9v7"/>',
  droplet: '<path d="M12 2.8s-6.5 6.5-6.5 11.2a6.5 6.5 0 0 0 13 0C18.5 9.3 12 2.8 12 2.8z"/>',
  wind: '<path d="M3 8h10a3 3 0 1 0-3-3"/><path d="M3 12h15a3 3 0 1 1-3 3"/><path d="M3 16h6a2.5 2.5 0 1 1-2.5 2.5"/>',
  bulb: '<path d="M9.5 18h5M10 21.5h4"/><path d="M12 2.5a6.5 6.5 0 0 0-3.8 11.8c.5.4.8 1 .8 1.7v.5h6V16c0-.7.3-1.3.8-1.7A6.5 6.5 0 0 0 12 2.5z"/>',
  plug: '<path d="M9 2v5M15 2v5"/><path d="M6 7h12v4a6 6 0 0 1-12 0V7z"/><path d="M12 17v5"/>',
  music: '<path d="M9 18V5l11-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="17" cy="16" r="3"/>',
  airplay: '<path d="M5 17H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h16a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2h-1"/><path d="M12 15l5 6H7l5-6z"/>',
  wifi: '<path d="M5 12.6a10.5 10.5 0 0 1 14 0"/><path d="M1.6 9a15.5 15.5 0 0 1 20.8 0"/><path d="M8.5 16.2a5.8 5.8 0 0 1 7 0"/><path d="M12 20h.01"/>',
  sun: '<circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M2 12h2M20 12h2M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4"/>',
  moon: '<path d="M21 12.8A9 9 0 1 1 11.2 3a7 7 0 0 0 9.8 9.8z"/>',
  cloud: '<path d="' + CLOUD + '"/>',
  rain: '<path d="' + CLOUD_TOP + '"/><path d="M8 15v5M12 14v5M16 15v5"/>',
  snow: '<path d="' + CLOUD_TOP + '"/><path d="M8 16h.01M8 20h.01M12 18h.01M12 22h.01M16 16h.01M16 20h.01"/>',
  fog: '<path d="M3 8h18M5 12h14M3 16h18M7 20h10"/>',
  storm: '<path d="M19 16.9A5 5 0 0 0 18 7h-1.3a8 8 0 1 0-11.6 9"/><path d="M13 11l-4 6h6l-4 6"/>',
  'partly-cloudy': '<path d="M12 2v2M4.9 4.9l1.4 1.4M20 12h2M19.1 4.9l-1.4 1.4"/><path d="M15.9 12.7a4 4 0 0 0-5.9-4.2"/><path d="M13 22H7a5 5 0 1 1 4.9-6H13a3 3 0 0 1 0 6z"/>',
  'partly-night': '<path d="M10.2 8.5A6 6 0 0 1 16 4a1 1 0 0 0 6 6 6 6 0 0 1-3 5.2"/><path d="M13 16a3 3 0 1 1 0 6H7a5 5 0 1 1 4.9-6z"/>',
  filter: '<path d="M22 3H2l8 9.5V19l4 2v-8.5L22 3z"/>',
  cpu: '<rect x="5" y="5" width="14" height="14" rx="2"/><rect x="9" y="9" width="6" height="6"/><path d="M9 1v4M15 1v4M9 19v4M15 19v4M1 9h4M1 15h4M19 9h4M19 15h4"/>',
  sparkles: '<path d="M12 3l1.9 5.1L19 10l-5.1 1.9L12 17l-1.9-5.1L5 10l5.1-1.9L12 3z"/><path d="M19 16l.9 2.1L22 19l-2.1.9L19 22l-.9-2.1L16 19l2.1-.9L19 16z"/>',
  refresh: '<path d="M21 12a9 9 0 1 1-2.64-6.36"/><path d="M21 3v6h-6"/>',
  mic: '<path d="M12 2a3 3 0 0 0-3 3v7a3 3 0 0 0 6 0V5a3 3 0 0 0-3-3z"/><path d="M19 10v2a7 7 0 0 1-14 0v-2"/><path d="M12 19v3M8 22h8"/>',
  check: '<path d="M5 13l4 4L19 7"/>',
  x: '<path d="M18 6L6 18M6 6l12 12"/>',
  chevronRight: '<path d="M9 6l6 6-6 6"/>'
};

export function icon(name, size, cls) {
  const s = size || 24;
  return '<svg class="ico' + (cls ? ' ' + cls : '') + '" width="' + s + '" height="' + s + '" viewBox="0 0 24 24" fill="none" ' +
    'stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' + (P[name] || '') + '</svg>';
}

// WMO hava kodu → simge adı
export function wmoIcon(code, isDay) {
  if (code == null) return isDay === false ? 'moon' : 'sun';
  if (code <= 1) return isDay === false ? 'moon' : 'sun';
  if (code === 2) return isDay === false ? 'partly-night' : 'partly-cloudy';
  if (code === 3) return 'cloud';
  if (code === 45 || code === 48) return 'fog';
  if ((code >= 51 && code <= 67) || (code >= 80 && code <= 82)) return 'rain';
  if ((code >= 71 && code <= 77) || code === 85 || code === 86) return 'snow';
  if (code >= 95) return 'storm';
  return 'cloud';
}

// Kod yoksa Türkçe durum metninden tahmin
export function conditionIcon(text, isDay) {
  const t = (text || '').toLocaleLowerCase('tr');
  if (/fırtına|gök gürültü|şimşek/.test(t)) return 'storm';
  if (/kar/.test(t)) return 'snow';
  if (/yağmur|çise|sağanak|yağış/.test(t)) return 'rain';
  if (/sis|pus/.test(t)) return 'fog';
  if (/parçalı|az bulutlu/.test(t)) return isDay === false ? 'partly-night' : 'partly-cloudy';
  if (/bulut|kapalı/.test(t)) return 'cloud';
  return isDay === false ? 'moon' : 'sun';
}
