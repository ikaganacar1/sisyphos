# Sisyphos AI sunucusu

Tek kullanıcılı, kendi sunucunuzda çalışan yapay zekâ sunucusu. Beş parçadan oluşur:

| Parça | Ne yapar | Nerede çalışır | Kod |
|---|---|---|---|
| Router (llama-swap) | Modelleri isteğe göre yükler ve boşaltır, OpenAI uyumlu `/v1/...` sunar | `:11345` | `config.legacy.yaml`, `generate.py`, `llama-swap.service` |
| Yönetim paneli | Model, ayar, indirme, aktivite ve sohbet ekranı; `/v1/` isteklerini router'a iletir | `:11435`, kimlik doğrulaması yoktur | `admin/`, `llama-swap-admin.service` |
| Gateway | Android uygulamasının API'si: sohbet, web araması, dosya, cihaz araçları | unix soketi, internete açık değil | `gateway/` |
| Edge | Gateway'in önünde mTLS zorunlu nginx | `:25565` | `deploy/edge/`, `deploy/systemd/` |
| SearXNG | Gateway'in web araması için docker kapsayıcısı | `127.0.0.1:8890` | `deploy/install-searxng.sh` |
| Android uygulaması | Telefondaki istemci | telefon | `android/` ([android/README.md](android/README.md)) |

Tasarım belgeleri: [mobil v1 tasarımı](docs/superpowers/specs/2026-12-21-sisyphos-mobile-v1-design.md), [P4 telefon araçları tasarımı](docs/superpowers/specs/2026-12-22-p4-phone-tools-design.md), uygulama planları `docs/superpowers/plans/` altında, uzun vadeli kararlar [Sisyphos-Deep-Research.md](Sisyphos-Deep-Research.md) ve [Sisyphos-Mobile-Voice-Agents.md](Sisyphos-Mobile-Voice-Agents.md).

Bu depo herkese açıktır: gerçek IP adresi, anahtar, sertifika, `deploy/host.env`, `local.properties` ve imza anahtarı depoya girmez. Belgelerde `203.0.113.x` ve `192.0.2.x` örnek adreslerdir; yerel ağ örnekleri `10.10.10.10` kullanır.

## Nereye kurulur

| Parça | Dosyalar | Servis |
|---|---|---|
| Router | `/usr/local/bin/llama-swap`, `/etc/llama-swap/config.yaml` (yedekler `/etc/llama-swap/backups/`) | `llama-swap.service` |
| Panel | `/opt/llama-swap-admin` (kod ve `venv`), durum `/var/lib/llama-swap-admin` | `llama-swap-admin.service`, `/etc/polkit-1/rules.d/49-llama-swap-admin.rules` |
| Gateway | `/opt/sisyphos-gateway/releases/<commit>`, `current` bağlantısı, `rollback/`; ayar `/etc/sisyphos/` (`host.env`, `capabilities.yaml`, `pki/`); veritabanı `/var/lib/sisyphos-gateway/gateway.sqlite` | `sisyphos-gateway.service`, soket `/run/sisyphos-gateway/gateway.sock` |
| Edge | `/etc/sisyphos/edge/nginx.conf`, günlükler `/var/log/sisyphos-edge/` (günlük döndürme `/etc/logrotate.d/sisyphos-edge`) | `sisyphos-edge.service` |
| SearXNG | `/etc/sisyphos/searxng/settings.yml` | docker kapsayıcısı `sisyphos-searxng` |

## Kurulum, güncelleme, geri alma

Kurucular kökle (`sudo`) çalışır ve kök, depo dizininde git veya Python çalıştırmaz: işlem, geliştiricinin `git archive` ile dışa aktardığı tam işleme (40 karakterlik commit) bakar. Betikler kendilerini o işlemdeki kopyayla karşılaştırır; yerel bir değişiklik varsa durur. Güvenlik duvarına, kapsayıcılara ve `:25565` dinleyicisine dokunmazlar: dışarıya açma ayrı ve elle yapılan bir adımdır.

