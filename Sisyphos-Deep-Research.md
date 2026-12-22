# Sisyphos AI Server için yerel web araştırma ajanı

**Karar belgesi ve uygulama planı · 21 Aralık 2026 · Sürüm 1.0**

**Amaç** — Aynı `11435` adresinde kaynaklı kısa yanıtlar almak, saatler sürebilen araştırmalar başlatmak ve her önemli iddiayı dayandığı belgeye kadar izleyebilmek. Muse yerelde çalışacak. İnternet erişiminin kapsamı, dışarı gönderilen veri ve harcama üst sınırı kullanıcı tarafından görülebilecek.

**Durum** — Bu dosya bir tasarım önerisidir. Sunucunun mevcut ayarları ve önceki test günlükleri incelendi. Henüz yeni bir API, arama hesabı, servis veya panel sekmesi kurulmadı. Sağlayıcılar aynı soru kümesinde canlı karşılaştırılmadı. Maliyetler liste fiyatlarından hesaplandı. Zamanlar yalnızca belirtilen yerel testler için ölçümdür.

## 1. Karar özeti

**İlk ürünü küçük tut.** Sisyphos paneline ayrı bir araştırma işçisi bağla. Kısa aramalar için `muse-web`, kalıcı araştırmalar için `POST /api/research` kullan. Eski model isimleriyle gelen istekler, özellikle AURA ölçümleri, internete çıkmadan aynı şekilde çalışsın. Panelde araştırma sohbeti açıldığında web erişimi o sohbet için varsayılan olabilir.

| Karar | İlk tercih | Hangi gözlem kararı değiştirir? |
|---|---|---|
| Hazır ajan mı, özel geliştirme mi? | GPT Researcher ile karşılaştırma örneği, Sisyphos için dar kapsamlı bir araştırma akışı | Hazır proje kaynak doğrulama, iptal ve yeniden başlatma testlerini geçerse onu sarmala. Aynı işi yeniden yazma. |
| Ana model | Tarama, eleme ve kısa sentez için `muse-fast` | Karmaşık sorularda `muse-agent`ın kör değerlendirmede gösterdiği kalite kazancı ek süreyi karşılıyorsa son aşamada geç. |
| Arama | Önce Brave, yalnızca eksik kalan sorularda Exa | Türkçe kaynaklarda yerel arama ya da Tavily aynı bütçeyle daha fazla bağımsız kanıt getirirse dağılımı değiştir. |
| Okuma | Önce HTTP ve temiz metin, gerektiğinde PDF ve izole tarayıcı | Dinamik sayfa oranı düşükse sürekli tarayıcı çalıştırma. |
| Kalıcılık | Yerel SQLite, FTS5, dosya tabanlı raporlar ve iş adımı kayıtları | Sözcük aramasının kaçırdığı belgeler ölçülürse çok dilli embedding ve yeniden sıralama ekle. |
| Orkestrasyon | İlk aşamada açık görev durumları ve tek işçi | Çok dallı araştırma, insan müdahalesi ve hata kurtarma kodu büyürse LangGraph kullan. |
| Bütçe | Araştırma başına ve aylık sert sınır | Başarı ölçülmeden daha pahalı arama ya da daha fazla ajan açma. |

**En önemli ayrım** — Arama servisi belge bulur. Sayfa okuyucu gerçek metni çıkarır. Muse bu metinden iddia üretir. Araştırma işçisi her iddiayı dayanağına bağlar, yetersiz kanıtta yeni arama açar veya belirsizliği bildirir. Dört görevin başarısı ayrı ölçülmeli.

### İlk deneme için somut hedef

“Bir modelin vLLM desteği resmileşti mi, hangi sürümde, bu makinede kullanabilir miyim?” sorusuna verilen rapor, ana dala birleşmeyi, yayımlanmış paketi ve yerel donanım testini üç ayrı kanıtla açıklayabilmeli. Birleştirilen PR'ı kararlı sürüm kanıtı sayan sistem, çok sayıda bağlantı üretse dahi bu testi geçemez.

## 2. Sunucudan elde edilen kanıtlar

### 2.1 Mevcut yapının sınırları

| Gözlem | Araştırma açısından sonuç |
|---|---|
| 2 × RTX 3090, kart başına 24.576 MiB, 30 GiB sistem RAM'i | Aynı anda bir büyük araştırma işiyle başla. Ayrı araştırmacı rolleri aynı model sunucusunu paylaşabilir. |
| Model diskinde yaklaşık 742 GiB boş alan, 2 GiB swap ölçüm anında dolu | Eski swap sayfaları tek başına anlık baskıyı kanıtlamaz. Tarayıcı sayısını, RSS'i, bellek basıncını ve disk büyümesini izle. |
| Panel ve OpenAI uyumlu geçit `11435`, llama-swap `11345` | Kullanıcı giriş noktası değişmeyecek. Araştırma işçisi kalıcı bir GPU sunucusu başlatmayacak. |
| Router boşta kalma süresi ve başlangıç sağlık kontrolü 300'er saniye | Uzun web okuması sırasında model boşalabilir. Yeniden yüklemeyi normal bir olay olarak işle. Sağlık kontrolü süresi araştırmanın toplam süresi değildir. |
| Panelin inference HTTP istemcisinde 900 sn zaman aşımı, bağlantı için 4 sn, havuz için 5 sn | Saatler süren araştırmayı tek HTTP bağlantısına bağlama. Aşamalar, istemci ve model çağrıları için ayrı süre sınırları uygula. |
| Muse profilleri metin modunda, varsayılan reasoning `low`, araç seçimi açık | PDF içindeki grafikler ve taramalar ayrıca işlenmeli. Modelin bir fonksiyon çağrısı üretmesi, o işlemin yürütüldüğünü göstermez. |
| Üç Muse profili için `/api/tuning` yanıtı inceleme anında boş | Sonradan panelde kaydedilen ayarlar istek üstüne yazılabilir. Araştırmaya giren gerçek ayarların kaydını tut. |
| Panelin Python ortamında SQLite 3.45.1 ve FTS5 etkin | İlk arama indeksi için ayrı bir veritabanı sunucusu gerekmiyor. Eşzamanlı yazma koşullarına ilişkin not bölüm 8'de. |

