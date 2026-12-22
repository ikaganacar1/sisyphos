# Doktor D4: onaylı onarım

Tarih: 2026-12-22. Üst belge: `2026-12-22-server-doctor-design.md` (D4 sınırları §son). Kararlar gece verildi ("sana
bırakıyorum herşeyi soru sorma bana bütün istekleri bitir"); her birinin nedeni yazılıdır.

## 1. Ne olacak

Telefonun Sunucu ekranında, çaresi bilinen bir bulgunun yanında **Onar** düğmesi. Dokununca ne yapılacağı ve bedeli sorulur;
onaydan sonra onarım çalışır, doktor yeniden bakar ve ekran sonucu söyler: düzeldi, sürüyor ya da yapılamadı.

| Bulgu | Onarım | Birim | Yapılan |
|---|---|---|---|
| `own_service:llama-swap*.service`, `panel_down` | Model sunucusunu yeniden başlat | `sisyphos-repair-engine` | `systemctl restart llama-swap llama-swap-admin` |
| `service_failed:sisyphos-speech.service` | Ses servisini yeniden başlat | `sisyphos-repair-speech` | servisin arızası silinir, soketi yeniden açılır |
| `container_bad:sisyphos-searxng` | Web aramasını yeniden başlat | `sisyphos-repair-search` | `docker restart sisyphos-searxng` |
| `backup` (alınamadı ya da eskidi) | Şimdi yedek al | `sisyphos-repair-backup` | `systemctl start sisyphos-backup` |

## 2. Kararlar

1. **Model önermez.** Üst belge "model yalnız eylem kimliği önerir" diyordu; daha azı yetiyor. Hangi bulgunun çaresi hangisi, sabit
   bir tablodur. Günlükten gelen bir cümle modeli kandırsa bile bir onarım başlatamaz, çünkü modelin böyle bir aracı yok.
2. **Root olarak yeni kod çalışmaz.** Onarımlar `/etc/systemd/system` altında, komutu yazılı, girdisiz `oneshot` birimlerdir. Üst
   belgedeki "root'a ait dosya" bu birimlerdir. Geçit onları `systemctl start` ile ister; polkit kuralı `sisyphos` kullanıcısına yalnız
   bu dört adı ve yalnız `start` fiilini açar (panelin llama-swap için kullandığı yöntem).
3. **Bulgu yoksa onarım yok.** Geçit onaydan sonra doktora yeniden sorar; bulgu kaybolduysa hiçbir şey çalıştırmaz. Çalışan bir
   llama-swap'ı (ve AURA'nın süren isteğini) yanlışlıkla yeniden başlatmanın önü böyle kesilir.
4. **Aynı anda bir onarım.** İkinci istek reddedilir.
5. **Yalnız telefondan.** Panelin raporunda onarım alanı yoktur; panel parolasızdır.
6. **Sınır durumu:** ele geçirilmiş bir geçit bu dört birimi onaysız başlatabilir. Hepsi zararsız tutulduğu için kabul edildi: geçit
   zaten modeli bellekten indirebiliyor, geri kalanı yedek almak ve iki yan servisi yeniden başlatmak.

## 3. Listede olmayanlar

- **Sunucuyu yeniden başlatma.** Bugünkü bulguların çoğunun çaresi budur, ama geri alınamaz, masaüstündeki açık işleri kapatır ve
  makine açılmazsa telefondan yapılacak bir şey kalmaz. Kağan ayrıca isterse eklenir.
- **Geçit ve edge.** Bozuklarsa telefon zaten ulaşamaz; sağlamlarsa yeniden başlatmanın anlamı yok.
- **Wi-Fi'yi kapatıp açma.** Sürücü hatası varken çekirdeği kilitleyebilir; ağa uzaktan dokunulmaz.
- Süreç öldürme, dosya silme, paket kurma: üst belgede kapsam dışı.

## 4. Sözleşme

- `GET /api/v1/server/health`: çaresi olan bulguda `repair: {"title", "effect"}`; yoksa alan `null`.
- `POST /api/v1/server/repairs` `{"finding": "<bulgu kimliği>"}` → `200 {"result", "health": <yeni rapor>}`; `result`:
  `fixed` (bulgu gitti), `still` (onarım çalıştı, bulgu duruyor), `failed` (birim hata verdi), `running` (40 saniyede bitmedi).
  - `409 repair_not_needed`: doktor bulguyu artık görmüyor. `409 repair_running`: başka onarım sürüyor.
  - `422 no_repair`: bu bulgunun çaresi yok. `503 server_doctor_unavailable`: doktora sorulamadı.
- Onarımdan sonra bulgu kaybolana kadar en çok 12 saniye yeniden bakılır. Doktor o konuyu okuyamıyorsa "düzeldi" denmez. Edge bir
  cevabı 60 saniye bekler; süreler bunun altında kalır.

Geçidin günlüğünde hangi telefonun hangi onarımı istediği ve sonucu kalır; birimin kendi çıktısı `journalctl -u sisyphos-repair-*`.

## 5. Kurulum

Birimler ve polkit kuralı geçit sürümünün içindedir; `install-gateway.sh` doktor ve yedek gibi sürümle birlikte kurar, onarımı
olmayan bir sürüme dönülünce kaldırır.