| | İlk kurulum | Güncelleme | Geri alma |
|---|---|---|---|
| Router ve panel | `sudo ./install.sh verified-vllm.json` (aşağıda) | panel: `sudo deploy/install-panel.sh <commit>`; router için bkz. aşağıda | panel: kendiliğinden; elle: `/var/backups/llama-swap/panel-previous` |
| Gateway ve edge | `deploy/host.env` oluşturun (`deploy/host.env.example`), sonra `sudo deploy/install-gateway.sh <commit>` | aynı komut, yeni commit ile | `sudo deploy/install-gateway.sh --rollback` |
| SearXNG | `sudo deploy/install-searxng.sh` | aynı komut | başarısız sağlık denetiminde kendiliğinden |

**Gateway.** Betik yayını `/opt/sisyphos-gateway/releases/<commit>` altında karma değeri sabitlenmiş paketlerle kurar, PKI'yı bir kez oluşturur, edge ayarını hazırlayıp `nginx -t` ile dener, ancak ondan sonra `current` bağlantısını değiştirir. Yayın değişirken gateway durdurulur, veritabanı (`gateway.sqlite`) ve değişen dosyalar `/opt/sisyphos-gateway/rollback` altına kopyalanır, yeni yayın başlatılır ve gateway'in soketi 30 saniyeye kadar yoklanır. Yanıt gelmezse betik hata ile çıkar ve `journalctl -u sisyphos-gateway -n 50` ile geri alma komutunu yazar. Kurulumdan önce durmuş bir gateway durmuş kalır. Aynı yayını yeniden kurmak eski yedeği korur.

`sudo deploy/install-gateway.sh --rollback` dosyaları, `current` bağlantısını ve veritabanını yedekten geri koyar, gateway'i yeniden başlatır ve yoklar. Yeni yayın veritabanını yeni şemaya taşımış olabilir ve eski yayın bunu okumaz; bu yüzden veritabanı da geri gelir ve **güncellemeden sonra yazılan mesajlar kaybolur**. Betik bunu yazar ve `yes` onayı ister (kaybolan veritabanı `rollback/after-upgrade/` altında saklanır). Yedek yoksa geri alma reddedilir.

**Panel.** `sudo deploy/install-panel.sh <commit>` `admin/` klasörünü işlemden dışa aktarır, mevcut dosyaları ve servis dosyasını `/var/backups/llama-swap/panel-previous` altına yedekler, yeni dosyaları `/opt/llama-swap-admin` içine koyar, `requirements.txt` değiştiyse yalnız o zaman venv'e yeni sürümleri kurar, paneli yeniden başlatır ve `http://127.0.0.1:11435/api/status` adresini yoklar. Yanıt gelmezse eski dosyaları, servis dosyasını ve paket sürümlerini geri koyar. `/etc/llama-swap`, panelin veritabanı ve llama-swap'e dokunmaz. Servis dosyasındaki `LLAMA_ADMIN_PANEL_HOSTS` satırı, depoda yalnız yer tutucular bulunduğu için, kurulu dosyadakiyle korunur: ilk kurulumdan sonra `/etc/systemd/system/llama-swap-admin.service` içindeki `TAILSCALE_IP` ve `TAILNET_NAME` yer tutucularını bu makinenin değerleriyle değiştirip `sudo systemctl daemon-reload && sudo systemctl restart llama-swap-admin` çalıştırın.

**Router.** llama-swap ikilisi ve `config.yaml` panelden değil, `install.sh` ile ve panelin yapılandırma ekranıyla yönetilir; güncelleme için elle yeni sürümü indirip `/usr/local/bin/llama-swap` üzerine koymak ve `config.yaml` yedeğine bakmak gerekir (otomatik bir güncelleme betiği yoktur).

**SearXNG.** Görüntü, betiğin içinde karma değeriyle sabitlenmiştir. Betik eski kapsayıcıyı ve ayarları yeni kapsayıcı sağlık denetimini geçene kadar saklar; denetim başarısız olursa veya betik INT/TERM ile kesilirse eskisini geri koyar.

**Edge günlükleri.** Geçerli sertifikası olmayan istekler kısa bir satır olarak yazılır (istek satırı yok); doğrulanmış cihazların tam satırı tutulur. `logrotate` günlük çalışır; `maxsize 50M` bir günlüğü yaklaşık 50 MB ile sınırlar (üstüne en çok bir günlük büyüme eklenir).

