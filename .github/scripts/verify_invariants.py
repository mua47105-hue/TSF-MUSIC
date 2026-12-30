#!/usr/bin/env python3
"""
Deterministic Anti-Cheat & Invariant Telemetry Gate for TSF-MUSIC Native Kotlin Port.

Runs after `./gradlew testDebugUnitTest assembleDebug` and BEFORE git push:
  1. Scans native/**/src/main/**/*.kt for forbidden stubs (`TODO(`, `NotImplementedError`,
     empty `catch (...) {}`) and forbidden `Random` usage in `:core:mindbeat` / `:core:audio`.
  2. Parses real JUnit XML test results under `native/**/build/test-results/**/*.xml`
     and matches passing test names against the exact 220 invariant IDs in
     `docs/native-port/INVARIANTS.md`.
  3. Writes `/tmp/invariant-report.json` and `/tmp/invariant-summary.md`, and optionally
     updates the live telemetry block in `WHATS_NOT_BUILT.md`.

Exit codes:
  0 = clean (or `native/` not yet scaffolded — no `gradlew`, no `src/main` sources)
  1 = gate failed: anti-cheat violation (stubs, empty catch, forbidden
      Random), OR failed/skipped JUnit tests, OR missing JUnit evidence
      (no XML reports / no tests / malformed reports) while `native/` is
      scaffolded, OR `--require-verified` floor not met
"""

import argparse
import glob
import json
import os
import re
import sys
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from pathlib import Path


INVARIANTS_DOC = Path("docs/native-port/INVARIANTS.md")
TRACKER_DOC = Path("WHATS_NOT_BUILT.md")
NATIVE_DIR = Path("native")
APK_RELEASE_URL = "https://github.com/mua47105-hue/TSF-MUSIC/releases/tag/nightly-kotlin-debug"

START_MARKER = "<!-- TELEMETRY:START -->"
END_MARKER = "<!-- TELEMETRY:END -->"

# IDs that must NOT be credited from a passing display name because the full
# clause has not shipped real Kotlin behavior yet. A passing name alone is NOT
# evidence: remove an ID only in the same commit that ships the missing
# behavior + lock test and restores its [x] in WHATS_NOT_BUILT.md.
# All audit-reverted IDs are restored: E1/E3/E4/E5/E8/E9/E12/A47 (2026-12-19
# Android migration), C3 (blame splits), G8 (2026-12-20 defensive-parse locks),
# A33 (WebView/minter host e4b5744 + #29 dead-page liveness guard), and F18
# (#28: TsfSearchBackend over searchMusicV2/verifyLyrics/prefetch/YtAppend/FTS
# + real :app Index-tab behavioral lock + thin-page eager top-up).
REVERTED_IDS: set[str] = set()


def load_canonical_invariants(doc_path: Path) -> set[str]:
    if not doc_path.exists():
        return set()
    text = doc_path.read_text(encoding="utf-8", errors="ignore")
    # Match `- A1 · ...` or `- G8 · ...`
    ids = set(re.findall(r"^\s*-\s+([A-G]\d+)\s*[·\-:]", text, flags=re.M))
    if not ids:
        ids = set(re.findall(r"\b([A-G]\d+)\b", text))
    return ids


def strip_line_comment(line: str) -> str:
    idx = line.find("//")
    return line[:idx] if idx != -1 else line


