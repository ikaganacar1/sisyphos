# Sisyphos ses: konuşarak sor, cevabı dinle

Tarih: 2026-12-22. Uzun vadeli belge: `Sisyphos-Mobile-Voice-Agents.md`. Bu belge o belgenin "bas-konuş" adımını kurar ve
§4 ile §13'teki model seçimini yeni ölçümlerle değiştirir. Kağan işi seçti ("1. 2. 4. 5. yi yapalım") ve kararları gece
için bıraktı ("sana bırakıyorum herşeyi soru sorma bana"); burada verilen kararlar nedenleriyle yazılıdır.

## 1. Ne olacak

1. Yazma alanında mikrofon düğmesi. Dokun, konuş, dokun. Söylenen yazıya döner ve **yazma alanına** gelir; gönderme elle.
2. Her cevabın altında "Sesli oku". Sesle sorulan sorunun cevabı kendiliğinden okunur (ayarlardan kapatılır).
3. Okuma cevap bitmeden başlar: ilk cümle hazır olunca ses gelir.

Yapılmayanlar: uyandırma sözcüğü, kilitli ekranda dinleme, arka planda okuma, konuşunca hemen gönderme, panele ses. Metin
önizlemesi bir tercih değil kuraldır: "başlat" ile "başlatma" arasında tek ek var.

## 2. Ölçümler (bu sunucu, 22 Aralık 2026)

İnsan sesi: FLEURS-tr test kümesinden 200 ayrı cümle. Komut: 40 cümle, olumsuzluklar, sayılar, teknik adlar; sentetik ses.
Kelime hatası (WER) aynı normalleştirmeyle; yazıyla ve rakamla sayı eşdeğer.

| Tanıma modeli | Yer | FLEURS WER | Komut WER | Medyan / p95 (FLEURS) | Bellek |
|---|---|---:|---:|---:|---|
| **Balbal v2 (45 M)** | işlemci, 4 iş parçacığı | %7,55 | %13,2 | 55 / 98 ms | 0,75 GB RAM |
| Mihu STT 66M v2 | işlemci | %7,58 | %16,7 | 516 / 829 ms | 0,2 GB RAM |
| UfakZeka Kulak | işlemci | %9,90 | %17,5 | 95 / 150 ms | 0,4 GB RAM |
| Whisper large-v3-turbo | RTX 3090 | %5,97 | %13,6 | 153 / 193 ms | 2,1 GB VRAM |
| Whisper large-v3-turbo | işlemci | ölçülmedi | %14,7 | komutta 3,9 / 4,5 sn | 1,6 GB RAM |
| Bitig Large | RTX 3090 | %5,26 | %10,0 | 418 / 621 ms | 3,7 GB VRAM |

- **Seçim: Balbal v2.** Sohbet modeli yüklüyken kartlarda yaklaşık 2,6 GB boş kalıyor; Bitig sığmaz, turbo sınırda. Balbal
  kartlara dokunmaz ve modelin yüklenmesini beklemez. İşlemcinin 12 iş parçacığından 8'i doluyken medyan 160 ms, p95 348 ms.
- **Sessizlik:** turbo sessiz kayda "Altyazı M.K." yazdı. Balbal sessizlik, hışırtı ve uğultuda `no_speech` dedi.
- **Zor koşul (Balbal / turbo):** 15 dB kalabalık %8,9 / %7,1; 5 dB kalabalık %21,4 / %17,1; yankılı oda %15,4 / %11,0.
- **Olumsuzluklar:** 40 komuttaki eklerin hepsi doğru. Hatalar İngilizce teknik adlarda ("SQL" → "Seküle", "Nginx" →
  "Ligins"); bir kısmı sentetik sesin telaffuzu olabilir. Metin önizlemesi ve sohbet modelinin bağlamı bunu karşılıyor.
- **Eksik kanıt:** Kağan'ın sesi ve gerçek telefon mikrofonu denenmedi.

| Ses | Gidiş dönüş WER (60 cümle) | Üretim süresi / ses süresi | Lisans |
|---|---:|---:|---|
| **Ahenk Cep (8,6 M)** | %2,6 | 0,063 | CC BY 4.0 |
| Antalia-2 Mini (7,6 M) | %3,6 | 0,030 | Apache-2.0 |
| Piper dfki | %5,8 | 0,037 | veri CC BY-NC-SA |

Varsayılan ses Ahenk Cep. Ses zevk işi olduğu için Antalia ayarlardan seçilebilir; ikisi aynı kitaplıkları kullanıyor.
Balbal'ın ağırlıkları kişisel kullanıma açık (Community License 1.1); depoya model konmaz, kurucu özetiyle indirir.

