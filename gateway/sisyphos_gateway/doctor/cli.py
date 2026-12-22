"""`sisyphos-doctor`: the report, or a conversation about it with a local model, in the terminal."""

import argparse
import asyncio
import json
import logging
import signal
import sys

from ..upstream import Upstream, UpstreamError
from . import ask, client
from .clean import printable

UPSTREAM = "http://127.0.0.1:11435"
MODEL = "muse-fast"
MARKS = {"critical": ("KRİTİK", "31"), "warning": ("UYARI", "33"), "info": ("BİLGİ", "36")}
CAUTION = "Komut çalıştırmadan önce kontrol et: bu cevap, dışarıdan yazılabilen günlük satırları okunarak yazıldı."
CHECK_NAMES = {"machine": "genel durum", "disks": "diskler", "disk_health": "disk sağlığı", "memory": "bellek",
               "pressure": "yoğunluk", "processes": "süreçler", "failed_units": "servisler",
               "own_units": "Sisyphos servisleri", "panel": "panel", "restarts": "yeniden başlamalar", "links": "ağ kartları",
               "network_manager": "ağ yöneticisi", "routing": "ağ yolu", "names": "ad çözme", "driver_errors": "ağ sürücüleri", "gpus": "ekran kartları", "models": "modeller",
               "containers": "konteynerler", "updates": "güncellemeler", "clock": "saat", "oom_kills": "bellek taşması",
               "disk_errors": "disk hataları",
               "gpu_errors": "ekran kartı hataları"}


def paint(text: str, code: str, color: bool) -> str:
    return f"\x1b[{code}m{text}\x1b[0m" if color else text


def render(report: dict, color: bool = False) -> str:
    lines = [paint(f"Sunucu sağlığı · {report['at']}", "1", color)]
    if not report["findings"]:
        lines.append("Bakılan yerlerde sorun yok.")
    return "\n".join(lines + details(report, color))


def details(report: dict, color: bool = False) -> list[str]:
    lines = []
    for finding in report["findings"]:
        label, code = MARKS[finding["severity"]]
        lines += ["", f"{paint(label, code, color)}  {paint(finding['title'], '1', color)}", f"  {finding['evidence']}",
                  f"  → {finding['advice']}"]
    if report["unknown"]:
        lines += ["", "Bakılamayanlar:"]
        lines += [f"  {CHECK_NAMES.get(u['check'], u['check'])}: {u['reason']}" for u in report["unknown"]]
    return lines


def news(before: dict, after: dict) -> dict:
    """What `after` found that the owner has not been shown yet. The model is told that the owner sees every finding."""
    shown = {(f["id"], f["severity"]) for f in before["findings"]}
    blind = {u["check"] for u in before["unknown"]}
    return {**after, "findings": [f for f in after["findings"] if (f["id"], f["severity"]) not in shown],
            "unknown": [u for u in after["unknown"] if u["check"] not in blind]}


def describe(name: str, arguments: dict) -> str:
    detail = next((arguments[k] for k in ("topic", "unit", "contains", "level") if arguments.get(k)), "")
    return f"{name.removeprefix('server.')} ({printable(str(detail))})"


def converse(question: str | None, model: str, report: dict, answer, refresh, read=input) -> int:
    """One question, or with None a conversation until an empty line. `answer(messages)` returns ask.answer's result or
    raises UpstreamError; `refresh()` returns a new report. Kept in memory: questions and answers, no tool results."""
    single, turns = question is not None, []
    while True:
        if question is None:
            try:
                question = read("\nsoru (çıkmak için boş bırak)> ").strip()
            except EOFError:
                question = ""
            except UnicodeDecodeError:
                print("Soru okunamadı, yeniden yaz.")
                continue
            if not question:
                return 0
            if turns:  # a follow-up is answered from new measurements
                try:
                    fresh = refresh()
                except client.DoctorUnavailable as exc:
                    print(f"{exc} Önceki rapor kullanılıyor.")
                else:
                    if added := details(news(report, fresh), color=sys.stdout.isatty()):
                        print("\n".join(["\nSon ölçümde yeni:", *added]))
                    report = fresh
        asked = {"role": "user", "content": question}
        try:
            result = answer([{"role": "system", "content": ask.opening(report)}, *turns, asked])
        except UpstreamError as exc:
            print(f"\n{exc.message} Yukarıdaki rapor modelden bağımsızdır.")
            if single:
                return 1
        else:
            text = printable(result["text"])
            turns += [asked, {"role": "assistant", "content": text}]
            if result["cut"]:
                text += "\n\n(Cevap uzunluk sınırında yarıda kesildi.)"
            print(f"\n{text}\n\n{model}, {result['seconds']:.0f} sn. {CAUTION}")
        if single:
            return 0
        question = None


async def _answer(model: str, messages: list[dict]) -> dict:
    async def call_tool(name: str, arguments: dict) -> dict:
        try:
            return client.tool(name, arguments)
        except client.DoctorUnavailable as exc:
            return {"error": str(exc)}

    upstream = Upstream(UPSTREAM)
    try:
        try:
            if (await upstream.status()).get(model) != "ready":
                print(f"\n{model} yükleniyor, bir iki dakika sürebilir…", flush=True)
        except UpstreamError:
            pass  # the question itself will say so
        return await ask.answer(upstream, model, messages, call_tool,
                                on_check=lambda name, arguments: print(f"  bakıyor: {describe(name, arguments)}", flush=True))
    finally:
        await upstream.aclose()


def _interrupt(*_) -> None:
    raise KeyboardInterrupt


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="sisyphos-doctor", description="Sunucunun sağlık raporu. Hiçbir şeyi değiştirmez.")
    parser.add_argument("--json", action="store_true", help="raporu JSON olarak yaz")
    parser.add_argument("--model", default=MODEL, help=f"cevabı yazacak yerel model (varsayılan: {MODEL})")
    parser.add_argument("komut", nargs="?", choices=["sor"], help="yerel modele sor")
    parser.add_argument("soru", nargs="*", help="soru; boşsa konuşma açılır")
    options = parser.parse_intermixed_args(argv)  # options may also stand between `sor` and the question
    # Without a handler Python prints warnings to the terminal, and the model server's raw text is one of them.
    logging.getLogger("sisyphos_gateway").addHandler(logging.NullHandler())
    # asyncio would turn the first Ctrl-C into a cancel that waits for whatever is being read; this one ends it at once.
    previous = signal.signal(signal.SIGINT, _interrupt)
    try:
        return _run(options)
    except KeyboardInterrupt:
        print()
        return 130
    finally:
        signal.signal(signal.SIGINT, previous)


def _run(options: argparse.Namespace) -> int:
    try:
        report = client.report()
    except client.DoctorUnavailable as exc:
        print(f"sisyphos-doctor: {exc}", file=sys.stderr)
        return 2
    if options.json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
        return 0
    print(render(report, color=sys.stdout.isatty()))
    if options.komut != "sor":
        return 0
    return converse(printable(" ".join(options.soru)) or None, options.model, report,
                    answer=lambda messages: asyncio.run(_answer(options.model, messages)), refresh=client.report)


if __name__ == "__main__":
    sys.exit(main())