def scan_kotlin_anti_cheat(native_dir: Path) -> list[dict]:
    violations: list[dict] = []
    if not native_dir.exists():
        return violations

    kt_files = sorted(native_dir.glob("**/src/main/**/*.kt"))
    for path in kt_files:
        rel = path.as_posix()
        text = path.read_text(encoding="utf-8", errors="ignore")
        lines = text.splitlines()

        in_block_comment = False
        for lineno, raw_line in enumerate(lines, start=1):
            line = raw_line
            if in_block_comment:
                if "*/" in line:
                    line = line.split("*/", 1)[1]
                    in_block_comment = False
                else:
                    continue
            while "/*" in line:
                before, rest = line.split("/*", 1)
                if "*/" in rest:
                    line = before + rest.split("*/", 1)[1]
                else:
                    line = before
                    in_block_comment = True
                    break

            code = strip_line_comment(line)

            if re.search(r"\bTODO\s*\(", code):
                violations.append({"file": rel, "line": lineno, "rule": "NO_TODO_STUB", "snippet": raw_line.strip()[:120]})
            if re.search(r"\bTODO\s*:|\bFIXME\b", raw_line):
                violations.append({"file": rel, "line": lineno, "rule": "NO_TODO_COMMENT", "snippet": raw_line.strip()[:120]})
            if re.search(r"\bNotImplementedError\b", code):
                violations.append({"file": rel, "line": lineno, "rule": "NO_NOT_IMPLEMENTED", "snippet": raw_line.strip()[:120]})
            # A one-line expression-bodied Boolean function returning the
            # literal `false` is a production no-op stub (e.g. nativePrefetch).
            if re.search(r"\bfun\s+\w+\s*\([^)]*\)\s*:\s*Boolean\s*=\s*false\b", code):
                violations.append({"file": rel, "line": lineno, "rule": "NO_FALSE_STUB", "snippet": raw_line.strip()[:120]})

            # Determinism law: no kotlin.random.Random or java.util.Random in mindbeat/audio main sources
            if ("/core/mindbeat/src/main/" in rel or "/core/audio/src/main/" in rel):
                if re.search(r"\b(kotlin\.random\.Random|java\.util\.Random|ThreadLocalRandom)\b", code):
                    violations.append({"file": rel, "line": lineno, "rule": "DETERMINISM_NO_RANDOM", "snippet": raw_line.strip()[:120]})

            # #149: minSdk 24 has no java.time.* before API 26 and core-library
            # desugaring is not enabled; production sources must stay API-24-safe.
            if re.search(r"\bimport\s+java\.time(?:\.|\b)", code) or re.search(r"\bjava\.time\.", code):
                violations.append({"file": rel, "line": lineno, "rule": "NO_UNDESUGARED_JAVA_TIME", "snippet": raw_line.strip()[:120]})

            # #166: java.util.Base64 is API 26+ on minSdk 24 without desugaring.
            if re.search(r"\bjava\.util\.Base64\b", code) or re.search(r"\bBase64\s*\.\s*(?:getDecoder|getUrlDecoder|getEncoder|getUrlEncoder|getMimeDecoder|getMimeEncoder)\b", code):
                violations.append({"file": rel, "line": lineno, "rule": "NO_UNDESUGARED_JAVA_BASE64", "snippet": raw_line.strip()[:120]})

            # #165: Resources.getFont(int) is API 26+; ResourcesCompat.getFont is safe.
            if re.search(r"(?<!Compat)\.\s*getFont\s*\(", code):
                violations.append({"file": rel, "line": lineno, "rule": "NO_API26_RESOURCES_GET_FONT", "snippet": raw_line.strip()[:120]})

        # Catch bodies containing only whitespace and/or comments are silent
        # failures, even though a regex for literally `{}` would pass them.
        for m in re.finditer(r"catch\s*\([^)]*\)\s*\{([^}]*)\}", text, re.S):
            body = re.sub(r"/\*.*?\*/", "", m.group(1), flags=re.S)
            body = re.sub(r"//[^\n]*", "", body)
            if body.strip() == "":
                lineno = text[: m.start()].count("\n") + 1
                violations.append({
                    "file": rel,
                    "line": lineno,
                    "rule": "NO_SILENT_CATCH",
                    "snippet": " ".join(m.group(0).split())[:120],
                })

    return violations


def native_scaffolded(native_dir: Path) -> bool:
    """True when the Kotlin port tree is real (gradlew or any src/main .kt)."""
    if not native_dir.exists():
        return False
    if (native_dir / "gradlew").exists():
        return True
    return any(native_dir.glob("**/src/main/**/*.kt"))


