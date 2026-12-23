"""One observer per router. Only structured startup events leave this module."""

import asyncio
import logging
import re
import time
from urllib.parse import quote

import httpx

LOG = logging.getLogger(__name__)
RULES = [
    (r"Resolved architecture: (\w+)", "Model mimarisi okundu", "{}"),
    (r"Using max model len (\d+)", "Bağlam boyutu belirlendi", "{} token"),
    (
        r"Initializing a V1 LLM engine|initializing engine",
        "vLLM motoru başlatılıyor",
        "",
    ),
    (r"world_size=(\d+)", "GPU süreçleri hazırlanıyor", "{} süreç"),
    (
        r"Loading model from scratch|Starting to load model|loading model from|load_model: loading model",
        "Ağırlıklar okunuyor",
        "",
    ),
    (
        r"Loading safetensors.*?\|(?:[^|]*\|)?\s*(\d+)\s*/\s*(\d+)",
        "Ağırlıklar okunuyor",
        "{} / {} safetensors parçası",
    ),
    (r"Model loading took ([\d.]+) GiB", "Ağırlıklar bellekte", "{} GiB · işçi süreci"),
    (r"offloaded (\d+)/(\d+) layers", "Katmanlar GPU’ya aktarıldı", "{} / {} katman"),
    (r"load_tensors:|loading model tensors", "Tensörler yükleniyor", ""),
    (r"Starting torch.compile", "PyTorch grafiği derleniyor", ""),
    (
        r"load AOT compilation|Using cached compilation",
        "Derleme önbelleği okunuyor",
        "",
    ),
    (r"torch.compile took ([\d.]+) s", "Derleme tamamlandı", "{} sn"),
    (
        r"Available KV cache memory: ([\d.]+) GiB",
        "KV belleği ayrılıyor",
        "{} GiB kullanılabilir",
    ),
    (r"llama_kv_cache|KV buffer size", "KV belleği hazırlanıyor", ""),
    (
        r"JIT kernel warmup starting|warming up|warmup run",
        "GPU çekirdekleri hazırlanıyor",
        "İlk istek için hazırlık",
    ),
    (r"JIT kernel warmup finished", "GPU çekirdekleri hazır", ""),
    (r"capturing cuda graphs|capturing cudagraph", "CUDA grafikleri oluşturuluyor", ""),
    (r"Graph capturing finished", "CUDA grafikleri hazır", ""),
    (
        r"GPU KV cache size: ([\d,]+) tokens",
        "KV belleği hazır",
        "{} token · toplam kapasite",
    ),
    (
        r"Started server process|starting vLLM API server",
        "API sunucusu başlatılıyor",
        "",
    ),
    (
        r"Application startup complete|server is listening|model loaded$",
        "Sağlık kontrolü bekleniyor",
        "",
    ),
    (
        r"out of memory|not enough memory|no available memory|larger than the available KV",
        "Bellek yetersiz",
        "VRAM ve bağlam ayarlarını kontrol et",
    ),
    (
        r"unrecognized arguments|invalid choice",
        "Başlatma parametresi geçersiz",
        "Model komutunu kontrol et",
    ),
    (
        r"no such file or directory|failed to open GGUF",
        "Dosya açılamadı",
        "Model yolunu kontrol et",
    ),
    (
        r"engine core initialization failed|failed to load model|fatal error",
        "Motor başlatılamadı",
        "Router günlüğünü kontrol et",
    ),
]
RULES = [(re.compile(pattern, re.I), title, detail) for pattern, title, detail in RULES]
STAMP = re.compile(r"\b(\d\d-\d\d \d\d:\d\d:\d\d)\b")
ANSI = re.compile(r"\x1b\[[0-9;]*[a-zA-Z]")


class Startup:
    def __init__(self, name, row):
        self.name = name
        self.backend = (
            "vllm" if "vllm" in row.get("cmd", "").lower() else "llama-server"
        )
        self.start = time.time()
        self.end = None
        self.state = "starting"
        self.events = []
        self.seen = set()
        self.add("Model başlatılıyor", self.backend)
        self.task = None

    def add(self, text, detail=""):
        if (text, detail) in self.seen or len(self.events) >= 120 and self.end is None:
            return
        self.seen.add((text, detail))
        self.events.append(dict(at=time.time(), text=text, detail=detail))

    def line(self, line):
        line = ANSI.sub("", line[:2048])
        if self.backend == "vllm" and (stamp := STAMP.search(line)):
            try:
                start = time.localtime(self.start)
                # The lines name no year: in a start of December, a line of January is of the next one.
                year = start.tm_year + (start.tm_mon == 12 and stamp[1].startswith("01"))
                at = time.mktime(time.strptime(f"{year}-{stamp[1]}", "%Y-%m-%d %H:%M:%S"))
                if at < self.start - 3 or at > time.time() + 5:
                    self.replay = True
                    return
                self.replay = False
            except ValueError:
                return
        if getattr(self, "replay", False):
            return
        for pattern, text, detail in RULES:
            if match := pattern.search(line):
                self.add(text, detail.format(*match.groups()))
                break

    async def follow(self, client):
        url = "/logs/stream/" + quote(self.name, safe="")
        while self.end is None:
            try:
                async with client.stream(
                    "GET", url, timeout=httpx.Timeout(60, connect=2)
                ) as response:
                    response.raise_for_status()
                    async for line in response.aiter_lines():
                        if self.end is not None:
                            return
                        self.line(line)
            except httpx.HTTPError:
                pass
            await asyncio.sleep(1)

    def finish(self, state):
        self.end = time.time()
        self.state = state
        if self.task:
            self.task.cancel()
        self.add(
            {
                "ready": "Model hazır",
                "failed": "Başlatma başarısız",
                "stopped": "Yükleme durduruldu",
            }[state]
        )

    def view(self):
        return dict(
            model=self.name,
            backend=self.backend,
            state=self.state,
            started_at=self.start,
            elapsed_s=round((self.end or time.time()) - self.start),
            stage=self.events[-1]["text"],
            events=list(self.events),
        )


class Loading:
    def __init__(self):
        self.jobs = {}
        self.stops = {}
        self.online = False

    def expect_stop(self, model="*"):
        """Record that the owner stopped one model, or all of them with "*"."""
        self.stops[model] = time.time()

    def stop_requested(self, model, since):
        return max(self.stops.get(model, 0), self.stops.get("*", 0)) >= since

    def update(self, client, rows):
        states = {row["model"]: row["state"] for row in rows}
        for key, job in list(self.jobs.items()):
            if job.end is not None:
                if time.time() - job.end > 30:
                    del self.jobs[key]
                continue
            state = states.get(key)
            if state not in ("starting", "loading"):
                job.finish(
                    "ready"
                    if state in ("ready", "running")
                    else "stopped"
                    if state in ("stopping", "stopped") or self.stop_requested(key, job.start)
                    else "failed"
                )
        for row in rows:
            key = row["model"]
            if states[key] in ("starting", "loading") and (
                key not in self.jobs or self.jobs[key].end
            ):
                job = self.jobs[key] = Startup(key, row)
                job.task = asyncio.create_task(job.follow(client))

    async def run(self, client):
        try:
            while True:
                try:
                    response = await client.get("/running", timeout=2)
                    response.raise_for_status()
                    self.update(client, response.json()["running"])
                    self.online = True
                except (httpx.HTTPError, KeyError, ValueError, TypeError):
                    self.online = False
                except Exception:
                    self.online = False
                    LOG.exception("Loading status unavailable")
                await asyncio.sleep(1)
        finally:
            tasks = [job.task for job in self.jobs.values() if job.task]
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
