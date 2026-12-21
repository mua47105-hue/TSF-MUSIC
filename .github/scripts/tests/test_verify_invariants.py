#!/usr/bin/env python3
"""Unit tests for .github/scripts/verify_invariants.py (TSF-MUSIC anti-cheat gate).

Covers: canonical invariant loading, anti-cheat Kotlin scanner (all rules),
JUnit XML parsing (dedupe, failure/skip handling, reverted-ID exclusion,
trailing-slash ID exclusion), dashboard update, and end-to-end exit codes.
"""
import importlib.util
import json
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT = HERE.parent / "verify_invariants.py"

spec = importlib.util.spec_from_file_location("verify_invariants", SCRIPT)
vi = importlib.util.module_from_spec(spec)
spec.loader.exec_module(vi)

PASS = 0
FAIL = 0


def ok(msg):
    global PASS
    PASS += 1
    print(f"  PASS: {msg}")


def bad(msg):
    global FAIL
    FAIL += 1
    print(f"  FAIL: {msg}")


def check(desc, cond):
    ok(desc) if cond else bad(desc)


def check_eq(desc, expected, actual):
    if expected == actual:
        ok(desc)
    else:
        bad(f"{desc} (expected {expected!r}, got {actual!r})")


T = Path(tempfile.mkdtemp())

# ---------------- load_canonical_invariants ----------------
print("== load_canonical_invariants ==")
doc = T / "inv.md"
doc.write_text("# Inv\n\n- A1 · first\n- B2 · second\n- G8 · last\n")
ids = vi.load_canonical_invariants(doc)
check_eq("bullet-style IDs parsed", {"A1", "B2", "G8"}, ids)
doc2 = T / "inv2.md"
doc2.write_text("mentions A1 and C42 inline only\n")
check("fallback regex finds inline IDs", {"A1", "C42"} == vi.load_canonical_invariants(doc2))
check_eq("missing doc -> empty set", set(), vi.load_canonical_invariants(T / "nope.md"))

# ---------------- scan_kotlin_anti_cheat ----------------
print("== scan_kotlin_anti_cheat ==")
nd = T / "native"
mk = nd / "core" / "demo" / "src" / "main" / "kotlin"
mk.mkdir(parents=True, exist_ok=True)
(mk / "TodoStub.kt").write_text("fun x() { TODO(\"later\") }\n")
(mk / "TodoComment.kt").write_text("// TODO: fix me\nfun y() {}\n")
(mk / "NotImpl.kt").write_text("fun z() { throw NotImplementedError() }\n")
(mk / "FalseStub.kt").write_text("fun nativePrefetch(): Boolean = false\n")
(mk / "SilentCatch.kt").write_text(
    "fun s() {\n    try { hit() } catch (e: Exception) { }\n}\n"
)
(mk / "CommentCatch.kt").write_text(
    "fun s2() {\n    try { hit() } catch (e: Exception) { /* nothing */ }\n}\n"
)
(mk / "GoodCatch.kt").write_text(
    "fun s3() {\n    try { hit() } catch (e: Exception) { log(e) }\n}\n"
)
(mk / "BlockComment.kt").write_text("/* TODO(not code) */\nfun q() {}\n")
mind = nd / "core" / "mindbeat" / "src" / "main" / "kotlin"
mind.mkdir(parents=True, exist_ok=True)
(mind / "Random.kt").write_text("val r = kotlin.random.Random\n")
net = nd / "core" / "network" / "src" / "main" / "kotlin"
net.mkdir(parents=True, exist_ok=True)
(net / "RandomOk.kt").write_text("val r = java.util.Random\n")  # not mindbeat/audio: allowed

violations = vi.scan_kotlin_anti_cheat(nd)
rules = {(v["file"].split("/")[-1], v["rule"]) for v in violations}
check("NO_TODO_STUB flagged", ("TodoStub.kt", "NO_TODO_STUB") in rules)
check("NO_TODO_COMMENT flagged", ("TodoComment.kt", "NO_TODO_COMMENT") in rules)
check("NO_NOT_IMPLEMENTED flagged", ("NotImpl.kt", "NO_NOT_IMPLEMENTED") in rules)
check("NO_FALSE_STUB flagged", ("FalseStub.kt", "NO_FALSE_STUB") in rules)
check("empty catch flagged (NO_SILENT_CATCH)", ("SilentCatch.kt", "NO_SILENT_CATCH") in rules)
check("comment-only catch flagged", ("CommentCatch.kt", "NO_SILENT_CATCH") in rules)
check("catch with real body NOT flagged", ("GoodCatch.kt", "NO_SILENT_CATCH") not in rules)
check("TODO inside block comment NOT flagged", ("BlockComment.kt", "NO_TODO_STUB") not in rules)
check("DETERMINISM_NO_RANDOM in mindbeat main", ("Random.kt", "DETERMINISM_NO_RANDOM") in rules)
check("Random outside mindbeat/audio NOT flagged", ("RandomOk.kt", "DETERMINISM_NO_RANDOM") not in rules)

