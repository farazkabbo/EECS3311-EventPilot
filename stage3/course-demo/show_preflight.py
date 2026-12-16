"""Prints each preflight Input, the Agent's answer and the recorded span names (no keys, no headers).

Usage: python show_preflight.py results-preflight-claude
"""

import json
import sys
from pathlib import Path


def names(obj):
    if isinstance(obj, dict):
        if isinstance(obj.get("name"), str) and obj["name"].startswith(("chat ", "execute_tool ", "invoke_agent ")):
            yield obj["name"]
        for value in obj.values():
            yield from names(value)
    elif isinstance(obj, list):
        for item in obj:
            yield from names(item)


def main():
    root = Path(sys.argv[1] if len(sys.argv) > 1 else "results-preflight-claude")
    runs = sorted((root / ".kuma" / "runs").glob("run_*"), key=lambda p: p.stat().st_mtime)
    if not runs:
        print("no preflight run found in", root)
        return
    for step in sorted((runs[-1] / "submissions").glob("step-*.json")):
        data = json.loads(step.read_text(encoding="utf-8"))
        output = next((v for k, v in _items(data) if k == "output"), "")
        print(f"--- {step.stem}  spans: {sorted(set(names(data)))}")
        print(str(output)[:600])
        print()


def _items(obj):
    if isinstance(obj, dict):
        for key, value in obj.items():
            yield key, value
            yield from _items(value)
    elif isinstance(obj, list):
        for item in obj:
            yield from _items(item)


if __name__ == "__main__":
    main()
