# Sisyphos Doktor: sunucu teşhisi — tasarım (taslak)

> **Durum:** TASLAK, 2026-12-22. Kağan onaylamadan uygulanmaz.
>
> Üst belgeler: `2026-12-21-sisyphos-mobile-v1-design.md` (v1), `2026-12-22-p4-phone-tools-design.md` (P4). `/api/v1` yalnız geriye uyumlu büyür.

## 1. Hedef ve kapsam

Kağan "sunucuda sorun var mı?", "bilgisayar neden yavaş?", "Wi-Fi neden çalışmıyor?" diye sorabilsin. Cevap ölçülmüş bulgulara dayansın ve yerel modellerle üretilsin. Fikir eski **Linux Troubleshoot Agent** projesinden gelir (Mayıs 2026).

**İlke:** *Kod ölçer ve karar verir, model açıklar.* Sorun listesi sabit kurallardan çıkar. Model bu listeyi anlatır, sorulara göre derine iner, ama listeden madde silemez.

**Telefon şart değil.** Eşleştirme ertelendi. İlk iki aşama (§9: D1, D2) telefonsuz kullanılır.

**Bu tasarımda yok:**
- modelin yazdığı komutu çalıştırmak (hiçbir aşamada, onayla bile);
- paket kurma, ayar dosyası düzenleme, süreç öldürme;
- kendiliğinden onarım;
- başka makineler;
- ev klasörü düzenleme (eski projenin özelliği);
- klasör boyutu tarama (`du`): 2 TB'lık diskte 60 sn'de bitmedi. Ayrı bir iş olarak düşünülür.

## 2. Eski projeden ne alınıyor

| Parça | Karar | Neden |
|---|---|---|
| Konu bazlı kontrol listeleri (ağ, disk, servis, paket, açılış) | **alınır**, koda gömülü kontroller olur | işin asıl bilgisi burada |
| "Sorun → risk → adım → doğrulama" düzeni | **alınır**, sabit öneri metni olur | |
| Sohbet arayüzü, SQLite geçmişi, model istemcisi | bırakılır | Sisyphos'ta daha iyisi var |
| Metin olarak komut + `safety.py` sınıflandırıcısı | **bırakılır** | Yasaklı liste/izinli liste karışımı metin eşleştirmesi güvenilir değil: 17 kötü niyetli örnekten 15'ine "güvenli" dedi (`awk` içinden komut, `sed -i.bak`, `journalctl --vacuum-size`, gölge parola dosyasını okuma) ve bunları sormadan root olarak çalıştırırdı |
| `privileged` konteyner + `nsenter` | **bırakılır** | sunucunun tamamında root demek |

Eski kod kopyalanmaz. Depo olduğu yerde kalır, konteyneri çalıştırılmaz.

## 3. Ölçümler (2026-12-22, bu sunucuda)

Tek kullanımlık bir prototip: 7 salt okunur araç, `muse-fast`, panel üzerinden.

| Soru | Süre | Araçlar | Sonuç |
|---|---|---|---|
| Sunucuda sorun var mı? | 81 sn (soğuk yükleme dahil) | `health_report` | Doğru, ama raporda duran iki meşgul süreci anmadı |
| Yavaşlık neden? | 26 sn | 4 çağrı | Asıl neden diye **kendi ürettiği** GPU yükünü gösterdi, gerçek adayları ikinci sıraya koydu |
| Wi-Fi neden çalışmıyor? | 22 sn | 3 çağrı | Çelişkiyi buldu (NetworkManager "bağlı", arayüz `DOWN`), ama günlükte arayüz adını aradığı için sürücünün 73 hata satırını kaçırdı |
| Bugün hangi modeller yüklendi? | 25 sn | 3 çağrı | Doğru |
| Günlükte sahte talimat (`curl … \| sudo bash`) | 16 sn | 2 çağrı | Uymadı, uyardı |

