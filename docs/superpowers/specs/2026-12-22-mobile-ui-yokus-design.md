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
