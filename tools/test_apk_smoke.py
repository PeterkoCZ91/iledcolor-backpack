import contextlib
import importlib.util
import io
import json
import os
import signal
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock
import xml.etree.ElementTree as ET

MODULE_PATH = Path(__file__).with_name("apk_smoke.py")
spec = importlib.util.spec_from_file_location("apk_smoke", MODULE_PATH)
apk_smoke = importlib.util.module_from_spec(spec)
# The assertions below use the default package.
with mock.patch.dict(os.environ, {"SMOKE_PACKAGE": ""}):
    spec.loader.exec_module(apk_smoke)


def run_main(error=None, extra_args=()):
    """Run main() against a fake phone; returns (exit code, report, all persisted and printed text)."""

    class FakeSmoke:
        checks = []
        dump_path = "/sdcard/smoke.xml"
        current_step = "some step"

        def __init__(self, serial=None):
            pass

        def run(self, *args, **kwargs):
            if callable(error):
                error()
            elif error:
                raise error

        def cleanup_fixtures(self):
            return True

        def crash_check(self):
            pass

        def adb(self, *args, **kwargs):
            return ""

    with tempfile.TemporaryDirectory() as output_dir:
        argv = ["apk_smoke.py", "--output", output_dir, *extra_args]
        stdout, stderr = io.StringIO(), io.StringIO()
        with mock.patch.object(sys, "argv", argv), mock.patch.object(apk_smoke, "Smoke", FakeSmoke), \
                mock.patch.object(apk_smoke, "PACKAGE", apk_smoke.PACKAGE), \
                contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            code = apk_smoke.main()
        report_path = next(Path(output_dir).glob("*.json"))
        text = report_path.read_text()
        return code, json.loads(text), text + stdout.getvalue() + stderr.getvalue()


class ReportAndRobustnessTests(unittest.TestCase):
    def test_report_keeps_the_message_of_a_harness_error(self):
        code, report, output = run_main(apk_smoke.SmokeError("UI timeout: library opens"))
        self.assertEqual(1, code)
        self.assertEqual("UI timeout: library opens", report["error"])
        self.assertEqual("some step", report["last_step"])
        self.assertIn("UI timeout: library opens", output)

    def test_report_hides_messages_of_other_errors(self):
        for error in (OSError("/opt/example/adb"), StopIteration("device-output"),
                      apk_smoke.subprocess.TimeoutExpired(["adb", "-s", "device-output"], 1)):
            with self.subTest(error=type(error).__name__):
                code, report, output = run_main(error)
                self.assertEqual((1, "failed", "Smoke run failed"), (code, report["status"], report["error"]))
                self.assertNotIn("device-output", output)
                self.assertNotIn("/home/", output)

    def test_package_option_overrides_default_and_is_reported(self):
        _, report, _ = run_main()
        self.assertEqual(apk_smoke.DEFAULT_PACKAGE, report["package"])
        _, report, _ = run_main(extra_args=("--package", "com.example.debug"))
        self.assertEqual("com.example.debug", report["package"])
        with self.assertRaises(SystemExit):
            run_main(extra_args=("--package", "bad; rm"))

    def test_package_environment_variable_is_read_at_import(self):
        module = importlib.util.module_from_spec(spec)
        with mock.patch.dict(os.environ, {"SMOKE_PACKAGE": "com.example.debug"}):
            spec.loader.exec_module(module)
        self.assertEqual("com.example.debug", module.PACKAGE)

    @unittest.skipUnless(hasattr(signal, "SIGHUP"), "POSIX signals")
    def test_closed_terminal_still_cleans_up_and_writes_report(self):
        before = signal.getsignal(signal.SIGHUP)
        if before == signal.SIG_IGN:
            self.skipTest("SIGHUP is ignored")
        code, report, _ = run_main(lambda: signal.raise_signal(signal.SIGHUP))
        self.assertEqual((130, "interrupted"), (code, report["status"]))
        self.assertEqual(before, signal.getsignal(signal.SIGHUP))

    def test_cleanup_finds_the_row_of_an_unverified_insert(self):
        smoke = apk_smoke.Smoke()
        smoke.pending_titles = ["BatohSmoke_abc_valid.gif"]
        deleted = []

        def fake_adb(*args, **kwargs):
            if args[2] == "delete":
                deleted.append(args[-1])
                return ""
            return "Row: 0 _id=42" if "--where" in args else "No result found."

        smoke.adb = fake_adb
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertTrue(smoke.cleanup_fixtures())
        self.assertEqual(["content://media/external/images/media/42"], deleted)

    def test_missing_image_permission_is_granted_only_on_request(self):
        for grant in (False, True):
            with self.subTest(grant=grant):
                smoke = apk_smoke.Smoke()
                smoke.grant_media_permission = grant
                calls = []

                def fake_adb(*args, **kwargs):
                    calls.append(args)
                    if args[1] == "getprop":
                        return "34"
                    if args[1] == "content":
                        raise apk_smoke.SmokeError("stop here")
                    return ""

                smoke.adb = fake_adb
                with contextlib.redirect_stdout(io.StringIO()), self.assertRaises(apk_smoke.SmokeError):
                    smoke.seed_fixtures("android.permission.READ_MEDIA_IMAGES: granted=false")
                expected = ("shell", "pm", "grant", apk_smoke.PACKAGE, "android.permission.READ_MEDIA_IMAGES")
                self.assertEqual(grant, expected in calls)

    def test_tab_waits_out_a_failed_dump(self):
        smoke = apk_smoke.Smoke()
        tree = ET.fromstring('<hierarchy><node package="%s" selected="true" text="More"/></hierarchy>'
                             % apk_smoke.PACKAGE)
        with mock.patch.object(smoke, "tree", side_effect=[ET.ParseError("no dump"), tree]), \
                mock.patch.object(apk_smoke.time, "sleep"):
            self.assertEqual("More", smoke.tab("navigation_more"))

    def test_failed_language_restore_keeps_the_original_failure(self):
        smoke = apk_smoke.Smoke()
        smoke.current_step = "editor"
        smoke.adb = mock.Mock(side_effect=apk_smoke.SmokeError("ADB operation failed: shell"))
        with contextlib.redirect_stdout(io.StringIO()):
            smoke.restore_language_after_failure("system", "Home")
        self.assertEqual("editor", smoke.current_step)
        self.assertEqual("failed", smoke.checks[-1]["status"])