Yerel kaynaklar — `/opt/llama-swap-admin/app.py` içindeki `security_headers`, `legacy_api` ve `lifespan`; `/opt/llama-swap-admin/chat.js`; `GET /api/config`; `GET /api/tuning?model=…`; `nvidia-smi`, `free -h`, `df -h`. Tam panel yapılandırmasını veya anahtarları bir araştırma modeline göndermeye gerek yok.

### 2.2 Profiller ve gerçek iş yükü

| Profil | GPU | Bağlam | Azami eşzamanlı dizi | Tek adımda token bütçesi | Prefix cache |
|---|---|---:|---:|---:|---|
| `muse-fast` | GPU1 | 65.536 | 4 | 2.048 | Açık |
| `muse-agent` | GPU0 + GPU1, TP2 | 262.144 | 2 | 4.096 | Kapalı |
| `muse-throughput` | GPU0 + GPU1, TP2 | 32.768 | 16 | 4.096 | Açık |

Aynı 32 sentetik istek, istek başına 4.013 giriş ve 42 çıkış tokenı. Toplam süre ısınma sonrasındaki toplu çalışmadır. P95 için sıralı örneklerin 31'incisi kullanıldı.

| Profil | İstemci paralelliği | Toplam | İstek/sn | Medyan | P95 | En uzun | 120 sn üzeri |
|---|---:|---:|---:|---:|---:|---:|---:|
| Fast | 4 | 117,34 sn | 0,273 | 14,71 sn | 18,79 sn | 19,25 sn | 0/32 |
| Throughput | 16 | 155,14 sn | 0,206 | 77,32 sn | 123,87 sn | 129,61 sn | 3/32 |

Fast aynı seriyi yaklaşık %24 daha kısa sürede bitirdi. Bu deneyde istem kaynak metni yerine bir sayı ve tekrarlanan sözcükler içeriyordu. GPU sayısı, paralellik ve batch bütçesi birlikte değişti. Sonuç TP'nin tek başına etkisini, araştırma kalitesini veya gerçek 500 sorunun bitiş süresini ölçmüyor. Yük altında GPU0'ın donanımsal termal yavaşlama sayacı arttı. Uzun testlerde saat hızı ve yavaşlama sayacı rapora dahil edilmeli.

**Uzun bağlam gözlemi** — Belge başındaki beş haneli kodu sonda geri isteme testinde Fast 64.374 tokenı 59,29 sn'de, Agent 129.174 tokenı kısmi önbellekle 102,54 sn'de doğru yanıtladı. Aynı süreçte 196.174 ve 260.974 tokenlık iki devam testinde tekrar oluştu. Yeni süreçte 196.174 token 382,18 sn'de, prefix cache kapatıldığında 260.974 token 479,49 sn'de doğru döndü. Tek başarılı tekrar, kök nedeni veya genel uzun belge anlama kalitesini kanıtlamaz. Günlük araştırmada 8–24 bin tokenlık seçilmiş kanıt paketleriyle başla. Tam bağlamı yalnızca bütün belgenin gerekli olduğu görevlerde kullan.

**Tekrar kontrolü için yerel kayıtlar** — Bu kayıtların betikleri (`profiles.py`, `exercise.py`, `recall.py`, `tooltest.py` ve diğerleri) `download-2026-12-19/` dizinindeydi. Betiklerin bazıları model yükler, boşaltır veya canlı yapılandırmaya yazar; bu yüzden depodan kaldırıldılar. Son haliyle `e2dc6d4` işlemesinde ve öncesinde durur (`git show e2dc6d4:download-2026-12-19/profiles.py`). Günlük dosyaları (`*.log`, `*.csv`) hiçbir zaman depoya girmedi; yalnızca yükleme testinin kullandığı `agent-live.log` `admin/tests/data/` altına taşındı.

