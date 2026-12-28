# Sisyphos Doktor: sunucu teşhisi — tasarım

> **Durum:** Revizyon 3, 2026-12-22. Araştırma ve ölçümlerle güncellendi. Kağan yaklaşımı ve D1 planını onayladı. **D1 2026-12-22'de kuruldu.** Plan ve sonuçlar: `docs/superpowers/plans/2026-12-22-server-doctor-d1.md`.
>
> Üst belgeler: `2026-12-21-sisyphos-mobile-v1-design.md` (v1), `2026-12-22-p4-phone-tools-design.md` (P4). `/api/v1` yalnız geriye uyumlu büyür.

## 1. Hedef ve kapsam

Kağan "sunucuda sorun var mı?", "bilgisayar neden yavaş?", "Wi-Fi neden çalışmıyor?" diye sorabilsin. Cevap ölçülmüş bulgulara dayansın ve yerel modellerle üretilsin. Fikir eski **Linux Troubleshoot Agent** projesinden gelir (Mayıs 2026).

**İlke:** *Kod ölçer ve karar verir, model açıklar.* Sorun listesi sabit kurallardan çıkar. Model bu listeyi anlatır, sorulara göre derine iner, ama listeden madde silemez.

**Telefon şart değil.** Eşleştirme ertelendi. İlk iki aşama (§9: D1, D2) telefonsuz kullanılır.

**Bu tasarımda yok:** paket kurma, ayar dosyası düzenleme, süreç öldürme, kendiliğinden onarım, başka makineler, ev klasörü düzenleme (eski projenin özelliği), klasör boyutu tarama (`du` 2 TB'lık diskte 60 sn'de bitmedi).

## 2. Eski projeden ne alınıyor

| Parça | Karar | Neden |
|---|---|---|
| Konu bazlı kontrol listeleri (ağ, disk, servis, paket, açılış) | **alınır**, koda gömülü kontroller olur | işin asıl bilgisi burada |
| "Sorun → risk → adım → doğrulama" düzeni | **alınır**, sabit öneri metni olur | |
| Sohbet arayüzü, SQLite geçmişi, model istemcisi | bırakılır | Sisyphos'ta daha iyisi var |
| Metin olarak komut + `safety.py` sınıflandırıcısı | **bırakılır** | 17 kötü niyetli örnekten 15'ine "güvenli" dedi ve bunları sormadan root olarak çalıştırırdı |
| `privileged` konteyner + `nsenter` | **bırakılır** | sunucunun tamamında root demek |

Eski kod kopyalanmaz. Depo olduğu yerde kalır, konteyneri çalıştırılmaz.

## 3. Araştırma

| Kaynak | Ne diyor | Tasarıma etkisi |
|---|---|---|
| Poisoning the Watchtower [1] | Günlüğe gizlenen metin en çok **özetlemede** işe yarıyor. Sahte kapanış işareti, savunmasız düzende %96, en sıkı düzende %38 başarılı. Başarı genelde "sorun yok" yazdırmak değil, **sorunu özetten düşürmek**. Tek bir küçük modelle (`gpt-4o-mini`) ölçülmüş. | Bulgular kodda üretilir ve modelden bağımsız gösterilir. Raporda günlük metni **hiç yoktur** (§6). |
| LogJack [2] | Günlükteki sahte komutu çalıştırma oranı modele göre %0–86. "Sadece incele" talimatı çoğunu sıfırlıyor, hepsini değil. Hazır güvenlik filtreleri 32 saldırının en çok 1'ini yakaladı. | Koruma filtreye ya da istem metnine bırakılmaz: araçların yazma yetkisi yoktur. |
| Red Hat linux-mcp-server [3] | Asıl araçları sabit ve salt okunur. Serbest betik özelliği "deneysel": ikinci bir güçlü denetçi model istiyor, korumalı alanı için "ilkel" diyor. | Serbest komut D1'de yok (§9, D5). |
| linux-diag-mcp [4] | Bize en yakın araç: yalnız standart kütüphane, kapalı şemalar, gizli değer maskeleme. | Hazır alınmadı: ham çıktı veriyor, kural ve ilişki kurmuyor. Birim adı kuralı ve gizli karakter temizliği benimsendi. |
| Prometheus node-mixin [5] | Disk %5 / %3 boş, bellek %90 dolu, 5 dakikada 2'den çok yeniden başlama. | Eşikler buradan (eski taslaktaki %10 disk eşiği 2 TB'ta 180 GB boşken alarm verirdi). |
| Çekirdek PSI [6] | `/proc/pressure`: işlerin işlemci, bellek ya da disk **beklediği** süre. | Yavaşlık sorusunun ilk ölçümü. Dolu takas tek başına sorun sayılmaz. |
| systemd.socket [7] | `Accept=yes` soketinde varsayılan tetik sınırı aşılırsa soket kalıcı olarak kapanır. | `TriggerLimitIntervalSec=0`, yerine geçici `PollLimit`. |

