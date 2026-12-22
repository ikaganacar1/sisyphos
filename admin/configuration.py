import hashlib
import io
import json
import os
import re
import shlex
import subprocess
import tempfile
from datetime import datetime, timezone
from pathlib import Path

from ruamel.yaml import YAML

LLAMA_SERVER = "/mnt/2tb_ssd/gguf_models/llama-config/llama.cpp-v0.7.0/build/bin/llama-server"
VLLM = "/home/ika/vllm_/venv/bin/vllm"
SWAP = "/usr/local/bin/llama-swap"
OPTIONS = json.loads(Path(__file__).with_name("backend-options.json").read_text())
OPTION_LOOKUP = {
    backend: {alias: option for option in options for alias in option["aliases"]}
    for backend, options in OPTIONS.items()
}
ROUTER_FLAGS = {"--host", "--port", "--alias", "-a", "--served-model-name", "--model", "-m"}
FIELDS = {
    "vllm": {
        name: ("--" + name,) for name in (
            "tensor-parallel-size", "dtype", "attention-backend", "kv-cache-dtype",
            "max-model-len", "gpu-memory-utilization", "reasoning-parser",
            "tool-call-parser", "speculative-config",
        )
    },
    "llama-server": {
        "ngl": ("--n-gpu-layers", "--gpu-layers", "-ngl"),
        "context": ("--ctx-size", "-c"),
        "parallel": ("--parallel", "-np"),
        "tensor-split": ("--tensor-split", "-ts"),
        "cache-type-k": ("--cache-type-k", "-ctk"),
        "cache-type-v": ("--cache-type-v", "-ctv"),
        "device": ("--device", "-dev"),
        "split-mode": ("--split-mode", "-sm"),
        "flash-attn": ("--flash-attn", "-fa"),
        "batch-size": ("--batch-size", "-b"),
        "ubatch-size": ("--ubatch-size", "-ub"),
    },
}


def parse(text):
    yaml = YAML(typ="rt")
    yaml.preserve_quotes = True
    data = yaml.load(text)
    if not isinstance(data, dict) or not isinstance(data.get("models"), dict):
        raise ValueError("YAML içinde models eşlemesi bulunmalı.")
    if any(not isinstance(name, str) or not isinstance(entry, dict)
           for name, entry in data["models"].items()):
        raise ValueError("Her modelin bir adı ve ayar eşlemesi olmalı.")
    return yaml, data


def dump(yaml, data):
    buffer = io.StringIO()
    yaml.dump(data, buffer)
    return buffer.getvalue()


def revision(text):
    return hashlib.sha256(text.encode()).hexdigest()


def split_command(cmd):
    # llama-swap supports multiline commands with shell-style continuations.
    return shlex.split(cmd.replace("\\\n", ""))


def command_view(entry):
    cmd = entry.get("cmd") or ""
    result = {"backend": "raw", "cmd": cmd, "ttl": entry.get("ttl", -1),
              "env": "\n".join((entry.get("env") or [])),
              "aliases": entry.get("aliases", []), "description": entry.get("description", ""),
              "concurrencyLimit": entry.get("concurrencyLimit", 0),
              "yaml": dump(YAML(typ="rt"), entry)}
    try:
        argv = split_command(cmd)
    except ValueError:
        return result
    if not argv:
        return result
    first = Path(argv[0]).name
    if first == "vllm" and len(argv) >= 3 and argv[1] == "serve":
        backend, path, rest = "vllm", argv[2], argv[3:]
    elif first == "llama-server":
        backend, path, rest = "llama-server", "", argv[1:]
    else:
        return result

    option_names = {flag: name for name, aliases in FIELDS[backend].items() for flag in aliases}
    lookup = OPTION_LOOKUP[backend]
    option_names.update({alias: option_names[flag] for flag in tuple(option_names)
                         for alias in lookup.get(flag, {}).get("aliases", ())})
    reserved = ROUTER_FLAGS - {"--model", "-m"}
    values, options, extras, unlisted = {}, [], [], []
    while rest:
        token, *rest = rest
        flag, equals, value = token.partition("=")
        if flag in ("--model", "-m") and backend == "llama-server":
            name = "path"
        elif flag in reserved:
            name = None
        elif flag in option_names:
            name = option_names[flag]
        else:
            option = lookup.get(flag)
            if not option:
                extras.append(token)
                unlisted.append(token)
                continue
            args = [value] if equals else []
            if option["kind"] == "many":
                while rest and not rest[0].startswith("--") and rest[0].split("=")[0] not in lookup:
                    args.append(rest.pop(0))
            elif option["kind"] == "value":
                while len(args) < option["arity"] and rest:
                    args.append(rest.pop(0))
            if option["kind"] == "switch" and equals:
                extras.append(token)
                unlisted.append(token)
            else:
                extras.extend((flag, *args))
                options.append({"flag": flag, "args": args})
            continue
        if not equals and not rest:
            return result
        if not equals:
            value, *rest = rest
        if name == "path":
            path = value
        elif name:
            values[name] = value

    return {**result, "backend": backend, "path": path, "program": argv[0],
            "fields": values, "extras": shlex.join(extras), "options": options, "unlisted": unlisted}


