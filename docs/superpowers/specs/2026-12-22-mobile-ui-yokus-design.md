# Sisyphos mobil arayüzü: "Yokuş" — tasarım

> **Durum:** 2026-12-22. Kağan arayüzün baştan ele alınmasını istedi ("kaliteli, işlevsel, profesyonel ve güzel"; animasyon serbest) ve yönü bana bıraktı. Değişen görünüm, hareket ve eksik birkaç işlevdir. **Uygulandı** (aynı gün); farklar §6'da.

## 1. Bugünkü ekranlarda bulunanlar

**İşlev:** cevap kopyalanamıyor ve paylaşılamıyor; uzun sohbette en sona dönüş yok; model etiketi başlığı sıkıştırıyor; boş sohbet yol göstermiyor; sunucu yükünün yalnız o anı görünüyor; açık tema yok.

**Görünüm:** neredeyse siyah zemin, tek turuncu vurgu ve Inter (kimsenin seçmediği varsayılan); her grup çerçeveli kutu; her bilgi hap biçimli etiket; ekran başlıkları farklı boyda; Material'ın mor bildirim şeridi; hareket yok.

## 2. Yön

- **Ürün.** Evdeki sunucuda çalışan yapay zekâyı cebe getirir. Tek kişi için.
- **Karakter.** Ağırbaşlı, somut, sabırlı.
- **Dünya.** Taş, yamaç, liken, günün ışığı. Adını Sisifos'tan alır.
- **An.** Sunucu ekranında ekran kartlarının yükü bir dağ silueti olarak çizilir; taş, "şimdi"nin üstünde durur. Eşleştirme ve boş sohbette yamaç manzarası, ışığı saate göre değişir.
- **İmza.** Taş. Seçili sekmede durur ve sekme değişince yuvarlanır; beklerken yokuşu tırmanır, tepeye varmadan geri kayar ve yeniden başlar (süresi bilinmeyen işin dürüst göstergesi); iş bitince tepede kalır.

## 3. Kurallar

- **Renk.** Taş grisi nötrler, koyu ve açık tema eşit değerde. Üç renk, üç anlam: **liken** canlı/hazır/seçili ve asıl eylem, **toprak sarısı** sürüyor/dikkat, **tuğla** hata. Arka planlarda renk yok.
- **Yazı.** Başlıklar Proza Libre (oyma harf), arayüz Schibsted Grotesk (çentikli büyük I: Türkçede I, ı ve l ayrılır), kod JetBrains Mono. Kalınlık 400–600.
- **Kutu.** Yalnız basılabilir ya da ayrı bir nesne olan şey yüzey alır. Liste satırları çizgisiz, gruplar boşlukla ayrılır. Etiket yerine düz metin.
- **Hareket.** Yaylar; konum yayla, renk ve saydamlık yaysız. Bir geçişte bir kahraman. Yalnız canlı bir şey sürekli hareket eder. Android'in "animasyonları kaldır" ayarında yer değiştirme yok, kısa solma var.
- **Titreşim.** Gönderme, onay, ret, eşleşme. Her dokunuşta değil.
- **Dokunma hedefi** en az 48 dp. Yazı %200 büyütülünce hiçbir şey kesilmez.

## 4. Yeni işlevler

Cevabı kopyala ve paylaş, kod bloğunu kopyala, metin seçme, en sona dön, boş sohbette fotoğraf/dosya/web kısayolları, sunucu yükünün son dakikaları, tema seçimi (sistem, açık, koyu).

## 5. Kaynaklar

`heydamir/unslop` (CC BY 4.0), `erkamyaman/unslop-anything`, `android/skills` (Compose performansı, geri hareketi), `dinoy-raj/material-3-expressive-skill`, `aldefy/compose-skill`. Kurallar buradan süzüldü; çeliştikleri yerde ürünün karakteri seçti.

## 6. Uygulanırken değişenler

