"""Render the edge nginx configuration (P1b D1). Used by deploy/install-gateway.sh and the tests."""

import argparse
import re
from pathlib import Path

PLACEHOLDER = re.compile(r"@[A-Z_]+@")


def render(template: str, values: dict[str, str]) -> str:
    text = template
    for key, value in values.items():
        text = text.replace(f"@{key}@", value)
    missing = sorted(set(PLACEHOLDER.findall(text)))
    if missing:
        raise ValueError(f"Unfilled placeholders: {', '.join(missing)}")
    return text


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Render the Sisyphos edge nginx configuration.")
    parser.add_argument("--template", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--set", action="append", default=[], metavar="KEY=VALUE")
    args = parser.parse_args(argv)
    values = dict(item.split("=", 1) for item in args.set)
    args.out.write_text(render(args.template.read_text(), values))
    args.out.chmod(0o644)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
