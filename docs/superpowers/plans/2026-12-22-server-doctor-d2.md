# D2: panelde "Sağlık" sayfası — uygulama planı

**Amaç:** `sisyphos-doctor` raporunu panelde göstermek. Tasarım: `docs/superpowers/specs/2026-12-22-server-doctor-design.md` §6.3, §7.

**Yapı:** Tarayıcı → `GET /api/health-report` (panel) → doktorun unix soketi, `{"op": "report"}` → rapor. Panel yeni bir şey ölçmez ve yorumlamaz.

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
2. **`GET /api/health-report`** (`admin/app.py`) — başka siteden açılan istek ölçüm başlatamaz (403).
3. **Erişim** — `llama-swap-admin.service` içine `SupplementaryGroups=sisyphos-doctor`. Grup yoksa systemd paneli hiç başlatmaz; bu yüzden `install.sh` ve `install-panel.sh` grubu önce açar, `install-gateway.sh` hazır grupla da kullanıcı oluşturur. Kurulum sırası önemsiz olur.
4. **Sayfa** (`index.html`, `health.js`, `style.css`) — durum cümlesi, bulgular (seviye, başlık, kanıt, öneri), bakılamayanlar, ölçümler (açık kalma, işlemci, bellek, diskler). Yenilerken eski rapor ekranda kalır. Metin yalnız `textContent` ile yazılır.
5. **Testler** — sahte doktor soketiyle: rapor, paylaşılan ölçüm, vazgeçen istemci, soketin olmaması, izin, yarım ve bozuk cevap, süre, başka site, günlüğe yazılmama; kurulumda grup. Sayfa Chromium'da koyu, açık ve dar ekranda denenir.
6. **Belgeler** — README, spec durumu, bu planın sonuçları. Sunucuya kurulum ayrıca Kağan'ın onayıyla.
