<p align="right"><a href="README.md">English</a> · <b>Türkçe</b></p>

<h1 align="center">Taulu</h1>

<p align="center">Televizyonu ev paneline, şarkı sözü ekranına ve dijital tabloya dönüştüren Android TV uygulaması.</p>

<p align="center">Android TV · Java · WebView · Node.js (geliştirme)</p>

<p align="center">
  <img src="docs/screenshots/ev.webp" alt="Taulu ev ekranı" width="100%">
</p>

<p align="center"><em>Görüntülerdeki bütün değerler örnek veridir.</em></p>

*Taulu* Fincede "tablo, resim" demektir.

## Neler gösterir?

- **Ev:** saat, hava durumu, ev içi sıcaklık ve nem, ışıklara göre değişen 3B salon görünümü.
- **Müzik:** çalan şarkı ve eş zamanlı sözler; Spotify ve HomePod/AirPlay kaynakları.
- **Tablo:** kullanılmadığında klasik tablolardan slayt gösterisi.
- **Bilgisayar:** Windows ajanından gelen işlemci, bellek ve ekran kartı durumu.
- **Kullanım:** Claude ve Codex kullanım sınırları.

| ![Müzik ve şarkı sözleri](docs/screenshots/muzik.webp) | ![Tablo modu](docs/screenshots/tablo.webp) |
| :---: | :---: |
| **Müzik ve şarkı sözleri** | **Tablo modu** |

## Nasıl çalışır?

Ürünün tamamı TV kutusundaki Android uygulamasında çalışır; bilgisayar yalnızca geliştirme ve yükleme için gerekir. Uygulama içindeki küçük HTTP sunucusu arayüzü sunar, Apple Home otomasyonlarından gelen bildirimleri ve kaynakları birleştirir.

```text
android/      TV uygulaması ve gömülü sunucu
ui/           Panel arayüzü (HTML, CSS, JavaScript)
server/       Arayüz geliştirmek için örnek veri sunucusu
pc-agent/     Bilgisayar durumunu gönderen Windows ajanı (.NET)
tools/        ADB ve kurulum yardımcıları
models/       3B salon modeli (glTF)
docs/         Mimari ve otomasyon belgeleri
```

## Arayüzü bilgisayarda açma

Bağımlılık kurmak gerekmez:

```bash
npm start
```

`http://localhost:8787` adresini aç. `1`–`4` tuşları Ev, Müzik, Tablo ve Ayarlar ekranları arasında geçer. `SPOTIFY_CLIENT_ID` tanımlı değilse örnek müzik verisi kullanılır.

Geliştirme sunucusu yalnızca bu bilgisayardan erişilebilir. Ağdaki başka cihazlardan açmak için `.env` dosyasında `HOST=0.0.0.0` yap ve açılışta yazdırılan `?k=` adresini kullan. Anahtarın yeniden başlatmalarda değişmemesi için `TAULU_KEY` tanımla.

## Android derlemesi

JDK 17 ve Android SDK gerekir. Spotify için kendi istemci kimliğini kök dizindeki `.env` dosyasına yaz (örnek: `.env.example`).

```bash
cd android
./gradlew assembleDebug
```

En düşük Android sürümü 7.0'dır (API 24).

## Gizlilik ve güvenlik

- Depoda anahtar, oturum bilgisi veya gerçek cihaz adresi yoktur. Belgelerdeki IP adresleri örnektir.
- `.env`, `data/` ve `pc-agent/config.json` Git'e eklenmez; kendi değerlerini buralarda tut.
- Anahtar ilk açılışta cihazda rastgele üretilir (32 onaltılık karakter; mevcut kurulumlar kendi anahtarını korur). TV'de Ayarlar ekranında görünür.
- Başka cihazlardan veri okumak veya ayar değiştirmek için bu anahtar gerekir. Arayüzü tarayıcıda `http://TV_ADRESI:8787/?k=ANAHTAR` adresiyle aç; tarayıcı sonrasında anahtarı çerezde saklar.
- Sunucu şifresiz HTTP kullanır ve yalnızca ev ağı içindir. Portu internete açma.

## Belgeler

- [Android arka ucu ve uç noktalar](docs/android-backend.tr.md)
- [Apple Home otomasyonları](docs/apple-home-automations.tr.md)
- [Müzik veri sözleşmesi](docs/music-contract.tr.md)

## Teşekkür

HomePod bağlantısı [pyatv](https://github.com/postlund/pyatv) projesinden uyarlanmıştır. Üçüncü taraf lisansları [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) dosyasındadır. Apple, Spotify, Xiaomi, Anthropic ve OpenAI ile resmî bir bağı yoktur.

## Lisans

[MIT](LICENSE). Üçüncü taraf parçalar kendi lisanslarını korur, bkz. [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
