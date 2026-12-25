"""From measurements to findings. Pure functions: no reading, no clock, no model.

Thresholds with a source: disk, memory and restart limits follow the Prometheus node-exporter alerts (5 % and 3 % free,
90 % memory, more than 2 restarts); GPU heat and the 20 GiB floor are the gateway monitor's. The rest are first values.
"""

from dataclasses import asdict, dataclass

from ..limits import DISK_LOW_BYTES, HOT_CELSIUS

ORDER = {"critical": 0, "warning": 1, "info": 2}
DISK_WARNING_PCT, DISK_CRITICAL_PCT = 5.0, 3.0
DISK_FLOOR_GB = DISK_LOW_BYTES / 1024 ** 3
DISK_FLOOR_ABOVE_GB = 200  # the 20 GiB floor only makes sense on a large disk, not on /boot
MEMORY_LOW_PCT = 10.0
MEMORY_STALL_PCT, IO_STALL_PCT = 5.0, 20.0
SWAP_FULL_PCT = 5.0
BUSY_NOW, BUSY_AVERAGE, BUSY_HOURS = 0.9, 0.3, 1.0
RESTARTS = 3
DRIVER_ERRORS = 10
SLOWED_SECONDS = 5.0  # in an hour; a card with working fans stayed at 0 under full load on this server (2026-12-25)
BACKUP_HOURS = 3 * 24
BACKUP_UNIT = "sisyphos-backup.service"  # when it fails, the finding about the backup says more
SPEECH_UNIT = "sisyphos-speech.service"
BUSY_CPU_HOURS = 1.0
# Xids whose immediate action in NVIDIA's catalogue (read 2026-12-22) is RESTART_APP or IGNORE, and 45 and 109, which have
# their own such steps. Left out: 92, 121, 157 and 176 (go to support) and 94 (a memory error). All others are about the
# card or its driver.
PROGRAM_XIDS = {8, 11, 13, 14, 25, 31, 32, *range(37, 42), 43, 44, 45, 60, *range(66, 73), 75, 76, 77, 80, *range(82, 87), 88,
                89, 93, *range(96, 110), *range(126, 136), 137, 139, 141, 162, 164, 165, 170, 174, 183}


@dataclass(frozen=True)
class Finding:
    id: str
    severity: str  # critical | warning | info
    title: str
    evidence: str
    advice: str


def decimal(value: float) -> str:
    """One decimal with a comma, and none when it is a whole number: 1 · 0,5."""
    return f"{value:.1f}".removesuffix(".0").replace(".", ",")


def _disks(facts) -> list[Finding]:
    found = []
    for disk in facts.get("disks") or ():
        inodes = disk["free_inodes_pct"]
        lowest = disk["free_pct"] if inodes is None else min(disk["free_pct"], inodes)
        floor = disk["total_gb"] >= DISK_FLOOR_ABOVE_GB and disk["free_gb"] < DISK_FLOOR_GB
        if lowest >= DISK_WARNING_PCT and not floor:
            continue
        files = inodes is not None and inodes < DISK_WARNING_PCT <= disk["free_pct"]
        found.append(Finding(f"disk_full:{disk['mount']}", "critical" if lowest < DISK_CRITICAL_PCT else "warning",
                             f"{disk['mount']} diski dolmak üzere",
                             f"Yer var, ama yeni dosya hakkının yalnız %{inodes:.0f} kadarı kaldı." if files
                             else f"{disk['free_gb']:.0f} GB boş (%{disk['free_pct']:.0f}).",
                             "Büyük klasörleri bul ve gereksizleri sil; emin olmadığın dosyayı silme."))
    return found


def _disk_health(facts) -> list[Finding]:
    return [Finding(f"disk_health:{d['model']}", "critical", f"{d['model']} diski arıza bildiriyor",
                    "Diskin kendi uyarısı: " + ", ".join(d["warnings"]) + ".",
                    "Önemli verileri hemen yedekle, sonra diski değiştirmeyi planla.")
            for d in facts.get("disk_health") or () if d["warnings"]]


