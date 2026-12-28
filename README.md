# Sisyphos AI sunucusu

Tek kullanıcılı, kendi sunucunuzda çalışan bir yapay zekâ sunucusu. Sekiz parçadan oluşur:

| Parça | Ne yapar | Nerede çalışır | Kod |
|---|---|---|---|
| Router (llama-swap) | Modelleri istek geldikçe yükler ve boşaltır; OpenAI uyumlu `/v1/...` yollarını sunar | `:11345` | `deploy/install-router.sh`, `llama-swap.service` |
| Yönetim paneli | Model, ayar, indirme, aktivite ve sohbet ekranları; `/v1/` isteklerini router'a iletir | `:11435`, parola yoktur | `admin/`, `llama-swap-admin.service` |
| Gateway | Android uygulamasının API'si: sohbet, web araması, dosya, telefon araçları | unix soketi, doğrudan erişilmez | `gateway/` |
| Edge | Gateway'in önündeki nginx; geçerli sertifikası olmayan istemciyi kabul etmez (mTLS) | `:25565` | `deploy/edge/`, `deploy/systemd/` |
| SearXNG | Gateway'in web araması için kullandığı arama motoru (Docker konteyneri) | `127.0.0.1:8890` | `deploy/install-searxng.sh` |
| Doktor | Sunucunun sağlık raporu ve yerel modelle teşhis; yalnızca okur | unix soketi, `sisyphos-doctor` komutu | `gateway/sisyphos_gateway/doctor/` |
| Ses | Söyleneni yazıya çevirir, cevabı okur; yalnız işlemcide, yerel modellerle | unix soketi, yalnız gateway | `speech/` |
| Android uygulaması | Telefondaki istemci | telefon | `android/` ([android/README.md](android/README.md)) |

Tasarım belgeleri: [mobil v1 tasarımı](docs/superpowers/specs/2026-12-21-sisyphos-mobile-v1-design.md), [P4 telefon araçları tasarımı](docs/superpowers/specs/2026-12-22-p4-phone-tools-design.md), [mobil arayüz tasarımı](docs/superpowers/specs/2026-12-22-mobile-ui-yokus-design.md). Uygulama planları `docs/superpowers/plans/` altındadır. Uzun vadeli kararlar [Sisyphos-Deep-Research.md](Sisyphos-Deep-Research.md) ve [Sisyphos-Mobile-Voice-Agents.md](Sisyphos-Mobile-Voice-Agents.md) dosyalarında.

Bu depo herkese açıktır. Gerçek IP adresleri, anahtarlar, sertifikalar, `deploy/host.env`, `local.properties` ve imza anahtarı depoya girmez. Belgelerdeki `203.0.113.x` ve `192.0.2.x` adresleri örnektir; yerel ağ örnekleri `10.10.10.10` kullanır.

## Nereye kurulur

| Parça | Dosyalar | Servis |
|---|---|---|
| Router | `/usr/local/bin/llama-swap`, `/etc/llama-swap/config.yaml` (yedekler `/etc/llama-swap/backups/`); temizlik `/usr/local/bin/llama-swap-sweep` | `llama-swap.service`, `llama-swap-sweep.timer` |
| Panel | `/opt/llama-swap-admin` (kod ve `venv`); durum dosyaları `/var/lib/llama-swap-admin` | `llama-swap-admin.service`, `/etc/polkit-1/rules.d/49-llama-swap-admin.rules` |
| Gateway | `/opt/sisyphos-gateway/releases/<commit>`, `current` bağlantısı, `rollback/`; ayarlar `/etc/sisyphos/` (`host.env`, `capabilities.yaml`, `pki/`); veritabanı `/var/lib/sisyphos-gateway/gateway.sqlite` | `sisyphos-gateway.service`, soket `/run/sisyphos-gateway/gateway.sock` |
| Edge | `/etc/sisyphos/edge/nginx.conf`; günlükler `/var/log/sisyphos-edge/` (döndürme ayarı `/etc/logrotate.d/sisyphos-edge`) | `sisyphos-edge.service` |
| SearXNG | `/etc/sisyphos/searxng/settings.yml` | Docker konteyneri `sisyphos-searxng` |
| Ses | `/opt/sisyphos-speech` (`releases/<commit>`, `files/` modeller) | `sisyphos-speech.socket` (ilk istekte `sisyphos-speech.service`) |
| Doktor | Gateway sürümünün içinde; komut `/usr/local/bin/sisyphos-doctor` | `sisyphos-doctor.socket` (soru başına bir `sisyphos-doctor@.service`), `sisyphos-doctor-probe.timer` |