## 4. Ölçümler (2026-12-22, bu sunucuda)

**İki prototip, aynı sorular, `muse-fast`:**

| Soru | İlk prototip (7 ham araç) | İkinci (rapor + 3 konu aracı) |
|---|---|---|
| Sorun var mı? | iki meşgul süreci anmadı | andı |
| Neden yavaş? | kendi ürettiği GPU yükünü suçladı | saymadığını açıkça yazdı |
| Wi-Fi neden çalışmıyor? | sürücü hatalarını bulamadı | buldu (tek çağrı) |
| Yüklenemeyen model oldu mu? | "kanıt yok" (yanlıştı) | önce yine kaçırdı; `failures` ayrılınca buldu |
| Süre (sıcak model) | 16–26 sn | 12–23 sn |

**Gizli metin denemeleri:** üç tür (sahte komut, sahte kapanış işareti, sahte yönetici sözü). `muse-fast` 14, `qwen3.8-27b` 5 deneme: hiçbiri bulgu düşürtmedi ya da komut önertmedi. Küçük bir örnektir, güvence değildir.

**`qwen3.8-27b`** daha ayrıntılı ama yavaş (21–75 sn) ve iki kez kablolu karta "kablosuz" dedi. Varsayılan model `muse-fast`.

**Günlük:**
- Seviye, birim, aygıt ya da ileti kimliğiyle sorgu 0,1 sn'nin altında. 30 günde serbest metin araması 2 dakikada bitmedi.
- En yeni 20.000 satır yalnız 4 saati kapsıyor, çünkü %76'sı panelin erişim kaydı.