def _memory(facts) -> list[Finding]:
    found, memory, pressure = [], facts.get("memory"), facts.get("pressure") or {}
    stalled = pressure.get("memory_full_pct", 0.0)
    if memory and (memory["available_pct"] < MEMORY_LOW_PCT or stalled >= MEMORY_STALL_PCT):
        found.append(Finding("memory_low", "warning", "Bellek yetmiyor",
                             f"{decimal(memory['available_mb'] / 1024)} GB kullanılabilir (%{memory['available_pct']:.0f}); "
                             f"işlerin bellek beklediği süre: son dakikada %{stalled:.0f}.",
                             "En çok bellek kullanan programı kapat ya da yüklü modeli boşalt."))
    elif memory and memory["swap_total_mb"] and 100 * memory["swap_free_mb"] / memory["swap_total_mb"] < SWAP_FULL_PCT:
        found.append(Finding("swap_full", "info", "Takas alanı dolu, ama bellek yetiyor",
                             f"{memory['available_mb'] / 1024:.0f} GB bellek boş ve işler bellek beklemiyor.",
                             "Acil değil. Yeniden başlatınca boşalır."))
    if facts.get("oom_kills"):
        found.append(Finding("oom_kill", "warning", "Bellek bittiği için program kapatıldı",
                             f"Son 24 saatte {facts['oom_kills']} kez.", "Hangi programın kapandığına günlükten bak."))
    if pressure.get("io_full_pct", 0.0) >= IO_STALL_PCT:
        found.append(Finding("io_stall", "warning", "Disk yetişemiyor",
                             f"Bütün işlerin diski beklediği süre: son dakikada %{pressure['io_full_pct']:.0f}.",
                             "Büyük bir kopyalama ya da indirme varsa bitmesini bekle."))
    if facts.get("disk_errors"):
        found.append(Finding("disk_errors", "warning", "Bir diskte okuma ya da yazma hatası var",
                             f"Çekirdek son 24 saatte {facts['disk_errors']} hata yazdı.",
                             "Önemli verileri yedekle ve hangi disk olduğuna günlükten bak."))
    return found


def _processes(facts) -> list[Finding]:
    found = []
    for p in facts.get("processes") or ():
        if p["own"] or p["cores_now"] < BUSY_NOW or p["hours"] < BUSY_HOURS:
            continue
        lasting = p["cores_average"] >= BUSY_AVERAGE
        if not lasting and p["cores_average"] * p["hours"] < BUSY_CPU_HOURS:
            continue
        # A process that is up for weeks needs days of spinning before its average says so: it is shown as a hint.
        found.append(Finding(
            f"busy_process:{p['name']}:{p['pid']}", "warning" if lasting else "info",
            f"{p['name']} {'sürekli' if lasting else 'şu an çok'} işlemci kullanıyor",
            f"Şu an {decimal(p['cores_now'])} çekirdek, {decimal(p['hours'] / 24)} gündür ortalama {decimal(p['cores_average'])}.",
            "Programı kapatıp yeniden aç; masaüstünün parçasıysa oturumu kapatıp aç."))
    return found


def _services(facts) -> list[Finding]:
    found = [Finding(f"service_failed:{unit}", "warning", "Ses servisi çöktü" if unit == SPEECH_UNIT else f"{unit} çalışmıyor",
                     "systemd servisi `failed` gösteriyor.",
                     "Yeniden başlatmak yeter; sık olursa servisin günlüğüne bak." if unit == SPEECH_UNIT
                     else "Servisin son hatalarına bak, nedenini anlamadan yeniden başlatma.")
             for unit in facts.get("failed_units") or ()
             if unit not in (facts.get("own_units") or {}) and unit != BACKUP_UNIT]
    found += [Finding(f"own_service:{unit}", "critical", f"Sisyphos servisi çalışmıyor: {unit}", f"Durumu: {state}.",
                      "Servisin günlüğüne bak.")
              for unit, state in (facts.get("own_units") or {}).items() if state not in ("active", "reloading")]
    if (facts.get("panel") or {}).get("answers") is False:
        found.append(Finding("panel_down", "critical", "Panel ya da llama-swap cevap vermiyor", "11435 portu cevap vermedi.",
                             "llama-swap-admin ve llama-swap servislerinin günlüğüne bak."))
    found += [Finding(f"service_flapping:{unit}", "warning", f"{unit} sürekli yeniden başlıyor",
                      f"Son 1 saatte {count} kez.", "Servisin son hatalarına bak.")
              for unit, count in (facts.get("restarts") or {}).items() if count >= RESTARTS]
    return found


