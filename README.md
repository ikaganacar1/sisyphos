# llama-swap geçişi

Sunucudaki etkin llama.cpp override dosyası `11435` üzerinde v0.7.0-dev derlemesini başlatıyor. Paket, bu portta parolasız yönetim panelini ve mevcut OpenAI HTTP istemcileri için `/v1/...` yönlendirmesini sunar. Asıl router `11345` üzerinde çalışır. `11435/` adresinde yönetim paneli, `11345/ui/` adresinde llama-swap arayüzü açılır.

`config.legacy.yaml` mevcut INI dosyasındaki 15 modelin önizlemesidir. Kurucu eski router'ın canlı `/v1/models` çıktısından alias ve çalışan komutları alır. Böylece router'ın diskten veya önbellekten keşfettiği ek modeller de aktarılır. llama-swap genel boşta kalma süresini `globalTTL: 300` ile tanımlar.

## Sunucuda uygulama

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

Yönetim paneline Tailscale, sunucunun loopback adresi ve serviste `LLAMA_ADMIN_LAN_NETWORKS` ile belirtilen yerel ağlar üzerinden doğrudan erişilir. Yerel ağ adresi `http://10.10.10.10:11435/`, Tailscale adresi `http://100.101.152.12:11435/`. `/v1/` API yolları yerel ağ ve Tailscale üzerinden parolasız çalışır. Panel değişikliklerinden önceki yapılandırmalar `/etc/llama-swap/backups/` içinde tutulur. Panel ve servis başlangıç betikleri `/opt/llama-swap-admin`, `/etc/llama-swap/config.yaml`, `/usr/local/bin/llama-swap`, `/etc/systemd/system/llama-swap.service`, `/etc/systemd/system/llama-swap-admin.service` ve `/etc/polkit-1/rules.d/49-llama-swap-admin.rules` yollarını kullanır.

## Yönetim paneli

Model kitaplığı llama.cpp ve vLLM modellerini ayrı gösterir. Sağ çekmecede başlangıç ayarları görsel form veya modele ait YAML ile düzenlenir. Başlangıç ayarlarının kaydı router’ın yapılandırmayı yeniden yüklemesini tetikler. Canlı istek sekmesi, :11435 üzerinden gelen yeni chat ve completion isteklerinde seçili örnekleme parametrelerini süreç yeniden başlatmadan uygular. :11345’e doğrudan gönderilen istekler kendi parametreleriyle çalışır.

İndirmeler sayfası Hugging Face’teki genel repoları sorgular. GGUF seçildiğinde ilgili parçaları, vLLM seçildiğinde safetensors ve yapılandırma dosyalarını doğrulanan repo sürümünden indirir. Dosyalar `/mnt/2tb_ssd/gguf_models/huggingface` dizininde kalır. İndirme geçmişi, canlı ayarlar ve yedi günlük GPU örnekleri `/var/lib/llama-swap-admin/observations.sqlite` dosyasında saklanır.

Aktivite geçmişi `/var/lib/llama-swap/activity.sqlite` dosyasına yazılır. İstek veya yanıt gövdelerinin saklanması kapalıdır. GPU süreç belleği, yalnızca router’da tek model hazırken NVIDIA süreçlerine göre o modele atanır. Ağırlık ve KV ayrımı motorun raporladığı değerlerden gelir. vLLM’in KV bütçesi rank başına gösterilir. Eksik metrik hücreleri boş kalır. Model ortalamaları son 24 saatteki en fazla 200 isteği kullanır.

Panel içinde canlı günlükler, yönlendirme profili seçimi, toplu unload, duraklatma/devam ve sürmekte olan istekleri iptal etme bulunur.

Model testi, seçilen modeli OpenAI chat akışı üzerinden çalıştırır. İlk çıktı süresine gerekiyorsa model yüklemesi dahildir. Motor kendi üretim hızını verirse panel onu kullanır. Akıştan hesaplanan hız tahmin olarak işaretlenir. Test geçmişi tarayıcı sekmesinde tutulur ve aynı istemle yapılan iki deneme bir referansa göre karşılaştırılabilir. Genel bakıştaki GPU grafikleri son 36 NVIDIA ölçümünü gösterir.
