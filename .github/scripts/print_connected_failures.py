#!/usr/bin/env python3
"""print_connected_failures.py — name failing :app instrumentation cases.

Run from the repository root after `./gradlew :app:connectedDebugAndroidTest`
(e.g. inside android-kotlin.yml's connected-androidtest job and the QA
tester). Prints every failing/erroring instrumentation test with its
message and stack head so CI logs name the failure without artifact
archaeology.
"""
import glob
import sys
import xml.etree.ElementTree as ET


def main() -> int:
    patterns = [
        "native/app/build/outputs/androidTest-results/**/*.xml",
        "app/build/outputs/androidTest-results/**/*.xml",
    ]
    failures = 0
    for pattern in patterns:
        for path in sorted(glob.glob(pattern, recursive=True)):
            try:
                root = ET.parse(path).getroot()
            except Exception:
                continue
            for tc in root.iter("testcase"):
                err = tc.find("failure") or tc.find("error")
                if err is not None:
                    failures += 1
                    print("FAILED-CASE:", tc.get("classname"), "::", tc.get("name"))
                    msg = (err.get("message") or "").replace("\n", " | ")[:600]
                    stack = (err.text or "").strip().replace("\n", " | ")[:800]
                    print("   MSG:", msg)
                    print("   STACK:", stack)
    if failures == 0:
        print("NO FAILING INSTRUMENTATION CASES FOUND")
    return 0


if __name__ == "__main__":
    sys.exit(main())
