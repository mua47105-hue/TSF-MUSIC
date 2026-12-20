#!/usr/bin/env python3
"""Build a lane worker prompt from the worker_gauntlet.md template.

Substitution contract (order matters — the concrete handoff filename must be
replaced before the generic <ID> placeholder):

    TEMPLATE LANE_ID LANE_BRANCH SCOPE PATHS HANDOFF OUTPUT

Exit codes: 0 ok, 2 usage/IO error.
"""

from __future__ import annotations

from pathlib import Path
import sys


def build(template: Path, lane_id: str, branch: str, scope: str, paths: str, handoff: str) -> str:
    text = template.read_text(encoding="utf-8")
    text = text.replace("HANDOFF_LANE_<ID>.md", handoff)
    text = text.replace("LANE_ID", lane_id)
    text = text.replace("LANE_BRANCH", branch)
    text = text.replace("<ID>", lane_id)
    text = text.replace("allowed paths", f"allowed paths ({paths})")
    text = text.replace("lane scope", scope)
    return text


def main() -> int:
    if len(sys.argv) != 8:
        print(
            "Usage: build_worker_prompt.py TEMPLATE LANE_ID LANE_BRANCH SCOPE PATHS HANDOFF OUTPUT",
            file=sys.stderr,
        )
        return 2
    template, lane_id, branch, scope, paths, handoff, output = sys.argv[1:8]
    try:
        prompt = build(Path(template), lane_id, branch, scope, paths, handoff)
    except OSError as exc:
        print(f"Unable to read prompt template {template}: {exc}", file=sys.stderr)
        return 2
    Path(output).write_text(prompt, encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