def parse_junit_results(native_dir: Path, canonical_ids: set[str]) -> dict:
    verified_ids: set[str] = set()
    malformed = 0
    xml_files = sorted(glob.glob(str(native_dir / "**" / "build" / "test-results" / "**" / "*.xml"), recursive=True))
    # Android library modules emit the SAME tests under both `test` and
    # `testDebugUnitTest`; count each (class, method) once (issue #11).
    # #87 — dedupe keeps the WORST outcome, never the first one: a passing
    # debug variant must not mask a failing/skipped release variant.
    worst: dict[tuple[str, str], dict] = {}
    rank = {"passed": 0, "skipped": 1, "failed": 2}

    for xml_file in xml_files:
        try:
            tree = ET.parse(xml_file)
            root = tree.getroot()
        except Exception:
            # #85 — a corrupt report is missing evidence, not a pass.
            malformed += 1
            continue

        for tc in root.iter("testcase"):
            key = (tc.attrib.get("classname", ""), tc.attrib.get("name", ""))
            has_failure = tc.find("failure") is not None or tc.find("error") is not None
            has_skip = tc.find("skipped") is not None
            outcome = "failed" if has_failure else ("skipped" if has_skip else "passed")
            prior = worst.get(key)
            if prior is None or rank[outcome] > rank[prior["outcome"]]:
                worst[key] = {
                    "outcome": outcome,
                    "combined": f"{tc.attrib.get('classname', '')} {tc.attrib.get('name', '')}",
                }

    total = len(worst)
    failed = sum(1 for v in worst.values() if v["outcome"] == "failed")
    skipped = sum(1 for v in worst.values() if v["outcome"] == "skipped")
    for entry in worst.values():
        if entry["outcome"] != "passed":
            continue
        # Trailing '/' is excluded so "C3/C1 support" no longer credits C3.
        for match in re.findall(r"(?<![A-Za-z0-9])([A-G]\d+)(?![A-Za-z0-9/])", entry["combined"]):
            if match in REVERTED_IDS:
                continue
            if not canonical_ids or match in canonical_ids:
                verified_ids.add(match)

    passed = max(0, total - failed - skipped)
    return {
        "xml_files": len(xml_files),
        "malformed": malformed,
        "total": total,
        "passed": passed,
        "failed": failed,
        "skipped": skipped,
        "verified_ids": sorted(verified_ids),
    }


def make_bar(done: int, total: int, width: int = 12) -> str:
    if total <= 0:
        return "[" + "░" * width + "] 0%"
    ratio = min(1.0, max(0.0, done / total))
    filled = round(ratio * width)
    pct = round(ratio * 100)
    return f"[{'█' * filled}{'░' * (width - filled)}] {pct}%"


def build_summary_md(canonical_ids: set[str], junit: dict, violations: list[dict]) -> str:
    total_inv = len(canonical_ids) or 220
    verified_set = set(junit["verified_ids"])
    done_inv = len(verified_set)
    bar = make_bar(done_inv, total_inv)
    ts = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M UTC")

    prefixes = ["A", "B", "C", "D", "E", "F", "G"]
    slice_parts = []
    for p in prefixes:
        p_total = sum(1 for x in canonical_ids if x.startswith(p))
        p_done = sum(1 for x in verified_set if x.startswith(p))
        slice_parts.append(f"`{p}:{p_done}/{p_total}`")

    cheat_status = "PASS (0 stubs, 0 forbidden RNG)" if not violations else f"FAIL ({len(violations)} violation(s))"
    lines = [
        f"### Live CI Telemetry (`{ts}`)",
        f"- **Verified Invariants (from real JUnit XML):** `{done_inv} / {total_inv}` {bar}",
        f"- **Slice Coverage:** {' · '.join(slice_parts)}",
        f"- **JUnit Suite:** `{junit['passed']} passed` / `{junit['total']} total` (`{junit['failed']} failed`, `{junit['skipped']} skipped` across {junit['xml_files']} XML reports)",
        f"- **Anti-Cheat Gate:** `{cheat_status}`",
        f"- **Latest Debug APK:** [nightly-kotlin-debug Release]({APK_RELEASE_URL})",
    ]
    if violations:
        lines.append("")
        lines.append("#### Anti-Cheat Violations (Blocking Push)")
        for v in violations[:20]:
            lines.append(f"- `{v['file']}:{v['line']}` **[{v['rule']}]** `{v['snippet']}`")
    return "\n".join(lines)