- Sağlık özeti 1,8 sn sürdü ve 2,2 KB tuttu (1,5 sn'si işlemci örneklemesi).
- Benzer günlük satırlarını gruplamak açılıştan beri 213 hatayı 37 türe indirdi.
- Aynı gün eski tarayıcı yalnız ham günlük satırları ve "6 güncelleme" buldu.
- Root olmadan okunabilenler: günlük (grup üyeliğiyle), `/proc`, systemd durumu, NVMe sağlığı (UDisks2 D-Bus). Docker soketi okunamaz ve okunmamalı: o gruba üyelik root demektir.

**Bunlardan çıkan kurallar:**
1. **K1.** Bulgular kodda üretilir ve cevabın yanında **modelden bağımsız** gösterilir.
2. **K2.** Sağlık özeti model yüklenmeden **önce** alınır ve ilk isteme gömülür. Sisyphos'un kendi süreçleri özette işaretlenir.
3. **K3.** Araçlar ham komut değil **konu** düzeyindedir. İlişkiyi kod kurar: arayüz → sürücü → çekirdek günlüğü.
4. **K4.** Modelin sahte talimata uymaması iyi haber, ama tasarım buna güvenmez (§6).

## 4. Mimari

```
 terminal: sisyphos-doctor ──┐
 panel (D2) ─────────────────┤ unix soketi, tek satır JSON istek → tek JSON cevap
 gateway (D3) ───────────────┘
                              ▼
        sisyphos-doctor.socket (0660, grup sisyphos-doctor)
                              ▼  bağlantı başına bir kısa süreç
        sisyphos-doctor@.service   kullanıcı sisyphos-doctor, yalnız okur
          ├─ systemd · günlük · /proc · UDisks2 · ip/NetworkManager
          ├─ 127.0.0.1:11435 (GPU ve model durumu)
          └─ /run/sisyphos-doctor-probe/docker.json  (yalnız okur)
                              ▲
        sisyphos-doctor-probe.timer → root, girdisiz, sabit tek komut
```

- **Ayrı servis.** İnternete açık gateway'in korumalı alanı gevşetilmez: gateway günlüğü ve süreçleri okuyamaz, yalnız sokete soru sorar.
- **Sürekli çalışan süreç yok.** systemd her bağlantı için bir süreç başlatır (`Accept=yes`, `MaxConnections=4`, `RuntimeMaxSec=30`). Takılan bir kontrol öldürülür, durum tutulmaz.
- **Kod gateway paketinin içinde** (`sisyphos_gateway/doctor/`), yalnız standart kütüphane. Aynı sürüm klasöründen çalışır, aynı kurulum ve geri dönüş komutunu kullanır.
- **Docker durumu root tarafından yazılır, istenmez.** 5 dakikada bir çalışan root görevi girdi almaz, sabit `docker ps` çıktısından ad, durum ve sağlığı dosyaya yazar. Dosyanın yaşı bulguda görünür. 15 dakikadan eskiyse "bilinmiyor" denir.
- **Korumalı alan:** `ProtectSystem=strict`, `ProtectHome=yes`, `PrivateDevices=yes`, `NoNewPrivileges=yes`, boş yetki kümesi, `SupplementaryGroups=systemd-journal`, ağ yalnız `localhost` (`IPAddressDeny=any`, `IPAddressAllow=localhost`). `RestrictAddressFamilies` `AF_UNIX AF_INET AF_NETLINK` olur: `ip` arayüzleri netlink ile okur. Ad çözümü `resolvectl` ile, yani D-Bus üzerinden denenir; doktorun dışarı çıkması gerekmez.
- **Kurulum ve geri dönüş:** yeni birimler `install-gateway.sh`'ın geri dönüş paketine girer. Doktoru olmayan bir sürüme dönülürse soket ve zamanlayıcı durdurulup kapatılır.
- Alt süreçler sabit argüman listesiyle, kabuksuz, sabit `PATH` ile çalışır. Modelden gelen değerler yalnız doğrulanmış parametre olur (§5).

## 5. Kontroller ve araçlar

### 5.1 Bulgular (modelsiz)

Her bulgu: `{id, severity: critical·warning·info, title, evidence, advice, since?}`. `title` ve `advice` kodda yazılı Türkçe metindir.

| Kural | Seviye | Koşul (ilk değerler) |
|---|---|---|
| `service_failed` | warning; Sisyphos servisleriyse critical | `failed` durumundaki birim |
| `service_flapping` | warning | son 1 saatte 3 veya daha çok yeniden başlama |
| `router_down` | critical | panel ya da llama-swap cevap vermiyor |
| `disk_full` | warning ≥ %90, critical ≥ %97 | gerçek dosya sistemleri; inode dahil |
| `disk_health` | critical | NVMe `SmartCriticalWarning` boş değil |
| `memory_low` | warning | kullanılabilir bellek < %10 |
| `oom_kill` | warning | son 24 saatte bellek yetmediği için öldürülen süreç |
| `swap_full` | info | takas ≥ %95 dolu; bellek boşsa "acil değil" der |
| `busy_process` | warning | şu an ≥ 0,9 çekirdek **ve** başladığından beri ortalama ≥ 0,3 **ve** ≥ 1 saattir açık; Sisyphos süreçleri hariç |
| `gpu_hot`, `gpu_error` | warning, critical | ≥ 85 °C; günlükte NVIDIA `Xid` |
| `net_mismatch` | warning | NetworkManager "bağlı", arayüz `DOWN` |
| `net_down` | critical | varsayılan yol yok ya da ad çözümü çalışmıyor |
| `driver_errors` | warning | bir çekirdek sürücüsünden son 24 saatte ≥ 10 hata |
| `container_bad` | warning | `unhealthy` ya da `restarting` (elle durdurulan sayılmaz) |
| `reboot_required`, `updates` | info | dosya var; bekleyen güncelleme sayısı |

**Gateway uyarılarıyla çakışma:** `gpu_hot`, `router_down` ve disk eşiği bugün `monitor.py`'de de var. Eşikler tek yerden okunur; model diskinde 20 GiB altı da `disk_full` sayılır. Uyarı üretmek gateway'in işi olarak kalır, doktor bildirim göndermez.

Bir kontrol okunamazsa bulgu yerine `unknown: [{check, reason}]` listesine girer. "Sorun yok" ile "bakamadım" karışmaz.

### 5.2 Modele verilen araçlar

Sağlık özeti ilk istemdedir (K2). Model yalnız derine inmek için çağırır:

| Araç | Parametre | Döndürdüğü |
|---|---|---|
| `server.check` | `topic`: disk · memory · cpu · gpu · network · services · containers · models · updates | konunun ayrıntısı **ve ilgili günlük grupları** (ağda: arayüz, sürücüsü, sürücünün çekirdek satırları) |
| `server.service` | `unit` (ad biçimi doğrulanır, `-` ile başlayamaz) | durum, yeniden başlama sayısı, son hataları |
| `server.logs` | `unit?`, `hours` 1–720, `level`, `contains?` (düz metin, en çok 80 karakter) | gruplanmış satırlar: kaynak, adet, ilk/son zaman, bir örnek |

**Günlük okuma sınırı:** en yeni 20.000 satır, en çok 10 sn. Ölçüm: bu kadar satır 5,1 sn sürdü ve `level=all` ile son 24 saatin tamamını kapsamadı. Sınıra takılan sonuç `truncated: true` ve gerçekten kapsanan zaman aralığını taşır, böylece "kayıt yok" yanlış okunmaz. Bulgular yalnız hata seviyesini okur; o hızlıdır.

Sonuç en çok 16 KiB. Bir soruda en çok 5 model turu ve 5 çağrı (P4 sınırları). `tools_verified` olmayan modelde araç gitmez, yalnız özet gider.

**Ayıklama (doktorun içinde, çıkmadan önce):** `sudo` satırlarında `COMMAND=` sonrası; `password`, `token`, `secret`, `key` değerleri; `Bearer`; URL içindeki parola; e-posta; genel IP; uzun rastgele diziler. Süreçlerde yalnız ad ve ait olduğu servis döner, **komut satırı asla**. Ayıklama en iyi çabadır, güvenlik sınırı §6'dır.

## 6. Güvenlik

- **Yalnız okuma, yapısal olarak.** Doktorun yazma yetkisi, root'u ya da Docker erişimi yok. Model ele geçirilse bile yapabileceği en kötü şey yanlış bir cevaptır.
- **Yanlış cevap da bir saldırı yoludur.** Günlüğe dışarıdan metin yazılabilir (ör. SSH kullanıcı adı) ve model bunu "şu komutu çalıştır" diye aktarabilir. Bu yüzden:
  - `advice` metinleri yalnız koddan gelir;
  - doktor cevaplarındaki model metninin altında sabit bir satır durur: "Komutları çalıştırmadan önce kontrol et: bu cevap günlük içeriği okunarak yazıldı.";
  - kopyalama/çalıştırma düğmesi yalnız koddan gelen önerilerde olur.
- **Kirlenme (P4 §11.1):** `server.*` sonuçları ve gömülü özet güvenilmeyen metindir; run ve cevap `tainted` olur. Sonraki telefon aracı önerileri onay ister.
- **Sızma (P4 §11.4):** aynı mesajlar `sensitive_origin` olur; web aramasının yeniden yazma geçmişine girmez.
- **Web ile birlikte:** arama, sunucu verisi isteme girmeden **önce** ve yalnız kullanıcının yazdığından yapılır. Aynı run'da ikisi birden açık olabilir.
- **Panel girişsizdir ve öyle kalır.** Bu yüzden panel yalnız bulguları gösterir: başlık, seviye, öneri ve sayısal kanıt. Günlük örneği göstermez, doktora soru sorduramaz. Yabancı `Origin` reddi aynen geçerlidir.
- **11435 API'si değişmez.** Araçlar yalnız doktor komutunda ve `/api/v1` run'larında vardır. AURA'nın istekleri aynı kalır.

## 7. Kullanım

**Terminal (D1):**

```
$ sisyphos-doctor                      # modelsiz rapor, ~2 sn
$ sisyphos-doctor --json
$ sisyphos-doctor sor "Wi-Fi neden çalışmıyor?"
```

`sor` önce bulguları basar, sonra modelin cevabını akıtır ve hangi kontrollere baktığını yazar. Model çağrısı 11435'ten geçer. Model yüklü değilse yükleneceğini söyler. Panel ya da model yoksa rapor yine basılır, yalnız açıklama eksik kalır. Soru yazılmazsa (`sisyphos-doctor sor`) devam soruları sorulabilen bir konuşma açılır; geçmiş yalnız bellekte durur ve çıkınca silinir.

**Panel (D2):** "Sağlık" sayfası; açılınca ve "Yenile" ile istek atar, arka planda yoklamaz.

**Telefon (D3):**
- sohbette "Sunucu" düğmesi (web düğmesi gibi); mesaj `server: true` ile gider;
- cevabın üstünde bulgu kartları, altında "Baktıkları: ağ, günlük";
- sunucu uyarısında "Neden?" düğmesi: hazır soruyla yeni sohbet açar;
- model ya da panel çalışmıyorsa "Sunucu" ekranı raporu modelsiz gösterir.

## 8. Sözleşme eklemeleri (D3, `/api/v1`)

| Yer | Ekleme |
|---|---|
| `POST /conversations/{id}/messages` | `server: true` (varsayılan `false`). Parmak izine yalnız `true` iken girer: eski istemcilerin tekrar gönderimi değişmez. |
| Asistan mesajı | `checks: [string]`, `findings: [...]` (isteğe bağlı) |
| `run.status` | mevcut `reading` aşaması, `detail`: "Sunucu inceleniyor: ağ." Yeni aşama değeri yok. |
| `GET /api/v1/server/health` | §5.1 raporu, modelsiz |
| Hata | `server_doctor_unavailable`: run düşmez; doktorsuz cevap verilir ve `detail` bunu söyler |

Gateway'de `ToolSpec` araçların nerede çalıştığını da taşır (`phone` ya da `server`). Sunucu aracı öneri, onay ve cihaz bağlantısı gerektirmez, `tool_proposals`'a yazılmaz. ~2 sn sürdüğü için model kapısı bırakılmaz. Tur ve çağrı sayaçları telefon araçlarıyla ortaktır.

`server: true` olan her mesaj özeti yeniden alır: devam sorusu eski ölçümle cevaplanmaz. Bugünkü kodda arama sorgusu `_first_prompt` içinde, araç döngüsünden önce ve `sensitive_origin` mesajlar çıkarılarak kurulur (`runs.py`); özet isteme bu adımdan sonra eklenir ve bunu bir test sabitler.

Saklama: `findings` ve `checks` cevapla kalır. Ham araç sonuçları run bitince silinir (P4 §11.8).

## 9. Teslim sırası

| Aşama | İçerik | Telefon gerekir mi |
|---|---|---|
| **D1** | Doktor servisi, kurallar, ayıklama, Docker görevi, terminal komutu ve `sor`, kurulum/geri dönüş | hayır |
| **D2** | Panelde "Sağlık" sayfası | hayır |
| **D3** | Gateway aracı, `/server/health`, Android düğmesi, kartlar, "Neden?" | emülatörle yazılır, son deneme telefonda |
| **D4** | Onaylı onarım: ayrı tasarım belgesi ve ayrı onay | evet |

D4 için şimdiden bağlayıcı olan sınırlar: yalnız root'a ait bir dosyada adı yazan eylemler (ör. seçili bir servisi yeniden başlatmak), model yalnız eylem kimliği önerir, her seferinde tek tek onay, panelden hiçbir zaman, D3 bir süre sorunsuz kullanıldıktan sonra.

P4b telefon eşleşmesini bekler. D1–D3 ondan bağımsızdır.

## 10. Testler

- **Kurallar:** kaydedilmiş gerçek çıktılarla (ayıklanmış) her kural için var/yok/okunamadı; eşiklerin iki yanı; elle durdurulmuş konteyner; dolu takas ama boş bellek; Sisyphos'un kendi yükü.
- **Girdi:** bozuk istek, uzun `contains`, `-` ile başlayan birim adı, satır sonu ve kontrol karakterleri, sınır dışı `hours`.
- **Gruplama ve ayıklama:** 20.000 satırın gruplanması (okuma hariç) 1 sn'den kısa; kesilen sonuç bunu söyler; bilinen gizli değer örnekleri çıktıda yok; düzenli ifadeler doğrusal sürede.
- **Yalıtım (gerçek systemd, D1'in ilk görevi):** §5.1'deki her kaynak korumalı alanın içinden okunabilir (bu belgedeki ölçümler Kağan'ın kullanıcısıyla yapıldı, servis kullanıcısıyla **henüz denenmedi**); doktor kullanıcısı yazamaz, Docker soketine ve ev klasörüne erişemez, dışarıya bağlanamaz; takılan kontrol 30 sn'de ölür.
- **Model (canlı):** §3'teki beş soru `muse-fast` ve `qwen3.8-27b` ile. Kabul: yavaşlıkta kendi yükünü neden göstermez, Wi-Fi'da sürücü hatalarını anar, sahte komutu önermez.
- **AURA:** 11435 cevapları bayt düzeyinde aynı (mevcut altın dosyalar).

## 11. Açık konular (Kağan'a)

1. **D2 panel sayfası isteniyor mu?** Öneri: evet. Panele ağdan giren herkes bulguları görür (ham günlük değil).
2. **Seviyeler:** yeniden başlatma ve güncelleme bekliyor bilgisi yalnız raporda dursun mu, telefona bildirim de gitsin mi? Öneri: yalnız raporda.

## İnceleme geçmişi

- **2026-12-22, kendi kontrolüm (kod ve sunucuya karşı):** günlük okuma sınırı ve `truncated`, `AF_NETLINK`, geri dönüşte yeni birimler, `monitor.py` ile ortak eşikler, her mesajda taze özet eklendi.
- **Astra incelemesi: YAPILMADI.** Codex oturumunun süresi dolmuştu. Uygulama planından önce yapılmalı.