## Kurulum, güncelleme, geri alma

Kurulum betikleri `sudo` ile, yani root olarak çalışır. Kurulacak sürümü commit'in 40 karakterlik tam kimliğiyle verirsiniz. Depo sahibi o commit'i `git archive` ile dışa aktarır ve betik yalnızca bu kopyayı kurar; root olarak depo dizininde git veya Python çalıştırılmaz. Betik kendisini de o commit'teki kopyasıyla karşılaştırır ve yerel bir değişiklik varsa kurulum başlamadan durur. Betikler güvenlik duvarına, Docker'a ve `:25565` dinleyicisine dokunmaz; dışarıya açmak ayrı bir adımdır ve elle yapılır.

| | İlk kurulum | Güncelleme | Geri alma |
|---|---|---|---|
| Router | `sudo deploy/install-router.sh <commit>` | aynı komut; değişen bir şey varsa sorar | yeni sürüm yanıt vermezse kendiliğinden |
| Panel | router'dan sonra `sudo deploy/install-panel.sh <commit>` | aynı komut | başarısız olursa kendiliğinden; elle: `/var/backups/llama-swap/panel-previous` |
| Gateway ve edge | önce `deploy/host.env` dosyasını oluşturun (örnek: `deploy/host.env.example`), sonra `sudo deploy/install-gateway.sh <commit>` | aynı komut, yeni commit ile | `sudo deploy/install-gateway.sh --rollback` |
| SearXNG | `sudo deploy/install-searxng.sh` | aynı komut | sağlık denetimi başarısız olursa kendiliğinden |
| Ses | gateway'den sonra `sudo deploy/install-speech.sh <commit>` | aynı komut | sesli deneme başarısız olursa kendiliğinden |

**Gateway.** Betik her sürümü `/opt/sisyphos-gateway/releases/<commit>` altına, karma değerleri sabitlenmiş paketlerle kurar. PKI'yı yalnızca bir kez oluşturur. Edge ayarını önce hazırlayıp `nginx -t` ile dener; `current` bağlantısını ancak bundan sonra değiştirir. Sürüm değişirken sırasıyla şunlar olur:

1. Çalışan gateway durdurulur.
2. Veritabanı (`gateway.sqlite`) ve değişecek dosyalar `/opt/sisyphos-gateway/rollback` altına kopyalanır.
3. Yeni sürüm başlatılır ve gateway'in soketi en çok 30 saniye boyunca yoklanır.
4. Yanıt gelirse, bu sürüm ve geri alma yedeğinin gösterdiği sürüm dışındaki eski sürümler silinir.