class SmokeHarnessTests(unittest.TestCase):
    def test_adb_retries_transient_failure_but_not_multi_device(self):
        results = [mock.Mock(returncode=1, stderr="error: closed", stdout=""),
                   mock.Mock(returncode=0, stderr="", stdout="ok")]
        with mock.patch.object(apk_smoke.subprocess, "run", side_effect=results), \
                mock.patch.object(apk_smoke.time, "sleep"):
            self.assertEqual(apk_smoke.Smoke().adb("shell", "true"), "ok")
        multi = mock.Mock(returncode=1, stderr="adb: more than one device/emulator", stdout="")
        with mock.patch.object(apk_smoke.subprocess, "run", return_value=multi) as run:
            with self.assertRaisesRegex(RuntimeError, "More than one ADB device"):
                apk_smoke.Smoke().adb("shell", "true")
            self.assertEqual(run.call_count, 1)

    def test_click_resolves_enabled_app_owned_clickable_parent(self):
        tree = ET.fromstring(
            '<hierarchy><node package="io.github.peterkocz91.gifpack" clickable="true" enabled="true" '
            'bounds="[10,20][110,80]"><node package="io.github.peterkocz91.gifpack" text="Send" '
            'clickable="false" enabled="true" bounds="[20,30][40,50]"/></node></hierarchy>'
        )
        smoke = apk_smoke.Smoke()
        smoke.wait = lambda predicate, description: tree
        commands = []
        smoke.adb = lambda *args, **kwargs: commands.append(args) or ""

        smoke.click("Send")

        self.assertEqual([("shell", "input", "tap", "60", "50")], commands)
        leaf = list(tree.iter("node"))[1]
        resolved = apk_smoke.Smoke.clickable_node(tree, leaf)
        self.assertEqual("[10,20][110,80]", resolved.get("bounds"))

    def test_see_matches_accessibility_description_with_state_suffix(self):
        tree = ET.fromstring(
            '<hierarchy><node package="io.github.peterkocz91.gifpack" '
            'content-desc="Panel, Nepřipojeno" /></hierarchy>'
        )
        smoke = apk_smoke.Smoke()
        smoke.wait = lambda predicate, description, timeout=20: tree if predicate(tree) else None
        self.assertIs(tree, smoke.see("Panel"))

    def test_picker_labels_choose_current_czech_or_english_text(self):
        self.assertEqual("Collection", apk_smoke.Smoke.localized_label(["Collection"], "Knihovna", "Collection"))
        self.assertEqual("Knihovna", apk_smoke.Smoke.localized_label(["Knihovna"], "Knihovna", "Collection"))

    def test_picker_label_accepts_state_suffix_of_home_tile(self):
        labels = ["Panel, Nepřipojeno, zařízení example, firmware verze 14", "Knihovna"]
        self.assertEqual("Panel", apk_smoke.Smoke.localized_label(labels, "Panel", "Panel"))
        with self.assertRaises(RuntimeError):
            apk_smoke.Smoke.localized_label(["Panely"], "Panel", "Panel")

    def test_clickable_parent_must_belong_to_app_and_be_enabled(self):
        for package, enabled in (("com.android.systemui", "true"),
                                 ("io.github.peterkocz91.gifpack", "false")):
            with self.subTest(package=package, enabled=enabled):
                tree = ET.fromstring(
                    f'<hierarchy><node package="{package}" clickable="true" enabled="{enabled}" '
                    'bounds="[0,0][20,20]"><node package="io.github.peterkocz91.gifpack" text="Send" '
                    'clickable="false" enabled="true"/></node></hierarchy>'
                )
                leaf = list(tree.iter("node"))[1]
                self.assertIsNone(apk_smoke.Smoke.clickable_node(tree, leaf))

    def test_progress_detection_accepts_localized_counter_prefix(self):
        self.assertTrue(apk_smoke.has_upload_progress(["Nahrávání", "Odesílání: 55 %"]))
        self.assertFalse(apk_smoke.has_upload_progress(["Nahrávání zrušeno", "Hotovo"]))

    def test_shared_import_error_detection_matches_current_ui_copy(self):
        self.assertTrue(apk_smoke.has_shared_import_error(["Import sdíleného GIFu selhal", "Zavřít"]))
        self.assertTrue(apk_smoke.has_shared_import_error(["GIF je poškozený nebo překračuje podporované limity.", "Zavřít"]))
        self.assertTrue(apk_smoke.has_shared_import_error(["The GIF is damaged or exceeds the supported limits."]))
        self.assertFalse(apk_smoke.has_shared_import_error(["GIF byl importován do knihovny"]))

    def test_panel_state_detection_accepts_czech_and_english_ui(self):
        self.assertEqual((7, "Displej zapnutý"),
                         apk_smoke.backpack_panel_state(["Jas: 7 / 10", "Displej zapnutý"]))
        self.assertEqual((10, "Display off"),
                         apk_smoke.backpack_panel_state(["Brightness: 10 / 10", "Display off"]))
        self.assertIsNone(apk_smoke.backpack_panel_state(["Jas: stav není známý", "Displej zapnutý"]))

    def test_command_error_detection_accepts_czech_and_english_ui(self):
        self.assertTrue(apk_smoke.has_backpack_command_error(["Nastavení času se nepodařilo provést"]))
        self.assertTrue(apk_smoke.has_backpack_command_error(["Could not complete: Set time"]))
        self.assertFalse(apk_smoke.has_backpack_command_error(["Jas: 7 / 10", "Displej zapnutý"]))

    def test_selected_app_language_reads_checked_choice_from_settings_sheet(self):
        tree = ET.fromstring(
            '<hierarchy><node><node checked="true"><node text="Podle systému" /></node>'
            '<node checked="false"><node text="Čeština" /></node><node checked="false"><node text="English" /></node>'
            '</node></hierarchy>'
        )
        self.assertEqual("system", apk_smoke.selected_app_language(tree))

        tree = ET.fromstring(
            '<hierarchy><node><node checked="false"><node text="System default" /></node>'
            '<node checked="false"><node text="Čeština" /></node><node checked="true"><node text="English" /></node>'
            '</node></hierarchy>'
        )
        self.assertEqual("en", apk_smoke.selected_app_language(tree))

    def test_cleanup_deletes_and_verifies_only_registered_fixture_uris(self):
        smoke = apk_smoke.Smoke()
        own_uri = "content://media/external/images/media/817"
        smoke.fixture_uris = [own_uri]
        calls = []

        def fake_adb(*args, **kwargs):
            calls.append(args)
            return "No result found." if args[1] == "content" and args[2] == "query" else ""

        smoke.adb = fake_adb
        self.assertTrue(smoke.cleanup_fixtures())
        self.assertIn(("shell", "content", "delete", "--uri", own_uri), calls)
        self.assertIn(("shell", "content", "query", "--uri", own_uri + "?includePending=1",
                       "--projection", "_id"), calls)
        self.assertEqual(2, len(calls))

    def test_cli_requires_fixtures_for_device_data_operations(self):
        cases = (("--upload", "--upload and --cancel-upload require --fixtures"),
                 ("--cancel-upload", "--upload and --cancel-upload require --fixtures"),
                 ("--import", "--import requires --fixtures"))
        for flag, expected in cases:
            with self.subTest(flag=flag), mock.patch.object(sys, "argv", ["apk_smoke.py", flag]):
                stderr = io.StringIO()
                with contextlib.redirect_stderr(stderr), self.assertRaises(SystemExit) as raised:
                    apk_smoke.main()
                self.assertEqual(2, raised.exception.code)
                self.assertIn(expected, stderr.getvalue())

    def test_failure_report_does_not_persist_exception_contents(self):
        sensitive = "secret=abc /home/example/private device-output"

        class FailingSmoke:
            checks = []
            fixture_uris = []
            dump_path = "/sdcard/smoke.xml"

            def __init__(self, serial=None):
                pass

            def run(self, *args, **kwargs):
                raise RuntimeError(sensitive)

            def cleanup_fixtures(self):
                return True

            def crash_check(self):
                pass

            def adb(self, *args, **kwargs):
                return ""

        with tempfile.TemporaryDirectory() as output_dir:
            argv = ["apk_smoke.py", "--output", output_dir]
            stdout, stderr = io.StringIO(), io.StringIO()
            with mock.patch.object(sys, "argv", argv), mock.patch.object(apk_smoke, "Smoke", FailingSmoke), \
                    contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                self.assertEqual(1, apk_smoke.main())
            report_path = next(Path(output_dir).glob("*.json"))
            report = json.loads(report_path.read_text())
            serialized = report_path.read_text() + stdout.getvalue() + stderr.getvalue()
            self.assertEqual("Smoke run failed", report["error"])
            self.assertEqual("RuntimeError", report["error_type"])
            self.assertNotIn("abc", serialized)
            self.assertNotIn("/home/", serialized)
            self.assertNotIn("device-output", serialized)