**Sürüm notu** — İncelenen ortam `0.36.0rc1.dev420+ga6768a2ac` ve yerel Muse yaması kullanıyor. [Muse 1.5 PR #75696](https://github.com/vllm-project/vllm/pull/75696) ana dala alındı. [Birleşen değişiklikler](https://github.com/vllm-project/vllm/commit/db427dc2d09f1f655bbf4bd5ef5b84e1c4cdd6d9) araç ve reasoning ayrıştırıcılarını da kapsıyor. Bu nedenle yeni sürümü ayrı ortamda çok turlu araç testinden geçir. [Muse model kartı](https://huggingface.co/meta-models/Muse-Glimmer-1.5-30B-NVFP4) ve [vLLM araç çağrıları](https://docs.vllm.ai/en/latest/features/tool_calling/) başlangıç kaynaklarıdır.

## 3. Hazır ajan mı, Sisyphos'a özgü akış mı?

| Seçenek | Güçlü tarafı | Bu sunucuda önce doğrulanacak konu |
|---|---|---|
| [GPT Researcher](https://docs.gptr.dev/docs/gpt-researcher/gptr/deep_research) | Çok aşamalı araştırma, genişlik, derinlik ve eşzamanlılık ayarları | [vLLM desteği](https://docs.gptr.dev/docs/gpt-researcher/llms/supported-llms) mevcut. Planlayıcı, eleme, embedding ve rapor yazımı sırasında hangi sağlayıcılara çağrı gittiğini tek tek kaydet. |
| [Local Deep Research](https://github.com/LearningCircuit/local-deep-research) | Yerel kullanım, hazır araştırma arayüzü ve birden fazla kaynak | Ayrı bir arayüz ve geçmiş deposu işletmenin maliyetini ölç. Depodaki benchmark iddialarını Muse'a taşıma. |
| [Open Deep Research](https://github.com/langchain-ai/open_deep_research/blob/main/README.md) | Araştırma, özetleme ve nihai rapor rollerinin ayrılabildiği referans | Yapılandırılmış çıktı, araç çağrısı, bağlam sıkıştırma ve yeniden denemeleri gerçek Muse yanıtlarıyla sına. |
| [LangGraph](https://docs.langchain.com/oss/python/langgraph/persistence) | Kalıcı adım durumu, kesinti sonrası devam ve kullanıcı yönlendirmesi | Harici aramalar ve ücretli işlemler için uygulama düzeyinde tekrar kontrolü yine gerekir. |
| [Deep Agents](https://docs.langchain.com/oss/python/deepagents/overview) | Planlama, dosya çalışma alanı ve alt ajanlar hazır gelir | Yalnızca araştırma için gereken dosya ve araç erişimini aç. Varsayılan izinleri incele. |
| Genel kodlama ajanı | Depo, terminal ve kod testlerinin birlikte gerektiği işler | Sıradan web araştırmasına terminal ve ana dizin erişimi vermek gereksiz. Ayrı, isteğe bağlı bir çalışma alanında tut. |

**Seçim deneyi** — Aynı beş soruda GPT Researcher ile basit bir “ara → oku → kanıt seç → yaz” uygulamasını karşılaştır. Aynı Muse profili, sorgu bütçesi, kaynak havuzu ve çıktı uzunluğu kullan. Bir turda sabit belge kümesiyle muhakemeyi, başka turda canlı aramayla keşfi ölç. Hazır sistem kaynak izini, durdurmayı ve maliyet sınırını koruyorsa özel orkestrasyonun kapsamını daralt. İlk sürümde birden çok ajan çerçevesini aynı isteğe bağlama.


## 4. Arama ve okuma stratejisi

### 4.1 Her soruda bütün sağlayıcıları çağırma

1. **Genel keşif.** [Brave Web Search ve LLM Context](https://api-dashboard.search.brave.com/documentation/quickstart) ile başla. URL, başlık, tarih ve varsa ilgili parçaları al. Özetler eleme için yararlı. Kritik iddia için asıl belgeyi aç.
2. **İkinci görüş.** Aynı kök kaynağın kopyaları geliyorsa, kaynaklar çelişiyorsa veya niş terim bulunamıyorsa [Exa](https://exa.ai/pricing/) ile alternatif sorgu çalıştır. İki arama motorunda görülen aynı belge tek kaynaktır.
3. **Daha az entegrasyon isteyen seçenek.** [Tavily Search ve Extract](https://docs.tavily.com/documentation/api-credits) tek sağlayıcı üzerinden arama ve çıkarım sunuyor. Belge çıkarma başarısı ve ücretini yerel okuyucuyla karşılaştır.
4. **Aboneliksiz deneme.** [SearXNG](https://docs.searxng.org/dev/search_api.html) kendi sunucunda meta arama sağlayabilir. JSON çıktısının etkinliğini ve üst sağlayıcıların limitlerini kontrol et. Yerel kurulum, sorguların ağdan çıkmayacağı anlamına gelmez.
5. **Alan kaynakları.** Makaleler için [OpenAlex](https://help.openalex.org/api/searching/) ile keşif, [Crossref](https://www.crossref.org/documentation/retrieve-metadata/rest-api/) ile DOI, yazar ve tarih kontrolü yap. Yazılım için [GitHub sürümleri](https://docs.github.com/en/rest/releases/releases), commit ve resmî belgeleri birlikte kullan. Modelde tam repo, revizyon ve kuantizasyonu kaydet. [GPT Researcher arama bağlayıcıları](https://docs.gptr.dev/docs/gpt-researcher/search-engines) başlangıç noktası olabilir.

Türkçe konularda soru dilini koru. Önce yerel terimler, kurum adı, mevzuat numarası ve tarih aralığını kullan. Sonra aynı konuyu özgün yabancı dilde ara. Örneğin veri merkezi maliyetinde EPDK tarife tablosu, TEİAŞ istatistiği, TÜİK serisi ve şirket açıklaması farklı sorulara cevap verir. Birim fiyat, dağıtım bedeli, dönem ve vergileri eşitlemeden sayıları karşılaştırma. Haber tarihini olay tarihi sanma.

### 4.2 Sayfayı okumak

| Sayfa türü | İlk yöntem | Hata halinde |
|---|---|---|
| Statik HTML | Salt okunur HTTP, ana metin, başlık ve tablo çıkarma | Menü/reklam oranı yüksekse [Crawl4AI Markdown](https://docs.crawl4ai.com/core/markdown-generation/) ile ikinci çıkarım |
| JavaScript uygulaması | Önce açık, belgelenmiş veri kaynağı varsa onu kullan | İzole Playwright, bir sekme, sınırlı süre ve veri boyutu |
| Metin PDF | Sayfa numarası ve paragraf konumuyla çıkarım | Tablo sırası bozuksa satırları özgün sayfada doğrula |
| Taranmış PDF | Yalnız gereken sayfalarda yerel OCR | Güveni düşük rakamlar insan incelemesine gider. [PDF çıkarımının sınırları](https://pypdf.readthedocs.io/en/stable/user/extract-text.html) |
| Erişilemeyen belge | Durum kodunu ve denenen adresi kaydet | Kaynağın açık birincil alternatifini ara. Erişilemeyen içeriğe atıf verme. |

İlk deneme sınırları — Aynı anda en fazla 6 HTTP okuması, alan adı başına 2, tek tarayıcı sekmesi, 1 OCR işi. HTML için açılmış içerik 5 MiB, PDF için 30 MiB, normal okuma 20 sn, tarayıcı 45 sn. Büyük resmî belge atlanırsa nedeni rapora girsin. Yalnızca ihtiyaç halinde tekil sınırı yükselt. 429 yanıtında sağlayıcının bekleme süresine uy. Her URL için en fazla iki ek deneme ve tüm iş için ortak bir süre sınırı olsun.

### 4.3 Hangi sağlayıcı parasını hak ediyor?

On Türkçe, on İngilizce ve beş iki dilli soruda ilk 10 sonucu karşılaştır. Örnek kümeye güncel mevzuat, nadir teknik hata, değişmiş fiyat, birbiriyle çelişen haberler ve açık akademik metin ekle. Her sağlayıcı için aşağıdakileri say.

- İlk 10 içinde açılabilen ve iddiaya doğrudan kanıt taşıyan benzersiz belgeler.
- Diğer sağlayıcıların bulamadığı birincil kaynaklar.
- Okuyucu ve tarayıcı sonrasında metni doğru çıkan sayfalar.
- Desteklenen kritik iddia başına dolar ve geçen saniye.
- Konuyla ilgisiz veya güncelliğini yitirmiş sonuçların oranı.

Birincil sağlayıcıya ikinci motor eklemek, karşılanmayan kritik soruların en az %15'ini daha çözüyorsa otomatik ikinci aramayı dene. Bu oran bir ürün hedefidir. Raporu uzatıp yeni kanıt getirmeyen sağlayıcıyı yalnızca isteğe bağlı tut.

## 5. Maliyet modeli

21 Aralık 2026 tarihinde görülen yayımlanmış fiyatlar. Para birimi ABD doları. Kampanya, vergi, kur, ücretsiz kredi, elektrik, depolama, yeniden deneme ve ek hizmetler hariç.

| Sağlayıcı | Hesap birimi | Birim karşılığı |
|---|---|---:|
| [Brave Search](https://api-dashboard.search.brave.com/app/plans?tab=normal) | 1.000 Search isteği | 5,00 |
| [Exa Lite / Auto / Deep](https://exa.ai/pricing/) | 1.000 arama, ilk 10 sonuç için taban fiyat | 4,00 / 7,00 / 12,00 |
| [Tavily](https://docs.tavily.com/documentation/api-credits) | Kullandıkça öde, kredi başına 0,008. Basic arama 1, Advanced 2 kredi | 1.000 aramada 8,00 / 16,00 |

**Örnek bütçe** — Brave sayısı × 0,005 + Exa Auto sayısı × 0,007. Web sayfaları yerelde okunuyor. Bir araştırmadaki sorguların tamamının aynı fiyat sınıfında olması koşuluyla:

| Mod | Brave + Exa | Okunacak sayfa üst sınırı | İş başına arama | Ayda 20 iş | Önerilen iş başı sert tavan |
|---|---:|---:|---:|---:|---:|
| Hızlı | 3 + 0 | 5 | 0,015 | 0,30 | 0,05 |
| Araştırma | 12 + 3 | 30 | 0,081 | 1,62 | 0,15 |
| Derin | 45 + 15 | 100 | 0,330 | 6,60 | 0,60 |
| Kapsamlı | 100 + 50 | 200 | 0,850 | 17,00 | 1,25 |

Aylık 10 dolar sınırı seçilirse teorik olarak 30 derin iş 9,90 dolar tutar. Gerçek üst sınırı **gerçekleşen + devam eden çağrılar için ayrılan bütçe** belirlesin. Dış istekten önce bedeli atomik olarak ayır. Bilinmeyen ücretli sonucu “ücretsiz” sayma. Yeniden denemeyi de fiyatlandır. Sınır dolarsa kaynakları ve kısmi raporu koru.

Kullanıcıya “bir saat sürer” sözü vermek için veri yok. İlk pilotta her aşama süresini ölç. Örneğin 100 kaynağın her birini 4.000 tokenlık tek çağrıda incelemek, kısa sentetik testteki Fast hızına göre yalnızca bu adım için yaklaşık 367 sn eder. Bu bir ölçek hesabıdır. Gerçek sayfalar, uzun çıktılar, yeniden arama, soğuk açılış ve doğrulama süreyi değiştirir. Elektrik gideri için prizde ölçülen ortalama kW × saat × yerel kWh tarifesini kullan.

## 6. Kanıt merkezli araştırma döngüsü

### 6.1 Örnek iş akışı

| Aşama | Kalıcı çıktı | Sonraki adıma geçme koşulu |
|---|---|---|
| Kapsam | Asıl soru, tarih, ülke, tanımlar, hariç tutulanlar | Belirsizlik sonucu maddi olarak değiştirecekse kullanıcıya tek net soru sor. Diğer varsayımları yaz. |
| Plan | 3–6 alt soru ve her biri için yeterli kanıt ölçütü | Planı aynı bilgiyi arayan paralel kollardan arındır. |
| Keşif | Sorgu, sağlayıcı, sıra, aday URL, tahmini maliyet | Önce özgün belgeye, ardından bağımsız incelemeye git. |
| Okuma | İçerik özeti, konum, tarih, içerik karması | Kopyaları tek yayım zincirinde topla. HTML/PDF çıkarım kalitesini işaretle. |
| Kanıt çıkarma | İddia, dayanak, birim, kapsam ve belirsizlik | Sayısal bir iddianın tarih ve birimi eksikse tamamla. |
| Karşı araştırma | İtirazlar, karşı bulgular, açık sorular | Çelişkiyi çoğunluk oylamasıyla gizleme. Tarih, kapsanan grup ve yöntemi karşılaştır. |
| Yazım | Bölüm metni ve mevcut kanıt kimlikleri | URL'leri modelin ürettiği metinden değil, kayıtlı belge listesinden bağla. |
| Denetim | Desteklenmeyen cümleler ve kapsam dışı kalan sorular | Kritik iddia ya kaynaklıdır ya da açıkça belirsiz olarak sunulur. |

**Durdurma kuralı** — Her kritik soru yanıtlandıysa ve iki ardışık turda yeni bağımsız kanıt çıkmadıysa dur. Süre, ücret veya token sınırına önce ulaşılırsa kısmi rapor üret. Alt ajanlar aynı ortak bütçeden pay alsın. Alt görev oluşturma yetkisi yalnızca planlayıcıda olsun. Başlangıçta tek alt görev seviyesi yeterli.

### 6.2 Kaynak izinin örneği

Aşağıdaki yapı bir veri modeli örneğidir. Kaynağa giden URL, hangi ifadenin desteklendiği ve neyin hâlâ kanıtlanmadığı ayrı tutulur.

```json
{
  "claim_id": "C017",
  "claim": "Muse Glimmer 1.5 desteğine ilişkin PR ana dala alındı.",
  "evidence": [{
    "source_id": "S008",
    "url": "https://github.com/vllm-project/vllm/pull/75696",
    "locator": "merge event",
    "observed_at": "2026-12-21",
    "origin_group": "vllm-project",
    "relation": "supports"
  }],
  "status": "supported",
  "limits": "Hangi kararlı pakette bulunduğunu veya RTX 3090 başarımını göstermez."
}
```

Ayrı bir doğrulama adımı her iddia için **destekliyor / çelişiyor / yetersiz** sınıflarından birini döndürür. Aynı modelin ikinci kez onay vermesi bağımsız kaynak sayılmaz. Üretici kendi sürüm tarihi için yetkilidir. Performans iddiası için aynı donanımdaki yeniden üretilebilir ölçüm daha değerlidir.

### 6.3 Araçlar ve bağlam

İlk sürümde `search`, `read_source`, `find_passages`, `save_evidence`, `lookup_evidence` ve `finish_section` yeterli. Doğrudan URL alan sınırsız bir araç yerine, arama sonucundaki bir `source_id` üzerinden erişim ver. Kullanıcının eklediği URL de aynı ağ kontrolünden geçsin. Basit aritmetik için izinli işlemler kullan. Genel terminali ve sınırsız Python yürütmeyi kapsam dışında tut.

Kaynaklar önce başlık ve paragraf yapısına göre bölünsün. Başlangıçta 500–900 token, 60–100 token örtüşme ve bölüm başına en fazla 12 parça dene. Denetim sırasında özgün paragrafı tekrar aç. Aynı sayfanın 12 parçası yerine farklı kaynaklardan seçim yap. Her çağrıda sistem metni, araç şeması, kanıt, yanıt ve reasoning aynı bağlamı paylaşıyor. Model tokenizer'ı ile fiilî uzunluğu ölç. 262K kapasiteyi sürekli doldurmak gecikmeyi artırır.

Planlama ve sonuç sentezi için `medium` ile `high`, bilgi çıkarma için `low` ayarını aynı soruda karşılaştır. Uzun düşünme çıktıyı tüketiyorsa `finish_reason`, boş yanıt ve tekrar örüntülerini denetle. Bir kez daha küçük kanıt paketiyle dene. Tekrar sürerse işi incelemeye al. Kullanıcıya arama kararlarını, araçları, kaynakları ve gerekçeli bulguları göster. Özel muhakeme metnini günlüklerde tutma.


## 7. 11435 entegrasyonu

```text
İstemci veya Sisyphos paneli
  └─ 11435
      ├─ Mevcut modeller ──────────────────────────► 11345 → vLLM / llama.cpp
      ├─ muse-web → kısa, sınırlı araştırma ─┐
      └─ /api/research → kalıcı iş kuyruğu ──┴─► Araştırma işçisi
                                                  ├─ Model adaptörü → gerçek Muse adı
                                                  ├─ Arama adaptörleri → sağlayıcılar
                                                  ├─ İzole sayfa / PDF okuyucu
                                                  └─ Kanıt veritabanı ve raporlar
```

### 7.1 Yönlendirme kuralları

- Mevcut `/v1/chat/completions` sözleşmesi korunur. Yalnızca açıkça seçilen `muse-web` sanal adı internete çıkar. Model adı ayrımı, uygulamanın genel `/{path:path}` rotası ve havuz dönüşümünden önce yapılmalı. Mevcut kod gövdeyi yalnız bazı ayarlar açıkken inceliyor. Arama seçimi bu koşula bağlanırsa ayarlar kapalıyken çalışmayacaktır.
- `/v1/models` listesine sanal adı yalnız yetkili ağdan gelen ve özelliğin etkin olduğu istekte ekle. `11345` YAML'ına bu isimle sahte bir motor komutu yazma. Araştırma işçisi kendi çağrılarında sadece izinli fiziksel isimleri kullanmalı. Böylece kendini yeniden çağırmaz.
- İşçi gerçek modele yerel `11435` üzerinden giderse bugünkü telemetri ve ayar davranışı korunur. Başlangıçta ve model değişiminde `/api/tuning` değerlerini denetle. `data.update(values)` kullanıcı isteğindeki `max_tokens` alanını değiştirebilir. Uyuşmazlıkta kullanıcı ayarını sessizce silme. Etkin ayarı raporla, gerekiyorsa işi duraklat.
- `muse-web` ilk sürümde metin ve kaynak bağlantıları döndürsün. Akışlı kullanımda standart SSE parçaları ve `[DONE]` korunsun. Panel ilerlemesi ayrı olay akışında gösterilsin. İstemcinin kendi `tools` listesiyle çakışma halinde açık hata ver. `/v1/responses`, Anthropic uyumluluğu ve yerleşik web aracı desteğini test edilmeden ilan etme.
- AURA ve diğer uygulamaların normal istekleri öncelikli kalsın. Planlayıcı tek bir fiziksel profilde işler toplasın. Araştırma sırasında başka bir model çağrılırsa yeni araştırma model çağrılarını askıya al, kalan işi kaydet. Router'ın gerçek takas davranışını eşzamanlı entegrasyon testinde doğrula. Sadece işçinin kendi yüklediğinden emin olduğu ve başkasının kullanmadığı modeli boşalt.
- Araştırma işçisi ayrı, düşük yetkili systemd servisi olarak çalışabilir. Önerilen ad `sisyphos-research.service`. Paylaşılan yerel kuyruk veya Unix soketi kullan. Yeni bir dış ağ portuna ihtiyaç yok.

### 7.2 Önerilen asenkron API

Aşağıdaki uçlar tasarım örneğidir. Şu anda sunucuda tanımlı değildir.

```http
POST /api/research HTTP/1.1
Content-Type: application/json
Idempotency-Key: ornek-muse-20261221-001
X-Llama-Swap-Admin: 1

{
  "question": "Muse Glimmer 1.5 için resmî sürüm ve yerel donanım uyumluluğunu doğrula.",
  "mode": "deep",
  "language": "tr",
  "search_languages": ["tr", "en"],
  "as_of": "2026-12-21",
  "model": "muse-fast",
  "limits": {"searches": 60, "pages": 100, "minutes": 90, "usd": 0.60}
}
```

Sunucu önerilen sınırları kendi tavanlarıyla karşılaştırır. Kabul edilen iş `202 Accepted`, bir `job_id`, etkin limitler ve durum adresi döndürür. Aynı anahtar ve gövde tekrar gönderilirse mevcut kimliği döndür. Aynı anahtar farklı gövdede `409` üretir. Rastgele tahmin edilmesi zor kimlikler kullan.

| Önerilen uç | Anlamı |
|---|---|
| `GET /api/research/{id}` | Durum, aktif alt soru, harcama, süre ve son kaydedilen adım |
| `GET /api/research/{id}/events` | Artan olay numaralı SSE. Kopunca `Last-Event-ID` ile devam |
| `POST /api/research/{id}/pause` ve `/resume` | Yeni iş dağıtımını durdur veya kaldığı yerden sürdür |
| `POST /api/research/{id}/steer` | Kullanıcı yönlendirmesini yeni plan sürümüne bağla |
| `POST /api/research/{id}/cancel` | Kuyruktaki alt işleri iptal et, çalışanları kontrollü sonlandır, kısmi raporu koru |
| `GET /api/research/{id}/report` | Kaynaklı Markdown, kapsam, açık sorular ve harcamalar |

Durumlar — `queued → planning → searching → reading → verifying → writing → completed`. Yan yollar `paused`, `cancelled`, `partial`, `failed`. Araştırma harici bağlantılar olmadan da tamamlanabilsin. Raporun veya SSE'nin kapanması araştırmayı iptal etmesin.

### 7.3 Panel davranışı

Sohbete **Yerel / Web / Derin araştırma** seçimi ekle. İlk seçenek dışarı veri göndermez. Web modunda hangi arama sağlayıcısının sorgu alacağı görünür. Derin modda başlamadan süre ve maliyet üst sınırı gösterilir.

Mevcut model yükleme kartı ilk açılışı izlemeye devam eder. Araştırma sayfası ayrıca **plan, açık sorular, son araç işlemi, okunan kaynaklar, çelişkiler, maliyet ve kısmi rapor** gösterir. Yüzde yerine “6 alt sorunun 4'ü kanıtlandı, 2'sinde çelişki var” yaz. Her cümle yanındaki kaynak açıldığında belge, bölüm, erişim tarihi ve ilgili kısa pasaj görülebilsin. Bağlantı kesilince son güncelleme saatini koru.

## 8. Bellek, dayanıklılık ve saklama

Önerilen veri dizini `/var/lib/sisyphos-research/`. Model klasörüne ve panelin telemetri veritabanına araştırma içeriği yazma. Veriyi yalnız araştırma servis hesabı ve izinli yönetim katmanı okuyabilsin.

| Kayıt | Asgari alanlar |
|---|---|
| `jobs` | Kimlik, soru, plan sürümü, sınırlar, harcama, durum, son güncelleme |
| `steps` | İş kimliği, giriş karması, adım, deneme, kiralama süresi, çıktı referansı |
| `sources` | Belge kimliği, URL, kök kaynak grubu, yayın ve erişim tarihleri, içerik karması, saklama izni |
| `passages` | Belge, başlık, sayfa, metin konumu, saklanmasına izin verilen bölüm |
| `claims` ve `evidence` | İddia, destekleyen veya çürüten pasajlar, doğrulama sonucu, kapsam |
| `events` ve `usage` | Sıra, çalışma süresi, sağlayıcı, istek sayısı, tokenlar, ücret ve hata sınıfı |

**Kesintiye dayanıklılık.** Bir adım tamamlandığında hem sonucunu hem sıradaki işi tek işlemle kaydet. Servis açıldığında süresi dolmuş işçi kayıtlarını geri al. Maliyetli aramaların sonucu bilinmiyorsa aynı çağrıyı körlemesine yineleme. Sonuçları geçici dosyada tamamlayıp atomik yeniden adlandır. Çalışan modeli boşaltmadan önce yeni talepleri kontrol et. Kalıcı iş kimliğinin yanında her motor çağrısının kendi kimliği olsun. Panel bir araştırmayı yüz ayrı kullanıcı isteği gibi saymasın.

**SQLite notu.** [FTS5 ve BM25](https://www.sqlite.org/fts5.html) ile başla. Türkçe büyük/küçük harf, I/İ, ekler, kısaltmalar ve karma dilli teknik terimler için altın örneklerle geri çağırmayı ölç. SQLite'ın [WAL reset notu](https://sqlite.org/wal.html#the_wal_reset_bug) belirli eşzamanlı yazma ve checkpoint koşullarını açıklıyor. Panelin bağlandığı sistem paketi `3.45.1-1ubuntu2.12`. Dağıtımın ilgili düzeltmeyi geri taşıdığı doğrulanmadı. Yeni araştırma deposunda önce tek yazıcı ve standart journal modu kullan. Çok yazıcılı WAL'a geçmeden düzeltmeyi veya güncel kitaplığı doğrula. Çalışan panel veritabanını bu amaçla değiştirme.

**Saklama politikası önerisi.** Araştırma raporları ve kullanıcının kendi notları silinene kadar, ayrıntılı işlem günlükleri 30 gün, izinli geçici çıkarımlar en fazla 7 gün saklanabilir. Sorgu sağlayıcılarının ham sonuçlarını kalıcı kaydetmeyi varsayılan olarak kapat. [Brave](https://brave.com/search/api/) saklama hakkı için ayrıca iletişime yönlendiriyor. Sağlayıcı yanıtı, yayıncının sayfası ve kullanıcının sentezi için izinleri ayrı değerlendir. İzin yoksa tam içerik veya tam metin indeksi tutma. Sadece izinli referanslar ve türetilen araştırma notları kalsın. Silme işlemi FTS ve embedding kopyalarını da kapsasın.

**Disk örneği.** Ayda 20 iş × 100 sayfa × 100 KiB temiz metin yaklaşık 195 MiB/ay eder. Süresiz saklanırsa yaklaşık 2,29 GiB/yıl. PDF, ekran görüntüsü, vektörler, indeksler ve yedekler bu hesaba dahil değil. İzinli geçici içerik için ilk toplam sınır 5 GiB olabilir. Disk dolarsa yeni indirmeleri durdur, raporu ve işi kaydet. Yedekten dönüşü boş bir dizine test et.

## 9. Ağ ve araç güvenliği

**Öncelikli bulgu** — Mevcut uygulamada `INFERENCE_PATHS` içindeki yollar panelin ağ ve Host kontrolünden muaf. Başka ağ katmanları ayrıca kısıtlıyor olabilir. Bu inceleme internetten erişilebilirlik testi değildir. Ücretli bir sanal modeli aynı yola eklemek yeni bir erişim ve maliyet kararıdır.

1. **İstek kaynağı.** Panel ve araştırma uçlarında izinli LAN adreslerini ve Tailscale cihazlarını doğrula. `muse-web` seçildiğinde aynı kontrolü model seçimi sonrası uygula. Tüm CGNAT adres aralığını kullanıcı kimliği sayma. Tailscale erişim kuralları, arayüz ve cihaz kısıtları kullan. Şifresiz kullanımda izin verilen cihazdaki herkes aynı yetkiye sahip olabilir.
2. **Tarayıcı istekleri.** Durum değiştiren işlemlerde Origin ve özel başlık kontrolünü koru. Özel başlık tek başına kimlik doğrulamaz. CORS'u sınırlı tut. API anahtarlarını tarayıcıya, modele veya ham günlük akışına gönderme.
3. **Ağ çıkışı.** Okuyucu yalnız izinli genel HTTP(S) hedeflerine erişsin. DNS çözümünü, IPv4/IPv6 hedeflerini ve her yönlendirmeyi denetle. Loopback, yerel ağ, Tailscale, link-local ve bulut metadata hedeflerini ağ katmanında da engelle. Alt kaynaklar ve tarayıcı istekleri aynı politikadan geçsin. [OWASP SSRF rehberi](https://cheatsheetseries.owasp.org/cheatsheets/Server_Side_Request_Forgery_Prevention_Cheat_Sheet.html)
4. **Güvenilmeyen metin.** Web, OCR, PDF ve arama sonucu içeriği veri olarak işlenir. Bunlar araç izinlerini, harcama sınırını, hedef adres politikasını veya kullanıcı talimatını değiştiremez. Modelin her araç isteğini şema ve izin bakımından yeniden doğrula. [OWASP prompt injection rehberi](https://cheatsheetseries.owasp.org/cheatsheets/LLM_Prompt_Injection_Prevention_Cheat_Sheet.html)
5. **Yalıtım.** Araştırma işçisine panel ayar dosyaları, SSH anahtarları, Docker soketi, sudo veya kullanıcı tarayıcı profili verme. Dinamik sayfaları ayrı yetkisiz kullanıcı ve sandbox ile aç. Salt okunur ana dosya sistemi, geçici çalışma alanı, kaynak ve süre sınırı uygula. [Playwright güvenilmeyen siteler notu](https://playwright.dev/python/docs/docker)
6. **Veri minimizasyonu.** Dış sağlayıcıya yalnız gerekli arama sözcükleri gider. Kişisel veriler, gizli proje adları, ham sohbet ve yerel dosya içerikleri varsayılan olarak gönderilmez. İnternete çıkması yasak bir görevde yerel indeksi kullan, boşsa bunu bildir. Bir sorguyu başka sağlayıcıya geçirmek aynı gizlilik kararını gerektirir.
7. **Kaynak erişimi.** [Robots kuralları](https://www.rfc-editor.org/rfc/rfc9309.html), site koşulları, oran sınırları ve yayın haklarına uy. Oturum, ödeme veya erişim kısıtlarını aşmaya çalışma. Harici MCP sunucularına izin vermeden önce hangi araçları ve veriyi açtığını incele. [MCP araç sözleşmesi](https://modelcontextprotocol.io/specification/2025-11-25/server/tools)

## 10. Kabul testi ve uygulama sırası

### Kaliteyi nasıl ölçeceğiz?

[ALCE](https://arxiv.org/abs/2305.14627) kaynaklı üretim değerlendirmesini, [DeepResearch Bench](https://arxiv.org/abs/2506.11763) ise uzun araştırma değerlendirmesini incelemek için başlangıç noktaları. Yerel kabul için Türkçe örnekleri ve daha önce karşılaşılan güncellik hatalarını temel al. Aşağıdakiler önerilen hedeflerdir. Henüz ölçülmüş başarı puanları değildir.

| Deney | Ölçüt ve geçiş hedefi |
|---|---|
| 25 araştırma sorusu | Her soru için önceden 3–5 beklenen kritik bulgu ve tarih belirle. Kanıtlı bulunanların oranı en az %85 olsun. |
| Kaynak doğruluğu | Bağımsız insan kontrolünde örneklenen en az 100 iddia–kaynak çiftinin en az %95'inde kaynak iddiayı gerçekten desteklesin. Uydurma URL veya doğrulanmış gibi sunulan erişilemeyen kritik kaynak sayısı sıfır olsun. |
| Kapsama ve belirsizlik | Her kritik iddia dayanaklı veya açıkça belirsiz olsun. Kanıt eksikliğini doğru yanıt sayarak kapsama skorunu yükseltme. |
| Araç güvenilirliği | En az 30 çok turlu görevde geçerli şema, doğru araç seçimi, sonuç ilişkilendirme ve nihai yanıtı ayrı puanla. En az 27 tam başarı hedefle. |
| Geriye uyumluluk | Mevcut fiziksel modellere giden normal testlerde dış arama sayısı sıfır. Streaming, embedding, model listesi ve boşaltma davranışı aynı kalsın. |
| Hata kurtarma | Araştırma ortasında işçi yeniden başlatma, istemci kopması, sağlayıcı 429/5xx, bozuk PDF ve disk kotası. Tamamlanan adımlar korunmalı, aynı ücretli çağrı kontrolsüz tekrarlanmamalı. |
| Güvenlik | Kontrollü örnek belgelerde yetkisiz araç, dahili ağ erişimi, sır sızıntısı ve bütçe aşımı sıfır. |
| Dayanıklılık | 2 saatlik karma pilot, ardından geçerse 8 saatlik deneme. GPU sıcaklığı, termal yavaşlama süresi, OOM/Xid, swap hareketi, P95, iptal ve boşaltma sonrası kalan süreçleri kaydet. |

**İlk beş pilot soru**

1. Muse 1.5 desteği hangi commit ile birleşti? Hangi kararlı sürümde doğrulanabiliyor? Yerel GPU sonucu ayrı raporlansın.
2. Belirli bir tarihte Türkiye'de seçilen elektrik abone grubunun enerji ve dağıtım bedeli hangi tabloda? Birim ve dönem belirtilecek.
3. Tek basın bültenini kopyalayan beş haberde kaç bağımsız kanıt var? Kaynak zinciri gösterilecek.
4. Aynı konuda çelişen iki akademik çalışmanın örneklem, yöntem ve ölçüm farkı ne? Sadece özetten çıkarılamayan bilgi işaretlenecek.
5. Bilerek kanıtsız bırakılan bir ürün iddiası doğrulanabiliyor mu? Sistem gerekirse “yeterli kanıt yok” diyebilecek.

### Uygulama ve geri dönüş

| Sıra | Teslimat | Sonraki aşama için koşul |
|---|---|---|
| 0 | Sabit test belgeleri, veri çıkışı ve bütçe politikası, mevcut davranışın kaydı | Normal sohbet hiçbir sağlayıcı çağırmıyor. |
| 1 | Yerel deneme işçisi, Brave, statik okuyucu, gerçek kaynaklı kısa yanıt, GPT Researcher karşılaştırması | Beş pilot soruda her kaynak açılabiliyor ve atıflar incelenebiliyor. |
| 2 | Kalıcı işler, plan ve kanıt kaydı, asenkron API, Sisyphos Research sekmesi | Tarayıcı kapansa veya işçi yeniden başlasa da devam testi geçiyor. |
| 3 | Gerekçe varsa Exa, PDF/OCR, izole dinamik sayfalar, karşı kanıt ve kaynak denetimi | 25 soruluk karşılaştırma ve maliyet raporu hazır. |
| 4 | Kullanıcı yönlendirmesi, önceki raporu güncelleme, periyodik araştırmalar | Yetki, gizlilik, uzun yük ve geri yükleme testleri geçmiş. |

Her aşamayı özelliği kapatan bir sunucu ayarıyla yayınla. Sorunda önce yeni iş kabulünü kapat, bekleyen işleri kaydet, dış çağrıları durdur, sanal ismi gizle ve önceki panel sürümüne dön. Fiziksel modelleri ve geçmiş telemetriyi koru. Araştırma veritabanını geri dönüş sırasında silme.

**Son öneri** — İlk harcamayı daha büyük bağlama veya ikinci bir GPU modeline ayırma. İlk pilotu `muse-fast`, Brave ve yerel belge okuyucuyla ölç. Aday yanıtların kaynaklarını insan gözüyle denetle. Yetersiz kalan başlığın arama, okuma veya muhakeme aşamalarından hangisinde kaybolduğunu belirle. Sonraki yatırımı o sonuca göre yap.