Yoklama gateway'in `/api/v1/hello` adresine sertifika başlığı olmadan istek atar ve 401 ile kendi `unauthorized` kodunu bekler (500 veren bozuk bir sürüm geçmez); edge için sertifikasız istemciye 400 beklenir. Gateway yanıt vermezse betik hata ile çıkar; `journalctl -u sisyphos-gateway -n 50` komutunu ve geri alma komutunu yazar. Kurulumdan önce kapalı olan gateway kapalı kalır. Aynı sürümü yeniden kurmak mevcut yedeği silmez. Yedek her zaman çalıştığı bilinen son sürüme aittir: değiştirilen sürüm, kurulumundan sonra yoklamayı geçip `.good` işareti aldıysa veya gateway değiştirilmeden hemen önce yoklamaya yanıt veriyorsa yedek yenilenir; aksi halde (örneğin yoklamayı geçemeyen bir sürümün üzerine yenisi kurulurken) eski yedek korunur ve betik bunu yazar. Edge'in servis dosyası değiştiyse ve edge çalışıyorsa, betik edge'i `reload` ile değil, yeniden başlatarak devreye alır; çünkü `reload` eski sandbox ayarlarını korur ve yeni ayarın hatası ancak bir sonraki açılışta ortaya çıkar. Ardından `127.0.0.1:25565` adresine TLS bağlantısı kurulabildiğini denetler. Edge açılmazsa önceki servis dosyasını geri koyar, bunu açıkça yazar ve hata ile çıkar; sürümün geri kalanı kurulu kalır.

`sudo deploy/install-gateway.sh --rollback` dosyaları, `current` bağlantısını ve veritabanını yedekten geri koyar, gateway'i yeniden başlatır ve yoklar. Yeni sürüm veritabanını yeni şemaya çevirmiş olabilir ve eski sürüm bu şemayı okuyamaz; bu yüzden veritabanı da eski haline döner. **Güncellemeden sonra yazılan mesajlar kaybolur.** Betik bunu söyler ve devam etmek için `yes` yazmanızı ister. Geri alınan veritabanının kopyası `/opt/sisyphos-gateway/rolled-back/<zaman>/` altında saklanır; hiçbir zaman üzerine yazılmaz. Geri alınan veritabanı güncellemeden öncesine ait olduğu için, betik gateway başlamadan önce şu anki veritabanındaki cihaz durumunu ona taşır (yalnızca `devices` tablosu, sertifika parmak izine göre): güncellemeden sonra iptal ettiğiniz telefon iptal kalır, sonradan eşleştirdiğiniz telefon çalışmaya devam eder. Şu anki veritabanı yoksa ya da okunamıyorsa betik bunu açıkça yazar, geri yüklenecek veritabanının yetkilendireceği telefonları listeler ve ikinci bir onay (`authorize`) ister. Onay vermezseniz hiçbir şey değişmez: şu anki sürüm ve veritabanı yerinde kalır. Yedek yoksa veya bu sürüm zaten geri alınmışsa betik hiçbir şey yapmadan durur.

**Panel.** `sudo deploy/install-panel.sh <commit>` şunları yapar:

1. `admin/` klasörünü commit'ten dışa aktarır.
2. Şu anki dosyaları ve servis dosyasını `/var/backups/llama-swap/panel-previous` altına yedekler.
3. `sisyphos-doctor` grubu yoksa açar (servis dosyası onu ister), yeni dosyaları `/opt/llama-swap-admin` içine koyar. `requirements.txt` değiştiyse yeni paket sürümlerini `venv`'e kurar; değişmediyse `venv`'e dokunmaz.
4. Paneli yeniden başlatır ve `http://127.0.0.1:11435/api/backend-options` adresini yoklar. Bu adres panelin kendi başına yanıtladığı bir yoldur; llama-swap kapalı olsa da iyi bir güncelleme geri alınmaz. Eski panel o adrese 2xx ile yanıt veriyorsa yenisi de 2xx vermelidir.

Panel yanıt vermezse eski dosyaları, servis dosyasını ve paket sürümlerini geri koyar. `/etc/llama-swap`, panelin veritabanı ve llama-swap'e dokunmaz. Depodaki servis dosyasında gerçek Tailscale değerleri yoktur, yalnızca yer tutucular vardır: kurulu dosyadaki tüm `Environment="LLAMA_ADMIN_..."` satırları (`LLAMA_ADMIN_PANEL_HOSTS`, `LLAMA_ADMIN_LAN_NETWORKS`, `LLAMA_ADMIN_ALLOWED_ORIGINS` ve sizin eklediğiniz diğerleri) güncellemede olduğu gibi korunur; depodaki servis dosyasında olmayan bir satır da silinmez. İlk kurulumdan sonra `/etc/systemd/system/llama-swap-admin.service` içindeki `TAILSCALE_IP` ve `TAILNET_NAME` yer tutucularını bu makinenin değerleriyle değiştirin, ardından `sudo systemctl daemon-reload && sudo systemctl restart llama-swap-admin` çalıştırın.

