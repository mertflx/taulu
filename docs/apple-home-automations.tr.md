<p align="right"><a href="apple-home-automations.md">English</a> · <b>Türkçe</b></p>

# Apple Home otomasyonları

Işık ve priz değişikliklerini, HomePod'un sıcaklık ve nem değerlerini Taulu'ya bildirmek için Ev uygulamasında otomasyon kurulur. Otomasyonları ev merkezi (HomePod veya Apple TV) çalıştırır; telefonun açık olması gerekmez.

## Başlamadan önce

- `TV_ADRESI`: TV kutusunun yerel ağdaki sabit IP adresi. Yönlendiriciden sabitle.
- `ANAHTAR`: Uygulamanın ilk açılışta rastgele ürettiği `pushKey` değeri. TV'deki Ayarlar ekranında görünür.
- Test: `http://TV_ADRESI:8787/api/home/ping?k=ANAHTAR` adresi `{"ok":true}` döndürmelidir.

> Anahtarı ve gerçek adresleri depoya ekleme. 8787 numaralı portu internete açma; sunucu yalnızca ev ağı için tasarlandı.

## Işık ve priz

1. Ev uygulaması → **Otomasyon** → **+** → **Bir Aksesuar Kontrol Edildiğinde**.
2. Aksesuarı seç, **Açılır** veya **Kapanır** seçeneğini işaretle.
3. En altta **Kestirmeye Dönüştür** → **URL İçeriğini Al** eylemini ekle ve adresi yapıştır.

| Aksesuar | Tetik | URL |
|---|---|---|
| Masa | Açılır | `http://TV_ADRESI:8787/api/home/device?k=ANAHTAR&id=masa&name=Masa&room=Salon&type=light&on=1` |
| Masa | Kapanır | `http://TV_ADRESI:8787/api/home/device?k=ANAHTAR&id=masa&name=Masa&room=Salon&type=light&on=0` |
| Lambader | Açılır | `http://TV_ADRESI:8787/api/home/device?k=ANAHTAR&id=lambader&name=Lambader&room=Salon&type=light&on=1` |
| Lambader | Kapanır | `http://TV_ADRESI:8787/api/home/device?k=ANAHTAR&id=lambader&name=Lambader&room=Salon&type=light&on=0` |
| Priz | Açılır | `http://TV_ADRESI:8787/api/home/device?k=ANAHTAR&id=priz&name=Priz&room=Salon&type=outlet&on=1` |
| Priz | Kapanır | `http://TV_ADRESI:8787/api/home/device?k=ANAHTAR&id=priz&name=Priz&room=Salon&type=outlet&on=0` |

Işıkların `id` değerlerini değiştirme, salon sahnesi bunları arar: `salon` (tavan), `lambader` ve `masa`. `name` serbesttir.

Addaki Türkçe karakterler URL içinde kodlanmalıdır: `ı` → `%C4%B1`, boşluk → `%20`. Işıklar için isteğe bağlı `brightness=80` eklenebilir.

## Sıcaklık ve nem

Tetikleyici olarak **Günün Belirli Bir Saatinde** kullan; gün içinde birkaç saat seçmek yeterlidir. Kestirme üç eylemden oluşur:

1. **Ev'in Durumunu Al** → HomePod sıcaklığı.
2. **Ev'in Durumunu Al** → HomePod nemi.
3. **URL İçeriğini Al** → `http://TV_ADRESI:8787/api/home/indoor?k=ANAHTAR&temp=[1. sonuç]&humidity=[2. sonuç]`

Sayılar `24,0` gibi virgüllü gelebilir.

## Evden çıkış ve dönüş (deneysel)

`/api/home/presence?k=ANAHTAR&state=away|home` uç noktası TV'yi beklemeye alıp dönüşte uyandırmayı dener. Erişilebilirlik hizmeti kapalıyken 503 döner. Bazı Android 9 kutuları uykuda ağdan istek almaz; kullanmadan önce kendi cihazında dene.

## Kontrol

- Işığı aç veya kapat: TV'de kısa bir bildirim görünür.
- Gelen son 50 istek: `http://TV_ADRESI:8787/api/home/log?k=ANAHTAR`