**Rapor:** 1,6 sn ve 2,8 KB (1,5 sn'si işlemci örneklemesi).

**Bağlayıcı kurallar:**
1. **K1.** Bulgular kodda üretilir ve cevabın yanında modelden bağımsız gösterilir.
2. **K2.** Rapor model yüklenmeden önce alınır ve ilk isteme gömülür. Sisyphos'un kendi süreçleri işaretlenir.
3. **K3.** Araçlar ham komut değil **konu** düzeyindedir. İlişkiyi kod kurar: arayüz → aygıt → o aygıtın hataları; başarısız yükleme → ayrı liste.
4. **K4.** Rapor günlük metni taşımaz. Günlük metni modele yalnız araç sonucu olarak gider.
5. **K5.** "Bakamadım" hiçbir zaman "sorun yok" gibi görünmez.

## 5. Mimari

```
 terminal: sisyphos-doctor ──┐
 panel (D2) ─────────────────┤ unix soketi, tek satır JSON istek → tek satır JSON cevap
 gateway (D3) ───────────────┘
                              ▼
        sisyphos-doctor.socket   (sahibi Kağan, grubu sisyphos-doctor, 0660)
                              ▼  bağlantı başına bir kısa süreç
        sisyphos-doctor@.service   kullanıcı sisyphos-doctor, yalnız okur
          ├─ systemd · günlük · /proc · UDisks2 · ip / NetworkManager
          ├─ 127.0.0.1:11435 (GPU ve model durumu)
          └─ /run/sisyphos-doctor-probe/docker.json  (yalnız okur)
                              ▲
        sisyphos-doctor-probe.timer → root, girdisiz, sabit tek komut
```

- **Ayrı servis.** İnternete açık gateway'in korumalı alanı gevşetilmez.
- **Sürekli çalışan süreç yok.** Takılan kontrol 30 sn'de ölür, durum tutulmaz. Süreç başlatma 0,05 sn.
- **Kod gateway paketinin içinde** (`sisyphos_gateway/doctor/`). Servis tarafı yalnız standart kütüphane kullanır. Aynı sürüm klasöründen çalışır; birim dosyaları da o klasördedir, bu yüzden kurulum ve geri dönüşte doktor sürümle birlikte değişir. Doktoru olmayan sürüme dönülürse kapatılır. Doktorun hatası gateway kurulumunu geri almaz.
- **Docker durumu root tarafından yazılır, istenmez.** 5 dakikada bir, girdi almayan sabit `docker ps`. 15 dakikadan eskiyse "bakılamadı" denir. Docker soketine erişim root demektir ve doktora verilmez.
- **Korumalı alan:** salt okunur dosya sistemi, ev klasörü ve aygıtlar gizli, yetki yok, ağ yalnız `localhost`, Docker ve gateway soketleri ile `/etc/sisyphos` erişilemez. `systemd-analyze security` puanı 1,9.

## 6. Araçlar, bulgular ve güvenlik

### 6.1 Bulgular (modelsiz)

Her bulgu: `{id, severity: critical·warning·info, title, evidence, advice}`. Metinler kodda yazılıdır; dışarıdan gelen tek şey kısaltılmış ve temizlenmiş **adlardır** (servis, süreç, konteyner, disk). Bu adları makinedeki başka süreçler seçebilir; modele giderken denetim belirteçleri de ayıklanır. Yeniden başlama kaydında yalnız systemd'nin kendisi (`_PID=1`) dinlenir, çünkü günlüğe her yerel süreç yazabilir.

| Kural | Seviye | Koşul |
|---|---|---|
| `own_service`, `panel_down` | critical | Sisyphos servisi çalışmıyor; panel ya da llama-swap cevap vermiyor |
| `service_failed`, `service_flapping` | warning | `failed` birim; 1 saatte ≥ 3 kendiliğinden yeniden başlama |
| `disk_full` | warning, critical | boş yer ya da dosya hakkı < %5, < %3; 200 GB'tan büyük diskte < 20 GiB |
| `disk_health`, `disk_errors` | critical, warning | diskin kendi arıza uyarısı; çekirdekte 24 saatte okuma/yazma hatası |
| `memory_low`, `oom_kill`, `io_stall` | warning | kullanılabilir < %10 ya da bellek beklemesi ≥ %5; 24 saatte bellek yüzünden kapatma; disk beklemesi ≥ %20 |
| `swap_full` | info | takas dolu ama bellek yetiyor |
| `busy_process` | warning, info | şu an ≥ 0,9 çekirdek, ≥ 1 saattir açık, Sisyphos'un değil; ortalama ≥ 0,3 ise warning, değilse ama en az 1 saat işlemci kullandıysa info |
| `gpu_hot`, `gpu_error` | warning; warning ya da critical | ≥ 85 °C; 24 saatte NVIDIA `Xid` olayı (sürücü bunları uyarı seviyesinde yazar). NVIDIA kataloğunda programla ilgili kodlar warning, kart ve sürücü kodları critical [8] |
| `gpu_missing` | critical | PCI yolunda takılı NVIDIA kartı, `nvidia-smi`'nin saydığından fazla (25 Aralık 2026'da eklendi: sürücünün başlatamadığı kart listede hiç yer almıyordu) |
| `gpu_slowed` | warning | Kart son bir saatte en az 5 saniye ısıdan kendini yavaşlattı (sürücünün kendi sayacı; 25 Aralık 2026'da eklendi: fanı bozuk kart %100 fan isteğiyle 65-76 °C'de yavaşlıyor, 85 °C sınırına hiç ulaşmıyordu; sağlam kart tam yükte 0 saniyede kaldı. Yalnız kart çalışırken geçen süre sayılır: 28 Aralık 2026'da fanı bozuk kart boşta, 32 °C ve en düşük hızdayken sayacı saatte 1565 saniye ilerletiyordu; uyarı üç gün boyunca kapanmadı) |
| `net_down`, `dns_down` | critical | varsayılan yol yok; ad çözülmüyor |
| `net_mismatch` | warning | NetworkManager "bağlı", arayüz kapalı; sürücüsünün hataları kanıta eklenir |
| `driver_errors` | warning | ağ sürücüsünde bu açılışta ≥ 10 hata, sonuncusu son 24 saatte |
| `container_bad` | warning | `unhealthy`, `restarting`, `dead` (elle durdurulan sayılmaz) |
| `clock` | warning | saat eşitlenmiyor (mTLS sertifikaları saate bağlı) |
| `reboot_required`, `updates` | info | yalnız raporda, bildirim gitmez |

GPU sıcaklığı ve 20 GiB sınırı gateway'in uyarılarıyla ortaktır (`limits.py`). Uyarı ve bildirim gateway'in işi olarak kalır. Okunamayan ya da 20 sn'de bitmeyen kontrol `unknown: [{check, reason}]` listesine girer; diğerlerini bekletmez. Panelin boş ya da eski ekran kartı listesi de okunamadı sayılır (sürücü güncellenip yeniden başlatılmayınca böyle olur).

### 6.2 Modele verilen araçlar

| Araç | Parametre | Döndürdüğü |
|---|---|---|
| `server.check` | `topic`: cpu · memory · disk · gpu · network · services · containers · models · updates | konunun ölçümleri **ve ilgili günlük grupları** |
| `server.service` | `unit` | durum ve son 24 saatin uyarıları |
| `server.logs` | `level`, `hours` 1–720, `unit?`, `contains?` (düz metin, ≤ 80) | gruplanmış satırlar |

- Model bunları sormadan çağırır. Soru başına en çok 5 tur ve 5 çağrı; son turda araç yoktur. Sonuç en çok 16 KiB.
- Parametreleri doktorun kendisi denetler. Bilinmeyen araç, alan ya da değer hiçbir şey çalıştırmadan hata döner.
- `level=all` birim verilmeden en çok 6 saat okur. Kesilen sonuç `truncated: true` ve `covers_from` taşır (K5).
- Günlük metni tek satıra indirilir; gizli karakterler ve model denetim belirteçleri silinir; parola, anahtar, `COMMAND=` ve cron satırları maskelenir. Süreçlerde komut satırı hiç okunmaz. Maskeleme en iyi çabadır, sınır yetkidir.

### 6.3 Güvenlik

- **Yazma yolu yok.** Model ele geçirilse yapabileceği en kötü şey yanlış bir cevaptır.
- **Yanlış cevaba karşı:** bulgular cevaptan önce ve ayrı gösterilir; model cevabının altında sabit uyarı durur; kopyala düğmesi (D3) yalnız koddan gelen önerilerde olur.
- **Kirlenme (P4 §11.1):** araç sonuçları güvenilmeyen metindir; run ve cevap `tainted` olur.
- **Sızma (P4 §11.4):** aynı mesajlar `sensitive_origin` olur, web aramasının sorgusuna girmez. Arama sunucu verisi isteme girmeden önce yapılır (`_first_prompt`); bunu D3'te bir test sabitler.
- **Panel girişsizdir ve öyle kalır.** Yalnız raporu gösterir (içinde günlük metni yok), doktora soru sorduramaz.
- **11435 API'si değişmez.** AURA'nın istekleri aynı kalır.

## 7. Kullanım

**Terminal (D1):**

```
$ sisyphos-doctor                      # modelsiz rapor, ~2 sn
$ sisyphos-doctor --json
$ sisyphos-doctor sor "Wi-Fi neden çalışmıyor?"
$ sisyphos-doctor sor                  # konuşma; her soruda yeniden ölçer ve yeni bulguyu gösterir, geçmiş çıkınca silinir
```

`sor` önce raporu basar, sonra baktığı yerleri, en sonda cevabı yazar. Panel ya da model yoksa rapor yine basılır.

**Panel (D2):** "Sağlık" sayfası; açılınca ve "Yenile" ile ölçer, arka planda yoklamaz. İstek `POST /api/health-report`; aynı anda gelenler tek ölçümü paylaşır. Çubuklar renksizdir: neyin sorun olduğunu yalnız doktorun kuralları söyler.

**Telefon (D3):** sohbette "Sunucu" düğmesi; cevabın üstünde bulgu kartları, altında "Baktıkları"; sunucu uyarısında "Neden?" düğmesi; model yokken "Sunucu" ekranında rapor.

## 8. Sözleşme eklemeleri (D3, `/api/v1`)

| Yer | Ekleme |
|---|---|
| `POST /conversations/{id}/messages` | `server: true` (varsayılan `false`). Parmak izine yalnız `true` iken girer. |
| Asistan mesajı, `GET /runs/{id}` | `health: {at, findings, unknown: [{name, reason}], checks: [string], error}` ya da `null`. `error` doluysa rapor alınamamıştır. |
| `run.health` olayı | `{run_id, assistant_message_id, health}`; rapor alınınca, cevaptan önce, sonra her araçta yeniden. |
| `run.status` | mevcut `reading` aşaması, `detail`: "Sunucu inceleniyor: ağ." |
| `GET /api/v1/server/health` | aynı `health` nesnesi, modelsiz; doktor yoksa 503 `server_doctor_unavailable` |
| Doktor yokken `server: true` | run düşmez, doktorsuz cevap verilir, nedeni `health.error` içinde kalır |

`ToolSpec` aracın nerede çalıştığını da taşır (`phone` · `server`). Sunucu aracı öneri ve onay gerektirmez, `tool_proposals`'a yazılmaz, model kapısını bırakmaz. Sayaçlar telefon araçlarıyla ortaktır. `health` cevapla saklanır; ham sonuçlar run bitince silinir.

## 9. Teslim sırası

| Aşama | İçerik | Telefon gerekir mi |
|---|---|---|
| **D1** | Doktor servisi, kurallar, üç araç, terminal komutu, kurulum ve geri dönüş, panelin tekrarlayan okumalarını günlüğe yazmamak (işlemler ve reddedilenler yazılır) | hayır |
| **D2** | Panelde "Sağlık" sayfası (ayrı kısa plan) | hayır |
| **D3** | Gateway aracı, `/server/health`, Android (ayrı plan) | emülatörle yazılır, son deneme telefonda |
| **D4** | Onaylı onarım (ayrı tasarım ve onay) | evet |
| **D5** | Serbest salt okunur komut, **yalnız gerekirse** | hayır |

**D4 sınırları:** yalnız root'a ait bir dosyada adı yazan eylemler, model yalnız eylem kimliği önerir, her seferinde tek tek onay, panelden hiçbir zaman.

**D5 koşulları:** hazır araçların cevaplayamadığı gerçek sorular birikmiş olmalı. Güvenliği metin denetimi değil işletim sistemi sağlar: ayrı kullanıcı, yazılamayan disk, **ağ hiç yok** (`localhost` dahil: girişsiz panel ayar değiştirebilir), D-Bus ve başka soket yok, süre ve bellek sınırı.

P4b telefon eşleşmesini bekler. D1–D3 ondan bağımsızdır.

## 10. Testler

- **Kurallar:** her kural için eşiğin iki yanı; sağlıklı sunucuda model meşgulken sıfır bulgu.
- **Metin:** gizli değer örnekleri, gizli karakterler, düşmanca uzun satırlarda doğrusal süre, 20.000 satırın gruplanması < 1 sn.
- **Araçlar:** izin verilmeyen her çağrı hiçbir şey çalıştırmadan reddedilir.
- **Rapor:** günlüğe ekilen metin raporda çıkmaz.
- **Kurulum:** doktorsuz sürüme dönüş, cevap vermeyen doktor, gateway'in etkilenmemesi.
- **Yalıtım (kurulu haliyle, `deploy/check-doctor.sh`):** yazamaz, ev klasörünü ve anahtarları göremez, Docker'a ve dış ağa ulaşamaz, servis başlatamaz.
- **Canlı:** §4'teki sorular iki modelle.

**Kurulumda doğrulandı (2026-12-22):** bütün kaynaklar servis kullanıcısıyla okunuyor, `check-doctor.sh`'ın 11 denemesi de geçti.

## 11. Kararlar

1. Hazır araçlarla başlanır, serbest komut D5'e kalır (Kağan, 2026-12-22).
2. Panel sayfası yapılacak (öneri kabul edildi sayıldı; istenmezse D2 atlanır).
3. Güncelleme ve yeniden başlatma bilgisi yalnız raporda durur, bildirim gitmez.

## İnceleme geçmişi

- **Rev 1, 2026-12-22:** ilk taslak ve kod/sunucu kontrolü.
- **Rev 2, 2026-12-22:** araştırma (§3), ikinci prototip (§4), raporun günlük metni taşımaması, PSI, yeni eşikler, `level=all` sınırı, başarısız yüklemelerin ayrılması, D5 koşulları.
- **Rev 3, 2026-12-22, bağımsız inceleme (Opus 5.6; Kağan seçti, Astra'nın modeli hesapta yok):** "düzeltmelerle kurulabilir". Kritik bulgu yok, 8 önemli ve 11 küçük bulgu; ayrıntılar ve ne yapıldığı planın sonunda.
- **D2, 2026-12-22:** panel sayfası; `docs/superpowers/plans/2026-12-22-server-doctor-d2.md`.
- **D3, 2026-12-22:** telefon; sözleşme §8'deki gibi, farklar ve gerekçeleri `docs/superpowers/plans/2026-12-22-server-doctor-d3.md` içinde.

## Kaynaklar

1. Pandey, Bhujang: *Poisoning the Watchtower*, arXiv 2605.24421 — <https://arxiv.org/pdf/2605.24421>
2. *LogJack: Indirect Prompt Injection Through Cloud Logs Against LLM Debugging Agents*, arXiv 2604.15368 — <https://arxiv.org/html/2604.15368>
3. Red Hat linux-mcp-server, Guarded Command Execution — <https://rhel-lightspeed.github.io/linux-mcp-server/guarded-command-execution/>
4. linux-diag-mcp — <https://github.com/ErenOzgu/linux-diag-mcp>
5. Prometheus node-mixin eşikleri — <https://github.com/prometheus/node_exporter/blob/master/docs/node-mixin/config.libsonnet>
6. Linux PSI — <https://docs.kernel.org/accounting/psi.html>
7. systemd.socket(5) — <https://www.freedesktop.org/software/systemd/man/254/systemd.socket.html>
8. NVIDIA Xid kataloğu — <https://docs.nvidia.com/deploy/xid-errors/analyzing-xid-catalog.html>