**Router.** `sudo deploy/install-router.sh <commit>` llama-swap'ı, servisini ve temizliği kurar; ikilisi ve servis dosyası değişmediyse router yeniden başlamaz (sürüm yükseltme: "Yeni makine" bölümü). `config.yaml` panelin yapılandırma ekranından değişir; yedekleri `/etc/llama-swap/backups/` altındadır.

**Çöken modelin artıkları.** llama-swap yalnız kendi başlattığı işlemi tanır. İki kartlı bir vLLM modelinin ilk işlemi çökerse işçileri yaşamaya devam edip iki kartın belleğini de tutabilir; o zaman başka model açılmaz ve modeli panelden kaldırmak da işe yaramaz. `llama-swap-sweep.timer` 30 saniyede bir, router'ın servisinde ilk işlemi ölmüş süreç grubu arar, 10 saniye sonra hâlâ duruyorsa kapatır. Çalışan modellere dokunmaz. Ne yaptığı: `journalctl -u llama-swap-sweep`.

**SearXNG.** Konteyner görüntüsü betiğin içinde karma değeriyle sabitlenmiştir. Betik önce yeni ayarları yanına hazırlar ve `docker pull` çalıştırır; ancak ondan sonra eski konteyneri ve ayarları saklayarak geçişi yapar. Aynı anda iki kurulum çalışmaz (kilit). Yeni konteyner sağlık denetimini geçene kadar eskisi saklanır. Denetim başarısız olursa, betik Ctrl-C ile veya bağlantı kopmasıyla kesilirse ya da kabuk bir hata verirse eskisini geri koyar ve geri konan konteynerin de gerçekten yanıt verdiğini denetler; vermiyorsa bunu açıkça yazar.

**Edge günlükleri.** Geçerli sertifikası olmayan istekler istek satırı olmadan, kısa bir satır olarak kaydedilir; doğrulanmış cihazların istekleri tam satırla kaydedilir. `logrotate` günde bir çalışır. `maxsize 50M` bir günlük dosyasını yaklaşık 50 MB ile sınırlar (üstüne en çok bir günlük büyüme eklenebilir).

## Telefon eşleştirme ve iptal

```bash
sudo sisyphos-pair add --name telefon     # terminalde bir QR gösterir; pencere 120 saniye açık kalır
sudo sisyphos-pair list
sudo sisyphos-pair revoke telefon         # açık bağlantı en geç 30 saniyede kapanır
```