def values_equal(previous, submitted):
    return previous == {key: str(value).strip() for key, value in submitted.items() if str(value).strip()}


def model_entry(model_id, form, previous):
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._/-]{0,127}", model_id):
        raise ValueError("Model adı harf veya rakamla başlamalı. . _ / - kullanılabilir.")
    if any(part in ("", ".", "..") for part in model_id.split("/")):
        raise ValueError("Model adında geçersiz yol bileşeni var.")
    backend = form["backend"]
    entry = previous.copy()
    ttl = int(form["ttl"] or -1)
    if ttl < -1:
        raise ValueError("Model TTL en az -1 olabilir.")
    env = [line for line in form["env"].splitlines() if line.strip()]
    if any(not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*=.*", line) for line in env):
        raise ValueError("Her ortam değişkenini ayrı satıra AD=DEĞER olarak yazın.")
    if backend == "raw":
        if "cmd" not in entry:
            raise ValueError("Özel çalıştırma komutunu YAML sekmesinde girin.")
    else:
        path = Path(form["path"])
        if not path.is_absolute() or (
            backend == "vllm" and not path.is_dir()
        ) or (
            backend == "llama-server" and (path.suffix.lower() != ".gguf" or not path.is_file())
        ):
            raise ValueError("Sunucuda bulunan mutlak bir model yolu girin.")

        current = command_view(previous)
        program = current.get("program") if current["backend"] == backend else None
        if backend == "vllm":
            argv = [program or VLLM, "serve", str(path), "--served-model-name", model_id]
        else:
            argv = [program or LLAMA_SERVER, "--model", str(path), "--alias", model_id]
        argv += ["--host", "127.0.0.1", "--port", "${PORT}"]
        for name, flags in FIELDS[backend].items():
            value = str(form["fields"].get(name, "")).strip()
            if not value:
                continue
            if name == "speculative-config":
                parsed = json.loads(value)
                if not isinstance(parsed, dict):
                    raise ValueError("speculative-config bir JSON nesnesi olmalı.")
                value = json.dumps(parsed, separators=(",", ":"))
            argv.extend((flags[0], value))
        lookup = OPTION_LOOKUP[backend]
        managed = ROUTER_FLAGS | {flag for flags in FIELDS[backend].values() for flag in flags}
        managed |= {alias for flag in tuple(managed) for alias in lookup.get(flag, {}).get("aliases", ())}
        if "options" in form:
            # Keep unrecognized arguments in the saved command. Their editor is the YAML tab.
            extras = current.get("unlisted", []) if current["backend"] == backend else []
            for row in form["options"]:
                flag, args = row["flag"], row["args"]
                option = lookup.get(flag)
                if not option or flag in managed or not isinstance(args, list) or not all(
                    isinstance(arg, str) and "\x00" not in arg for arg in args
                ):
                    raise ValueError("Geçersiz gelişmiş seçenek.")
                expected = 0 if option["kind"] == "switch" else option["arity"]
                if option["kind"] != "many" and len(args) != expected:
                    raise ValueError(f"{flag} için {expected} değer gerekiyor.")
                if any(arg.split("=")[0] in managed for arg in args):
                    raise ValueError("Forma ait bayrakları kendi alanında düzenleyin.")
                extras = [*extras, flag, *args]
        else:
            extras = shlex.split(form.get("extras", ""))
            if any(arg.split("=")[0] in managed for arg in extras):
                raise ValueError("Forma ait bayrakları kendi alanında düzenleyin.")
        if backend == "llama-server" and current["backend"] != backend and "--metrics" not in extras:
            extras.append("--metrics")
        same_flags = values_equal(current.get("fields", {}), form["fields"]) and (
            current.get("options") == form["options"] if "options" in form
            else current.get("extras") == shlex.join(extras)
        )
        if model_id != form.get("previous_name") or current.get("path") != str(path) or not same_flags:
            entry["cmd"] = shlex.join(argv + extras)
    if ttl == -1:
        entry.pop("ttl", None)
    else:
        entry["ttl"] = ttl
    if "concurrencyLimit" in form:
        limit = int(form["concurrencyLimit"] or 0)
        if limit < 0:
            raise ValueError("Eşzamanlı istek sınırı negatif olamaz.")
        if limit > 0:
            entry["concurrencyLimit"] = limit
        else:
            entry.pop("concurrencyLimit", None)
    if env:
        entry["env"] = env
    else:
        entry.pop("env", None)
    return entry


def routing_view(data):
    matrix = data.get("matrix")
    if data.get("routing") or data.get("groups"):
        return {"mode": "custom", "sets": []}
    if not matrix:
        return {"mode": "exclusive", "sets": []}
    if not isinstance(matrix, dict) or set(matrix) != {"vars", "sets"}:
        return {"mode": "custom", "sets": []}
    variables, expressions = matrix["vars"], matrix["sets"]
    if not isinstance(variables, dict) or not isinstance(expressions, dict) or not expressions:
        return {"mode": "custom", "sets": []}
    sets = []
    for name, expression in expressions.items():
        if not isinstance(name, str) or not re.fullmatch(r"panel-set-[0-9]+", name) or not isinstance(expression, str):
            return {"mode": "custom", "sets": []}
        identifiers = expression.split(" & ")
        if len(identifiers) < 2 or any(key not in variables for key in identifiers):
            return {"mode": "custom", "sets": []}
        sets.append([variables[key] for key in identifiers])
    return {"mode": "matrix", "sets": sets}


def set_routing(data, sets):
    if not isinstance(sets, list) or len(sets) > 50:
        raise ValueError("En fazla 50 eşzamanlı model kümesi kaydedilebilir.")
    variables = {}
    expressions = {}
    existing = set()
    for index, members in enumerate(sets, 1):
        if (not isinstance(members, list) or not 2 <= len(members) <= 16
                or any(not isinstance(model, str) or model not in data["models"] for model in members)
                or len(set(members)) != len(members)):
            raise ValueError("Her küme için 2–16 farklı kayıtlı model seçin.")
        key = frozenset(members)
        if key in existing:
            raise ValueError("Bu model kümesi zaten var.")
        existing.add(key)
        for model in members:
            variables.setdefault(model, f"m{len(variables) + 1}")
        expressions[f"panel-set-{index}"] = " & ".join(variables[model] for model in members)
    if expressions:
        data["matrix"] = {"vars": {key: model for model, key in variables.items()}, "sets": expressions}
    else:
        data.pop("matrix", None)


def mutate_config(text, action, payload):
    yaml, data = parse(text)
    models = data["models"]
    if action == "globals":
        ttl = int(payload["ttl"])
        timeout = int(payload["healthCheckTimeout"])
        if ttl < 0 or timeout < 15:
            raise ValueError("Global TTL en az 0, sağlık kontrolü en az 15 saniye olmalı.")
        data["globalTTL"] = ttl
        data["healthCheckTimeout"] = timeout
        if "globalConcurrencyLimit" in payload:
            limit = int(payload["globalConcurrencyLimit"] or 0)
            if limit < 0:
                raise ValueError("Eşzamanlı istek sınırı negatif olamaz.")
            if limit > 0:
                data["globalConcurrencyLimit"] = limit
            else:
                data.pop("globalConcurrencyLimit", None)
        return dump(yaml, data)

    routing = routing_view(data)
    if action == "routing":
        if routing["mode"] == "custom":
            raise ValueError("Özel yönlendirmeyi YAML sekmesinde düzenleyin.")
        set_routing(data, payload["sets"])
        return dump(yaml, data)

    old = payload.get("old")
    name = payload.get("name")
    source = payload.get("source")
    if old is not None and old not in models:
        raise ValueError("Düzenlenen model bulunamadı.")
    if name and name in models and name != old:
        raise ValueError("Bu model adı zaten kullanılıyor.")
    if source is not None and source not in models:
        raise ValueError("Klonlanacak model bulunamadı.")

    if old and (action == "delete" or (action in {"model", "model_yaml"} and name and name != old)):
        for alias, selector in (data.get("selectors") or {}).items():
            if isinstance(selector, dict) and old in (selector.get("targets") or ()):
                verb = "kaldırılamaz" if action == "delete" else "yeniden adlandırılamaz"
                raise ValueError(f"“{old}” modeli “{alias}” seçicisinin hedefi olduğu için {verb}. "
                                 "Önce seçiciyi YAML sekmesinde güncelleyin.")

    # Carry explicit group membership along with model IDs.
    groups = data.get("groups", {})
    if action == "delete":
        if not old:
            raise ValueError("Kaldırılacak model bulunamadı.")
        del models[old]
        if routing["mode"] == "matrix":
            sets = [[name for name in members if name != old] for members in routing["sets"]]
            remaining = {frozenset(members): members for members in sets if len(members) > 1}
            set_routing(data, list(remaining.values()))
        for group in groups.values():
            if old in group["members"]:
                group["members"].remove(old)
    elif action in {"model", "model_yaml"}:
        if not isinstance(name, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._/-]{0,127}", name) or any(
            part in ("", ".", "..") for part in name.split("/")
        ):
            raise ValueError("Geçerli bir model adı girin.")
        previous = models[old or source] if old or source else {}
        if action == "model":
            entry = model_entry(name, {**payload["form"], "previous_name": old}, previous)
        else:
            entry = yaml.load(payload["yaml"])
            if not isinstance(entry, dict) or not isinstance(entry.get("cmd"), str):
                raise ValueError("Model YAML'ı bir cmd satırı içeren eşleme olmalı.")
        if source:
            entry.pop("aliases", None)
        if old and old != name:
            del models[old]
        models[name] = entry
        if old and old != name and routing["mode"] == "matrix":
            set_routing(data, [[name if member == old else member for member in members]
                               for members in routing["sets"]])
        for group in groups.values():
            members = group["members"]
            if old in members:
                members[members.index(old)] = name
            elif source in members:
                members.append(name)
    else:
        raise ValueError("Bilinmeyen düzenleme işlemi.")
    return dump(yaml, data)