# ---------------- parse_junit_results ----------------
print("== parse_junit_results ==")
tr = nd / "core" / "demo" / "build" / "test-results" / "testDebugUnitTest"
tr.mkdir(parents=True, exist_ok=True)
def junit_xml(cases):
    body = "".join(
        f'<testcase classname="{c[0]}" name="{c[1]}">'
        + ('<failure message="boom"/>' if c[2] == "fail" else (" <skipped/>" if c[2] == "skip" else ""))
        + "</testcase>"
        for c in cases
    )
    return f'<?xml version="1.0"?><testsuite name="S" tests="{len(cases)}">{body}</testsuite>'

(tr / "TEST-a.xml").write_text(junit_xml([
    ("FooTest", "A1: decrypt works", "pass"),
    ("BarTest", "C3/C1 support", "pass"),
    ("FailTest", "B2: should fail", "fail"),
    ("SkipTest", "D1: skipped", "skip"),
    ("RevTest", "A33: webview minter", "pass"),
    ("SearchWiringTest", "F18: search screen", "pass"),
]))
# same (classname,name) in a second XML (Android `test` + `testDebugUnitTest` duplication)
tr2 = nd / "core" / "demo" / "build" / "test-results" / "test"
tr2.mkdir(parents=True, exist_ok=True)
(tr2 / "TEST-a.xml").write_text(junit_xml([("FooTest", "A1: decrypt works", "pass")]))

canonical = {"A1", "A47", "B2", "C1", "C3", "D1", "A33", "G8", "F18"}
res = vi.parse_junit_results(nd, canonical)
check_eq("deduped total (6 unique cases)", 6, res["total"])
check_eq("failed counted", 1, res["failed"])
check_eq("skipped counted", 1, res["skipped"])
check_eq("passed = total-failed-skipped", 4, res["passed"])
check_eq("verified IDs exclude failed/skipped", ["A1", "A33", "C1", "F18"], res["verified_ids"])
check("C3 trailing-slash NOT credited", "C3" not in res["verified_ids"])
check("A33 restored and credited", "A33" in res["verified_ids"])
check("F18 credited after #28 behavioral wiring", "F18" in res["verified_ids"])

# ---------------- build_summary_md / make_bar ----------------
print("== build_summary_md / make_bar ==")
check_eq("make_bar 60%", "[███████░░░░░] 60%", vi.make_bar(132, 220))
summary = vi.build_summary_md({"A1": True, "A2": True, "C1": True}, {"verified_ids": ["A1"], "passed": 1, "total": 1, "failed": 0, "skipped": 0, "xml_files": 1}, [])
check("summary shows PASS cheat gate", "PASS (0 stubs, 0 forbidden RNG)" in summary)
check("summary shows verified count", "`1 / 3`" in summary)
summary_fail = vi.build_summary_md({"A1": True}, {"verified_ids": [], "passed": 0, "total": 1, "failed": 1, "skipped": 0, "xml_files": 1}, [{"file": "f.kt", "line": 1, "rule": "NO_TODO_STUB", "snippet": "TODO"}])
check("summary shows FAIL cheat gate", "FAIL (1 violation" in summary_fail)

# ---------------- update_dashboard ----------------
print("== update_dashboard ==")
tracker = T / "WNB.md"
tracker.write_text("# What's Not Built\n\n<!-- TELEMETRY:START -->\nOLD\n<!-- TELEMETRY:END -->\n\nbody\n")
vi.update_dashboard(tracker, "NEW TELEMETRY")
content = tracker.read_text()
check("telemetry block replaced", "NEW TELEMETRY" in content and "OLD" not in content)
check("markers preserved", "<!-- TELEMETRY:START -->" in content and "<!-- TELEMETRY:END -->" in content)
tracker2 = T / "WNB2.md"
tracker2.write_text("# Title only\n\nbody\n")
vi.update_dashboard(tracker2, "INSERTED")
c2 = tracker2.read_text()
check("block inserted after H1 when no markers", "# Title only\n\n<!-- TELEMETRY:START -->\nINSERTED\n<!-- TELEMETRY:END -->" in c2)

# ---------------- end-to-end exit codes ----------------
print("== end-to-end exit codes ==")
def run_main(extra):
    return subprocess.run(
        [sys.executable, str(SCRIPT)] + extra,
        capture_output=True, text=True, cwd=str(T),
    )
r_clean = run_main(["--native-dir", str(T / "native_clean"),
                    "--invariants-doc", str(doc),
                    "--tracker-doc", str(T / "clean_tracker.md"),
                    "--report-json", str(T / "r1.json"),
                    "--summary-md", str(T / "s1.md")])
check_eq("clean tree (no native/) exits 0", 0, r_clean.returncode)
bad_nd = T / "native_bad" / "core" / "x" / "src" / "main" / "kotlin"
bad_nd.mkdir(parents=True, exist_ok=True)
(bad_nd / "Bad.kt").write_text("fun b() { TODO(\"x\") }\n")
r_bad = run_main(["--native-dir", str(T / "native_bad"),
                  "--invariants-doc", str(doc),
                  "--tracker-doc", str(T / "bad_tracker.md"),
                  "--report-json", str(T / "r2.json"),
                  "--summary-md", str(T / "s2.md")])
check_eq("violation tree exits 1", 1, r_bad.returncode)
rep = json.loads((T / "r2.json").read_text())
check_eq("report json violation count", 1, len(rep["violations"]))

print()
print(f"RESULT: {PASS} passed, {FAIL} failed")
sys.exit(0 if FAIL == 0 else 1)
