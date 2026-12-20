#!/usr/bin/env python3
"""Exercise the worker boundary guard against a real temporary Git remote.

Proves that enforce_lane_boundary.sh strips out-of-lane changes (including
untracked files, workflow edits, and files outside the lane's allowed paths)
while preserving both in-lane work and concurrent integration-branch changes.
Adapted from the lane-factory blueprint; the bot co-author trailer was removed
(the factory commits with the runner identity only).
"""

from pathlib import Path
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[3]
GUARD = ROOT / ".github/scripts/enforce_lane_boundary.sh"


def git(directory: Path, *args: str) -> str:
    result = subprocess.run(
        ["git", *args],
        cwd=directory,
        check=False,
        capture_output=True,
        text=True,
    )
    if result.returncode:
        raise AssertionError(f"git {' '.join(args)} failed: {result.stderr}")
    return result.stdout.strip()


def commit(directory: Path, subject: str) -> str:
    return git(directory, "commit", "-m", subject)


class WorkerBoundaryTest(unittest.TestCase):
    def test_strips_out_of_lane_changes_and_keeps_concurrent_integration(self) -> None:
        with tempfile.TemporaryDirectory(prefix="worker-boundary-") as temporary:
            root = Path(temporary)
            remote = root / "remote.git"
            worker = root / "worker"
            integrator = root / "integrator"
            git(root, "init", "--bare", str(remote))
            git(root, "init", "-b", "native-kotlin-compose", str(worker))
            git(worker, "config", "user.name", "Boundary Test")
            git(worker, "config", "user.email", "boundary@example.invalid")
            files = {
                "native/core/audio/Existing.kt": "package audio\n",
                "native/feature/core/Existing.kt": "package feature.core\n",
                ".github/workflows/opencode-worker.yml": "name: stable\n",
            }
            for name, contents in files.items():
                path = worker / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(contents, encoding="utf-8")
            git(worker, "add", ".")
            commit(worker, "base")
            git(worker, "remote", "add", "origin", str(remote))
            git(worker, "push", "origin", "HEAD:refs/heads/native-kotlin-compose")
            base = git(worker, "rev-parse", "HEAD")
            git(worker, "branch", "lane/audio")
            git(worker, "push", "origin", "lane/audio")

            git(root, "clone", "--branch", "native-kotlin-compose", str(remote), str(integrator))
            git(integrator, "config", "user.name", "Concurrent Integrator")
            git(integrator, "config", "user.email", "integration@example.invalid")
            concurrent = integrator / "native/feature/core/Concurrent.kt"
            concurrent.write_text("package feature.core\n// concurrent integration\n", encoding="utf-8")
            git(integrator, "add", "native/feature/core/Concurrent.kt")
            commit(integrator, "concurrent integration")
            git(integrator, "push", "origin", "native-kotlin-compose")
            integration_sha = git(integrator, "rev-parse", "HEAD")

            git(worker, "fetch", "origin")
            git(worker, "checkout", "lane/audio")
            git(worker, "rebase", "origin/native-kotlin-compose")
            baseline = git(worker, "merge-base", "HEAD", "origin/lane/audio")
            self.assertEqual(base, baseline)

            (worker / "native/core/audio/Bar.kt").write_text("package audio\n", encoding="utf-8")
            (worker / "native/feature/core/Foo.kt").write_text("package feature.core\n", encoding="utf-8")
            (worker / ".github/workflows/opencode-worker.yml").write_text("name: changed\n", encoding="utf-8")
            git(worker, "add", ".")
            commit(worker, "worker changes with boundary violations")
            (worker / "native/feature/core/Untracked.kt").write_text(
                "package feature.core\n", encoding="utf-8"
            )
            (worker / ".github/workflows/opencode-untracked.yml").write_text(
                "name: untracked\n", encoding="utf-8"
            )
            (worker / "HANDOFF_LANE_AUDIO.md").write_text("# Audio handoff\n", encoding="utf-8")
            (worker / "HANDOFF_LANE_AUDIO.md.bak").write_text("out of scope\n", encoding="utf-8")
            subprocess.run(
                [
                    "bash",
                    str(GUARD),
                    baseline,
                    "origin/native-kotlin-compose",
                    "native/core/audio/",
                    "HANDOFF_LANE_AUDIO.md",
                ],
                cwd=worker,
                check=True,
                capture_output=True,
                text=True,
            )

            self.assertTrue((worker / "native/core/audio/Bar.kt").is_file())
            self.assertFalse((worker / "native/feature/core/Foo.kt").exists())
            self.assertFalse((worker / "native/feature/core/Untracked.kt").exists())
            self.assertEqual(
                "name: stable\n",
                (worker / ".github/workflows/opencode-worker.yml").read_text(encoding="utf-8"),
            )
            self.assertFalse((worker / ".github/workflows/opencode-untracked.yml").exists())
            self.assertTrue((worker / "HANDOFF_LANE_AUDIO.md").is_file())
            self.assertFalse((worker / "HANDOFF_LANE_AUDIO.md.bak").exists())
            self.assertTrue((worker / "native/feature/core/Concurrent.kt").is_file())
            git(worker, "add", "-A")
            commit(worker, "apply lane boundary cleanup")
            git(worker, "push", "origin", "HEAD:refs/heads/lane/audio")
            remote_lane = git(root, "--git-dir", str(remote), "rev-parse", "refs/heads/lane/audio")
            self.assertEqual(git(worker, "rev-parse", "HEAD"), remote_lane)
            subprocess.run(
                ["git", "--git-dir", str(remote), "merge-base", "--is-ancestor", integration_sha, remote_lane],
                check=True,
                capture_output=True,
            )

    def test_guard_rejects_bad_arguments(self) -> None:
        with tempfile.TemporaryDirectory(prefix="worker-boundary-bad-") as temporary:
            workdir = Path(temporary)
            for argv in ([], ["only-one-arg"], ["bad-sha", "also-bad"]):
                result = subprocess.run(
                    ["bash", str(GUARD), *argv],
                    cwd=workdir,
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(result.returncode, 2, argv)
                self.assertIn("Usage", result.stderr)


if __name__ == "__main__":
    unittest.main()