def validate_config(path, executable):
    validated = subprocess.run(
        [executable, "-config", str(path), "-validate"],
        capture_output=True, text=True, timeout=15,
    )
    if validated.returncode:
        raise ValueError((validated.stdout + validated.stderr).strip()[-2000:])


def validate_change(pending, yaml, data, old, executable):
    store = data.get("store")
    _, previous = parse(old)
    previous_store = previous.get("store")
    store_path = store.get("path") if isinstance(store, dict) else None
    if not (isinstance(store_path, str) and store_path and isinstance(previous_store, dict)
            and store_path == previous_store.get("path")):
        validate_config(pending, executable)
        return

    # llama-swap checks the database for write access. The admin service may
    # validate other settings without opening the router's existing database.
    with (tempfile.TemporaryDirectory(dir=pending.parent, prefix=".store-check-") as scratch,
          tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=pending.parent,
                                      prefix=".config-check-") as check):
        store["path"] = str(Path(scratch) / "activity.sqlite")
        check.write(dump(yaml, data))
        check.flush()
        validate_config(check.name, executable)


def atomic_save(path, old, new, executable=SWAP):
    yaml, data = parse(new)
    with tempfile.NamedTemporaryFile(
        mode="w", encoding="utf-8", dir=path.parent, prefix=".config-", delete=False
    ) as pending:
        temporary = Path(pending.name)
        try:
            pending.write(new)
            pending.flush()
            os.fchmod(pending.fileno(), 0o640)
            os.fsync(pending.fileno())
            validate_change(temporary, yaml, data, old, executable)
            if path.read_text() != old:
                raise ValueError("Yapılandırma kayıt sırasında değişti.")
            backup_dir = path.parent / "backups"
            stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S.%fZ")
            backup = backup_dir / ("config-" + stamp + ".yaml")
            with backup.open("x", encoding="utf-8") as handle:
                os.fchmod(handle.fileno(), 0o600)
                handle.write(old)
                handle.flush()
                os.fsync(handle.fileno())
            sync_directory(backup_dir)
            os.replace(temporary, path)
            sync_directory(path.parent)
            for expired in sorted(backup_dir.glob("config-*.yaml"))[:-20]:
                expired.unlink()
        finally:
            temporary.unlink(missing_ok=True)


def sync_directory(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)
