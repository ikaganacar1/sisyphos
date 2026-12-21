"""Build the form option catalogue from the installed engines' CLI help."""
import argparse
import ast
import json
import re
from pathlib import Path

FLAG = re.compile(r"(?<!\S)--?[\w][\w.-]*(?=\s|,|$)")
NARGS = re.compile(r"(\[[A-Z_]+(?: \.\.\.)?\]|\.\.\.)$")
CATEGORIES = re.compile(r"^([\w][\w -]+):\s*$")
EXCLUDED = {"--help", "--usage", "--version", "--host", "--port", "--model", "-m",
            "--alias", "-a", "--served-model-name"}


def options(text, backend):
    records = []
    category = ""
    current = None
    for line in text.splitlines():
        if line.startswith("-----") or CATEGORIES.fullmatch(line):
            category = line.strip("- :")
        if backend == "vllm":
            heading = line.startswith("  -")
        else:
            heading = line.startswith("-") and not line.startswith("-----")
        if not heading:
            if current and line.startswith(" " * 16) and line.strip():
                current["help"] += " " + line.strip()
            continue
        signature, *description = re.split(r"(?<![,\s])\s{2,}", line.strip(), maxsplit=1)
        signature = signature.split(" or name registered in ", 1)[0]
        flags = FLAG.findall(signature)
        current = None
        if not flags or EXCLUDED.intersection(flags):
            continue
        argument = FLAG.sub("", signature).strip(" ,")
        choices = []
        if match := re.match(r"\{([^}]+)\}", argument):
            choices = match.group(1).split(",")
        elif argument.startswith("['") and "'" in argument:
            try:
                choices = ast.literal_eval(argument[:argument.index("]") + 1])
            except (ValueError, SyntaxError):
                pass
        elif match := re.fullmatch(r"[\[<]([\w|.-]+)[\]>]", argument):
            if "|" in match.group(1):
                choices = match.group(1).split("|")
        many = not choices and bool(NARGS.search(argument))
        arity = len(argument.split()) if re.fullmatch(r"[A-Z_]+(?: [A-Z_]+)+", argument) else 1
        canonical = next((flag for flag in flags if flag.startswith("--")), flags[0])
        current = {"flag": canonical, "aliases": flags, "kind": "many" if many else "value" if argument else "switch",
                   "arity": arity, "group": category, "help": description[0] if description else ""}
        if choices:
            current["choices"] = choices
        records.append(current)
    return records


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("llama_help", type=Path)
    parser.add_argument("vllm_help", type=Path)
    parser.add_argument("--reasoning-registry", type=Path)
    args = parser.parse_args()
    output = {backend: options(path.read_text(), backend) for backend, path in
              (("llama-server", args.llama_help), ("vllm", args.vllm_help))}
    if args.reasoning_registry:
        module = ast.parse(args.reasoning_registry.read_text())
        for assignment in module.body:
            if isinstance(assignment, ast.Assign) and any(
                isinstance(name, ast.Name) and name.id == "_REASONING_PARSERS_TO_REGISTER"
                for name in assignment.targets
            ):
                names = sorted(ast.literal_eval(assignment.value))
                for option in output["vllm"]:
                    if option["flag"] == "--reasoning-parser":
                        option["choices"] = ["none", *names]
                break
    destination = Path(__file__).with_name("admin") / "backend-options.json"
    destination.write_text(json.dumps(output, ensure_ascii=False, indent=2) + "\n")
