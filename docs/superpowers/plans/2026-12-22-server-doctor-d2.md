# D2: panelde "Sağlık" sayfası — uygulama planı

**Amaç:** `sisyphos-doctor` raporunu panelde göstermek. Tasarım: `docs/superpowers/specs/2026-12-22-server-doctor-design.md` §6.3, §7.

**Yapı:** Tarayıcı → `POST /api/health-report` (panel) → doktorun unix soketi, `{"op": "report"}` → rapor. Panel yeni bir şey ölçmez ve yorumlamaz.

## Sınırlar

- Panel girişsiz kalır. Doktora yalnız `report` sorulur; araç çağırmanın ve soru sormanın panelden yolu yoktur. Raporda günlük metni yoktur (K4).
- Ölçüm sayfa açılınca ve "Yenile" ile yapılır. Arka planda yoklama yoktur.
- "Bakamadım" hiçbir zaman "sorun yok" gibi görünmez (K5): bakılamayan yer varsa başlık bunu söyler.
- Doktor yoksa ya da cevap vermiyorsa panelin geri kalanı aynen çalışır.
- 11435 API'si ve AURA'nın istekleri değişmez.

## İşler

1. **`admin/health.py`** — sokete soran küçük istemci. Panelin sanal ortamı gateway paketini içermez, bu yüzden ayrı yazılır.
   - Eşzamansızdır: doktor ölçerken panele de sorar (`/api/status`, `/api/overview`); paneli bekletmek kilitlenme demektir.
   - Aynı anda gelen istekler tek ölçümü paylaşır. Biri vazgeçince diğerlerinin ölçümü düşmez.
   - Süre 35 sn, cevap en çok 1 MiB. Her hata Türkçe tek cümledir ve 503 döner.
   - Bakılamayan yerlerin Türkçe adları burada durur; bir test bunları doktorun kendi listesiyle karşılaştırır.
2. **`POST /api/health-report`** (`admin/app.py`) — ölçüm bir işlemdir, panelin işlem koruması (`mutation`) uygulanır: başka bir site ölçüm başlatamaz. Tarayıcı düz HTTP adreslere `Sec-Fetch-Site` göndermediği için `GET` bunu engelleyemezdi. Her ölçüm erişim günlüğünde bir satır bırakır.
3. **Erişim** — `llama-swap-admin.service` içine `SupplementaryGroups=sisyphos-doctor`. Grup yoksa systemd paneli hiç başlatmaz; bu yüzden `install.sh` ve `install-panel.sh` grubu önce açar, `install-gateway.sh` hazır grupla da kullanıcı oluşturur. Kurulum sırası önemsiz olur.
4. **Sayfa** (`index.html`, `health.js`, `style.css`) — durum cümlesi, bulgular (seviye, başlık, kanıt, öneri), bakılamayanlar, ölçümler (açık kalma, işlemci, bellek, diskler). Yenilerken eski rapor ekranda kalır. Metin yalnız `textContent` ile yazılır.
5. **Testler** — sahte doktor soketiyle: rapor, paylaşılan ölçüm, vazgeçen istemci, soketin olmaması, izin, yarım ve bozuk cevap, süre, başka site, günlüğe yazılmama; kurulumda grup. Sayfa Chromium'da koyu, açık ve dar ekranda denenir.
6. **Belgeler** — README, spec durumu, bu planın sonuçları. Sunucuya kurulum ayrıca Kağan'ın onayıyla.

## Sonuçlar (2026-12-22)

- Yazıldı ve gerçek doktorla, panelin geçici bir kopyasında denendi. **2026-12-22 20:25'te sunucuya kuruldu** (`86a5e70`, panel ve gateway).
- Chromium'da denenen durumlar: sorun yok, yalnız bilgi, uyarı, kritik, bakılamayan yer, ilk ölçümün düşmesi, sonraki ölçümün düşmesi (eski rapor zamanıyla kalır), yavaş doktor, çift tıklama ve sayfadan çıkıp dönme (tek ölçüm), sayfa açık beklerken ölçüm olmaması, bulgu metnindeki HTML'in çalışmaması. Koyu, açık ve 390 px ekran.
- Kod yedi ayrı yerden bilerek bozuldu, testler yedisini de yakaladı.
- Yan düzeltmeler: doktorun cümlelerinde ondalıklar virgüllü (`rules.py`, gateway sürümüyle gelir); dar ekranda dokuz menü öğesi 5 + 4 dizilir.
- Kurulu halde doğrulandı: panel kendi kullanıcısıyla sokete erişiyor (rapor 1,7 sn), sayfa gerçek adresten açılıyor, başka siteden ve başlıksız istek 403 alıyor, adres ayarları korundu, `check-doctor.sh` 11/11.