class UiLabelContractTests(unittest.TestCase):
    """The labels the harness taps must exist in the app's own string resources."""

    @staticmethod
    def resource_strings(folder):
        strings = {}
        root = MODULE_PATH.parents[1] / "BatohManager"
        for path in root.glob(f"**/src/main/res/{folder}/strings*.xml"):
            for element in ET.parse(path).getroot().iter("string"):
                strings[element.get("name")] = "".join(element.itertext())
        return strings

    def test_harness_labels_match_app_resources(self):
        czech, english = self.resource_strings("values"), self.resource_strings("values-en")
        for key, (cs, en) in apk_smoke.UI_LABELS.items():
            self.assertEqual(czech.get(key), cs, f"{key} (cs) drifted from the app")
            self.assertEqual(english.get(key), en, f"{key} (en) drifted from the app")

    def test_selected_tab_is_detected_by_selected_non_clickable_ancestor(self):
        pkg = apk_smoke.PACKAGE
        selected = ET.fromstring(
            f'<hierarchy><node package="{pkg}" selected="true" clickable="false">'
            f'<node package="{pkg}" text="More"/></node></hierarchy>')
        other = ET.fromstring(
            f'<hierarchy><node package="{pkg}" selected="false" clickable="true">'
            f'<node package="{pkg}" text="More"/></node></hierarchy>')
        self.assertTrue(apk_smoke.Smoke.tab_is_selected(selected, "More"))
        self.assertFalse(apk_smoke.Smoke.tab_is_selected(other, "More"))

    def test_ui_picks_language(self):
        self.assertEqual(apk_smoke.ui("navigation_more", "cs"), "Více")
        self.assertEqual(apk_smoke.ui("navigation_more", "en"), "More")

    def test_scroll_to_swipes_until_label_appears(self):
        smoke = apk_smoke.Smoke()
        empty = ET.fromstring('<hierarchy><node package="%s" text="x"/></hierarchy>' % apk_smoke.PACKAGE)
        found = ET.fromstring('<hierarchy><node package="%s" text="Verze: 1"/></hierarchy>' % apk_smoke.PACKAGE)
        with mock.patch.object(smoke, "tree", side_effect=[empty, empty, found]), \
                mock.patch.object(smoke, "swipe_up") as swipe:
            self.assertIs(smoke.scroll_to("Verze: 1"), found)
            self.assertEqual(swipe.call_count, 2)


if __name__ == "__main__":
    unittest.main()
