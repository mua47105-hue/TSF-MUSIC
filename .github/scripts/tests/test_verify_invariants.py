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
(net / "JavaTime.kt").write_text("import java.time.Instant\nval i = Instant.now()\n")
(net / "JavaTimeComment.kt").write_text("// java.time would need desugaring on API 24/25\nfun ok() {}\n")
(net / "JavaBase64.kt").write_text("import java.util.Base64\nval b = Base64.getDecoder().decode(\"\")\n")
(net / "JavaBase64Static.kt").write_text("val b = Base64.getDecoder()\n")
(net / "JavaBase64Comment.kt").write_text("// java.util.Base64 needs API 26\nfun ok() {}\n")
(net / "FontApi26.kt").write_text("fun load(resources: android.content.res.Resources) { resources.getFont(1) }\n")
(net / "FontCompat.kt").write_text("fun loadCompat(ctx: Context, id: Int) { ResourcesCompat.getFont(ctx, id) }\n")
(net / "FontCompatFqn.kt").write_text("fun loadCompatFqn(ctx: Context, id: Int) { androidx.core.content.res.ResourcesCompat.getFont(ctx, id) }\n")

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
check("NO_UNDESUGARED_JAVA_TIME flagged in main", ("JavaTime.kt", "NO_UNDESUGARED_JAVA_TIME") in rules)
check("java.time in comment NOT flagged", ("JavaTimeComment.kt", "NO_UNDESUGARED_JAVA_TIME") not in rules)
check("NO_UNDESUGARED_JAVA_BASE64 flagged (FQN import)", ("JavaBase64.kt", "NO_UNDESUGARED_JAVA_BASE64") in rules)
check("NO_UNDESUGARED_JAVA_BASE64 flagged (static use)", ("JavaBase64Static.kt", "NO_UNDESUGARED_JAVA_BASE64") in rules)
check("java.util.Base64 in comment NOT flagged", ("JavaBase64Comment.kt", "NO_UNDESUGARED_JAVA_BASE64") not in rules)
check("NO_API26_RESOURCES_GET_FONT flagged", ("FontApi26.kt", "NO_API26_RESOURCES_GET_FONT") in rules)
check("ResourcesCompat.getFont NOT flagged", ("FontCompat.kt", "NO_API26_RESOURCES_GET_FONT") not in rules)
check("ResourcesCompat.getFont FQN NOT flagged", ("FontCompatFqn.kt", "NO_API26_RESOURCES_GET_FONT") not in rules)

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

# #87: dedupe must keep the WORST outcome. The debug variant passes the same
# (classname, name) that the release variant fails/skips; first-win dedupe
# used to mask the release failure.
worst_nd = T / "native_worst" / "core" / "w" / "src" / "main" / "kotlin"
worst_nd.mkdir(parents=True, exist_ok=True)
(worst_nd / "Ok.kt").write_text("fun ok() = 1\n")
worst_debug = T / "native_worst" / "core" / "w" / "build" / "test-results" / "testDebugUnitTest"
worst_release = T / "native_worst" / "core" / "w" / "build" / "test-results" / "testReleaseUnitTest"
worst_debug.mkdir(parents=True, exist_ok=True)
worst_release.mkdir(parents=True, exist_ok=True)
(worst_debug / "TEST-a.xml").write_text(junit_xml([
    ("ReleaseGateTest", "F30: release purity", "pass"),
    ("ReleaseSkipTest", "G1: release skip", "pass"),
]))
(worst_release / "TEST-a.xml").write_text(junit_xml([
    ("ReleaseGateTest", "F30: release purity", "fail"),
    ("ReleaseSkipTest", "G1: release skip", "skip"),
]))
worst = vi.parse_junit_results(T / "native_worst", {"F30", "G1"})
check_eq("#87 dedupe keeps worst outcome total", 2, worst["total"])
check_eq("#87 release failure not masked by debug pass", 1, worst["failed"])
check_eq("#87 release skip not masked by debug pass", 1, worst["skipped"])
check_eq("#87 failed invariant is not credited", [], worst["verified_ids"])

# #85: malformed XML is missing evidence, not a silent skip.
malformed_nd = T / "native_malformed" / "core" / "m" / "src" / "main" / "kotlin"
malformed_nd.mkdir(parents=True, exist_ok=True)
(malformed_nd / "Ok.kt").write_text("fun ok() = 1\n")
malformed_tr = T / "native_malformed" / "core" / "m" / "build" / "test-results" / "testDebugUnitTest"
malformed_tr.mkdir(parents=True, exist_ok=True)
(malformed_tr / "TEST-broken.xml").write_text("<testsuite><testcase")
malformed = vi.parse_junit_results(T / "native_malformed", {"A1"})
check_eq("#85 malformed XML counted", 1, malformed["malformed"])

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

# ---------------- native_scaffolded / #85 hard JUnit gates ----------------
print("== native_scaffolded ==")
empty = T / "native_empty"
empty.mkdir(exist_ok=True)
check("empty dir is NOT scaffolded", not vi.native_scaffolded(empty))
check("missing dir is NOT scaffolded", not vi.native_scaffolded(T / "native_missing"))
gw = T / "native_gradlew"
gw.mkdir(exist_ok=True)
(gw / "gradlew").write_text("#!/bin/sh\n")
check("gradlew present IS scaffolded", vi.native_scaffolded(gw))
check("nd fixture (src/main .kt) IS scaffolded", vi.native_scaffolded(nd))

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

