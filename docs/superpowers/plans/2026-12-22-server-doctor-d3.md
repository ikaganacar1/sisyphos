# D3: doktor telefonda — uygulama planı

**Amaç:** Sohbette "Sunucu" düğmesi açıkken yerel model, sunucunun ölçülmüş raporuyla ve doktorun üç salt okunur aracıyla cevap verir. Uyarılarda "Neden?" bu soruyu hazırlar. Model yokken rapor "Sunucu" ekranında durur. Tasarım: `docs/superpowers/specs/2026-12-22-server-doctor-design.md` §6–§8.

**Yapı:** telefon → `server: true` → gateway raporu alır (model yüklenmeden önce) → `run.health` ile telefona gönderir → raporu isteme koyar → model araç çağırırsa gateway doktora sorar → cevap.

## Sınırlar

- `/api/v1` yalnız geriye uyumlu büyür. `server` göndermeyen bir isteğin modele giden baytları, parmak izi ve olayları bugünküyle aynıdır (altın dosyalar bunu tutar).
- 11435 API'si, panel ve AURA'nın istekleri değişmez.
- Sunucu aracı onay istemez, `tool_proposals`'a yazılmaz ve model kapısını bırakmaz. Bütçe telefon araçlarıyla ortaktır (5 tur, 5 çağrı).
- Ham araç sonuçları saklanmaz ve telefona gitmez.
- Doktor yoksa cevap doktorsuz verilir ve bu **kalıcı olarak** görünür; "sorun yok" gibi durmaz (K5).

## Tasarımdan farklar

1. **`findings` + `checks` yerine tek alan: `health`.** `{at, findings, unknown: [{name, reason}], checks: [string], error}` ya da `null`. Bakılamayan yerler ve doktorun olmaması da cevapla saklanmalı; ayrı iki alan bunu taşımıyordu.
2. **Yeni olay `run.health`.** Bulgular cevaptan önce görünsün diye rapor alınınca, sonra her araçta yeniden gönderilir (`run.sources` gibi). Eski uygulama tanımadığı olayı atlar.
3. **Kirlenme ve gizlilik raporla başlar, ilk araçla değil.** Rapordaki servis, süreç ve konteyner adlarını makinedeki başka programlar seçebilir. `server: true` olan ve raporu alınan her run `tainted` ve `sensitive_origin` olur: aynı mesajda telefon aracı istenirse onay sorulur, cevap web aramasına girmez.
4. **Kod bloğundaki kopyala düğmesi bu cevaplarda çıkmaz.** Model günlük satırlarından etkilenmiş bir komut yazabilir; tek dokunuşla kopyalanan yalnız doktorun kendi önerisidir.

## İşler: gateway

1. **`doctor/client.py`:** eşzamansız `ask()`; iptal edilince bağlantıyı bırakır. Terminal komutunun eşzamanlı yolu aynı kalır.
2. **`doctor/ask.py`:** kurallar girişten ayrılır, sohbet aynı kuralları kullanır. Terminal komutunun istemi değişmez.
3. **`store.py`, şema 3:** `runs.server`, `messages.health`. Silinen sohbetin temizliği `health`'i de siler.
4. **`tools.py` / `toolrun.py`:** `ToolSpec.where` (`phone` · `server`). Telefon sunucu aracı sunamaz, sunucu aracı da öneri olamaz. Argümanları doktor denetler.
5. **`serverrun.py`:** rapor, `health` görünümü, Türkçe konu adları, bir aracın çalıştırılması.
6. **`runs.py`:** `server` bayrağı, rapor kapıdan önce, sunucu turları kapının içinde. Karışık turda (telefon ve sunucu aracı birlikte) kapı bugünkü gibi bırakılır.
7. **`GET /api/v1/server/health`:** rapor, modelsiz. Doktor yoksa 503 `server_doctor_unavailable`.
8. **Birim dosyası:** `SupplementaryGroups=sisyphos-doctor`.
9. **Canlı deneme:** worktree'den geçici gateway, gerçek doktor, `muse-fast` ve `qwen3.8-27b`.

## İşler: Android

1. Sözleşme: `server`, `health`, `run.health`, `/server/health`; Room göçü.
2. Sohbet: "Sunucu" düğmesi, boş sohbette kısayol, cevabın üstünde bulgular, altında "Baktıkları" ve sabit uyarı. "Yeniden dene" bayrağı taşır.
3. "Sunucu" ekranı: Sağlık bölümü (açılınca ve düğmeyle ölçer), uyarılarda ve bulgularda "Neden?".
4. "Neden?" yeni sohbeti hazır soru ve açık düğmeyle açar; göndermek kullanıcıda kalır. Yanlış dokunuş model yüklemesin, soru değiştirilebilsin.
5. Örnek veri, testler, emülatörde koyu/açık/büyük yazı.

## Sonuçlar (2026-12-22)

- **2026-12-22 21:20'de sunucuya kuruldu** (`b8cfe44`, veritabanı şema 3). Testler: gateway 1103, panel 100, Android 598. Gateway dokuz ayrı yerden bilerek bozuldu, testler dokuzunu da yakaladı. Lint hatasız.
- **Gerçek modellerle** (dal kodu, gerçek doktor, geçici veritabanı):

| Soru | Model | Süre | Baktığı | Cevap |
|---|---|---|---|---|
| Wi-Fi neden çalışmıyor? | muse-fast | 84 sn (yükleme dahil) | ağ | doğru: kart kapalı, sürücü 73 hata, internet kablodan |
| Bilgisayar neden kasıyor? | muse-fast | 21 sn | işlemci | doğru: `kwin_x11`, `plasmashell` |
| 24 saatte yükleme hatası oldu mu? | muse-fast | 11 sn | modeller | doğru: 01:08'deki `muse-fast` hatası |
| `ath12k_pci` bilinen bir sorun mu? (web ile) | muse-fast | 29 sn | ağ | web kaynağı ile kendi kaydını ayırdı |
| Wi-Fi neden çalışmıyor? | qwen3.8-27b | 130 sn (yükleme dahil) | ağ, günlük | doğru |
| Ekran kartlarında sorun var mı? | qwen3.8-27b | 24 sn | ekran kartı | kendi yükünü sorun saymadı |
| Disk doluyor mu? (doktor kapalı) | muse-fast | 5 sn | — | "bilmiyorum" dedi |

- **Emülatörde** örnek veriyle: koyu, açık, dar (320 dp) ve %200 yazı.
- **Yan düzeltme:** cevaplarda paragraf araları açıldı.
- **Kurulu halde uçtan uca:** emülatör gerçek sunucuya eşleştirildi, Sunucu ekranındaki "Neden?" ile Wi-Fi soruldu. Gateway kendi kullanıcısıyla doktora ulaştı, rapor cevaptan önce geldi, model yüklendi, ağa ve günlüğe baktı, doğru cevap verdi (yükleme dahil 65 sn). Onay kaydı oluşmadı, cevap `tainted` ve `sensitive_origin` işaretli. Sohbet silindi, cihaz iptal edildi.
- **Bu denemede bulunan:** yük grafiğinin sol ucu, veri azken "3 dk önce" diyordu; sabit zaman (6 dk) yazıyor.
- **Kalan:** gerçek telefonda deneme.
