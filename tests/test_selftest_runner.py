"""Exercise headless reporting without Windows or a frozen executable."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class SelfTestRunnerTests(unittest.TestCase):
    def run_case(self, body):
        with tempfile.TemporaryDirectory() as directory:
            report = Path(directory) / "result.txt"
            report.write_text("stale success", encoding="utf-8")
            script = (
                "from desktop.selftest_runner import run_self_test\n"
                "import sys, time\n"
                "def checks(report, stage):\n"
                "    stage('Checking sample')\n"
                + "".join("    " + line + "\n" for line in body.splitlines())
                + "sys.exit(run_self_test(sys.argv[1], checks, timeout=1))\n"
            )
            result = subprocess.run([sys.executable, "-c", script, str(report)],
                                    cwd=ROOT, capture_output=True, text=True, timeout=5)
            trace = report.with_name(report.name + ".trace.txt").read_text(encoding="utf-8")
            return result.returncode, report.read_text(encoding="utf-8") if report.exists() else None, trace

    def test_success(self):
        code, report, trace = self.run_case("report.write_text('passed', encoding='utf-8')")
        self.assertEqual(code, 0)
        self.assertEqual(report, "passed")
        self.assertIn("Self-test completed", trace)

    def test_exception_is_reported(self):
        code, report, trace = self.run_case("raise ValueError('sample failure')")
        self.assertNotEqual(code, 0)
        self.assertIn("sample failure", report)
        self.assertIn("Self-test failed", trace)

    def test_missing_report_is_failure(self):
        code, report, trace = self.run_case("pass")
        self.assertNotEqual(code, 0)
        self.assertIn("did not create its report", report)
        self.assertIn("Self-test failed", trace)

    def test_hang_exits_with_trace(self):
        code, report, trace = self.run_case("time.sleep(10)")
        self.assertNotEqual(code, 0)
        self.assertIsNone(report)
        self.assertIn("Timeout", trace)
        self.assertIn("Checking sample", trace)


if __name__ == "__main__":
    unittest.main()
