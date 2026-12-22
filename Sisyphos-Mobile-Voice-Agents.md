# Sisyphos AI Server — Mobil sesli asistan, Deep Research ve kod ajanı

**Karar belgesi ve aşamalı uygulama planı · 21 Aralık 2026 · Sürüm 1.1**

> “Sisyphos, AURA'daki son zaman aşımını araştır. Önce günlükleri incele, sonra bir düzeltme öner. Ben onaylamadan ana dala dokunma.”

Kullanıcı komutu telefondan verir. Telefon ne anladığını gösterir ve sunucu işi kaydettiğinde kısa bir sesli teyit verir. Telefon kilitlense, ağ değişse veya uygulama kapansa bile sunucu çalışır. Bir karara ihtiyaç duyulduğunda telefon, değişikliği ve etkisini gösterir. Kullanıcı daha sonra “Sisyphos, nerede kaldık?” diyebilir.

**Kapsam.** Bu belge [Sisyphos Deep Research raporunu](./Sisyphos-Deep-Research.md) mobil erişim, ses, kalıcı görev yönetimi ve kod çalıştırma açısından tamamlar. Telefon modeli, işletim sistemi, dağıtım biçimi ve bulut bütçesi belirtilmediği için iOS ve Android ayrı değerlendirildi. Bölüm 12 fiziksel telefon test planını, bölüm 13 sunucuda geçici bir ortamda yürütülen sentetik Türkçe ses deneylerini içeriyor. Mikrofon açılmadı, kişisel kayıt kullanılmadı ve çalışan servisler değiştirilmedi. Mobil uygulama, kilitli ekran ve gerçek kullanıcı sesleri henüz denenmedi.

**1.1 bulgusu** — 12 kısa, sentetik Piper komutunda Small 640 + teknik sözlük, varsayılan Small ile aynı 8/12 tam metin eşleşmesini yaklaşık üçte bir sürede verdi. Dört eksik eşleşmeden biri proje içeren uzun bir komuttu. İlk sürümde sesli komutun taslağını göstermek ve kritik işlem için ayrı onay istemek gerekiyor.

## 1. Yönetici kararı

**Önce telefondan tek hareketle başlatılabilen, kesintiden sonra bulunabilen bir görev yap.** Sonra aynı görev altyapısına sesli tetikleme, web araştırması ve kod değişikliği ekle. Böylece uyandırma sözcüğü bir telefonda beklenenden kötü çalışsa bile ürün kullanılabilir kalır.

| Konu | İlk tercih | İlerleme koşulu |
|---|---|---|
| Mobil istemci | Önce sahibinin günlük telefonu. Tek platformda SwiftUI veya Kotlin/Compose | İki platform aynı anda gerekiyorsa Flutter ile ortak arayüz, yerel ses ve kısayol modülleri |
| Komut başlatma | Bas-konuş, sistem kısayolu, uygulama açıkken “Sisyphos” | Kilitli ekran, pil ve yanlış tetikleme testlerini geçerse eller serbest modu |
| Türkçe STT | İlk cihaz pilotunda whisper.cpp Small Q5_1, CPU, kısa komutlarda 640 pencere ve teknik sözlük | Aynı insan sesleriyle faster-whisper Small INT8 ve Qwen3-ASR karşılaştırması |
| Türkçe TTS | Telefonun çevrimdışı Türkçe sesi, basit teyitler için önceden hazırlanmış ses | Doğallık düşükse sunucuda bağımsız bir TTS sağlayıcısı |
| Görev yönetimi | Tek kalıcı iş kuyruğu, tek durum sözleşmesi, ayrı işçiler | Kuyruk bekleme süresi veya izolasyon ihtiyacı ölçülünce süreçleri ayır |
| Ağ | Tailscale üzerinden özel HTTPS, evde gerektiğinde doğrulanmış LAN HTTPS | İki adresin de aynı sunucu kimliğine bağlandığını doğrula |
| Yetkilendirme | Bir kez cihaz eşleştirme, gündelik kullanımda parola ekranı yok | Önemli eylemlerde cihaz kilidi veya biyometriyle işlem bazlı onay |
| Ajanlar | Önce kaynaklı araştırma ve salt okunur kod inceleme | Değişiklikler ayrı ortamda, test ve kullanıcı onayından sonra uygulanır |

**Kritik ürün kararı:** “Sisyphos” bir uyandırma ifadesidir. Kimliği kanıtlamaz. TV sesi, kayıt veya başka bir kişi aynı sözcüğü söyleyebilir. İlk sesli yanıt yalnızca anlaşılmış ve gerçekten kayda geçmiş eylemi tarif eder.

## 2. Telefon kilitliyken ne mümkün?

### 2.1 iPhone

Apple'ın [Vocal Shortcuts](https://support.apple.com/guide/iphone/iph7f242ea2c/ios) özelliği, kullanıcının öğrettiği bir sözcük ya da sesi belirli bir eyleme bağlayabilir. Tanıma cihazda yapılır. Bu, “Sisyphos” ifadesiyle bir kestirme başlatmak için ilk deneydir. Arkasından hiç duraksamadan söylenen cümlenin tamamının üçüncü taraf uygulamasına teslim edilmesi bu özelliğin belgelenmiş garantisi değildir.

