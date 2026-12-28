import contextlib
import io
import subprocess
import sys
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).parent))
import static_image_send_check as module  # noqa: E402


class FakeMediaStore:
    """Answers the `content` commands the script uses; `adb` calls never reach a device."""

    base = ["adb"]
    dump_path = "/sdcard/fake.xml"

    def __init__(self, fail_update=False):
        self.rows = set()
        self.fail_update = fail_update

    def adb(self, *args, **options):
        action = args[2] if args[:2] == ("shell", "content") else None
        if action == "insert":
            self.rows.add("7")
        elif action == "query":
            return "".join(f"Row: 0 _id={row}\n" for row in self.rows) or "No result found."
        elif action == "delete":
            self.rows.discard(args[-1].rsplit("/", 1)[-1])
        elif action == "update" and self.fail_update:
            raise RuntimeError("ADB operation failed: shell")
        return ""


class StaticImageCleanupTests(unittest.TestCase):
    def test_failure_after_insert_removes_the_fixture_and_reports_why(self):
        smoke = FakeMediaStore(fail_update=True)
        written = subprocess.CompletedProcess([], 0, b"", b"")
        with mock.patch("sys.argv", ["static_image_send_check.py"]), \
                mock.patch.object(module.apk_smoke, "Smoke", return_value=smoke), \
                mock.patch.object(module.subprocess, "run", return_value=written), \
                mock.patch.object(module.panel, "require_package"), mock.patch.object(module, "close_overlays"), \
                mock.patch.object(module.panel, "write_report") as write, \
                contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(1, module.main())
        self.assertEqual(set(), smoke.rows)
        report = write.call_args.args[0]
        self.assertEqual(("insert fixture", "ADB operation failed: shell"), (report["last_stage"], report["reason"]))
        self.assertNotIn("cleanup_error", report)


if __name__ == "__main__":
    unittest.main()
