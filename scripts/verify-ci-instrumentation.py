#!/usr/bin/env python3
"""Verify a successful Gradle invocation actually executed the debug device tests."""
import pathlib
import re
import sys
import unittest

TASK = ":app:connectedDebugAndroidTest"


def verify(log):
    task_lines = re.findall(
        rf"^> Task {re.escape(TASK)}(?: ([A-Z-]+))?[ \t]*\r?$",
        log, flags=re.MULTILINE,
    )
    if task_lines != [""]:
        raise ValueError("Expected one executed connectedDebugAndroidTest task, not cached/skipped")
    starts = re.findall(r"^Starting (\d+) tests? on ([^\r\n]+)", log, flags=re.MULTILINE)
    finishes = re.findall(r"^Finished (\d+) tests? on ([^\r\n]+)", log, flags=re.MULTILINE)
    if len(starts) != 1 or starts != finishes or int(starts[0][0]) <= 0:
        raise ValueError("Missing or mismatched fresh device test start/finish counts")
    cached = len(re.findall(r"^> Task [^\r\n]+ FROM-CACHE[ \t]*\r?$", log, flags=re.MULTILINE))
    return int(starts[0][0]), cached


class GuardTest(unittest.TestCase):
    fresh = (
        "> Task :app:compileDebugKotlin FROM-CACHE\n"
        "> Task :app:connectedDebugAndroidTest\n"
        "Starting 88 tests on emulator-5554 - 15\n"
        "Finished 88 tests on emulator-5554 - 15\n"
    )

    def test_fresh_run_with_cached_compile(self):
        self.assertEqual(verify(self.fresh), (88, 1))

    def test_cached_or_skipped_device_tests(self):
        for status in ("FROM-CACHE", "UP-TO-DATE", "SKIPPED", "NO-SOURCE"):
            with self.subTest(status=status), self.assertRaises(ValueError):
                verify(self.fresh.replace(TASK + "\n", TASK + " " + status + "\n"))

    def test_missing_or_mismatched_execution(self):
        for invalid in (
            self.fresh.replace("Finished 88 tests", "Finished 87 tests"),
            self.fresh.replace("88 tests", "0 tests"),
            self.fresh.split("Finished")[0],
            self.fresh.replace("Starting 88 tests on emulator-5554 - 15\n", ""),
            self.fresh.replace("> Task " + TASK + "\n", ""),
        ):
            with self.assertRaises(ValueError):
                verify(invalid)


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("Usage: verify-ci-instrumentation.py LOG | --self-test")
    if sys.argv[1] == "--self-test":
        unittest.main(argv=[sys.argv[0]], verbosity=2)
    else:
        try:
            count, cached = verify(pathlib.Path(sys.argv[1]).read_text(encoding="utf-8"))
        except (ValueError, OSError) as exc:
            sys.exit(f"Fresh instrumentation check failed: {exc}")
        print(f"RASCHET_FRESH_INSTRUMENTATION_PASS tests={count} GRADLE_TASKS_FROM_CACHE={cached}")
