// Sahte veri kaynağı. Arayüz: { start(onUpdate), stop() }
// onUpdate(patch) -> state'e kısmi yama uygular.

const LYRICS = [
  { t: 0, line: '♪' },
  { t: 4000, line: 'Akşam çöker şehrin üstüne' },
  { t: 9000, line: 'Işıklar yanar tek tek' },
  { t: 14000, line: 'Sessizlik dolar odayı' },
  { t: 19000, line: 'Sen yine de yanımdasın' },
  { t: 24000, line: 'Zaman yavaşça akar' },
  { t: 29000, line: 'Bir şarkı kalır geriye' },
  { t: 34000, line: 'Yıldızlar sayılır camdan' },
  { t: 39000, line: 'Gece hiç bitmesin' },
  { t: 44000, line: 'Bu an sonsuza dek sürsün' },
  { t: 50000, line: 'Ve sabah bizi bulsun' }
];

const TRACKS = [
  { title: 'Gece Yarısı', artist: 'Mock Sanatçı', album: 'Deneme Albümü', durationMs: 56000 },
  { title: 'Sahil Yolu', artist: 'Örnek Grup', album: 'Yaz Notları', durationMs: 56000 }
];

export function createMockSource(opts) {
  const withMusic = !opts || opts.music !== false;
  let timers = [];
  let onUpdate = function () {};
  let t = 0;
  let trackIdx = 0;
  let playing = false;
  let progress = 0;

  const devices = [
    { id: 'salon-isik', name: 'Salon Işık', room: 'Salon', on: true },
    { id: 'mutfak-isik', name: 'Mutfak Işık', room: 'Mutfak', on: false },
    { id: 'klima', name: 'Klima', room: 'Salon', on: true },
    { id: 'perde', name: 'Perde', room: 'Yatak Odası', on: false },
    { id: 'priz', name: 'TV Prizi', room: 'Salon', on: true },
    { id: 'kamera', name: 'Kapı Kamerası', room: 'Giriş', on: true }
  ];

  function music() {
    const tr = TRACKS[trackIdx];
    return {
      source: 'mock',
      trackId: 'mock-' + trackIdx,
      isPlaying: playing,
      title: tr.title,
      artist: tr.artist,
      album: tr.album,
      coverUrl: null,
      progressMs: Math.round(progress),
      sampledAt: Date.now(),
      durationMs: tr.durationMs,
      device: null,
      videoId: null,
      lyrics: { synced: true, lines: LYRICS, source: 'mock' },
      lyricsStatus: 'ok'
    };
  }

  return {
    name: 'mock',
    start(cb) {
      onUpdate = cb;
      onUpdate({
        indoor: { temp: 22.5, humidity: 45 },
        weather: { temp: 14, condition: 'Parçalı bulutlu' },
        devices: devices.slice(),
        pc: {
          online: true,
          host: 'OYUN-PC',
          cpu: { percent: 26, temp: 54, name: 'Örnek CPU' },
          memory: { percent: 51, usedGb: 16.3, totalGb: 32.0 },
          gpu: { percent: 18, temp: 41, vramUsedGb: 2.3, vramTotalGb: 8.0, name: 'Örnek GPU' }
        },
        usage: {
          claude: {
            configured: true, ok: true, source: 'direct', plan: 'pro',
            fiveHour: { percent: 34, resetsAt: Date.now() + 2.4 * 3600 * 1000 },
            sevenDay: { percent: 18, resetsAt: Date.now() + 4.2 * 86400 * 1000 },
            updatedAt: Date.now()
          },
          codex: {
            configured: true, ok: true, source: 'direct', plan: 'plus',
            fiveHour: { percent: 63, resetsAt: Date.now() + 2.1 * 3600 * 1000 },
            sevenDay: { percent: 30, resetsAt: Date.now() + 5.0 * 86400 * 1000 },
            updatedAt: Date.now()
          }
        }
      });
      if (withMusic) onUpdate({ music: music() });

      // İç mekan değerleri yavaşça kayar
      timers.push(setInterval(function () {
        t += 1;
        onUpdate({
          indoor: {
            temp: Math.round((22.5 + Math.sin(t / 40) * 0.8) * 10) / 10,
            humidity: Math.round(45 + Math.sin(t / 55) * 4)
          }
        });
      }, 5000));

      // Hava durumu
      const conds = ['Güneşli', 'Parçalı bulutlu', 'Bulutlu', 'Hafif yağmur'];
      timers.push(setInterval(function () {
        const c = conds[Math.floor(Math.random() * conds.length)];
        onUpdate({ weather: { temp: 12 + Math.round(Math.random() * 6), condition: c } });
      }, 60000));

      // Müzik ilerlemesi (5 sn'de bir; arayüz aradaki konumu kendisi hesaplar)
      if (withMusic) timers.push(setInterval(function () {
        if (!playing) return;
        progress += 5000;
        if (progress >= TRACKS[trackIdx].durationMs) {
          progress = 0;
          trackIdx = (trackIdx + 1) % TRACKS.length;
        }
        onUpdate({ music: music() });
      }, 5000));

      // ~90 sn'de bir çalıyor/durdu geçişi
      if (withMusic) timers.push(setInterval(function () {
        playing = !playing;
        if (playing) progress = 0;
        onUpdate({ music: music() });
      }, 90000));
    },
    stop() {
      timers.forEach(clearInterval);
      timers = [];
    }
  };
}