def update_dashboard(tracker_path: Path, summary_md: str) -> None:
    if not tracker_path.exists():
        return
    content = tracker_path.read_text(encoding="utf-8")
    block = f"{START_MARKER}\n{summary_md}\n{END_MARKER}"
    if START_MARKER in content and END_MARKER in content:
        new_content = re.sub(
            re.escape(START_MARKER) + r"[\s\S]*?" + re.escape(END_MARKER),
            lambda _: block,
            content,
            count=1,
        )
    else:
        # Insert right after the first H1 heading line
        parts = content.split("\n", 1)
        new_content = f"{parts[0]}\n\n{block}\n\n{parts[1]}" if len(parts) == 2 else f"{content}\n\n{block}\n"
    tracker_path.write_text(new_content, encoding="utf-8")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--native-dir", default=str(NATIVE_DIR))
    parser.add_argument("--invariants-doc", default=str(INVARIANTS_DOC))
    parser.add_argument("--tracker-doc", default=str(TRACKER_DOC))
    parser.add_argument("--update-dashboard", action="store_true")
    parser.add_argument("--report-json", default="/tmp/invariant-report.json")
    parser.add_argument("--summary-md", default="/tmp/invariant-summary.md")
    parser.add_argument(
        "--require-verified",
        type=int,
        default=0,
        help="Minimum number of canonical invariants that must be verified "
        "from passing JUnit tests (0 = telemetry only, no floor).",
    )
    args = parser.parse_args()

    native_dir = Path(args.native_dir)
    canonical_ids = load_canonical_invariants(Path(args.invariants_doc))
    violations = scan_kotlin_anti_cheat(native_dir)
    junit = parse_junit_results(native_dir, canonical_ids)
    summary_md = build_summary_md(canonical_ids, junit, violations)

    report = {
        "canonical_count": len(canonical_ids),
        "verified_count": len(junit["verified_ids"]),
        "junit": junit,
        "violations": violations,
    }
    Path(args.report_json).write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    Path(args.summary_md).write_text(summary_md + "\n", encoding="utf-8")

    print(summary_md)

    if args.update_dashboard:
        update_dashboard(Path(args.tracker_doc), summary_md)

    if violations:
        print(f"\nANTI-CHEAT GATE FAILED: {len(violations)} violation(s) detected.", file=sys.stderr)
        return 1

    # #85 — hard JUnit gates: a scaffolded native/ tree must back its
    # invariant telemetry with real, passing, non-skipped JUnit evidence.
    # A verifier that exits 0 on failed/skipped tests or on absent evidence
    # lets callers gate "green" on runs that never actually passed.
    scaffolded = native_scaffolded(native_dir)
    if scaffolded:
        if junit["xml_files"] == 0:
            print("\nJUNIT GATE FAILED: native/ is scaffolded but no JUnit XML reports were found.", file=sys.stderr)
            return 1
        if junit["malformed"] > 0:
            print(
                f"\nJUNIT GATE FAILED: {junit['malformed']} malformed JUnit XML report(s); "
                "missing evidence cannot pass.",
                file=sys.stderr,
            )
            return 1
        if junit["total"] == 0:
            print("\nJUNIT GATE FAILED: JUnit XML reports contain zero tests.", file=sys.stderr)
            return 1
        if junit["failed"] > 0:
            print(f"\nJUNIT GATE FAILED: {junit['failed']} test(s) failed.", file=sys.stderr)
            return 1
        if junit["skipped"] > 0:
            print(f"\nJUNIT GATE FAILED: {junit['skipped']} test(s) skipped.", file=sys.stderr)
            return 1
    if args.require_verified > 0 and len(junit["verified_ids"]) < args.require_verified:
        print(
            f"\nINVARIANT FLOOR FAILED: {len(junit['verified_ids'])} verified < required {args.require_verified}.",
            file=sys.stderr,
        )
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