def _gpus(facts) -> list[Finding]:
    found = [Finding(f"gpu_hot:{g['index']}", "warning", f"GPU{g['index']} çok sıcak", f"{g['temp_c']:.0f} °C.",
                     "Kasanın hava akışına ve fanlara bak.")
             for g in facts.get("gpus") or () if g["temp_c"] is not None and g["temp_c"] >= HOT_CELSIUS]
    for card in facts.get("gpus") or ():
        slowed = card.get("slowed_s")
        if slowed is None or slowed < SLOWED_SECONDS:
            continue
        now = [f"{card['temp_c']:.0f} °C"] if card["temp_c"] is not None else []
        if card.get("fan_pct") is not None:
            now.append(f"fandan istenen hız %{card['fan_pct']:.0f}")
        found.append(Finding(
            f"gpu_slowed:{card['index']}", "warning", f"GPU{card['index']} ısıdan yavaşlıyor",
            f"Son bir saatte {slowed:.0f} saniye kendini yavaşlattı." + (f" Şu an {', '.join(now)}." if now else ""),
            "Kartın fanlarına gözünle bak: dönüyor mu, tozlu mu? Düzelene kadar o karta model yükleme."))
    working, slots = len(facts.get("gpus") or ()), facts.get("gpu_slots") or 0
    if working and slots > working:
        found.append(Finding(
            "gpu_missing", "critical", f"{slots - working} ekran kartı çalışmıyor",
            f"Takılı {slots} karttan {working} tanesi çalışıyor.",
            "Sunucunun yanındaysan kapat, elektriğini 2-3 dakika kes ve aç. Uzaktaysan kapatma: geri açamazsın."))
    errors = facts.get("gpu_errors") or {}
    if errors.get("codes"):
        serious = not set(errors["codes"]) <= PROGRAM_XIDS
        found.append(Finding(
            "gpu_error", "critical" if serious else "warning",
            "Ekran kartı ya da sürücüsü hata verdi" if serious else "Bir program ekran kartında hata verdi",
            f"Son 24 saatte {errors['incidents']} olay, sonuncusu {errors['last']} "
            f"(NVIDIA Xid {', '.join(map(str, errors['codes']))}).",
            "Sunucuyu yeniden başlat; tekrarlarsa kartın gücünü ve sıcaklığını kontrol et." if serious
            else "Bu tür hata genelde karttan değil programdan gelir: çöktüyse modeli ya da programı yeniden başlat."))
    return found


