# Gecelik yedek ve doktorun bildirimleri — tasarım ve plan

> Kağan, 2026-12-22: "1. 2. 4. 5. yi yapalım". Bu belge ilk ikisidir.

## A. Yedek

**Bugün:** düzenli yedek yok. Kurulumlar yalnız bir önceki sürümü saklar, o da aynı diskte.

**Ne:** yeniden üretilemeyen her şey, bugün ~13 MB.

| Bölüm | İçerik |
|---|---|
| `gateway` | sohbet veritabanı, ekler, `/etc/sisyphos` (CA ve sunucu anahtarları, adresler) |
| `panel` | ölçüm veritabanı, servis dosyası (yerel adres ayarları) |
| `router` | `/etc/llama-swap`, istek geçmişi, servis dosyası |
| `phone-key` | Android imza anahtarı |

Modeller, sanal ortamlar ve kod girmez: hepsi yeniden indirilir ya da depodadır.

**Nasıl**
- Her gece 04:30, root, ağsız, yalnız okuyan bir servis; makine kapalıysa açılınca. Hedef ikinci disk: `/mnt/2tb_ssd/sisyphos-backup`, yalnız root okur (içinde özel anahtarlar var).
- Veritabanları SQLite'ın kendi yedek yoluyla kopyalanır; servisler durmaz.
- Yazılan dosya **yeniden okunur**: her parçanın özeti ve her veritabanının bütünlüğü denetlenmeden "alındı" denmez.
- Hedef disk bağlı değilse (aynı diske yazacaksa) ya da yer azsa hata verir.
- Saklanan: son 14 gün, sonra 8 hafta, sonra 12 ay. Doğrulanmış yeni yedek yoksa eskiye dokunulmaz.
- Durum `/var/lib/sisyphos-backup/status.json`; doktor bunu okur: alınamayan, eksik ya da 3 günden eski yedek uyarıdır.

**Geri yükleme:** `sudo sisyphos-backup restore <yedek> <bölüm>` arşivi doğrular, etkin telefonları gösterir, onay ister, servisi durdurur, bugünkü dosyaları `/var/backups/sisyphos-restore/` altına taşır, yedeği koyar, servisi başlatır. Yarıda kalırsa eskisini geri koyar.

**Sınır:** iki disk aynı makinede. Yangın, hırsızlık ya da güç kaynağı arızası ikisini birden götürebilir; makine dışı kopya bu işin dışında.

## B. Doktor haber versin

**Bugün:** telefona giden uyarılar yalnız GPU ısısı, llama-swap, model yükleme ve model diski.

- Gateway saatte bir doktordan rapor alır (1,7 sn). İlk ölçüm açılıştan 3 dakika sonra.
- Yalnız **ciddi** bulgular uyarı olur: bütün `critical` bulgular; `warning` olanlardan çöken ya da sürekli yeniden başlayan servis, dolan disk, disk hatası, bellek yüzünden kapatılan program, ekran kartı hatası, bozuk konteyner, kayan saat, yedek sorunu. Meşgul süreç, kapalı Wi-Fi gibi olanlar yalnız raporda kalır.
- Yeni bulgu 60 sn sonra yeniden ölçülür; ikisinde de varsa bildirilir.
- Aynı şey bir kez bildirilir (mevcut uyarı tablosu). Bulgu kaybolunca kapanır; o yere **bakılamadıysa** açık kalır.
- Gateway'in kendi uyarılarıyla çakışanlar (GPU ısısı, panel, model diski) atlanır.
- Telefonda yeni bir şey gerekmez: bildirim, "Sunucu" ekranı ve "Neden?" bu uyarılarla çalışır.

## Sonuçlar (2026-12-22)

- **2026-12-22 akşamı sunucuya kuruldu.** Testler: gateway 1151, panel 100.
- Testlerin bulduğu gerçek hatalar: bozuk sıkıştırma hatası yakalanmıyordu (bozuk yedek sessiz çökerdi); arşivin son baytları okunmuyordu.
- Router'ın kullanımdaki veritabanı (WAL) salt okunur bir dosya sisteminden kopyalandı: 15.271 kayıt, bütünlük tamam, yanına dosya yazılmadı.
- Kod on yerden bilerek bozuldu; ikisi önce kaçtı, testler sağlamlaştırıldı.
- **Kurulumda çıkan iki hata, ikisi de gerçek yedekle görüldü ve testle düzeltildi:**
  - Panelin veritabanı WAL kipinde ve çoğu zaman kapalı; salt okunur ortamda SQLite onu açamıyordu, ilk yedek alınamadı. Kimsenin açmadığı veritabanı artık dosya olarak, değişmediği denetlenerek kopyalanıyor.
  - SearXNG'nin grubu ana makinede adsız bir numara; geri yükleme isim aradığı için `gateway` bölümü geri konamıyordu.
- **Gerçek yedekten geri yükleme** (geçici klasöre, dört bölüm): 42 dosya canlılarla birebir aynı, sahip ve izinler aynı, üç veritabanı sağlam. Yedek 0,9 MB.