# #85: scaffolded native/ with failing+skipped JUnit results and ZERO
# anti-cheat violations must exit 1 (the old script exited 0 and printed
# "Anti-Cheat Gate: PASS"). Clean sources; only the JUnit evidence fails.
junit_nd = T / "native_junit" / "core" / "z" / "src" / "main" / "kotlin"
junit_nd.mkdir(parents=True, exist_ok=True)
(junit_nd / "Ok.kt").write_text("fun ok() = 1\n")
junit_tr = T / "native_junit" / "core" / "z" / "build" / "test-results" / "testDebugUnitTest"
junit_tr.mkdir(parents=True, exist_ok=True)
(junit_tr / "TEST-a.xml").write_text(junit_xml([
    ("X", "A1: fail", "fail"),
    ("X", "B2: skip", "skip"),
    ("X", "C1: pass", "pass"),
]))
r_fail = run_main(["--native-dir", str(T / "native_junit"),
                   "--invariants-doc", str(doc),
                   "--tracker-doc", str(T / "fail_tracker.md"),
                   "--report-json", str(T / "r3.json"),
                   "--summary-md", str(T / "s3.md")])
check_eq("scaffolded + failed/skipped JUnit exits 1 (#85)", 1, r_fail.returncode)
check("failure names the JUnit gate", "JUNIT GATE FAILED" in r_fail.stderr)
rep3 = json.loads((T / "r3.json").read_text())
check_eq("report json still has zero violations", 0, len(rep3["violations"]))
check_eq("junit failed counted", 1, rep3["junit"]["failed"])
check_eq("junit skipped counted", 1, rep3["junit"]["skipped"])

# #85: scaffolded native/ with no JUnit XML at all must exit 1.
noxml = T / "native_noxml" / "core" / "y" / "src" / "main" / "kotlin"
noxml.mkdir(parents=True, exist_ok=True)
(noxml / "Ok.kt").write_text("fun ok() = 1\n")
r_noxml = run_main(["--native-dir", str(T / "native_noxml"),
                    "--invariants-doc", str(doc),
                    "--tracker-doc", str(T / "noxml_tracker.md"),
                    "--report-json", str(T / "r4.json"),
                    "--summary-md", str(T / "s4.md")])
check_eq("scaffolded + no JUnit XML exits 1 (#85)", 1, r_noxml.returncode)
check("missing-evidence reason printed", "no JUnit XML reports" in r_noxml.stderr)

# #87: a release-only failure masked by a passing debug duplicate must exit 1.
r_worst = run_main(["--native-dir", str(T / "native_worst"),
                    "--invariants-doc", str(doc),
                    "--tracker-doc", str(T / "worst_tracker.md"),
                    "--report-json", str(T / "r_worst.json"),
                    "--summary-md", str(T / "s_worst.md")])
check_eq("#87 release-only failure still exits 1", 1, r_worst.returncode)
check("release failure reason printed", "test(s) failed" in r_worst.stderr)

# #85: a malformed JUnit report must exit 1, never pass silently.
r_malformed = run_main(["--native-dir", str(T / "native_malformed"),
                        "--invariants-doc", str(doc),
                        "--tracker-doc", str(T / "malformed_tracker.md"),
                        "--report-json", str(T / "r_malformed.json"),
                        "--summary-md", str(T / "s_malformed.md")])
check_eq("malformed JUnit XML exits 1", 1, r_malformed.returncode)
check("malformed reason printed", "malformed JUnit XML" in r_malformed.stderr)

# #85: scaffolded native/ with all-passing JUnit XML exits 0.
goodxml = T / "native_good" / "core" / "z" / "src" / "main" / "kotlin"
goodxml.mkdir(parents=True, exist_ok=True)
(goodxml / "Ok.kt").write_text("fun ok() = 1\n")
goodtr = T / "native_good" / "core" / "z" / "build" / "test-results" / "testDebugUnitTest"
goodtr.mkdir(parents=True, exist_ok=True)
(goodtr / "TEST-a.xml").write_text(junit_xml([("FooTest", "A1: decrypt works", "pass")]))
r_good = run_main(["--native-dir", str(T / "native_good"),
                   "--invariants-doc", str(doc),
                   "--tracker-doc", str(T / "good_tracker.md"),
                   "--report-json", str(T / "r5.json"),
                   "--summary-md", str(T / "s5.md")])
check_eq("scaffolded + all-passing JUnit exits 0", 0, r_good.returncode)

# #85: --require-verified floor.
r_floor = run_main(["--native-dir", str(T / "native_good"),
                    "--invariants-doc", str(doc),
                    "--tracker-doc", str(T / "floor_tracker.md"),
                    "--report-json", str(T / "r6.json"),
                    "--summary-md", str(T / "s6.md"),
                    "--require-verified", "5"])
check_eq("require-verified floor unmet exits 1", 1, r_floor.returncode)
check("floor reason printed", "INVARIANT FLOOR FAILED" in r_floor.stderr)
r_floor_ok = run_main(["--native-dir", str(T / "native_good"),
                       "--invariants-doc", str(doc),
                       "--tracker-doc", str(T / "floor2_tracker.md"),
                       "--report-json", str(T / "r7.json"),
                       "--summary-md", str(T / "s7.md"),
                       "--require-verified", "1"])
check_eq("require-verified floor met exits 0", 0, r_floor_ok.returncode)

print()
print(f"RESULT: {PASS} passed, {FAIL} failed")
sys.exit(0 if FAIL == 0 else 1)
