#!/usr/bin/env python3
"""Lane configuration lookup for the 3-lane parallel factory.

Prints one lane's config as newline-separated fields so run_worker.sh can
consume it with `mapfile`:

    integration_branch
    default_model
    healing_model
    lane.branch
    lane.handoff
    lane.artifact_prefix
    lane.issue_label
    lane.scope
    lane.allowed_paths... (one per line)

Exit codes: 0 ok, 1 unknown lane / bad config, 2 usage.
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

CONFIG_PATH = Path(".github/factory/lanes.json")
REQUIRED_TOP_LEVEL = ("integration_branch", "default_model", "healing_model", "lanes")
REQUIRED_LANE_FIELDS = (
    "id",
    "branch",
    "handoff",
    "artifact_prefix",
    "issue_label",
    "allowed_paths",
    "scope",
)


def load_config(path: Path = CONFIG_PATH) -> dict:
    config = json.loads(path.read_text(encoding="utf-8"))
    for key in REQUIRED_TOP_LEVEL:
        if key not in config:
            raise SystemExit(f"lanes.json is missing required key: {key}")
    if not isinstance(config["lanes"], list) or not config["lanes"]:
        raise SystemExit("lanes.json must contain a non-empty 'lanes' array")
    for lane in config["lanes"]:
        for field in REQUIRED_LANE_FIELDS:
            if field not in lane:
                raise SystemExit(f"lane entry is missing required field: {field}")
        if not isinstance(lane["allowed_paths"], list) or not lane["allowed_paths"]:
            raise SystemExit(f"lane {lane['id']} has no allowed_paths")
    return config


def main() -> int:
    if len(sys.argv) != 2:
        print(f"Usage: {sys.argv[0]} LANE_ID", file=sys.stderr)
        return 2
    lane_id = sys.argv[1]
    try:
        config = load_config()
    except FileNotFoundError:
        print(f"lane config not found: {CONFIG_PATH}", file=sys.stderr)
        return 1
    except json.JSONDecodeError as exc:
        print(f"lane config is not valid JSON: {exc}", file=sys.stderr)
        return 1
    except SystemExit as exc:
        print(f"lane config is invalid: {exc}", file=sys.stderr)
        return 1

    lane = next((item for item in config["lanes"] if item["id"] == lane_id), None)
    if lane is None:
        known = ", ".join(item["id"] for item in config["lanes"])
        print(f"Unknown lane: {lane_id} (known: {known})", file=sys.stderr)
        return 1

    lines = [
        config["integration_branch"],
        config["default_model"],
        config["healing_model"],
        lane["branch"],
        lane["handoff"],
        lane["artifact_prefix"],
        lane["issue_label"],
        lane["scope"],
        *lane["allowed_paths"],
    ]
    print("\n".join(lines))
    return 0


if __name__ == "__main__":
    sys.exit(main())
