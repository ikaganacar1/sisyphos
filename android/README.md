# Sisyphos Android

Sisyphos sunucusunun yerel Android uygulaması: sohbet (akışlı yanıt, web araması, fotoğraf ve dosya), modeller, sunucu durumu ve uyarılar. Kotlin ve Jetpack Compose ile yazıldı. Android 13 ve üstünde çalışır (minSdk 33, hedef 36). Yalnız sunucunun yerel modellerini kullanır.

![Sohbetler, sohbet, sunucu ve modeller ekranları, koyu ve açık temada](docs/ekranlar.webp)

Görüntüler örnek veriyle çekildi.

Sunucuya, gateway'in önündeki mTLS ucu üzerinden bağlanır (`:25565`). İstemci anahtarı telefondaki Android Keystore'da üretilir ve telefondan çıkmaz. Uygulama yalnız sunucunun kendi CA'sına güvenir ve yalnız TLS 1.3 konuşur.

## Gereksinimler

- JDK 17 veya üstü.
- Android SDK: platform 36 ve build-tools. `android/local.properties` dosyasında `sdk.dir=/home/ika/Android/Sdk` satırı olmalı. Bu dosya depoya girmez.
- Telefona kurmak için `adb` (SDK'daki `platform-tools`) ve telefonda USB hata ayıklaması.

## Derleme

```bash
cd android
./gradlew testDebugUnitTest assembleDebug
```

Debug APK `app/build/outputs/apk/debug/app-debug.apk` yoluna yazılır. Debug derlemesi emülatör testleri içindir. İçinde eşleştirme QR'ını kamerasız vermeye yarayan `qr` ve yerel veritabanını örnek veriyle dolduran `seed` intent alanları vardır. Arayüze sunucusuz bakmak için:

```bash
adb shell am start -n net.sisyphos.app/.MainActivity --ei seed 1
```

Ek alanlar: `--es open seed-c2` o sohbeti açar, `--es link off` bağlantıyı kopuk gösterir, `--es more 1` iki uyarı ve bir araç onayı ekler, `--ei hour 6` manzaranın saatini seçer. Bunlar `src/debug/` altında durur ve release derlemesinde yoktur.

### Release (telefon için)

Release derlemesi, depo dışındaki bir imza dosyasıyla imzalanır. Gradle bu dosyayı `sisyphosKeystore` özelliğinden okur. Özellik verilmezse varsayılan yol `~/.config/sisyphos-android/keystore.properties` olur:

```properties
storeFile=/home/ika/.config/sisyphos-android/sisyphos-release.jks
storePassword=...
keyAlias=sisyphos
keyPassword=...
```

```bash
./gradlew assembleRelease
```

İmza dosyası yoksa release APK imzasız çıkar ve kurulamaz. Anahtar deposunu yedekleyin. Kaybolursa güncelleme için uygulamayı kaldırıp yeniden kurmanız ve telefonu yeniden eşleştirmeniz gerekir.

## Telefona kurulum

Telefona release derlemesi kurulur. Release APK emülatörde imzalandı, açıldı ve QR kamerası çalıştı. Gerçek bir QR'ın kamerayla okunması ilk kez telefonda denenecek. Okuma olmazsa debug APK aynı akışla kurulabilir; debug derlemesinde R8 küçültmesi yoktur.

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```

Debug ile release farklı anahtarlarla imzalanır. Birinden diğerine geçerken önce `adb uninstall net.sisyphos.app` gerekir. Bu, eşleştirmeyi de siler.

## Eşleştirme

1. Telefon ev Wi-Fi'sine bağlı olsun. Eşleştirme penceresi yalnız ev ağından açılır.
2. Sunucuda bir cihaz adıyla eşleştirmeyi başlatın:

   ```bash
   sudo sisyphos-pair add --name telefon
   ```

   Terminal bir QR gösterir. Pencere 120 saniye açık kalır.
3. Uygulama ilk açılışta kamerayı ister ve QR'ı arar. QR'ı okutun.
4. Uygulama anahtarı üretir ve **anahtar özetini** gösterir. Terminal de aynı özeti sorar:

   ```
   telefon · anahtar özeti a1b2:c3d4:e5f6:0718 · onaylıyor musun? [e/H]
   ```

   Özetler aynıysa terminalde `evet` yazın. Farklıysa `hayır` yazın; cihaz eklenmez.
5. Uygulama "Eşleştirildi" ekranını gösterir. Sertifika telefonda saklanır.

## Arka planda bağlı kalmak

Ayarlar → Bağlantı → **Sürekli bağlı**:

- **Açık:** uygulama kapalıyken de bağlantı sürer. "Sisyphos bağlı" bildirimi kalıcı görünür. Sunucu uyarıları ve "Yanıt hazır" bildirimleri gelir.
- **Kapalı:** bağlantı yalnız uygulama ön plandayken açıktır. Uygulama kapalıyken bildirim gelmez. Uygulama açılınca kaçırılan olaylar sunucudan yeniden oynatılır.

Sürekli bağlıyken **Pil optimizasyonu → Muaf tut** önerilir; yoksa Android bağlantıyı uykuda kesebilir. Android 17'de LAN üzerinden bağlanmak için **Yerel ağ erişimi** izni gerekir. Bu izin olmadan uygulama genel uca bağlanır.

## Cihazı iptal etmek

```bash
sudo sisyphos-pair revoke telefon
```

Açık bağlantı en geç 30 saniyede kapanır ve uygulama "Cihaz iptal edildi" ekranını gösterir. **Yeniden eşleştir** anahtarı, sertifikayı ve yerel önbelleği siler, sonra eşleştirme ekranına döner. İptal edilen cihazın adı tekrar kullanılabilir.

## Yapı

| Paket | İçerik |
|---|---|
| `net/tls` | Keystore anahtarı, CSR, sertifika zinciri, sabitlenmiş TLS istemcisi |
| `net/api` | `/api/v1` uçları için ince OkHttp istemcisi ve DTO'lar |
| `net/events` | WebSocket olay istemcisi: `hello`, `last_seq` ile tekrar oynatma, kapanış kodları, geri çekilme |
| `data` | Room önbelleği, olayların veritabanına işlenmesi, delta birleştirme, depolar |
| `service` | Ön plan servisi ve bildirimler |
| `ui` | Compose ekranları: sohbetler, sohbet, modeller, sunucu (yük, sağlık raporu), ayarlar, eşleştirme |

Sohbet geçmişinin aslı sunucudadır. Telefondaki Room veritabanı yalnız önbellektir.

## Arayüz

Yönün adı "Yokuş"; kuralları `docs/superpowers/specs/2026-12-22-mobile-ui-yokus-design.md` içindedir. Kısaca:

- Taş (`ui/stone/`) uygulamanın tek imzasıdır: seçili sekmenin altında yuvarlanır, beklerken yokuşu tırmanır, sunucu yükünün çizildiği dağda "şimdi"nin üstünde durur. Tepedeki manzaranın ışığı saate göre değişir.
- Üç rengin üç anlamı vardır: yeşil hazır ya da seçili, sarı sürüyor ya da dikkat, kırmızı hata.
- Tema Ayarlar → Görünüm'den seçilir: sistem, açık, koyu. Android'in "animasyonları kaldır" ayarına uyulur.
- Yazı tipleri SIL Open Font License ile dağıtılır: Proza Libre, Schibsted Grotesk, JetBrains Mono. Lisans metinleri `android/docs/licenses/` altındadır.

Tasarım ve kararlar: `docs/superpowers/specs/2026-12-21-sisyphos-mobile-v1-design.md` (§10) ve `docs/superpowers/plans/2026-12-22-p3-android-v1.md`.