Eşleştirme akışı (QR'ı okutma, anahtar özetini terminalde onaylama) [android/README.md](android/README.md) dosyasında anlatılır. `sisyphos-pair` komutu, gateway kurulurken `/usr/local/sbin/` altına bağlanır. Sunucu sertifikasını yenilemek için `sudo sisyphos-pair renew-server` çalıştırın, ardından `sudo systemctl reload sisyphos-edge`.

## Sunucu doktoru

```bash
sisyphos-doctor                                   # sağlık raporu, modelsiz, 2 saniye kadar
sisyphos-doctor --json
sisyphos-doctor sor "Wi-Fi neden çalışmıyor?"     # rapor, sonra yerel modelin cevabı
sisyphos-doctor sor                               # devam soruları sorulabilen konuşma
```

Sorunları sabit kurallar bulur, model yalnızca açıklar. Model üç salt okunur araç çağırabilir (`server.check`, `server.service`, `server.logs`) ve komut yazamaz. Doktor kendi kullanıcısıyla, yazma, dış ağ ve Docker erişimi olmadan çalışır; konteyner listesini 5 dakikada bir root olarak çalışan, girdi almayan küçük bir görev dosyaya yazar. Komutu yalnızca deponun sahibi olan kullanıcı çalıştırabilir.

Telefonda sohbetteki **Sunucu** düğmesi açıkken model aynı raporla ve aynı salt okunur araçlarla cevap verir. Bulgular cevabın üstünde, modelden bağımsız gösterilir; model ya da doktor yokken de ne olduğu yazılır. **Sunucu** ekranındaki "Neden?" düğmesi soruyu hazırlar.

Aynı rapor panelin **Sağlık** sayfasındadır. Sayfa açılınca ve "Yenile" ile ölçer; açık duran **NOC** ekranı ise dakikada bir ölçtürür, kapanınca durur. Panel parolasız olduğu için doktordan yalnız raporu ister; soru sormak ve günlük okumak terminalde kalır. Panelin servis dosyası bu yüzden `sisyphos-doctor` grubunu taşır; grubu kurulum betikleri açar.

`install-gateway.sh` doktoru da kurar ve kurulan sürümle birlikte değiştirir. Doktor çalışmazsa betik bunu yazar, gateway etkilenmez. Doktoru olmayan bir sürüme dönülürse kapatılır. Korumalı alanı kurulu haliyle denemek için: `sudo deploy/check-doctor.sh`.

Doktor kendiliğinden de haber verir: gateway saatte bir raporu okur, ciddi ve bir dakika sonra da süren bulguları (disk arızası, çöken servis, alınamayan yedek gibi) telefona uyarı olarak gönderir. Meşgul süreç gibi rahatsızlıklar yalnız raporda kalır.

### Onarımlar

Çaresi bilinen bir bulgunun yanında telefonun **Sunucu** ekranında "Onar" düğmesi durur; ne yapılacağını söyler ve onay ister. Onaydan sonra gateway doktora yeniden sorar, bulgu duruyorsa onarımı çalıştırır ve sonucu gösterir. Onarımlar girdisiz dört systemd birimidir (`sisyphos-repair-engine`, `-speech`, `-search`, `-backup`); gateway'in kullanıcısı polkit ile yalnız bunları başlatabilir. Hangi bulguya hangi onarımın düştüğü sabit bir tablodur, model karışmaz. Panelde onarım yoktur. Kim, neyi onayladı: `journalctl -u sisyphos-gateway | grep repair`.

## Ses

```bash
sudo deploy/install-speech.sh $(git rev-parse HEAD)
sudo journalctl -u sisyphos-speech -n 50
```

Telefonda yazma alanındaki mikrofonla konuşulur; söylenen, gönderilmeden önce yazma alanına gelir. Cevapların altındaki "Sesli oku" cevabı okur, sesle sorulan sorunun cevabı kendiliğinden okunur. Ses `sisyphos-speech` servisinde, yalnız işlemcide ve yerel modellerle işlenir: tanıma Balbal v2, okuma Ahenk Cep ya da Antalia-2 Mini (telefonun ayarlarından seçilir). Ses ve metin diske ya da günlüğe yazılmaz.

Servis geçitten ayrı kurulur ve ayrı bozulur: yokken telefon mikrofonu göstermez, sohbet sürer. İlk istekte başlar, 15 dakika boş kalınca kapanıp belleği geri verir. Ağı ve yazma hakkı yoktur, soketini yalnız geçit açabilir. Kurucu modelleri `speech/files.lock` dosyasındaki SHA-256 özetleriyle indirir; yeni sürüm bir cümleyi okuyup geri yazamazsa öncekini geri koyar. Paketler değişince `deploy/make-lock.sh speech`. Modellerin ağırlıkları kendi lisanslarındadır (`files.lock` başında yazar) ve depoda değildir; Balbal'ınki ticari olmayan kullanıma açıktır.

## Yedek

```bash
sudo sisyphos-backup now                          # şimdi al (kendiliğinden her gece 04:30)
sudo sisyphos-backup list
sudo sisyphos-backup check                        # en yenisini baştan sona oku
sudo sisyphos-backup restore <yedek> <bölüm>      # gateway, panel, router ya da phone-key
```

Sohbetler, ekler, sertifikalar, panel ve router ayarları ve Android imza anahtarı tek dosyada `/mnt/2tb_ssd/sisyphos-backup` altına gider; içinde özel anahtarlar olduğu için yalnız root okuyabilir. Bir yedek ancak yeniden okunup doğrulanınca "alındı" sayılır. 14 günlük, 8 haftalık ve 12 aylık yedek saklanır; silinen bir sohbet de eski yedeklerde bu süre boyunca kalır. Modeller yedeklenmez, yeniden indirilir.

`restore` önce yedeği doğrular ve onay ister. Bugünkü dosyaları silmez, `/var/backups/sisyphos-restore/` altına taşır; yarıda kalırsa geri koyar. Yeni bir makinede sıra aşağıdaki "Yeni makine" bölümündedir. İki disk aynı makinede olduğundan yangın ya da hırsızlığa karşı arada bir dosyayı başka bir yere de kopyalayın.

## Testler

| Takım | Komut | Not |
|---|---|---|
| Gateway | `cd gateway && python -m pytest -q -p no:cacheprovider` | `gateway/.venv` içinde çalıştırın. Edge testleri geçici bir nginx başlatır (nginx yoksa atlanır). Kurulum betikleri sahte komutlarla sınanır, root gerekmez. |
| Ses servisi | `gateway/.venv/bin/python -m pytest -q -p no:cacheprovider speech/tests` | depo kökünden; model gerekmez. Gerçek modelleri her kurulumda kurucu dener. |
| Panel | `python -m pytest -q -p no:cacheprovider admin/tests` | depo kökünden; `admin/requirements.txt` paketleri ve `pytest` olan bir Python ortamı gerekir; sahte bir llama-swap kullanır |
| Android | `cd android && ./gradlew testDebugUnitTest assembleDebug` | JDK ve Android SDK 36 gerekir. |
| Panel: bağlantı yükü | `bash run_connections.sh` | Panelin geçici bir kopyasını `18435` portunda açar ve 100 canlı akış dener. Her dizinden çalışır. |
| Canlı doğrulama | `smoke_11435.py` | Gerçek modelleri yükler; bilerek çalıştırın. |

`.github/workflows/tests.yml` her push ve pull request'te gateway ve panel testlerini (Python 3.12) ve Android birim testlerini, ardından `assembleDebug` derlemesini çalıştırır. `.github/workflows/audit.yml` haftada bir, sabitlenmiş Python paketlerinde yayımlanmış bir güvenlik açığı olup olmadığına bakar; bulursa GitHub e-posta gönderir.

## Panelde sohbet ve geçmiş

Panelin **Sohbet** sayfası router'daki modellerle konuşmak içindir; sohbet geçmişi tarayıcıda saklanır. **Geçmiş** sayfası günlük istek ve GPU ölçümlerini gösterir (İstanbul saati). Bir `selector` modelinin `metadata` bölümüne `sisyphos_round_robin: <N>` yazılırsa panel, gelen istekleri o selector'ın hedef modelleri arasında sırayla dağıtır ve her hedefe aynı anda en çok N istek verir. Bunun için en az iki, birbirinden farklı hedef gerekir.

**NOC** sayfası (`#noc`) duvara ya da ikinci ekrana açılacak tam ekran görünümdür: iki kartın son bir saati, doktorun bulguları, modeller, süren ve son istekler, servisler, diskler ve dış kapıda son 24 saatte reddedilen sertifikasız bağlantıların sayısı. Her şey yolundayken gri kalır; renk yalnız bir sorun olduğunda çıkar ve yeni ölçüm gelmiyorsa bunu yazar. Model yükleme ve kaldırma, istek iptali ve router'ı yeniden başlatma oradan yapılır; geri dönüşü olmayan düğmeler ikinci bir basış ister. Adres ve istek satırı göstermez.

Aynı sayfadaki **Manzara** düğmesi ekranı canlı bir manzaraya çevirir: öndeki dağlar GPU 0'ın, arkadakiler GPU 1'in son bir saatlik yüküdür, taş "şimdi"de durur, bir model yazarken üstünden üretim hızı kadar kıvılcım kalkar. Gökyüzü sunucunun bulunduğu yerin o anki gökyüzüdür (güneş, ay ve ayın evresi hesaplanır, hiçbir yere sorulmaz). Düğme her zaman açar ve doktorun cümlesi manzarada da yazar. Sorun yokken tam ekranda üç dakika dokunulmazsa kendiliğinden gelir; durum kötüleşince ya da bir tuşa basınca NOC geri döner.

Panelin hareketleri `admin/motion.js`, taşı `admin/hill.js`, gökyüzü ve arazisi `admin/scene.js` içindedir (WebGL2; yoksa manzarasız çalışır). İşletim sisteminde "hareketi azalt" açıksa hiçbir şey yer değiştirmez.

## Yeni makine

Sistem diski bozulursa ya da makine değişirse sıra budur. Gerekenler: Ubuntu 24.04 tabanlı bir sistem, NVIDIA sürücüsü, `ika` adlı kullanıcı, `/mnt/2tb_ssd` altında veri diski ve `nginx git curl python3-venv polkitd docker.io` paketleri. Komutlar deponun kökünden çalışır; veri diski de gittiyse önce depoyu GitHub'dan alın ve modelleri yeniden indirin.

```bash
sha=$(git rev-parse HEAD)
sudo deploy/install-router.sh "$sha"
sudo deploy/install-panel.sh "$sha"
cp deploy/host.env.example deploy/host.env     # iki IP adresini yazın
sudo deploy/install-gateway.sh "$sha"
sudo deploy/install-searxng.sh
sudo deploy/install-speech.sh "$sha"
sudo systemctl enable --now sisyphos-gateway sisyphos-edge

sudo sisyphos-backup list                      # kurulum da bir yedek alır: ondan öncekini seçin
sudo sisyphos-backup restore <yedek> router
sudo sisyphos-backup restore <yedek> panel
sudo sisyphos-backup restore <yedek> gateway   # sohbetler, eşleşmiş telefonlar ve sertifikalar
```

Router modelsiz başlar; model listesi ve ayarları yedekle ya da panelden gelir. Yedekte olmayanlar: modeller ve onları çalıştıran motorlar. Model ayarları vLLM'i `/home/ika/vllm_/venv`, llama.cpp'yi `/mnt/2tb_ssd/gguf_models/llama-config` altında arar; ilki sistem diskindedir ve elle yeniden kurulur.

`install-router.sh` llama-swap'ın betikte yazan sürümünü SHA-256 özetiyle indirir. Yükseltmek için betikteki sürümü ve özeti değiştirip aynı komutu yeni commit ile çalıştırın: yalnız bir şey değiştiyse ve siz `yes` yazınca yeniden başlatır, yeni sürüm yanıt vermezse öncekini geri koyar. Var olan `/etc/llama-swap/config.yaml` dosyasına dokunmaz.

Yönetim paneline Tailscale, sunucunun loopback adresi ve serviste `LLAMA_ADMIN_LAN_NETWORKS` ile belirtilen yerel ağlar üzerinden doğrudan erişilir. Yerel ağ adresi `http://10.10.10.10:11435/`, Tailscale adresi `http://<TAILSCALE_ADRESİ>:11435/`. `/v1/` API yolları yerel ağ ve Tailscale üzerinden parolasız çalışır. Başka bir sitenin tarayıcıdan yaptığı istekler (yabancı `Origin`) reddedilir; tarayıcıda çalışan başka bir arayüz kullanacaksanız adresini servis dosyasında `LLAMA_ADMIN_ALLOWED_ORIGINS` ile (virgülle ayırarak) tanıtın. `Origin` göndermeyen istemciler (betikler, SDK'lar) etkilenmez. Panel değişikliklerinden önceki yapılandırmalar `/etc/llama-swap/backups/` içinde tutulur. Panel ve servis başlangıç betikleri `/opt/llama-swap-admin`, `/etc/llama-swap/config.yaml`, `/usr/local/bin/llama-swap`, `/etc/systemd/system/llama-swap.service`, `/etc/systemd/system/llama-swap-admin.service` ve `/etc/polkit-1/rules.d/49-llama-swap-admin.rules` yollarını kullanır.

## Yönetim paneli

Model kitaplığı llama.cpp ve vLLM modellerini ayrı gösterir. Sağ çekmecede başlangıç ayarları görsel form veya modele ait YAML ile düzenlenir. Başlangıç ayarlarının kaydı router’ın yapılandırmayı yeniden yüklemesini tetikler. Canlı istek sekmesi, :11435 üzerinden gelen yeni chat ve completion isteklerinde seçili örnekleme parametrelerini süreç yeniden başlatmadan uygular. :11345’e doğrudan gönderilen istekler kendi parametreleriyle çalışır.

Formdaki seçenek listesi motorların kendi yardım metninden üretilir (`admin/backend-options.json`). vLLM ya da llama.cpp güncellenince yeniden üretip paneli kurun:

```bash
/mnt/2tb_ssd/gguf_models/llama-config/llama.cpp-v0.7.0/build/bin/llama-server --help > /tmp/llama.txt
/home/ika/vllm_/venv/bin/vllm serve --help=all > /tmp/vllm.txt
python3 generate_options.py /tmp/llama.txt /tmp/vllm.txt --reasoning-registry /home/ika/vllm_/venv/lib/python3.13/site-packages/vllm/reasoning/__init__.py
```

İndirmeler sayfası Hugging Face’teki genel repoları sorgular. GGUF seçildiğinde ilgili parçaları, vLLM seçildiğinde safetensors ve yapılandırma dosyalarını doğrulanan repo sürümünden indirir. Dosyalar `/mnt/2tb_ssd/gguf_models/huggingface` dizininde kalır. İndirme geçmişi, canlı ayarlar ve yedi günlük GPU örnekleri `/var/lib/llama-swap-admin/observations.sqlite` dosyasında saklanır.

Aktivite geçmişi `/var/lib/llama-swap/activity.sqlite` dosyasına yazılır. İstek veya yanıt gövdelerinin saklanması kapalıdır. GPU süreç belleği, yalnızca router’da tek model hazırken NVIDIA süreçlerine göre o modele atanır. Ağırlık ve KV ayrımı motorun raporladığı değerlerden gelir. vLLM’in KV bütçesi rank başına gösterilir. Eksik metrik hücreleri boş kalır. Model ortalamaları son 24 saatteki en fazla 200 isteği kullanır.

Panel içinde canlı günlükler, yönlendirme profili seçimi, toplu unload, duraklatma/devam ve sürmekte olan istekleri iptal etme bulunur.

Model testi, seçilen modeli OpenAI chat akışı üzerinden çalıştırır. İlk çıktı süresine gerekiyorsa model yüklemesi dahildir. Motor kendi üretim hızını verirse panel onu kullanır. Akıştan hesaplanan hız tahmin olarak işaretlenir. Test geçmişi tarayıcı sekmesinde tutulur ve aynı istemle yapılan iki deneme bir referansa göre karşılaştırılabilir. Genel bakıştaki GPU grafikleri son 36 NVIDIA ölçümünü gösterir.