## 3. Parçalar

```text
Telefon ── mTLS :25565 ── gateway ── /run/sisyphos-speech/speech.sock ── sisyphos-speech (ağsız, ayrı kullanıcı)
```

### 3.1 `sisyphos-speech` servisi (`speech/`)

Tek dosya, `speech/speech.py`. Unix soketinde HTTP:

- `POST /transcribe`: gövde 16 kHz, tek kanal, 16 bit PCM. Cevap `{"text": "..."}`; konuşma yoksa metin boş.
- `POST /speak`: `{"text", "voice"}` → `audio/ogg` (Opus, 48 kHz, yaklaşık 8 kB/sn).

Soketi systemd tutar; servis ilk istekte başlar, 15 dakika boş kalınca kapanır. Kullanılmazken bellek tutmaz. Modeller
üçüncü kişilerin kodu ve ağırlıkları olduğu için servis kendi kullanıcısıyla, ağsız (`PrivateNetwork`), yazma hakkı olmadan,
bellek sınırıyla çalışır; geçidin veritabanını ve anahtarları göremez. Ses ve metin günlüğe yazılmaz, diske konmaz.

### 3.2 Kurulum (`deploy/install-speech.sh <sha>`)

Geçidin kurucusundan ayrı: sesin sorunu geçidi durdurmaz. `/opt/sisyphos-speech/releases/<sha>` (özet kilitli
tekerlekler), `/opt/sisyphos-speech/files/<kilit özeti>` (modeller; `speech/files.lock` her dosyanın adresini, sabit
sürümünü ve SHA-256'sını tutar). Yeni sürüm gerçek bir cümleyi okuyup geri yazamadan yerine geçmez.

### 3.3 Geçit

- `POST /api/v1/speech/transcriptions`: ham PCM, en fazla 2 dakika (3 840 000 bayt). Nginx'te bu yola 4 MB sınırı.
- `GET /api/v1/messages/{id}/speech/{n}?voice=`: cevabın n. parçası. `200` ses, `202` henüz yazılmadı (yeniden sor; sunucu 20
  saniyeye kadar bekler), `204` parça kalmadı. Telefon n = 0'dan başlar ve 204'e kadar sorar; hiçbir liste tutmaz.
- `GET /api/v1/hello` cevabına `"speech": true|false`: soket yoksa uygulama mikrofonu göstermez.
- Hata: `503 speech_unavailable`.

Konuşma metni (`speechtext.py`) markdown'dan üretilir: kod, tablo ve formül yerine "Kod ekranda." gibi tek cümle; bağlantıdan
yalnız adı; kaynak numarası, adres ve emoji okunmaz. Parçalar **önek kararlıdır**: cevap uzadıkça daha önce verilmiş bir
parça değişmez. Yalnız kayıtlı cevaplar okunur; telefon sunucuya serbest metin okutamaz.

### 3.4 Uygulama

- `voice/Recorder.kt`: `AudioRecord`, 16 kHz, bellekte; ekran kapanınca durur; 2 dakikada kendiliğinden biter.
- `voice/Speaker.kt`: parçaları sırayla ister, `MediaPlayer` ile aralıksız çalar; aynı anda tek okuma. Ekrandan çıkınca,
  yeni kayıt başlayınca, başka uygulama sesi alınca durur.
- Yazma alanı: gönder düğmesinin yanında mikrofon. Kayıtta alanın yerini ses düzeyiyle yükselen yokuş çizgisi, süre, vazgeç
  ve bitir alır. Yazı gelen metnin sonuna eklenir; eldeki taslak silinmez.
- Mikrofon izni ilk dokunuşta istenir. Ayarlar: ses seçimi ve "Sesle sorduğumda cevabı oku".

## 4. Hatalar

| Durum | Telefonda |
|---|---|
| Konuşma yok | "Konuşma duyulmadı." Taslak değişmez |
| Servis kapalı | "Ses servisi çalışmıyor." Kayıt bir kez yeniden gönderilebilir |
| Bağlantı yok | Kayıt bellekte kalır, "Yeniden dene" |
| Okuma ortasında hata | Okuma durur; metin zaten ekranda |

## 5. Sınama

- Servis: sahte motorlarla protokol, sınırlar, boşta kapanma; kurulumda gerçek modellerle gidiş dönüş.
- `speechtext`: her örnek metnin her öneki için parçaların kararlılığı.
- Geçit: sınırlar, 202/204, silinmiş sohbet, kapalı servis.
- Uygulama: durum makineleri birim testiyle; emülatörde sentetik sesle uçtan uca.
