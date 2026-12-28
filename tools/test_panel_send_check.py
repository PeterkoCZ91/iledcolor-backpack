import contextlib
import importlib.util
import io
import subprocess
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from unittest import mock


spec = importlib.util.spec_from_file_location("panel_send_check", Path(__file__).with_name("panel_send_check.py"))
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class AllPanelEvidenceTests(unittest.TestCase):
    def test_old_summary_and_missing_backpack_log_cannot_pass(self):
        labels = ["Done on 3 of 3 panels", "✓ LED_BLE_one: Sent", "✓ LED_BLE_two: Sent",
                  "✓ iledcolor_backpack: Sent"]
        self.assertIsNone(module.verify_all(labels, chosen=False, seen_active=False,
                                            ipixel_logs=2, backpack_logs=0))
        self.assertIsNone(module.verify_all(labels, chosen=True, seen_active=False,
                                            ipixel_logs=2, backpack_logs=0))
        self.assertEqual("unverified", module.verify_all(labels, chosen=True, seen_active=True,
                                                          ipixel_logs=2, backpack_logs=0)[0])
        self.assertEqual("ok", module.verify_all(labels, chosen=True, seen_active=True,
                                                ipixel_logs=2, backpack_logs=1)[0])

    def test_already_present_is_reported_separately_from_a_new_transfer(self):
        labels = ["Hotovo na 2 z 2 panelů", "✓ LED_BLE_one: Odesláno",
                  "✓ iledcolor_backpack: Už byl v panelu (potvrzeno)"]
        outcome, _, rows = module.verify_all(labels, chosen=True, seen_active=True,
                                             ipixel_logs=1, backpack_logs=0)
        self.assertEqual("unverified", outcome)
        self.assertEqual("already_present", rows[1]["outcome"])

    def test_unavailable_backpack_keeps_confirmed_ipixel_results_as_partial(self):
        labels = ["Hotovo na 2 z 3 panelů", "✕ iledcolor_backpack: Není v dosahu",
                  "✓ LED_BLE_one: Odesláno", "✓ LED_BLE_two: Odesláno"]
        outcome, _, rows = module.verify_all(labels, chosen=True, seen_active=True,
                                             ipixel_logs=2, backpack_logs=0)
        self.assertEqual("partial", outcome)
        self.assertEqual(2, sum(row["outcome"] == "sent" for row in rows))

    def test_nothing_sent_is_not_partial(self):
        labels = ["Done on 0 of 1 panels", "✕ LED_BLE_one: Not in range"]
        self.assertEqual("unverified", module.verify_all(labels, True, True, 0, 0)[0])


class SinglePanelEvidenceTests(unittest.TestCase):
    DONE = ["Done — image is on the panel"]

    def test_old_done_text_without_fresh_log_is_not_success(self):
        self.assertIsNone(module.verify_single(self.DONE, True, True, 0, 0))

    def test_backpack_needs_the_log_and_the_confirmation(self):
        self.assertIsNone(module.verify_single([], True, True, 0, 1))
        self.assertIsNone(module.verify_single(self.DONE, True, False, 0, 1))
        self.assertEqual("ok", module.verify_single(self.DONE, True, True, 0, 1)[0])
        self.assertEqual("ok", module.verify_single([], True, False, 1, 0)[0])

    def test_send_without_the_size_sheet_does_not_prove_the_size(self):
        self.assertEqual("unverified", module.verify_single(self.DONE, False, True, 1, 0)[0])


class FailureReportTests(unittest.TestCase):
    def test_reason_holds_no_serial_path_or_panel_name(self):
        timeout = subprocess.TimeoutExpired(["adb", "-s", "SERIAL123", "shell"], 30)
        missing = FileNotFoundError(2, "No such file or directory", "/opt/someone/adb")
        row = RuntimeError("enabled control: LED_BLE_ab12, AA:BB:CC:DD:EE:FF")
        text = " ".join(module.reason(e) for e in (timeout, missing, row, ValueError("/opt/someone")))
        for secret in ("SERIAL123", "someone", "ab12", "AA:BB"):
            self.assertNotIn(secret, text)
        self.assertIn("enabled control", text)

    def test_harness_error_becomes_a_failed_round_with_a_reason(self):
        check = module.PanelCheck()
        with mock.patch.object(check, "wait_idle", side_effect=RuntimeError("ADB operation failed: shell")), \
                mock.patch.object(check, "labels", return_value=[]), contextlib.redirect_stdout(io.StringIO()):
            check.round(0, "all", fresh=False)
        self.assertEqual("error", check.results[0]["outcome"])
        self.assertEqual("wait for idle app", check.results[0]["last_stage"])
        self.assertEqual("ADB operation failed: shell", check.results[0]["detail"])

    def test_setup_failure_still_writes_a_report_and_fails(self):
        with mock.patch.object(module.sys, "argv", ["panel_send_check.py"]), \
                mock.patch.object(module, "require_package", side_effect=RuntimeError("not installed")), \
                mock.patch.object(module, "remove_dump"), mock.patch.object(module, "write_report") as write, \
                contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(1, module.main())
        self.assertEqual("not installed", write.call_args.args[0]["reason"])

class TilesTest(unittest.TestCase):
    def test_only_cards_with_a_file_name_are_tiles(self):
        def node(bounds, child=""):
            return ('<node package="%s" clickable="true" text="" content-desc="" bounds="%s">'
                    '<node content-desc="%s"/></node>') % (module.apk_smoke.PACKAGE, bounds, child)

        tree = ET.fromstring("<h>" + node("[630,149][810,330]", "Drag handle")
                             + node("[60,742][1380,967]", "Search by name")
                             + node("[743,1027][1380,1893]", "b.gif") + node("[60,1027][698,1894]", "a.GIF") + "</h>")
        self.assertEqual([n.get("bounds") for n in module.tiles(tree)],
                         ["[60,1027][698,1894]", "[743,1027][1380,1893]"])


class FakePicker:
    """Stands in for PanelCheck: labels are a fixed list, and KEYCODE_BACK clears the screen."""
    stage = "setup"

    def __init__(self, visible, closes=True):
        self.visible = list(visible)
        self.closes = closes
        self.presses = 0
        self.smoke = self

    def labels(self):
        return list(self.visible)

    def adb(self, *args):
        if args[-1] == "KEYCODE_BACK":
            self.presses += 1
            if self.closes:
                self.visible = []


class DismissTests(unittest.TestCase):
    def test_back_is_pressed_while_the_library_picker_is_open(self):
        fake = FakePicker([module.LIBRARY_PICKER[0]])
        module.PanelCheck.dismiss(fake)
        self.assertEqual(1, fake.presses)
        self.assertEqual("cleanup", fake.stage)

    def test_no_back_press_when_no_sheet_is_visible(self):
        fake = FakePicker(["Hotovo"])
        module.PanelCheck.dismiss(fake)
        self.assertEqual(0, fake.presses)
        self.assertEqual("setup", fake.stage)


if __name__ == "__main__":
    unittest.main()