- **Eşit genişlikte rakam yok.** Virgülü de genişletip "21 , 3" gibi gösteriyordu. Yalnız dönen rakamlar kendi yuvasında durur.
- **Uçan başlık yok.** Sohbet adının satırdan başlığa taşınması, cevabın üstünden geçerken okunmaz oluyordu. Sayfalar birbirinin üstüne binmez: önce çıkan söner, sonra gelen açılır.
- **Taş köşeli.** Parlak yüzlü ilk hali cam bilyeye benziyordu. Işık hep yukarıdan gelir; taş döndükçe aydınlanan yüz değişir.
- **Sohbet listesinin başında manzara.** Taşın yeri sunucunun hâlini söyler: hazırken tepede, cevap yazılırken yolda, bağlantı yokken aşağıda.
- **Yük geçmişi gateway'den gelir.** `GET /monitor/snapshot` geriye uyumlu bir `load` alanı kazandı (son 36 ölçüm, yalnız bellekte). Alan yoksa uygulama kendi gördüğünü çizer.
- **Okunan yer paragrafla saklanır.** Eskiden cevap yüksekliğinin yüzdesiydi; ekran dönünce uzun cevapta 11 paragraf kayabiliyordu.
- **Eski bir hata kapandı:** var olan bir sohbet açılırken bir an boş sohbet ekranı görünüyordu.

## 7. İkinci hareket turu (2026-12-25)

Kağan iki tarafta daha çok animasyon ve efekt istedi. Kurallar (§3) aynı kaldı; eklenen her hareket ya bir hâli ya da parmağın yaptığını gösterir. Telefon ve panel aynı dünyayı çizer; renkler iki yerde ayrılırsa `SkyTest` düşer.

- **Gökyüzü gerçek.** Güneşin ve ayın yeri, ayın evresi saatten hesaplanır (`Sky.kt`, panelde `scene.js`); konum sabittir, telefonun konumu sorulmaz. Durum çubuğunun işaretleri her saatte okunur (en az 3:1). Arazi AGSL ile çizilir.
- **Gökyüzü dinlenir.** Bulut ve yıldızlar ekran açılınca ya da dokununca 16 saniye, bir de sunucu yazarken hareket eder. Boşta duran ekran çizim yapmaz.
- **Taş itilir.** Parmakla tutulur, bırakınca yuvarlanır, dipte seker ve toz kaldırır; sonra asıl yerine tırmanır. Dibe her çarpışta hafif bir titreşim vardır (§3'teki titreşim kuralının tek istisnası).
- **Aşağı çekince yenileme** Material'ın halkasını değil yokuşu kullanır: yokuş esner, taş dibe iner, liste gelirken yeniden tırmanır. Aramada yokuş olmadığı için halka kalır.
- **Taze mürekkep.** Yazılan cevabın yeni kelimeleri sırayla, liken renginde çıkar ve 0,9 saniyede kurur (`FreshInk.kt`). Metin her parçada bir kez yerleştirilir, kareden kareye yalnız çizim değişir. Açıldığında zaten uzun olan cevap kuru başlar.
- **Tema parmağın altından yayılır** (`Daybreak.kt`).
- **Yük grafiği okunur.** Parmak durunca ya da yana kayınca taş o ana yuvarlanır ve değerleri yazar; dikey kaydırma sayfanındır.
- **Eşleştirme gün doğumudur.** Tarama gecede başlar, her adımda ufuk açılır, eşleşince güneş çıkar; hata geceye döner.
- "Animasyonları kaldır" açıkken gökyüzü durur, taş itilmez, mürekkep ve yayılma yoktur; grafikte taş parmağın altına yuvarlanmadan gelir.

Araştırma: [Streamdown](https://streamdown.ai/docs/animation) ve [LibreChat](https://www.librechat.ai/docs/features/smooth_streaming) (akan metin), [Open Systems duvar ekranı](https://truth-and-beauty.net/projects/open-systems-wall-display), [View Transitions](https://developer.chrome.com/docs/web-platform/view-transitions/same-document), [AGSL](https://developer.android.com/develop/ui/views/graphics/agsl/using-agsl), [Compose başarımı](https://developer.android.com/develop/ui/compose/performance/bestpractices).