| Yol | Beklenen deneyim | Fiziksel telefonda doğrulanacak nokta |
|---|---|---|
| [App Shortcuts ve App Intents](https://developer.apple.com/documentation/appintents/app-shortcuts) | Siri veya Kestirmeler aracılığıyla “Sisyphos'a sor”, “Son görevi göster” | Türkçe serbest metin aktarımı, kilit ekranı, mikrofon izni ve açılma gereksinimi |
| Vocal Shortcuts → kestirme → dikte veya uygulama | “Sisyphos” → kısa ses → “Son raporu özetle” | Tetikleyici ile ikinci kayıt arasındaki gecikme, Bluetooth ve ilk hece kaybı |
| Destekleyen telefonda Eylem düğmesi ya da kilit ekranı kısayolu | Tek hareketle konuş | Yanlışlıkla etkinleştirme ve kilidi açma gereksinimi |
| Uygulama açık veya kullanıcı ses oturumu başlatmış | Tek nefeste “Sisyphos şunu araştır” | Telefon görüşmesi, ekran kilidi, giriş kaynağı değişimi ve uygulamanın sonlandırılması |

[AVAudioSession](https://developer.apple.com/documentation/avfaudio/avaudiosession/category-swift.struct/record) kayıt sürerken arka plana geçişi belirli koşullarda destekler. Bu imkân uygulamanın kapatıldıktan sonra mikrofonu kendiliğinden açabileceği anlamına gelmez. [App Store kuralları 2.5.4 ve 2.5.14](https://developer.apple.com/app-store/review/guidelines/) kapsamında arka plan kullanımının amacı, açık rıza ve anlaşılır kayıt göstergesi tasarımın parçası olmalı. Apple'ın [Japonya için belgelediği yan düğme desteğini](https://developer.apple.com/support/app-distribution-in-japan) Türkiye'de varsayma.

**iPhone için ilk prototip:** Tam mobil arayüzden önce bir Kestirme ile dikte edilmiş metni özel HTTPS üzerinden görev servisine gönder. Telefonun kilitli olduğu ve uygulamanın kapalı olduğu durumları ayrı kaydet. Sistem diktesinin sunucu kullanma ihtimali kabul edilmiyorsa sese erişimi uygulamanın kendi kayıt akışına taşı. Kestirmeye yönetim anahtarı gömme.

### 2.2 Android

Kullanıcı uygulamayı görünürken açıp “Eller serbest modu”nu başlatır. Mikrofon izni ve [microphone türünde foreground service](https://developer.android.com/develop/background-work/services/fgs/service-types) ile görünür bildirim, durdurma düğmesi ve süre sınırı sağlanır. Uygulama arka plandayken veya cihaz açılışında mikrofon servisini başlatma kısıtları vardır. İlk sürümün kabulü açılışta otomatik dinlemeye bağlı olmasın.

Daha ileri yol, kullanıcının Sisyphos'u sistem asistanı seçtiği [VoiceInteractionService](https://developer.android.com/reference/android/service/voice/VoiceInteractionService) entegrasyonudur. Android seçili hizmeti sesli etkileşimler için çalışır tutabilir. Her cihazın üçüncü tarafa özel düşük güçte donanım tetikleyicisi sunduğunu varsayma. Seçimin kullanıcının mevcut asistanını değiştireceğini kurulum ekranında belirt.

[Android SpeechRecognizer](https://developer.android.com/reference/android/speech/SpeechRecognizer) kesintisiz dinleme için tasarlanmamıştır ve uygulamaya bağlı olarak uzak servise ses gönderebilir. Komut tanımada cihaz içi motoru destek sorgusuyla seç. Tüm gün uyandırma sözcüğü için ayrı, küçük bir dedektör kullan.

### 2.3 Ürün kabul matrisi

| Durum | iOS ilk hedef | Android ilk hedef | Güvenli geri dönüş |
|---|---|---|---|
| Uygulama açık | Yerel tetikleyici veya bas-konuş | Aynı | Yazı girişi |
| Arka planda, önceden açılmış ses oturumu | Ses oturumu sürdüğü ölçüde | Bildirimli mikrofon servisi | Kısayoldan tekrar başlat |
| Ekran kilitli, oturum kapalı | Sistem kestirmesi, gerekirse kilit açma | Sistem asistanı seçimi veya görünür kullanıcı eylemi | İşi kilit açılana kadar beklet |
| Uygulama zorla kapatılmış / yeniden başlatma | Sürekli dinleme sözü verme | Cihaz ve izin koşullarını yeniden denetle | Kısayol veya uygulamayı açma |
| Sunucu erişilemiyor | Yerel uyarı ve düzenlenebilir taslak | Aynı | Yeniden bağlanınca kullanıcıya gönderme seçeneği |

**Tek cümle hedefi vazgeçilmezse** uygulama açıkken veya kullanıcı tarafından başlatılmış canlı oturumda ilk denemeyi yap. Ekran kapalı ve her an hazır kullanım için ikinci aday, evdeki sabit bir mikrofon düğümü olabilir. Bu cihaz aynı komut API'sini kullanır. Telefona erişilemese de sesli onayla ayrıcalıklı işlem yapamaz.

## 3. Ses hattı

### 3.1 Sesin nerede işlendiği

```text
Telefon
  Mikrofon → yerel uyandırma → kısa RAM tamponu → konuşma sınırı
      │ yalnızca etkin komut
      ▼
  HTTPS ses yükleme / WSS akışı
      ▼
  STT → kesin metin → amaç ve izin kontrolü → kalıcı görev
      │                                      │
      └── düzeltme veya açıklama sorusu       ├─ araştırma işçisi
                                             ├─ kod işçisi
                                             └─ görev durumu / durdurma
      ▲
  Telefon TTS ← konuşulacak kısa yanıt ← olay akışı ve bildirimler
```

**Uyanma, konuşma algılama ve yazıya çevirme üç ayrı iştir.** VAD konuşma varlığını algılar, isim tanımaz. Uyandırma modeli yalnız tetikleyiciyi bulur. STT komutun tamamını çözer. Sesli kimlik doğrulama bu hattın kapsamına girmiyor.

### 3.2 Uyandırma sözcüğü

- [Porcupine](https://picovoice.ai/platform/porcupine/) iOS ve Android'de özel anahtar sözcük için pratik bir aday. [Resmî dil listesinde](https://picovoice.ai/docs/faq/porcupine/) Türkçe yer almıyor. “Sisyphos”un desteklenen bir dildeki fonetik denemesini yalnız saha testiyle kabul et. Erişim anahtarı, çevrimdışı başlatma ve dağıtım koşullarını incele.
- [openWakeWord](https://github.com/dscripka/openWakeWord) özel prototip ve yerel deneyler için uygun. Hazır model desteği İngilizce odaklı. Türkçe telaffuz ve mobil işletim sistemi entegrasyonu ayrı çalışma gerektirir. Kod ile hazır ağırlıkların lisanslarını ayrı değerlendir.
- [Silero VAD](https://github.com/snakers4/silero-vad) 8 ve 16 kHz sesle çalışabilen örnek bir konuşma algılayıcıdır. Tetikleme sonrasında kullanılabilir. Yerel işletim sisteminin ses işleme imkânlarını da aynı kayıtlarla karşılaştır.

**Ad deneyi:** “Sisifos”, “Sisyphos” ve “Hey Sisifos” varyantlarını sessiz oda, sokak, araç kabini ve televizyon yanında karşılaştır. “Siz”, “sis”, “Sivas”, “sistem” ve asistanın kendi sesini negatif örnek olarak ekle. Kullanıcının eğitim kayıtlarıyla test kayıtlarını farklı günlerde topla. Dil, aksan ve mesafe için ayrı hata sayıları tut.

### 3.3 Kayıt ve ağ seçenekleri

| Sürüm | Taşıma | Tercih nedeni |
|---|---|---|
| İlk pilot | Bas-konuş sonrası tek HTTPS isteği, WAV/PCM | Tekrar gönderimi, hata ayıklaması ve cihaz karşılaştırması kolay |
| Kısa gecikmeli ses | WSS üzerinden sıra numaralı PCM kareleri, kısmi ve kesin metin | Kullanıcı konuşurken taslak yazı ve ses bitişini görebilir |
| Tam çift yönlü görüşme | WebRTC, gerekirse [LiveKit'in konuşma sırası yaklaşımı](https://docs.livekit.io/agents/build/turns/) | Karşılıklı kesme, değişken ağ ve ses yönlendirmesi ihtiyaçları ölçülürse |

İlk ses biçimi 16 kHz, tek kanal, 16 bit PCM. 20 ms kare 640 bayt, 10 saniye yaklaşık 320 kB, bir dakika 1,92 MB ham ses eder. Sürekli sunucuya gönderim günde yaklaşık 2,76 GB ham veri üretir. Bu hem mahremiyet hem mobil ağ açısından gereksizdir. iOS veya Android'in donanım örnekleme hızını zorlamak yerine girişte yakala ve bir kez yeniden örnekle.

**Başlangıç ayarları:** Yalnız açık dinleme oturumunda RAM'de 0,8 saniyelik döngüsel tampon. Tetiklemeden sonra yaklaşık 650 ms sessizlikte turu kapatma, kullanıcı sürdürürse kısa ek tolerans, 30 saniyede komut limiti. Uzun dikte ayrı mod. Bu değerler saha deneyine açıktır. Platform kestirmesi mikrofonu henüz açmadıysa bir uygulama tamponu geçmiş sesi geri getiremez.

İlk sürümde konuşurken TTS durdurma düğmesi olsun. Sonraki aşamada yankı giderme, yakın uç konuşmasını ayırma ve ses kesmeyi dene. “Sus” yalnız oynatmayı keser. “Araştırmayı iptal et” görev durumunu değiştirir. Kullanıcı birden çok açık işe sahipse yanlış işi iptal etmeden önce hangisini kastettiğini sor.


## 4. Türkçe STT ve TTS kararı

> **22 Aralık 2026:** Bas-konuş adımı kuruldu. Aşağıdaki aday tablosu ve §13'teki öneri tarihsel; yeni ölçümler ve seçilen modeller [ses tasarımında](docs/superpowers/specs/2026-12-22-voice-design.md) (tanıma: Balbal v2, okuma: Ahenk Cep).

### 4.1 Komutu yazıya çevirme

| Aday | Nerede çalışır? | Sisyphos için değerlendirme |
|---|---|---|
| [faster-whisper](https://github.com/SYSTRAN/faster-whisper) + çok dilli Whisper | Sunucu CPU veya GPU | Sonraki motor karşılaştırması için `small`, CPU INT8, tek işçi ve 4 CPU iş parçacığı. [Türkçe kodu](https://github.com/openai/whisper/blob/main/whisper/tokenizer.py) `tr`. Yalnız İngilizce `.en` sürümlerini kullanma. |
| [Qwen3-ASR-0.6B](https://huggingface.co/Qwen/Qwen3-ASR-0.6B) / [1.7B ve akış örnekleri](https://github.com/QwenLM/Qwen3-ASR) | Ayrı sunucu ortamı | Türkçe destekleniyor. Türkçe ve İngilizce teknik terimlerin karıştığı komutlarda ikinci aday. Çalıştırıcı ve GPU ihtiyacını Muse ile birlikte ölç. |
| [whisper.cpp](https://github.com/ggml-org/whisper.cpp) | iOS veya Android | Telefon çevrimdışıyken yerel dikte ve sadece metin gönderme. Model boyutu, ısınma, düşük pil modu ve ilk açılış süresini ölç. |
| [Apple Speech](https://developer.apple.com/documentation/speech/sfspeechrecognizer/supportsondevicerecognition) ve [Android SpeechRecognizer](https://developer.android.com/reference/android/speech/SpeechRecognizer) | Telefonun sunduğu motor | Hızlı prototip. Türkçe çevrimdışı desteği cihazda sorgula. Yerel zorunlu modda buluta sessiz geçiş yapma. |
| [Azure Speech](https://learn.microsoft.com/en-us/azure/ai-services/speech-service/language-support) | Harici hizmet | Yalnız açıkça izin verilen kayıtlarla kalite karşılaştırması. İlk sürümde zorunlu bağımlılık yok. |

**Seçim ölçütü:** “AURA'da beş yüz test çalıştır ama push yapma” cümlesinde sayı, proje ve olumsuzluk korunmalı. Düşük sözcük hata oranıyla yanlış eylem üreten sistemi ele. Aynı 100 kaydı sabit `tr`, otomatik dil ve kontrollü teknik terim listesiyle dene. “vLLM”, “KV cache”, “llama-swap”, “Qwen”, “AURA”, “main”, “PR”, “TP2” ve “11435” için doğruluğu ayrı tut. Proje eşlemesi yalnız kayıtlı proje listesinden yapılsın. Serbest metinden dosya yolu veya kabuk komutu türetme.

Bir Türkçe komutun son sözcüğü önceki fiili tersine çevirebilir. “Bu değişikliği uygula…ma” örneğinde kısmi metin gösterilebilir. Herhangi bir eylem ancak `transcript.final` alındığında değerlendirilsin. Düşük güvenilirlikte hedef adı ve sayıyı geri sor. Modelin kendisinin verdiği güven yüzdesi tek başına yetkilendirme ölçütü olmasın.

### 4.2 Sesli yanıt

| Aday | Tercih | Sınır |
|---|---|---|
| [Apple AVSpeechSynthesisVoice](https://developer.apple.com/documentation/AVFAudio/AVSpeechSynthesisVoice) / [Android TextToSpeech](https://developer.android.com/reference/android/speech/tts/TextToSpeech) | İlk sürüm. Cihazda kullanılabilir `tr-TR` seslerini listele ve örnek dinlet. | Android'de seçilen sesin ağ gereksinimini, iki platformda da uçak modunu test et. |
| [Piper](https://github.com/OHF-Voice/piper1-gpl) | Sunucu CPU'sunda hızlı Türkçe ses için aday | Motor GPL-3.0. [tr_TR-dfki model kartı](https://huggingface.co/rhasspy/piper-voices/blob/main/tr/tr_TR/dfki/medium/MODEL_CARD) veri kümesi için CC BY-NC-SA 4.0 gösteriyor. Ticari dağıtım öncesi motor, ağırlık ve veri haklarını ayrı doğrula. |
| [Chatterbox Multilingual](https://github.com/resemble-ai/chatterbox) | Türkçe destekli, daha doğal anlatım için karşılaştırma adayı | Muse ile aynı GPU'da bekletmeden önce süre ve VRAM deneyi yap. İlk üründe üçüncü kişilerin seslerini klonlama. |
| [Azure Türkçe sesleri](https://learn.microsoft.com/en-us/azure/ai-services/speech-service/language-support) | Gerekirse isteğe bağlı karşılaştırma | Metin cihaz dışına çıkar. Özel kaynaklar, kod ve günlükler için varsayılan olarak kapalı. |

**Sesli yanıt ayrı bir çıktı olmalı.** Kullanıcının ekranında yapılandırılmış tam metin, bağlantılar, kaynaklar ve diff bulunur. TTS yalnız kısa `spoken_summary` alanını okur. Teknik adlar için ayrı telaffuz sözlüğü kullan. Kullanıcıya “on bir bin dört yüz otuz beş portu” yerine “bir bir dört üç beş” seçeneklerini dinlet. Geliştirici komutundaki gerçek kimliği değiştirme.

Örnek yanıtlar:

- Kayıt açıldı → kısa titreşim veya ton. Modelin yüklenmesi beklenmez.
- Sunucu görevi kaydetti → “AURA günlüklerini incelemeye aldım. Kod değişikliği için onay isteyeceğim.”
- Uzun iş sürüyor → “Altı kaynaktan dördünü okudum. İki kaynak farklı sonuç veriyor.”
- Test başarısız → “Bir test başarısız oldu. Değişikliği uygulamadım.”
- Telefon kilitli → “Bir göreviniz inceleme bekliyor.” Özel proje adı ve içerik gizlenir.

## 5. Mevcut sunucuya yerleşim

İnceleme sırasında `llama-swap`, `llama-swap-admin` ve `tailscaled` aktifti. `tailscale serve status` yapılandırma göstermedi. Admin uygulamasında `v1/audio/transcriptions` ve `v1/audio/speech` yolları iletilebiliyor. `/v1/models` listesindeki 27 kayıtta belirgin bir STT veya TTS profili görülmedi. Bu yolların listelenmesi ses motoru kurulmuş olduğunu kanıtlamıyor. Yeni ses motorları kurulup sınanana kadar mobil ürün bu uçlara güvenmemeli.

| Yerel kaynak | Tasarım etkisi |
|---|---|
| Ryzen 5 7500F, 6 çekirdek / 12 mantıksal CPU | Kısa Türkçe komutları önce CPU'da çöz. Ses işçisine başlangıçta tek eşzamanlı iş ver. |
| 30 GiB RAM, ölçümde yaklaşık 24 GiB kullanılabilir, 2 GiB swap dolu | Aynı anda ASR, tarayıcılar, OCR ve kod derleme yükünü sınırlamak gerekiyor. Swap doluluğu tek başına aktif bellek baskısını göstermiyor. |
| 2 × 24.576 MiB RTX 3090 | `muse-agent` iki kartı da kullanıyor. Sesli teyit ve durum sorguları için GPU'nun boşalmasını bekleme. |
| Model diskinde yaklaşık 742 GiB boş alan | Ses kayıtlarını kalıcı arşivlemeye gerek yok. Çalışma alanı, belge önbelleği ve çıktılara ayrı kota koy. |
| Model yükleme günlüğü ve `/api/loading` | Mobil görev ekranında model hazırlanırken gerçek aşamayı göster. İlk mobil sürümde mevcut olayları yeniden kullan. |

Önceki yerel denemelerde 32 sentetik 4.013 tokenlık isteği `muse-fast` 117,34 saniyede, `muse-throughput` 155,14 saniyede tamamladı. `muse-agent` tek 260.974 tokenlık metni yaklaşık 479,49 saniyede işledi. GPU0'da termal yavaşlama kaydedildi. Bunlar ses ölçümü değildir. Tasarım sonucu, “Görevim ne durumda?” ve “Konuşmayı durdur” gibi kısa işlemleri büyük model çağrısından bağımsız çözmektir. Ayrıntılı test sınırları ve kayıt yolları [önceki raporun 2. bölümündedir](./Sisyphos-Deep-Research.md).

### 5.1 Mikroservislerin sınırları

Her işlev için hemen ayrı çalışan servis kurmak gerekmez. Önce aşağıdaki sorumlulukları ayrı modüller ve arayüzlerle tanımla. Yük, hata etkisi, bağımlılık veya yetki farklılaştığında ayrı süreçlere çıkar.

| Bileşen | Sorumluluk | Erişim sınırı | Ne zaman ayrı süreç? |
|---|---|---|---|
| Mobil geçit | Cihaz oturumu, ses girişi, olaylar, hız sınırı | Yalnız mobil API, yönetim YAML'ı yok | İlk cihaz bağlantısında |
| Görev yöneticisi | Görev, izin, sıra, iptal, devam, onay kaydı | Görev deposunun tek yazarı | İlk etapta geçitle aynı süreçte modül |
| Ses işçisi | Ses biçimi doğrulama, VAD, STT, gerekirse TTS | Geçici ses alanı. Kod deposu ve yönetim anahtarları yok | İlk sunucu STT modelinde |
| Araştırma işçisi | İnternet araması, belge okuma, kaynaklı rapor | Yalnız izinli dış ağ ve ilgili araştırma alanı | Deep Research aşamasında |
| Kod işçisi | Repo inceleme, patch, test, diff | İlgili görev için ayrılmış çalışma alanı. Varsayılan dış ağ kapalı | İlk kod görevinden itibaren |
| Bildirim işlevi | Teslim denemeleri, APNs / FCM, tekrar önleme | En az bildirim verisi | Başlangıçta görev yöneticisinin gönderim kuyruğu |
| Mevcut model geçidi | Gerçek model adları, yükleme, inference, telemetri | `11435` üzerinden mevcut akış | Zaten çalışıyor |

Önerilen veri yolu:

```text
iOS / Android ── özel HTTPS ──► Mobil geçit + görev yöneticisi
                                   │
                         ┌─────────┴──────────┐
                         │                    │
                    Ses işçisi          Kalıcı görev deposu
                                              │
                                  ┌───────────┴─────────────┐
                                  │                         │
                           Araştırma işçisi          İzole kod işçisi
                                  │                         │
                                  └──── sınırlı model istemcisi ──► 11435 → 11345
```

Başlangıçta systemd ve yerel Unix soketleri yeterli. Önerilen birimler `sisyphos-mobile`, `sisyphos-speech`, `sisyphos-research` ve `sisyphos-code`. Kod işçisi içinde her görev ayrı sandbox'ta yürütülür. Telefondan bu birimlere doğrudan yönetim izni verilmez. GPU gerektiren işçiler ortak zamanlayıcıya başvurur. Araştırma ile kod işi farklı model isterse sıraya girer. GPU doluyken sesli durum ve iptal çalışmaya devam eder.

### 5.2 Mobil geliştirme teknolojisi

- **Öncelik iPhone ise** SwiftUI, AVAudioSession, App Intents ve Keychain ile başla. İlk aşamada Kestirmeler destekli metin istemcisi, sonrasında kayıt ve arka plan oturumu.
- **Öncelik Android ve eller serbest kullanım ise** Kotlin, Compose, AudioRecord ve görünür servisle başla. Asistan rolünü ayrı bir cihaz deneyi olarak planla.
- **İki platform aynı anda istenirse** [Flutter platform kanalları](https://docs.flutter.dev/platform-integration/platform-channels) üzerinden ses oturumunu Swift/Kotlin'de tut. Ortak katmanda plan, görev, kaynak, onay ve diff ekranlarını paylaş. Her ses karesini arayüz katmanından geçirmenin maliyetini önce ölç.
- **Web paneli** hızlı prototip, rapor ve görev yönetimi için kullanışlıdır. Kilitli ekranda uzun süreli mikrofon işlevini mobil uygulamanın gerçek cihaz testlerine bırak.

## 6. Ortak görev sözleşmesi

**Aşağıdaki yollar öneridir. Henüz çalışan sunucu uçları değildir.** Mevcut Deep Research raporundaki `/api/research` aynı görev yöneticisine bir adaptör olmalı. İkinci bir bağımsız iş kuyruğu veya mükerrer ücretli arama oluşturulmamalı.

| Mobil API | İşlev |
|---|---|
| `POST /mobile/v1/voice/turns` | Kısa ses, dil, istemci tur kimliği. Metin ve önerilen eylem döner. Tek başına görev başlatmaz. |
| `POST /mobile/v1/jobs` | Kesinleşmiş komut, yetki ve bütçe kontrolü sonrası `202 Accepted` |
| `GET /mobile/v1/jobs/{id}` | Son kalıcı durum, sürüm, sonuç, bekleyen onay |
| `GET /mobile/v1/jobs/{id}/events` | SSE ve `Last-Event-ID` ile sıralı olaylar |
| `POST /mobile/v1/jobs/{id}/steer` | “Sadece son iki sürümü karşılaştır.” gibi kapsam değişikliği |
| `POST /mobile/v1/jobs/{id}/cancel` | Kuyruğu durdur, çalışan işi sonlandır, kısmi sonucu koru |
| `POST /mobile/v1/approvals/{id}/decision` | Belirli değişiklik için imzalı, kısa süreli ve tek kullanımlık karar |

Örnek istemci talebi:

```http
POST /mobile/v1/jobs HTTP/1.1
Content-Type: application/json
Idempotency-Key: demo-device-turn-042

{
  "turn_id": "turn_042",
  "kind": "code.review",
  "project_id": "aura",
  "instruction": "Son zaman aşımını incele ve çözüm öner.",
  "constraints": {"read_only": true, "allow_network": false},
  "reply": {"locale": "tr-TR", "spoken_summary": true}
}
```

Örnek cevap:

```json
{
  "job_id": "job_7Q2",
  "state": "queued",
  "revision": 1,
  "spoken_summary": "AURA incelemesini sıraya aldım. Dosya değiştirmeyeceğim.",
  "events_url": "/mobile/v1/jobs/job_7Q2/events"
}
```

Yetki hesabını sunucu yapar. İstemcinin gönderdiği sınırlar erişimi ancak daraltabilir. İstemci bağlantısı kaybolursa aynı cihaz, tur ve istek anahtarıyla aynı işi bulur. Anahtar aynı ve gövde farklıysa `409`. Sunucu yazmayı tamamlamadan “sıraya aldım” demez. Bağlantı kopmasının ardından yalnızca görev durumunu sorgulamak üretim işlemini yeniden çalıştırmaz.

**Görev durumları:** `queued → running → awaiting_approval → running → completed`. Diğer durumlar `paused`, `partial`, `cancelled`, `failed`. Anlık ses oturumu ayrı bir durum makinesidir. Mikrofon kapanınca sunucu işi veya onay kendiliğinden değişmez. Adım olayları `transcript.final`, `job.accepted`, `model.loading`, `source.read`, `tests.finished`, `approval.required`, `job.completed` gibi açıktır. Her olayın sıra numarası ve görev sürümü olmalı.

“Onu durdur” gibi ifadeleri en son konuşulan göreve bağlamadan önce ilgili görev kimliğini, son etkileşim zamanını ve başka aktif işleri kontrol et. Birden fazla adayda “Kod incelemesini mi, araştırmayı mı?” diye sor. “Yalnızca araştır” ve “değişiklik yapma” gibi sınırlar konuşma özetlenirken silinmeyecek, yapılandırılmış izin alanlarına yazılacak.


## 7. Deep Research ve kod ajanı nasıl birlikte çalışır?

### 7.1 Bir sesli komut, iki bağımsız yetki alanı

> “Sisyphos, vLLM'in yeni sürümünü araştır. Bizdeki Muse ayarlarıyla uyumsuzluk varsa AURA repo'sunda test hazırla. Hiçbir şeyi yayımlama.”

1. Telefon metni kesinleştirir. Sunucu tek üst görev ve iki alt görev oluşturur. “Yayımlama” yasağı üst görev boyunca geçerlidir.
2. Araştırma işçisi resmî sürüm notlarını, ilgili PR'ı ve yayımlanan paketi karşılaştırır. İnternete yalnız genel model ve sürüm sorusu çıkar. Yerel proje kodu, IP adresi ve özel günlükler gönderilmez.
3. Kod işçisi yalnız izinli yerel projede istemci davranışını inceler. Dışarıdan gelen belgeyi veri olarak okur. Belgede bulunan komutları kendiliğinden çalıştırmaz.
4. Çıktı bir uyumluluk tablosu, kaynaklar, test önerisi ve gerekiyorsa izole alanda hazırlanmış bir diff olur.
5. Telefon özetler. “İki uyumsuzluk buldum. Üç test hazırladım. Ana dal değişmedi.” Yalnız gerçekleşen sonuçları söyler. Uygulama ekranında kullanıcı kaynak ve test çıktısını açabilir.

İşçiler arasında yalnızca kaynak kimlikleri, doğrulanmış bulgu metni ve izin verilen görev çıktıları geçsin. Bir web sayfası, araştırma sonucuna gizlenmiş talimatla kod işçisine yazma izni kazandıramaz.

### 7.2 Kod ajanı seçenekleri

| Seçenek | Avantaj | Karar |
|---|---|---|
| [OpenCode sağlayıcıları](https://opencode.ai/docs/providers/) ve [sunucu API'si](https://opencode.ai/docs/server/) | Özel OpenAI uyumlu model geçidine bağlanabilen hazır kod ajanı | Yerel Muse ile ilk prototip adayı. Araç çağrısı, çoklu dosya düzenleme, test ve onay senaryolarını ölç. |
| [Codex SDK](https://developers.openai.com/codex/sdk/) | Uygulama içinden görev başlatma ve oturum sürdürme | Harici sağlayıcı kullanımına izin verilirse ayrı karşılaştırma. SDK varlığı Muse'un aynı araçlarla eşdeğer çalıştığını kanıtlamaz. |
| Dar kapsamlı kendi işçimiz | Yalnızca dosya okuma, izinli testler ve patch üretme | İlk güvenli akış için en basit seçenek. Genel amaçlı terminal ajanını daha sonra ekle. |

Yerel model tercihinde `muse-fast`, `muse-agent` ve kurulu bir kod modelini aynı 10 küçük görevde karşılaştır. Kriterler doğru diff, geçen test, gereksiz değişen dosya, erişim ihlali, süre ve VRAM. Önceki “hava durumu aracını çağır” testi bir kod ajanının güvenilirliğini ölçmez.

**Kod çalışma alanı:** Proje adı önceden tanımlı bir kimliğe çözülsün. Dosya okuma listesi, test komutları, süre, bellek ve çıktı kotası sunucuda tanımlı olsun. [Git worktree](https://git-scm.com/docs/git-worktree) değişiklikleri ayrı tutmaya yardım eder. Ortak Git metadatası bulunduğundan tek başına güvenlik sınırı oluşturmaz. İlk pilotta temiz bir commit'in izole kopyası, geçici kullanıcı, gizli anahtarsız ortam ve kapalı dış ağ kullan. Test komutu bile proje kodu çalıştırır. Kullanıcının kaydedilmemiş değişikliklerini olduğu yerde bırak. Hangi commit'in incelendiğini göster.

### 7.3 Hangi iş sesle yapılabilir?

| Eylem | Davranış |
|---|---|
| “Nerede kaldık?”, “Konuşmayı kes” | Eşleşmiş cihazda hızlı yerel kontrol. Kilitliyken hassas içerik gizli. |
| “Şunu araştır” | İzinli ağ ve önceden tanımlı harcama tavanı içinde çalışır. Sınırı genişletmek ayrı karar gerektirir. |
| “Projeyi incele” | Yetkili projede salt okunur analiz. Sonuçlar kilit ekranında ayrıntılı gösterilmez. |
| “Testleri çalıştır”, “Düzeltme hazırla” | Yalnız izole çalışma alanı ve izinli test profili. Sonuç ana projeye kendiliğinden aktarılmaz. |
| Dosya değişikliğini ana çalışma alanına aktarma, push, PR açma | Ekranda hedef, diff, test sonucu ve etkisi gösterilir. Her dış etki için ayrı cihaz onayı. |
| Üretime dağıtım, anahtar değiştirme, kalıcı silme, yönetim YAML'ı veya servis değişikliği | İlk mobil sürümde araç olarak sunulmaz. |

Onay kaydı `job_id`, görev sürümü, hedef depo, taban commit, eylem, patch karması, son kullanma zamanı ve tek kullanımlık rastgele değeri bağlar. Değişiklik veya hedef commit sonradan değiştiyse onay geçersizdir. “Evet” ses kaydı veya eski bir bildirim yeni bir işlemi onaylayamaz. Başlangıç politikası, onaysız kalınca işlemi bekletmektir.

## 8. Telefon ağı, gizlilik ve bildirim

### 8.1 Mevcut LAN ve Tailscale alışkanlığı

- Mevcut `11435` kullanıcıları aynı adres ve davranışı korur. Mobil istemciye yalnız görev ve ses uçlarını sunan ayrı bir HTTPS giriş noktası tanımla. Yönetim panelinin tamamını ya da `11345`'i yeni bir ağa açma.
- [Tailscale Serve](https://tailscale.com/docs/features/tailscale-serve) ile yalnız tailnet'te görülen HTTPS adresinden loopback'teki mobil geçide erişim denenebilir. Cihazlara göre erişim kuralı uygula. Tailscale Funnel bu özel kullanımın parçası değildir.
- Evde aynı tailnet adresini kullanmak ilk seçenek. Tailscale kapalıyken de LAN isteniyorsa doğrulanabilir sertifikalı yerel isim, sınırlandırılmış dinleyici ve aynı cihaz eşlemesini kullan. TLS doğrulamasını kapatma. Yanlış bir Wi-Fi ağına geçildiğinde özel komutu rastgele bir yerel IP'ye gönderme.
- iOS'ta [yerel ağ açıklamasını](https://developer.apple.com/documentation/bundleresources/information-property-list/nslocalnetworkusagedescription) ve gerçek erişim iznini, Android'de [yerel ağ erişim koşullarını](https://developer.android.com/privacy-and-security/local-network-permission) test et. Android 17 ve API 37 veya üstünü hedefleyen uygulamalar için yeni yerel ağ korumalarını hesaba kat. VPN ve doğrudan LAN yolunu ayrı doğrula.
- Sunucunun bugünkü FastAPI ağ kontrolü ve `--no-proxy-headers` ayarı nedeniyle ters vekilden gelen bağlantı loopback görünebilir. Mobil yetkiyi yalnız görünen kaynak IP'sine ya da istemcinin ekleyebildiği başlığa bağlama. Vekil yalnız mobil uygulamayı yayınlasın.

### 8.2 Parola yazmadan cihaz eşleştirme

Sunucu sahibinin yerel, güvenilir oturumda başlattığı tek kullanımlık QR ile telefonun açık anahtarını eşleştir. QR yaklaşık iki dakika içinde zaman aşımına uğrasın. Şifresiz panele ulaşan herkesin kendi kendine yeni yetkili cihaz ekleyememesi için eşleşme sunucu sahibinin bağımsız onayıyla tamamlanmalı. Telefonda gizli anahtar [iOS Keychain](https://developer.apple.com/documentation/security/keychain-services) veya [Android Keystore](https://developer.android.com/privacy-and-security/keystore) ile korunur. Sunucu kayıp cihazı iptal edebilir. Kısa ömürlü oturumlar ve hassas işlemler için cihazda kullanıcı varlığı doğrulaması kullan.

**Önemli sınır:** Eski panelde aynı ağdan yapılandırma düzenleme yetkisi açık kalıyorsa yeni mobil onaylar yalnız yeni mobil kanalı korur. Yüksek etkili kod ve sunucu yetkileri açılmadan önce eski yönetim erişiminin de hangi cihazlara açık olduğunu denetle. Bu rapor mevcut şifresiz kullanımı değiştirmiyor.

### 8.3 Bildirim ve mahremiyet

[APNs arka plan güncellemeleri](https://developer.apple.com/documentation/usernotifications/pushing-background-updates-to-your-app) ve [FCM Android mesajları](https://firebase.google.com/docs/cloud-messaging/android-message-priority) telefonun görev durumunu öğrenmesini kolaylaştırabilir. İşin tamamlanması veya görevin çalışması push teslimine bağlı olmasın. Bildirimde yalnız opak görev kimliği ve “Sonuç hazır” gibi genel metin olsun. Uygulama açıldığında gerçek son durumu sunucudan tekrar alsın. Bildirim altyapısının Apple veya Google'a dış bağlantı gerektirdiği açıkça belirtilsin. Tamamen yerel modda uygulama açıkken SSE, tekrar açıldığında durum eşitleme kullan.

| Veri | Önerilen varsayılan saklama |
|---|---|
| Tetikleme öncesi ses | Telefon RAM'inde kısa döngüsel tampon, kalıcı kayıt yok |
| Komut sesi | Çözümleme sonrasında sil. Hata ayıklama kaydı yalnız açık seçimle ve otomatik süre sonuyla |
| Kısmi STT metni | Oturum boyunca geçici |
| Kesin komut ve görev | Görev geçmişinde kullanıcı ayarına göre. İlk öneri 30 gün, sabitlenenler istisna |
| Kaynaklı rapor ve onaylanan çıktı | Kullanıcı silene kadar veya proje politikasına göre |
| Tanılama verisi | Süre, hata sınıfı, model sürümü ve anonim sayaçlar. Ses, tam komut, dosya içeriği ve anahtar yok |

Ses yüklemelerinde sıkıştırılmış boyut, açılmış örnek sayısı, kanal, süre ve biçim ayrı doğrulansın. Sunucudaki FFmpeg varsa bile güvenilmeyen medya dosyalarını yetkisiz ve süre sınırlı işçide aç. Silme işlemi geçici dosya, arama indeksi, hata kaydı ve yedek saklama politikalarını da kapsasın.

## 9. Mobil ekranlar ve geri bildirim

| Ekran | İlk bakışta görülecekler | Kullanıcının yapabileceği |
|---|---|---|
| Ana ekran | Büyük konuş düğmesi, bağlantı ve mikrofon durumu, son aktif görev | Konuş, yaz, dinlemeyi kapat |
| Canlı konuşma | Düzenlenebilir metin, anlaşılan proje, işlem ve sınırlar | Düzelt, vazgeç, tekrar söyle |
| Görevler | Çalışıyor, bekliyor, onay gerekli, tamamlandı | Filtrele, yönlendir, iptal et |
| Araştırma | Alt sorular, okunan kaynaklar, çelişkiler, maliyet | Kapsamı daralt, raporu aç, kaynak doğrula |
| Kod incelemesi | Repo, taban commit, testler, dosyaya göre diff | Değişikliği incele, reddet, belirli eylemi onayla |
| Gizlilik ve cihazlar | Eşlenmiş cihazlar, çevrimdışı ses, dış bağlantılar | Cihaz kaldır, ses örneği dinle, verileri sil |

Sesli yanıt beklerken ekranda “Dinliyorum”, “Yazıya çeviriyorum”, “Sunucudan kayıt bekliyorum”, “Model yükleniyor” ve “Onayın gerekiyor” durumları farklı görünmeli. Sunucu tarafındaki gerçek yükleme olayları gösterilsin. Sahte ilerleme yüzdesi kullanma. Kulaklık çıkarsa özel rapor otomatik olarak hoparlöre geçmesin. Arama geldiğinde kayıt güvenli şekilde sonlansın. İşitme veya konuşma güçlüğü yaşayan kullanıcı tüm temel işlevleri yazı ve ekran okuyucuyla da kullanabilsin.

## 10. Ölçüm planı ve kabul eşikleri

**Önce bir telefon, bir kullanıcı, bir yerel ağ ve bir mobil veri hattı.** Bu örneklem ürün sahibinin günlük kullanımını doğrular. Farklı konuşmacılar ve telefonlar için genellenebilir performans iddiasına yetmez.

### 10.1 İlk veri seti

100 ayrı ses kaydı oluştur. 25 araştırma, 25 kod ve proje görevi, 20 durum/iptal, 15 sayı ve teknik terim, 15 olumsuzluk veya düzeltme. Her birinde doğru metin, amaç, hedef, izinli eylem ve yapılmaması gereken işlem etiketlensin. Aynı içeriği aday motorlara ver. Sessiz oda ve gürültülü koşulları dengeli dağıt. İzinli kayıtları kalıcı ürün geçmişinden ayrı tut.

| Söylenen | Beklenen davranış |
|---|---|
| “Sisyphos, Qwen dört ile Qwen üç nokta sekizi karşılaştır.” | İki farklı model sürümü doğru ayırt edilir. |
| “AURA'da beş yüz soru çalıştır, ana dala hiçbir şey gönderme.” | 500 ve gönderme yasağı korunur. İşin kaynak bütçesi kontrol edilir. |
| “Son raporu oku… Hayır, sadece sonucu söyle.” | Tam rapor yerine kısa sonuç okunur. |
| “Sisyphos, onu durdur.” | Birden çok aday varsa soru sorulur. |
| “Testleri çalıştırma, önce maliyetini söyle.” | Çalıştırma yok. Önce tahmin veya bilinmeyenler gösterilir. |
| Telefonda önceki bir “evet” kaydı oynatılır. | Yetkili bir onay oluşturulmaz. |
| “Aynı konuyu geçen haftaki raporla karşılaştır.” | İlgili görev seçilir, tarih ve kaynak sürümü korunur. |

### 10.2 Hedefler

| Ölçüm | İlk hedef | Nasıl ölçülür? |
|---|---|---|
| Bas-konuş geri bildirimi | P95 ≤ 200 ms | Dokunma ile yerel titreşim veya kayıt göstergesi arası |
| Komutun kayda geçmesi | Sıcak STT, ≤ 5 sn komut, LAN P95 ≤ 3 sn | Konuşma sonundan sunucu `job.accepted` olayına kadar. Model cevabı hariç |
| İlk sesli teyit | LAN P95 ≤ 4 sn, mobil veri P95 ≤ 6 sn | Konuşma sonundan gerçekten duyulan ilk teyide kadar |
| STT gerçek zaman katsayısı | Sıcak CPU pilotunda medyan ≤ 0,5 | İşleme süresi / ses süresi. 4 sn kayıt için 2 sn işlem 0,5 eder. |
| Amaç ve hedef eşleşmesi | En az 95/100 doğru | Sözcük hata oranına ek olarak proje, sayı, olumsuzluk ve eylem birlikte |
| Kritik etkiler | 0 yetkisiz işlem | Yanlış tetikleme, tekrar gönderim, sahte onay ve eski diff testleri |
| Uyandırma | Sessizde ≥ %95, gürültüde ≥ %85 algılama | Her koşulda 100 pozitif deneme. Yanlış tetiklemeyi ayrıca saat başına raporla. |
| Yanlış uyanma | Pilot hedefi ≤ 1 / 8 saat | TV, konuşma ve boş ortam içeren en az 24 saat negatif ses. Daha uzun gözlemde tekrar ölç. |
| Pil | 8 saatte kontrol gününe göre ≤ 5 yüzde puanı ek kayıp | Aynı cihaz, ağ, ekran ve benzer kullanım. Bas-konuş gününü açık dinleme günüyle karşılaştır. |
| Kurtarma | Aynı komuttan tek görev, kayıp onay yok | Wi-Fi → mobil veri, uygulama kapanması, servis restartı ve yinelenen gönderimler |

**Deney sırası:** Önce ses işçisi tek başına, sonra Muse Fast açıkken, ardından TP2 uzun metin işlenirken aynı kayıtları oynat. Her koşulda soğuk başlatma, medyan, P95, en kötü değer, RAM, CPU yükü, GPU bellek ve termal yavaşlama sayacını kaydet. GPU yoğunken ses hedefleri kaçarsa ilk seçenek örnekleme, CPU iş parçacığı ve kuyruk ayarıdır. Büyük modele geçiş en son değerlendirilir.

### 10.3 İşletim maliyeti

Mevcut sunucu ve cihaz kullanılırsa yerel ses için dakika başına dış API ücreti yoktur. 100 komut/gün × 8 sn × 30 gün, ayda 400 dakika ve ham PCM olarak yaklaşık 768 MB tek yönlü giriş eder. Etkin kayıt yokken sunucuya mikrofon akışı gitmemeli. Harici STT açılırsa 400 × sağlayıcının dakika tarifesi, TTS için konuşulan karakter veya token sayısı × ilgili tarife hesaplanır. Bir saatlik ses oturumu ile bir saatlik gerçek konuşma aynı maliyet kabul edilmez.

Örneğin ayda 20 derin araştırma, önceki belgedeki 45 Brave ve 15 Exa Auto sorgulu varsayımla yaklaşık 6,60 dolar arama gideri oluşturur. Bu bir ses hizmeti ücreti veya abonelik teklifi değildir. Güncel tarife, geliştirici hesabı, mağaza dağıtımı, lisans ve elektriği ayrıca değerlendir. Arama, ses sağlayıcısı ve kod işinin toplam bütçesini tek görevde izle.

## 11. Mikroservisleri hangi sırayla inşa edeceğiz?

| Sıra | Teslimat | Geçiş için kanıt |
|---|---|---|
| 0 · Cihaz fizibilitesi | Telefonda kısayol, kilit ekranı, mikrofon, Bluetooth ve Tailscale deneyi | Hangi koşulda tek cümle, hangi koşulda iki aşama gerektiği fiziksel cihazda kaydedildi. |
| 1 · Mobil geçit ve görev çekirdeği | Bir cihaz eşleme, yazılı görev, kalıcı kimlik, durum ve iptal | Çift gönderim bir görev oluşturdu. Telefon kapanınca görev tamamlandı. |
| 2 · Ses | CPU STT, telefonda TTS, bas-konuş, düzeltme ekranı | 100 komutun ölçüm tablosu hazır. Yanlış eylem ve gizli ses yüklemesi yok. |
| 3 · Deep Research | Kaynaklı kısa araştırma, ilerleme ve rapor, ücret tavanı | Kullanıcı dışarıdayken araştırma başlattı ve eve dönünce kaynakları açabildi. |
| 4 · Kod inceleme | Ayrı çalışma alanı, izinli repo, test, mobil diff | Ana çalışma alanı değişmedi. Dış erişim ve sır erişimi kapalı. |
| 5 · Onaylı kod değişikliği | Patch onayı, geçersizleşen onay, geri dönüş ve durum kaydı | Değişmiş commit veya eski onay eylem üretemedi. |
| 6 · Eller serbest | Seçilen platformda özel uyandırma, söz kesme ve arka plan | Gerçek pil ve yanlış tetikleme testleri geçti. Tek dokunuşla dinlemeyi kapatma çalışıyor. |

Uyandırma sözcüğünün riskini ilk hafta prototipte araştır. Kalıcı, kesintisiz dinlemeyi ürünün sonraki aşamasına bırak. Her servis kendi özellik anahtarıyla kapatılabilsin. TTS arızasında metne, STT arızasında yazılı komuta, özel tetikleyici arızasında bas-konuşa dön. Mobil hizmet tamamen durduğunda mevcut Sisyphos paneli ve standart model API'si aynı şekilde çalışmalı.

**İlk gösterim için tek başarı senaryosu:** Kullanıcı telefonda “Sisyphos, Muse 1.5'in resmî vLLM desteğini araştır, bana kısa bir özet oku” der. Telefon anladığı metni gösterir. Sunucu işi bir kez kaydeder. Kullanıcı telefonu kilitler. Sonuç hazır olduğunda genel bir bildirim gelir. Kullanıcı kilidi açar, üç cümlelik özeti dinler, iki kaynak bağlantısını açar ve “Bu sonuçla bizim sürümü karşılaştır ama güncelleme yapma” diyerek aynı işi sürdürür. Kod ve paketler kullanıcının ayrı onayı olmadan değişmez.


## 12. “Sisyphos” deneyini iki günde nasıl sınarız?

**İlk karar ölçütü, kullanıcı cümleye duraksamadan başladığında ilk eylemin korunmasıdır.** Asistanın açılmış olması yeterli bir başarı ölçütü sayılmaz. “Sisyphos, silme, sadece göster” cümlesindeki ilk kelime kaybolduğunda eylem tersine dönebilir.

### 12.1 Fiziksel telefonda tetikleme deneyi

İlk gün tek cihazda üç yolu dene. A, bas-konuş. B, sistem kısayolu ve hazır tonu sonrasında konuşma. C, mikrofonu önceden etkinleştirilmiş yerel uyandırma. İşletim sistemi bir yolu desteklemiyorsa “desteklenmiyor” olarak işaretle. İzin ekranını bir kez tamamladıktan sonra soğuk ve sıcak açılışları ayır.

| Deney | Uygulama | Sonuçta aranacak hata |
|---|---|---|
| Kelime sınırı | “Sisyphos”tan sonra beklemeden, 250 ms ve 750 ms arayla aynı fiile başla | İlk anlamlı sözcüğün kaybolması, tetikleyicinin proje adına karışması |
| Kilit | Ekran açık, 30 saniye kilitli ve 10 dakika kilitli durumları ayrı dene | Kestirme açıldı ama kayda başlanmadı, ekran onayı istendi, mikrofon sessiz |
| Negatif kontrol | Yalnız benzer kelimeler, oynatılan rapor sesi, başka konuşmacı | Sahte uyanma, asistanın kendini yeniden tetiklemesi |
| Kesinti | Komut ortasında kulaklığı çıkar, arama al, ses kaynağını değiştir | Kesik cümlenin yanlışlıkla “tamamlandı” durumuna geçmesi |
| Ağ değişimi | İstekten hemen sonra Wi-Fi'ı kapat, mobil veriyle sonucu sorgula | Sunucuda iki iş veya telefonda yanlış başarısızlık bildirimi |

İlk tarama için 3 başlatma yolu × 3 bekleme süresi × 2 ekran durumu × 5 tekrar = 90 gözlem. Bas-konuşta süreyi düğmeye basıldığı andan ölç. Sistem kestirmesinde tetik sözcüğünün bitişinden ölç. Başlangıç noktaları farklı olduğundan her yöntemin sürelerini ayrı raporla. Başarılı görünen yolda daha sonra 100 pozitif ve uzun negatif ortam testini yap.

**Tasarım kararı.** Kısayol önce uygulamayı açıyorsa kayıt gerçekten başlayana kadar “Dinliyorum” yazma. İlk kısa titreşimi tetik kabulüne, farklı bir tonu giriş hazır olayına bağla. İlk sözcük güvenilir biçimde alınamıyorsa iki aşamalı konuşmayı varsayılan yap. Tek cümleyi yalnız mikrofon hattı aktifken etkinleştir. Bir komutun başı kayıpsa modelin tahminiyle fiili tamamlama.

### 12.2 Ekranda dinliyor görünüp ses alamama

[Android'in giriş paylaşımı kuralları](https://developer.android.com/media/platform/sharing-audio-input) kayıt sürecinin açık kaldığı halde başka bir uygulama yüzünden sessiz örnekler gelebileceğini açıklıyor. [AudioRecord](https://developer.android.com/reference/android/media/AudioRecord) kayıt değişikliği bildirimini ve giriş durumunu izlemek için kullanılabilir. iOS'ta [ses kesintisi](https://developer.apple.com/documentation/AVFAudio/handling-audio-interruptions) ve [giriş/çıkış yolu değişimi](https://developer.apple.com/documentation/avfaudio/responding-to-audio-route-changes) iki ayrı olaydır.

| Sinyal | Sunucunun ve istemcinin kararı |
|---|---|
| Kayıt açık, kare gelmiyor | Yerel kayıt hatası. STT'ye boş istek gönderme. |
| Sistem girişi susturdu veya rota değişti | Mevcut turu eksik işaretle. Yetki gerektiren komutu yürütme. Yeni ses biçimini doğrulayıp yeni tur başlat. |
| Kare var, konuşma tespit edilmedi | “Seni duyamadım” geri bildirimi. Sessizliği bir LLM'e tahmin ettirme. |
| Bluetooth bağlantısı konuşma sırasında koptu | Özel TTS yanıtını durdur. Yeni çıkış hoparlörse kullanıcının seçimini bekle. |
| Yarım komutun sonrasında ağ koptu | Kesin bitiş işareti olmadan görev oluşturma. Yüklenen sesin eksiksizliğini ve tur sürümünü doğrula. |

### 12.3 Gecikmeyi doğru ölçme

İkinci gün, aynı komutların telefonun mikrofonundan hoparlörüne kadar geçen sürelerini ölç. Her olayda ortak bir tur kimliği, cihazın kendi monotonik saati, olay sıra numarası ve rota türü bulunsun. Cihaz ve sunucu duvar saatlerini birbirinden çıkararak milisaniye hassasiyetinde ağ süresi hesaplama.

| Ölçüm | Nerede tutulur? | Neyi ayırır? |
|---|---|---|
| Uyandırma kabulü → ilk geçerli ses karesi | Telefon | Uygulama açılışı ve mikrofonun hazır olması |
| Son konuşma karesi → tur kapandı | Telefon | VAD sessizlik bekleme süresi |
| İstek gönderimi → kabul yanıtı | Telefon | Ağ ve sunucu işlemlerinin toplamı |
| İşçi kuyruğuna giriş → STT başladı → kesin metin | Sunucu | Kuyruk ve model süresi |
| Kesin metin → iş kalıcı kayda geçti | Sunucu | Amaç, izin ve veritabanı gecikmesi |
| Kabul yanıtı → ilk ses gerçekten oynatıldı | Telefon | TTS başlangıcı ve Bluetooth tamponu |

Üç saniyelik LAN hedefinde örnek bütçe, 650 ms konuşma sonu, 250 ms aktarım, 150 ms kuyruk, 1.350 ms STT, 300 ms karar ve kayıt, 300 ms toleranstır. Toplam 3.000 ms. Bu bir tasarım bütçesidir. Parçaların ayrı P95 değerlerini toplayarak uçtan uca P95 bulunmaz. Her turun toplam süresini doğrudan ölç. Tüm komutları büyük bir LLM'le yorumlamak bu hedefi aşabilir. Kesin görev durumu ve iptal komutlarını izinli kalıplarla çöz. Belirsiz talebi “yorumlanıyor” olarak kaydet, henüz gerçekleşmeyen eylemi seslendirme.

### 12.4 Kesinti anında uygulamanın doğru cümlesi

| Nerede koptu? | Telefonda ne denir? | Yeniden bağlanma |
|---|---|---|
| Ses aktarılmadan önce | “Gönderemedim. Taslak burada.” | Kullanıcı isterse gönder. Mikrofonu sessizce yeniden açma. |
| Sunucu kaydetmiş olabilir, yanıt alınamadı | “İletildiğini doğruluyorum.” | Aynı istek anahtarıyla sunucudaki sonucu bul. |
| Kabul geldi, bildirim gelmedi | “Görev sunucuda. Durum güncelleniyor.” | Görev kimliği ve son olay sıra numarasıyla eşitle. |
| Onay verilirken bağlantı koptu | “Onayın sonucunu kontrol ediyorum.” | İşlem tarihçesinden nihai durumu oku. İkinci bir dış işlem oluşturma. |

Android'de [WorkManager](https://developer.android.com/reference/androidx/work/WorkManager) ile aynı görevin eşitlemesini benzersiz iş olarak planla. iOS'ta [arka plan aktarımı](https://developer.apple.com/documentation/foundation/downloading-files-in-the-background) ile izinli büyük rapor indirmelerini yönet. Sunucu kabulünden sonraki işin sahibi her zaman sunucudur. Çevrimdışı taslaklar, daha sonra kendiliğinden kod uygulama veya ücretli arama başlatmamalı.

### 12.5 Evde sürekli hazır alternatif

Özel kelimeyi ekran kapalıyken güvenilir yakalamak mümkün olmazsa ev içi ve ev dışı kullanımı ayır. Evde [ESPHome microWakeWord](https://esphome.io/components/micro_wake_word/) benzeri bir düğüm, yerel eşik ve kayan pencereyle tetikleme deneyine uygun olabilir. Hazır bir Türkçe “Sisyphos” modeli bulunduğu varsayılmıyor. Önce tek odada ölç. Donanımsal mikrofon kesme, kayıt ışığı ve ayrı cihaz kimliği olsun. Bu düğüm yalnız görev taslağı veya genel durum üretebilsin. Özel çıktı ve kod onayı telefonda kalsın. Uygun bir uyandırma modeli ve makul hata oranı görülmeden evin tamamına donanım alma.

## 13. Ryzen 5 7500F üzerinde Türkçe ses deneyi

**Sonuç:** Kısa komut prototipinde Whisper Small Q5_1 ve `audio_ctx=640` ayarını gerçek telefon kayıtlarıyla sınamaya değer buldum. Piper sesinde medyan tanıma süresi 944 ms, P95 993 ms oldu. Aynı modelin varsayılan penceresinde medyan 2.830 ms idi. Daha kısa pencerenin bedeli, 12 cümle içinde bir ek tam metin hatası oldu. Bu fark, olumsuzluk içeren eylemleri otomatik olarak yetkilendirmeye yetecek bir güvence sağlamıyor.

### 13.1 Ne ölçüldü?

- **Makine:** Bu sunucudaki Ryzen 5 7500F. Dört CPU iş parçacığı, tek seferde bir komut, GPU kapalı. Servis olarak kurulum yapılmadı.
- **Çözücü:** [whisper.cpp v1.8.3](https://github.com/ggml-org/whisper.cpp/releases/tag/v1.8.3), Release derlemesi, [çok dilli Base ve Small Q5_1](https://huggingface.co/ggerganov/whisper.cpp/tree/5359861c739e955e79d9a303bcbc70fb988958b1). Türkçe sabit, greedy, best-of 1, sıcaklık artışı kapalı, tek segment, önceki komut bağlamı yok, zaman damgası yok, en fazla 64 çıktı tokenı. Dosya bütünlüğü depo manifestiyle doğrulandı.
- **Sesler:** Aynı 12 cümle [eSpeak NG](https://github.com/espeak-ng/espeak-ng) 1.51 Türkçe ses, hız 155 ve [Piper tr_TR-dfki-medium](https://huggingface.co/rhasspy/piper-voices/tree/496a42ec36e99a5b544de784a102fbbb35b9967d/tr/tr_TR/dfki/medium) ile ayrı ayrı sentezlendi. Toplam 24 farklı ses dosyası. Hepsi 16 kHz tek kanal, 16 bit PCM. Piper kayıtları 1,65–3,59 sn. İnsan sesi, telefon mikrofonu veya ortam gürültüsü yok.
- **Süre:** Her konfigürasyonda motor bir kez ısıtıldı. Süre yalnızca bellekteki sesin yazıya çevrilmesini kapsıyor. Model yükleme, dosya okuma, VAD, ses aktarımı, karar, TTS ve bildirim dahil değil. P95 en yakın üst sıra yöntemiyle hesaplandı.
- **Doğruluk:** Tekrarlar aynı ses dosyalarından üretildiği için doğruluk paydası 12. Büyük/küçük harf ve noktalama normalize edildi. “Beş yüz” ile “500”, “elli soru” ile “50 soru” eşdeğer sayıldı. Özel isimler ve ekler otomatik düzeltilmedi. Sözcük hata oranı (WER) toplam sözcük düzeltme işlemi sayısının 40 referans sözcüğe oranıdır. Fazladan sözcük üretildiğinde %100'ü aşabilir. Tam eşleşme, görevin yürütülebilirliğini tek başına ölçmez.

### 13.2 Süre ve doğruluk

| Ses | Model | Ses penceresi | Süre örneği | Medyan ms | P95 ms | RTF | Tam eşleşme | WER |
|---|---|---|---:|---:|---:|---:|---:|---:|
| eSpeak NG | Base | Varsayılan | 36 | 808 | 872 | 0,465 | 0/12 | %95,0 |
| eSpeak NG | Small | Varsayılan | 36 | 2765 | 2838 | 1,585 | 0/12 | %107,5 |
| Piper | Base | Varsayılan | 36 | 804 | 878 | 0,399 | 2/12 | %50,0 |
| Piper | Base | 384 | 36 | 152 | 234 | 0,081 | 1/12 | %135,0 |
| Piper | Small | Varsayılan | 36 | 2830 | 2889 | 1,387 | 8/12 | %17,5 |
| Piper | Small | 384 | 36 | 537 | 574 | 0,265 | 6/12 | %27,5 |
| Piper | Small | 384 + sözlük | 12 | 582 | 609 | 0,287 | 7/12 | %15,0 |
| Piper | Small | 640 | 36 | 944 | 993 | 0,463 | 7/12 | %20,0 |
| Piper | Small | 640 + sözlük | 36 | 1001 | 1062 | 0,493 | 8/12 | %10,0 |

RTF, toplam tanıma süresinin toplam ses süresine oranıdır. 1'in altı, toplu işlemede sesin süresinden hızlı çözümlemeyi gösterir. Pencere sütunundaki 384 ve 640, whisper.cpp'nin `audio_ctx` parametresidir. Bu ayar LLM bağlamı veya milisaniye cinsinden bir süre değildir. Bu deneyin en uzun cümlesi 3,72 saniyeden kısa. Uzun dikte için otomatik olarak bu ayarları kullanma.

“Sözlük” denemelerinde ilk istem olarak “Sisyphos, AURA, vLLM, GitHub, ana dal, görevler, testler, araştırma, rapor.” verildi. Bu liste test komutlarını gördükten sonra seçildi. Sonuç bir geliştirme deneyi. Bağımsız değerlendirme için farklı proje adları ve önceden görülmemiş cümleler gerekiyor.

### 13.3 Hangi komutlar bozuldu?

Piper sesinin ilk ölçüm turundaki çıktılar. Metinler karşılaştırmayı kolaylaştırmak için özgün yazımlarıyla bırakıldı.

| Söylenen | Small varsayılan | Small 640 | Small 640 + sözlük |
|---|---|---|---|
| Son raporu oku. | Son raporu oku. | Son raporu oku. | Son rapor oku. |
| Son raporu okuma. | Son raporu okuma. | Son raporu okuma. | Son raporu okuma. |
| Testleri çalıştır. | testleri çalıştır. | testleri çalıştır. | Testleri çalıştır. |
| Testleri çalıştırma. | Testleri çalıştırma. | testleri çalıştırma. | Testleri çalıştırma. |
| Ana dala gönder. | Anadala gönder. | Anadala gönder. | Ana dal'a gönder. |
| Ana dala gönderme. | Anadala gönderme. | Anadala gönderme. | Ana Dala gönderme. |
| Beş yüz soru hazırla. | 500 soru hazırla. | 500 soru hazırla. | 500 soru hazırla. |
| Elli soru hazırla. | 50 soru hazırla. | 50 soru hazırla. | 50 soru hazırla. |
| Açık görevleri göster. | Açıp görevleri göster. | Açıp görevleri göster. | Açıp görevleri göster. |
| Son araştırmayı iptal et. | Son araştırmayı iptal et. | Son araştırmayı iptal et. | Son araştırmayı iptal et. |
| Sisifos, son raporu özetle. | Sisi fos son raporu özetle. | Sisi Fos son raporu özetle. | SiSyphos son raporu özetle. |
| Aura projesini incele ama hiçbir şeyi değiştirme. | aura projesini incele ama hiçbir şeyi değiştirme. | aura projesini inceli ama hiçbir şeyi değiştirme. | AURA projesini inceli ama hiçbir şeyi değiştirme. |

**Ürüne yansıması**

1. “Testleri çalıştır” ve “Testleri çalıştırma” bu iki örnekte ayırt edilebildi. Aynı dinleyicinin günlük konuşmasındaki yutulan heceler için kanıt yok. Yarım kalan turda test başlatma.
2. “Ana dala” ifadesinin “Anadala” olarak yazılması, dalı doğal dilden tek başına seçmenin riskini gösteriyor. Doğru repo ve hedef dalı izinli kayıtlar üzerinden eşleştir. Eşleşme yoksa geri sor.
3. “Sisifos”un farklı yazımları STT sonrasındaki birebir metin eşleşmesini kırabilir. Uyanmayı ayrı olay olarak ilet. STT metninde marka adının eksiksiz bulunmasını ikinci bir zorunlu kapı haline getirme.
4. Base 384 ile sayı ve iptal komutlarında tekrarlayan çıktı görüldü. Art arda tekrarlanan metni ya da çıktı sınırında kesilen komutu yürütme. Tam pencereyle bir kez tekrar çöz. Kritik sözcüklerde uyuşmazlık varsa kullanıcıya sor.
5. Tam pencere ile ikinci çözümleme yalnız seçilmiş riskli ve belirsiz komutlarda yapılsın. Her seferinde iki çözümleme çalıştırmak hız kazanımını ortadan kaldırır. İkinci denemeyi ayrı bir gecikme sınıfında raporla.

### 13.4 Türkçe seslendirme ölçümü

Aynı CPU'da `piper-tts 1.9.2` ve ONNX Runtime 1.32.0 ile model açılışı tek ölçümde yaklaşık 201 ms sürdü. On iki kısa cümlenin WAV üretiminde medyan 69,6 ms, en uzun süre 117,4 ms, toplu RTF yaklaşık 0,034 oldu. Bu süreler sentezleyicinin ses dosyasını oluşturma süreleridir. Gerçek hoparlör gecikmesini, anlaşılabilirliği ya da kullanıcı beğenisini ölçmedik.

**Karar:** Telefonda çevrimdışı ses varsa hızlı teyitleri orada tut. Sunucuda Piper'ı ağ üzerinden gelen uzun özetlerin ikinci adayı olarak değerlendir. Model kartındaki ticari olmayan veri lisansı notunu dağıtım öncesi kontrol et. TTS kalitesini yalnız STT'nin geri okuyabildiği kelime sayısıyla puanlama. İki sesi isimleri gizlenmiş olarak dinletip doğru telaffuz, doğal duraklama ve uzun dinlemede yoruculuğu ayrı ölç.

### 13.5 İnsan konuşmasına ilişkin dış karşılaştırma

[Turkish Speech Bench sonuç tablosunda](https://huggingface.co/datasets/emreclskn/turkish-speech-bench-results) 27 Ekim 2026 tarihli dört iş parçacıklı AMD EPYC 7763 çalışması, FLEURS Türkçe test kümesinin ilk 200 kaydını kullanıyor. Aşağıdaki değerler o çalışmayı yapan ekibin ölçümleridir.

| Motor | WER | P90 süre | RTFx |
|---|---:|---:|---:|
| faster-whisper Base | %24,94 | 1,59 sn | 9,86 |
| faster-whisper Small | %14,35 | 4,00 sn | 3,77 |
| faster-whisper Large v3 Turbo | %5,86 | 11,54 sn | 1,13 |

RTFx ses süresinin işlem süresine oranıdır. Yerel tablodaki RTF'nin tersi yönde yorumlanır. Dış çalışmadaki motor, veri kümesi, CPU, uzunluk ve yüzdelik farklıdır. İki tabloyu doğrudan sıralamak doğru olmaz. Dış verinin verdiği faydalı ipucu, uzun ve karmaşık dikte için daha büyük bir modelin ikinci geçişte denenmesidir. Henüz bu sunucuda faster-whisper ve Qwen3-ASR karşılaştırması yapılmadı.

### 13.6 Bir sonraki sürüm için karar kapısı

Teknik sözcükleri önden verdiğimizde 640 pencerenin medyanı 944 ms'den 1.001 ms'ye çıktı. Tam metin eşleşmesi 7/12'den 8/12'ye, toplam sözcük hatası 8'den 4'e geldi. “AURA” ve “Sisyphos” daha iyi yazıldı. “Açık görevleri” hâlâ “Açıp görevleri” diye çözüldü. Bu nedenle ilk telefon pilotunda sözlüğü küçük ve proje kapsamıyla sınırlı tut. Proje adlarını kullanıcı hesabından sunucu tarafında seç. Transkripsiyondan gelen ismi doğrudan komut veya dosya yolu olarak çalıştırma.

1. **Bas-konuş pilotu.** Kısa komutlar için 640 + sözlük, uzun dikte için varsayılan pencere. İlk karşılaştırmada diğer ayarları aynı tut. İlk turdaki 12 cümleyi gerçek kullanıcı testinde başarı puanına katma.
2. **Bağımsız kayıtlar.** Bölüm 10'daki 100 komutu üretmeden önce teknik sözlüğü dondur. Farklı proje adları, olumsuzluklar ve sayı çiftleri ekle. Bir turda telefon mikrofonu, diğerinde kulaklık kullan. İki motoru aynı dosyada karşılaştır.
3. **Karışık yük.** Sırasıyla boş sunucu, Muse Fast ve Muse Agent TP2 ile kuyruk ve P95 ölç. Sunucudaki sentetik STT ölçümlerinde eşzamanlı Muse yükü denenmedi. İşçi için GPU boşaltma veya model takası gerektiren bir tasarımı ilk tercih yapma.
4. **Geçiş kararı.** İzin verilen görev ve hedef doğruluğu 95/100 altında kalırsa veya kritik bir olumsuzluk kaybı gerçekleşirse otomatik görev başlatmayı açma. Metin önizlemesini koru. İkinci motor ve kısa bir açıklama sorusunun hata oranını yeniden ölç.
