#!/usr/bin/env python3
"""Validate .github/factory/lanes.json + lanes_lookup.py against the real repo.

Guards the 3-lane factory contract: exactly the three expected lanes, correct
branches/labels/handoffs, allowed paths that exist in the repo, modules
registered in native/settings.gradle.kts, and a worker script whose module
mapping matches the config.
"""

from __future__ import annotations

import json
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
CONFIG_PATH = ROOT / ".github/factory/lanes.json"
LOOKUP = ROOT / ".github/scripts/lanes_lookup.py"
WORKER = ROOT / ".github/scripts/run_worker.sh"
SETTINGS = ROOT / "native/settings.gradle.kts"
GAUNTLET = ROOT / ".github/prompts/worker_gauntlet.md"
PROMPT_BUILDER = ROOT / ".github/scripts/build_worker_prompt.py"

EXPECTED_LANES = ("audio", "ui-core", "ui-ai")
LANE_TEST_TASKS = {
    "audio": ":core:audio:testDebugUnitTest",
    "ui-core": ":feature:core:testDebugUnitTest",
    "ui-ai": ":feature:ai:testDebugUnitTest",
}


class LaneConfigTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.config = json.loads(CONFIG_PATH.read_text(encoding="utf-8"))

    def test_expected_lane_set(self) -> None:
        ids = tuple(lane["id"] for lane in self.config["lanes"])
        self.assertEqual(ids, EXPECTED_LANES)

    def test_top_level_contract(self) -> None:
        self.assertEqual(self.config["integration_branch"], "native-kotlin-compose")
        self.assertEqual(
            self.config["default_model"], "opencode/deepseek-v4.1-flash-free#max"
        )
        self.assertEqual(self.config["healing_model"], "opencode/hy4-flash-free")

    def test_lane_fields(self) -> None:
        for lane in self.config["lanes"]:
            with self.subTest(lane=lane["id"]):
                self.assertEqual(lane["branch"], f"lane/{lane['id']}")
                self.assertEqual(
                    lane["handoff"],
                    f"HANDOFF_LANE_{lane['id'].upper().replace('-', '_')}.md",
                )
                self.assertTrue(lane["artifact_prefix"].startswith("opencode-lane-"))
                self.assertEqual(lane["issue_label"], f"lane:{lane['id']}")
                self.assertTrue(lane["scope"].strip())
                self.assertGreaterEqual(len(lane["allowed_paths"]), 2)
                # every lane owns exactly one source tree + its handoff file
                source_paths = [
                    path
                    for path in lane["allowed_paths"]
                    if path != lane["handoff"]
                ]
                self.assertEqual(len(source_paths), 1, lane["allowed_paths"])
                self.assertTrue(source_paths[0].endswith("/"))

    def test_allowed_paths_exist_in_repo(self) -> None:
        for lane in self.config["lanes"]:
            for path in lane["allowed_paths"]:
                if path == lane["handoff"]:
                    continue
                resolved = ROOT / path
                self.assertTrue(
                    resolved.is_dir(), f"missing allowed path dir: {path}"
                )
                self.assertTrue(
                    any(resolved.iterdir()), f"allowed path dir is empty: {path}"
                )

    def test_lane_modules_registered_in_settings(self) -> None:
        settings = SETTINGS.read_text(encoding="utf-8")
        for lane in self.config["lanes"]:
            source_dir = next(
                path for path in lane["allowed_paths"] if path != lane["handoff"]
            )
            module = ":" + source_dir.removeprefix("native/").rstrip("/").replace("/", ":")
            self.assertIn(f'include("{module}")', settings, module)

    def test_worker_lane_task_mapping_matches_config(self) -> None:
        worker = WORKER.read_text(encoding="utf-8")
        for lane_id, task in LANE_TEST_TASKS.items():
            self.assertIn(f'{lane_id}) LANE_TEST_TASK="{task}"', worker)

    def test_lanes_lookup_matches_json(self) -> None:
        for lane in self.config["lanes"]:
            result = subprocess.run(
                ["python3", str(LOOKUP), lane["id"]],
                cwd=ROOT,
                capture_output=True,
                text=True,
                check=True,
            )
            lines = result.stdout.strip().splitlines()
            self.assertEqual(
                lines[0], self.config["integration_branch"], lane["id"]
            )
            self.assertEqual(lines[1], self.config["default_model"], lane["id"])
            self.assertEqual(lines[2], self.config["healing_model"], lane["id"])
            self.assertEqual(lines[3], lane["branch"], lane["id"])
            self.assertEqual(lines[4], lane["handoff"], lane["id"])
            self.assertEqual(lines[5], lane["artifact_prefix"], lane["id"])
            self.assertEqual(lines[6], lane["issue_label"], lane["id"])
            self.assertEqual(lines[7], lane["scope"], lane["id"])
            self.assertEqual(lines[8:], lane["allowed_paths"], lane["id"])

    def test_lanes_lookup_rejects_unknown_lane(self) -> None:
        result = subprocess.run(
            ["python3", str(LOOKUP), "nope"],
            cwd=ROOT,
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Unknown lane", result.stderr)

    def test_worker_has_no_bot_coauthor_trailer(self) -> None:
        for script in (WORKER, ROOT / ".github/scripts/run_orchestrator.sh"):
            text = script.read_text(encoding="utf-8")
            self.assertNotIn("Co-authored-by", text, script.name)
            self.assertNotIn("copilot-swe-agent", text, script.name)


class WorkerPromptTest(unittest.TestCase):
    """Regression: the live 16:22Z 2026-12-20 lane runs died with an empty
    prompt ('You must provide a message') because the inline prompt builder
    mis-sliced its argv. The builder is now a standalone, tested script and
    run_worker.sh treats any prompt-build failure as fatal (exit 2)."""

    def _build(self, tmp: Path, lane: dict) -> Path:
        output = tmp / "prompt.md"
        paths = " ".join(lane["allowed_paths"])
        result = subprocess.run(
            [
                "python3",
                str(PROMPT_BUILDER),
                str(GAUNTLET),
                lane["id"],
                lane["branch"],
                lane["scope"],
                paths,
                lane["handoff"],
                str(output),
            ],
            cwd=ROOT,
            capture_output=True,
            text=True,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        return output

    def test_prompt_substitution_for_every_lane(self) -> None:
        import tempfile

        config = json.loads(CONFIG_PATH.read_text(encoding="utf-8"))
        with tempfile.TemporaryDirectory(prefix="worker-prompt-") as temporary:
            tmp = Path(temporary)
            for lane in config["lanes"]:
                with self.subTest(lane=lane["id"]):
                    output = self._build(tmp, lane)
                    text = output.read_text(encoding="utf-8")
                    self.assertGreater(len(text), 2000)
                    self.assertIn(f"worker for `{lane['id']}`", text)
                    self.assertIn(f"branch `{lane['branch']}`", text)
                    self.assertIn(lane["handoff"], text)
                    self.assertIn(lane["scope"], text)
                    for path in lane["allowed_paths"]:
                        self.assertIn(path, text)
                    # no leftover template placeholders
                    self.assertNotIn("LANE_ID", text)
                    self.assertNotIn("LANE_BRANCH", text)
                    self.assertNotIn("<ID>", text)

    def test_prompt_builder_rejects_wrong_arg_count(self) -> None:
        result = subprocess.run(
            ["python3", str(PROMPT_BUILDER), str(GAUNTLET), "audio"],
            cwd=ROOT,
            capture_output=True,
            text=True,
        )
        self.assertEqual(result.returncode, 2)
        self.assertIn("Usage", result.stderr)

    def test_worker_calls_builder_and_fails_hard_on_prompt_errors(self) -> None:
        worker = WORKER.read_text(encoding="utf-8")
        self.assertIn("build_worker_prompt.py", worker)
        self.assertIn('|| exit 2', worker)


if __name__ == "__main__":
    unittest.main()