## Telefon eşleştirme ve iptal

```bash
sudo sisyphos-pair add --name telefon     # terminalde QR; pencere 120 saniye açık
sudo sisyphos-pair list
sudo sisyphos-pair revoke telefon         # açık bağlantı en geç 30 saniyede kapanır
```

Ayrıntılı akış (QR'ı okutma, anahtar özetini terminalde onaylama) [android/README.md](android/README.md) içindedir. `sisyphos-pair`, `sisyphos-gateway` kurulumu sırasında `/usr/local/sbin/` altına bağlanır; sunucu sertifikasını yenilemek için `sudo sisyphos-pair renew-server`, ardından `sudo systemctl reload sisyphos-edge`.

## Testler

| Takım | Komut | Not |
|---|---|---|
| Gateway | `cd gateway && python -m pytest -q -p no:cacheprovider` | `gateway/.venv` içinde; edge testleri geçici bir nginx başlatır (yoksa atlanır); kurulum betikleri sahte komutlarla sınanır, kök gerekmez |
| Android | `cd android && ./gradlew testDebugUnitTest assembleDebug` | JDK 17 ve Android SDK 36 gerekir |
| Panel yükleme ayrıştırıcısı | `python3 test_loading.py` | `admin/tests/data/agent-live.log` kaydını okur |
| Panel bağlantı yükü | `bash run_connections.sh` | geçici bir panel kopyasını `18435` portunda açar, 100 canlı akış dener; her dizinden çalışır |
| Canlı doğrulamalar | `verify_vllm.py`, `verify_router.py`, `smoke_11435.py` | gerçek modelleri yükler; yalnızca kurulum sırasında veya bilerek çalıştırın |

`.github/workflows/tests.yml` her push ve pull request'te gateway testlerini (Python 3.12) ve Android birim testlerini ile `assembleDebug` derlemesini çalıştırır.

## Panel ve sohbet

Panelin **Sohbet** sayfası router'daki modellerle konuşmak içindir; sohbet geçmişi tarayıcıda saklanır. **Geçmiş** sayfası günlük istek ve GPU ölçümlerini gösterir (İstanbul saati). Bir `selector` modeli `metadata` içinde `sisyphos_round_robin: <N>` taşırsa panel, istekleri hedef modeller arasında dönüşümlü dağıtır ve her hedefe aynı anda en çok N istek verir (en az iki, birbirinden farklı hedef gerekir).

## İlk kurulum: router ve panel

Sunucu oturumu NVIDIA aygıtlarına, systemd'ye ve indirme ağına erişebilmelidir. Keşifte iki RTX 3090 ve ayrıca GPU 0'ı kullanabilen ayrı bir `llama-qwen36-3090.service` bulundu. Başlatmadan önce `nvidia-smi` ile GPU'ların boş olduğuna bakın.

Aşağıdaki komutları paket dizininden, model ve vLLM'e erişebilen `ika` hesabıyla çalıştırın.

```bash
vllm=/home/ika/vllm_/venv/bin/vllm
model=/mnt/2tb_ssd/gguf_models/Qwen3.8-27B-INT8-W8A16-MTP
repo=lued/Qwen3.8-27B-INT8-W8A16-MTP

"$vllm" --version
"$vllm" serve --help=all
hf download "$repo" --local-dir "$model"
hf cache verify "$repo" --local-dir "$model"
python3 verify_vllm.py --output "$PWD/verified-vllm.json"
sudo ./install.sh "$PWD/verified-vllm.json"
```

`verify_vllm.py` geçici bir loopback portu kullanır. Önce istenen FP8 ve 262144 bağlamla FLASHINFER dener. Bellek hatasında KV türünü ve bağlamı sırayla değiştirir. Dikkat backend'i uyumsuzsa FLASH_ATTN dener. Başarılı bir reasoning yanıtı ve GPU temizliği gördüğünde kesin komutu JSON'a yazar. Model kartındaki Mamba, prefix caching veya PCIe ayarları gerekirse önce logu inceleyin ve `--env AD=DEĞER` veya sondaki `--` aracılığıyla ek seçenekleri doğrulama komutuna ekleyin. [Model kartı](https://huggingface.co/lued/Qwen3.8-27B-INT8-W8A16-MTP)

Kurucu GitHub Linux amd64 varlığının SHA-256 değerini denetler, eski dosyaları `/var/backups/llama-swap/` altına yedekler ve yeni YAML'ı llama-swap ikilisiyle doğrular. Canlı geçişte önceki model kataloğunu, Qwen reasoning yanıtını, embedding modeline otomatik takası, unload sonrası GPU taban değerine dönüşü ve panel erişimini kontrol eder. Geçiş denetimi başarısız olursa önceki servisi geri başlatır. Kurulum dosyaları teşhis için diskte kalır.

Yönetim paneline Tailscale, sunucunun loopback adresi ve serviste `LLAMA_ADMIN_LAN_NETWORKS` ile belirtilen yerel ağlar üzerinden doğrudan erişilir. Yerel ağ adresi `http://10.10.10.10:11435/`, Tailscale adresi `http://<TAILSCALE_ADRESİ>:11435/`. `/v1/` API yolları yerel ağ ve Tailscale üzerinden parolasız çalışır. Panel değişikliklerinden önceki yapılandırmalar `/etc/llama-swap/backups/` içinde tutulur. Panel ve servis başlangıç betikleri `/opt/llama-swap-admin`, `/etc/llama-swap/config.yaml`, `/usr/local/bin/llama-swap`, `/etc/systemd/system/llama-swap.service`, `/etc/systemd/system/llama-swap-admin.service` ve `/etc/polkit-1/rules.d/49-llama-swap-admin.rules` yollarını kullanır.

## Yönetim paneli

Model kitaplığı llama.cpp ve vLLM modellerini ayrı gösterir. Sağ çekmecede başlangıç ayarları görsel form veya modele ait YAML ile düzenlenir. Başlangıç ayarlarının kaydı router’ın yapılandırmayı yeniden yüklemesini tetikler. Canlı istek sekmesi, :11435 üzerinden gelen yeni chat ve completion isteklerinde seçili örnekleme parametrelerini süreç yeniden başlatmadan uygular. :11345’e doğrudan gönderilen istekler kendi parametreleriyle çalışır.

İndirmeler sayfası Hugging Face’teki genel repoları sorgular. GGUF seçildiğinde ilgili parçaları, vLLM seçildiğinde safetensors ve yapılandırma dosyalarını doğrulanan repo sürümünden indirir. Dosyalar `/mnt/2tb_ssd/gguf_models/huggingface` dizininde kalır. İndirme geçmişi, canlı ayarlar ve yedi günlük GPU örnekleri `/var/lib/llama-swap-admin/observations.sqlite` dosyasında saklanır.

Aktivite geçmişi `/var/lib/llama-swap/activity.sqlite` dosyasına yazılır. İstek veya yanıt gövdelerinin saklanması kapalıdır. GPU süreç belleği, yalnızca router’da tek model hazırken NVIDIA süreçlerine göre o modele atanır. Ağırlık ve KV ayrımı motorun raporladığı değerlerden gelir. vLLM’in KV bütçesi rank başına gösterilir. Eksik metrik hücreleri boş kalır. Model ortalamaları son 24 saatteki en fazla 200 isteği kullanır.

Panel içinde canlı günlükler, yönlendirme profili seçimi, toplu unload, duraklatma/devam ve sürmekte olan istekleri iptal etme bulunur.

Model testi, seçilen modeli OpenAI chat akışı üzerinden çalıştırır. İlk çıktı süresine gerekiyorsa model yüklemesi dahildir. Motor kendi üretim hızını verirse panel onu kullanır. Akıştan hesaplanan hız tahmin olarak işaretlenir. Test geçmişi tarayıcı sekmesinde tutulur ve aynı istemle yapılan iki deneme bir referansa göre karşılaştırılabilir. Genel bakıştaki GPU grafikleri son 36 NVIDIA ölçümünü gösterir.
