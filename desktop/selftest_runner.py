"""Headless-safe self-test reporting for the windowed Windows executable.

A windowed PyInstaller executable otherwise displays an invisible exception
dialog on a CI runner. Keep a separate trace file so even a native hang has
a last completed stage and Python thread stacks.
"""
import faulthandler
from pathlib import Path
import traceback


def run_self_test(report_path, checks, timeout=75):
    report = Path(report_path)
    report.unlink(missing_ok=True)  # Never accept a stale success report.
    trace_path = report.with_name(report.name + ".trace.txt")
    with trace_path.open("w", encoding="utf-8", buffering=1) as trace:
        def stage(message):
            print(message, file=trace, flush=True)

        stage("Starting DropBridge packaged self-test")
        faulthandler.enable(file=trace)
        faulthandler.dump_traceback_later(timeout, file=trace, exit=True)
        try:
            checks(report, stage)
            if not report.is_file():
                raise RuntimeError("Self-test did not create its report")
            stage("Self-test completed")
            return 0
        except BaseException:
            stage("Self-test failed")
            traceback.print_exc(file=trace)
            report.write_text("DropBridge self-test failed; see " + trace_path.name + "\n" +
                              traceback.format_exc(), encoding="utf-8")
            return 1
        finally:
            faulthandler.cancel_dump_traceback_later()
            faulthandler.disable()