def _network(facts) -> list[Finding]:
    found, routing = [], facts.get("routing")
    if routing and not routing["default_via"]:
        found.append(Finding("net_down", "critical", "İnternet yolu yok", "Varsayılan ağ yolu tanımlı değil.",
                             "Kabloyu ya da Wi-Fi bağlantısını kontrol et."))
    elif (facts.get("names") or {}).get("resolve") is False:
        found.append(Finding("dns_down", "critical", "Adresler çözülemiyor", "Ağ yolu var, ama DNS cevap vermiyor.",
                             "Modemi ya da DNS ayarını kontrol et."))
    errors = {(d["bus"], d["address"]): d for d in facts.get("driver_errors") or ()}
    explained = set()
    for link in facts.get("links") or ():
        if link["manager_state"] != "connected" or link["up"]:
            continue
        own = errors.get((link["bus"], link["address"]))
        because = f" Sürücüsü ({link['driver']}) son açılıştan beri {own['count']} hata verdi." if own else ""
        explained.add((link["bus"], link["address"]))
        found.append(Finding(f"net_mismatch:{link['name']}", "warning",
                             f"{'Wi-Fi' if link['wifi'] else 'Ağ'} kartı kapalı, ama sistem bağlı sanıyor",
                             f"{link['name']} arayüzü kapalı, NetworkManager 'bağlı' diyor.{because}",
                             "Bağlantıyı kapatıp aç; düzelmezse sunucuyu yeniden başlat."))
    found += [Finding(f"driver_errors:{d['driver']}", "warning", f"{d['driver']} sürücüsü hata veriyor",
                      f"Son açılıştan beri {d['count']} hata, sonuncusu {d['last']}.",
                      "Aygıt düzgün çalışmıyorsa sunucuyu yeniden başlat.")
              for key, d in errors.items() if key not in explained and d["recent"] and d["count"] >= DRIVER_ERRORS]
    return found


def _containers(facts) -> list[Finding]:
    return [Finding(f"container_bad:{c['name']}", "warning", f"{c['name']} konteyneri sorunlu", f"Durumu: {c['status']}.",
                    "Konteynerin günlüğüne bak.") for c in facts.get("containers") or ()
            if c["state"] in ("restarting", "dead") or "unhealthy" in c["status"]]


def _upkeep(facts) -> list[Finding]:
    found, updates, clock = [], facts.get("updates") or {}, facts.get("clock")
    if clock and not clock["synchronized"]:
        found.append(Finding("clock", "warning", "Saat eşitlenmiyor", "Saat sunucusuyla eşitleme yok.",
                             "Saat kayarsa telefonun sertifikası reddedilebilir; ağ bağlantısını kontrol et."))
    if updates.get("reboot_since"):
        found.append(Finding("reboot_required", "info", "Yeniden başlatma bekliyor",
                             f"{updates['reboot_since']} tarihinden beri.", "Uygun bir zamanda yeniden başlat."))
    if updates.get("packages"):
        found.append(Finding("updates", "info", f"{updates['packages']} paket güncellemesi var", "apt listesinden.",
                             "Güncelleme yöneticisinden kur."))
    return found


def _backup(facts) -> list[Finding]:
    state = facts.get("backup")
    if state is None:
        return []
    if state["error"]:
        last = "Sağlam yedek hiç alınmadı." if state["hours"] is None else f"Son sağlam yedek {_ago(state['hours'])} önce."
        return [Finding("backup", "warning", "Yedek alınamadı", f"{state['error']} {last}",
                        "Yedek diskinin bağlı olduğuna bak, sonra terminalde sudo sisyphos-backup now ile yeniden dene.")]
    if state["hours"] is not None and state["hours"] > BACKUP_HOURS:
        return [Finding("backup", "warning", "Yedek eskidi", f"Son sağlam yedek {_ago(state['hours'])} önce.",
                        "sisyphos-backup.timer çalışıyor mu bak.")]
    if state["missing"]:
        return [Finding("backup", "warning", "Yedek eksik", f"Yedeğe girmeyen: {', '.join(state['missing'])}.",
                        "Bu dosya ya da klasör taşındıysa haber ver, silindiyse geri koy.")]
    return []


def _ago(hours: float) -> str:
    return f"{hours:.0f} saat" if hours < 48 else f"{hours / 24:.0f} gün"


def judge(facts: dict) -> list[dict]:
    """Every finding, worst first. A fact that is missing (unreadable) simply yields nothing here."""
    found = [finding for rule in (_services, _disks, _disk_health, _memory, _gpus, _network, _processes, _containers,
                                  _upkeep, _backup) for finding in rule(facts)]
    return [asdict(finding) for finding in sorted(found, key=lambda f: (ORDER[f.severity], f.id))]
