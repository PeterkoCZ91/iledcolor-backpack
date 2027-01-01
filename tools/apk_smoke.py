#!/usr/bin/env python3
"""Bounded UI smoke test; hardware connection is opt-in, deletion is never confirmed."""
import argparse
import base64
import datetime
import json
import os
import random
from pathlib import Path
import re
import signal
import subprocess
import sys
import time
import uuid
import xml.etree.ElementTree as ET

DEFAULT_PACKAGE = "io.github.peterkocz91.gifpack"
# Read at import, so the scripts that import this module target the same package.
PACKAGE = os.environ.get("SMOKE_PACKAGE") or DEFAULT_PACKAGE
# Kotlin namespace of the launcher activity (differs from the application id)
ACTIVITY = "com.batoh.manager.MainActivity"
ROOT = Path(__file__).resolve().parent.parent
# Two animated 64x64 RGB frames, generated once with Pillow; no runtime image dependency.
VALID_GIF = base64.b64decode(
    "R0lGODlhQABAAIEAAP8AAAAAAAAAAAAAACH/C05FVFNDQVBFMi4wAwEAAAAh+QQAFAAAACwAAAAAQABAAAAIaQABCBxIsKDBgwgTKlzIsKHDhxAjSpxIsaLFixgzatzIsaPHjyBDihxJsqTJkyhTqlzJsqXLlzBjypxJs6bNmzhz6tzJs6fPn0CDCh1KtKjRo0iTKl3KtKnTp1CjSp1KtarVq1izagUQEAAh+QQBFAABACwAAAAAQABAAIEAAP8AAAAAAAAAAAAIaQABCBxIsKDBgwgTKlzIsKHDhxAjSpxIsaLFixgzatzIsaPHjyBDihxJsqTJkyhTqlzJsqXLlzBjypxJs6bNmzhz6tzJs6fPn0CDCh1KtKjRo0iTKl3KtKnTp1CjSp1KtarVq1izagUQEAA7"
)
# Valid container/header + first frame descriptor, invalid LZW code size and truncated block.
# No valid first frame exists: accepting later/truncated frames cannot hide this regression.
MALFORMED_GIF = bytes.fromhex(
    "47494638396140004000800000ff00000000ff2c000000004000400000ffff00"
)
DETAIL_ERROR = "GIF se nepodařilo zobrazit. Soubor může být poškozený; zkus ho stáhnout znovu."


class SmokeError(RuntimeError):
    """A failure described by the harness itself, safe to persist in a report.

    The message must never contain ADB output, a serial number, a file path or user data.
    """


def say(text, file=None):
    """Print, but never let a closed terminal interrupt the run or its cleanup."""
    try:
        print(text, file=file or sys.stdout, flush=True)
    except OSError:
        pass


def unique_gif(token):
    """VALID_GIF with a comment block, so the panel cannot answer "already present" instead of taking the upload."""
    comment = token.encode("ascii")
    return VALID_GIF[:-1] + b"\x21\xfe" + bytes([len(comment)]) + comment + b"\x00;"


def make_cancel_gif(seed):
    """Build a large, valid 64x64 GIF fixture without runtime dependencies."""
    rng = random.Random(seed)
    output = bytearray(b"GIF89a\x40\x00\x40\x00\x80\x00\x00\x00\x00\x00\xff\x00\x00")
    # Roughly 450 KB keeps upload active long enough for a UI-driven cancel.
    frames = 96
    for _ in range(frames):
        output.extend((0x21, 0xF9, 4, 4, 5, 0, 0, 0,
                       0x2C, 0, 0, 0, 0, 64, 0, 64, 0, 0))
        pixels = bytes(rng.getrandbits(1) for _ in range(64 * 64))
        codes = [256]
        for offset, value in enumerate(pixels):
            codes.append(value)
            if (offset + 1) % 64 == 0:
                codes.append(256)  # bound the dictionary so every code stays nine bits
        codes.append(257)
        encoded = bytearray()
        bit_buffer = 0
        bit_count = 0
        for code in codes:
            bit_buffer |= code << bit_count
            bit_count += 9
            while bit_count >= 8:
                encoded.append(bit_buffer & 255)
                bit_buffer >>= 8
                bit_count -= 8
        if bit_count:
            encoded.append(bit_buffer & 255)
        output.append(8)
        for offset in range(0, len(encoded), 255):
            block = encoded[offset:offset + 255]
            output.append(len(block))
            output.extend(block)
        output.append(0)
    output.append(0x3B)
    return bytes(output)


def has_upload_progress(labels):
    """Return whether the app exposes its localized upload-progress status."""
    return any(label.startswith("Odesílání:") for label in labels)


SHARED_IMPORT_ERRORS = (
    "Import sdíleného GIFu selhal",
    "GIF je poškozený nebo překračuje podporované limity.",
    "The GIF is damaged or exceeds the supported limits.",
)


def has_shared_import_error(labels):
    """Return whether a shared-import failure message (typed, localized) is visible."""
    return any(message in labels for message in SHARED_IMPORT_ERRORS)


def backpack_panel_state(labels):
    brightness = None
    for label in labels:
        match = re.fullmatch(r"(?:Jas|Brightness): ([1-9]|10) / 10", label)
        if match:
            brightness = match.group(1)
            break
    screen = next((label for label in labels
                   if label in {"Displej zapnutý", "Displej vypnutý", "Display on", "Display off"}), None)
    if brightness is None or screen is None:
        return None
    return int(brightness), screen


def has_backpack_command_error(labels):
    return any("se nepodařilo provést" in label or "Could not complete:" in label for label in labels)


# Labels the harness relies on: string key -> (Czech, English). tools/test_apk_smoke.py checks every
# entry against the app's own string resources, so a copy change in the app fails offline, not on a phone.
UI_LABELS = {
    "navigation_home": ("Domů", "Home"),
    "navigation_search": ("Hledat", "Search"),
    "navigation_panel": ("Panel", "Panel"),
    "navigation_library": ("Sbírka", "Collection"),
    "navigation_more": ("Více", "More"),
    "home_search_hint": ("Hledej GIFy…", "Search GIFs…"),
    "home_text_banner_button": ("Běžící text", "Scrolling text"),
    "more_section_tools": ("Nástroje", "Tools"),
    "more_section_settings": ("Nastavení", "Settings"),
    "more_section_about": ("O aplikaci", "About"),
    "home_settings_language": ("Jazyk aplikace", "App language"),
    "search_categories_heading": ("Kategorie", "Categories"),
    "search_hint": ("Hledat GIFy…", "Search GIFs…"),
    "effects_open": ("Efekty", "Effects"),
    "effects_title": ("Vestavěné efekty", "Built-in effects"),
    "effect_plasma": ("Plazma", "Plasma"),
    "effect_rainbow": ("Duhová vlna", "Rainbow wave"),
    "library_title": ("Moje sbírka", "My collection"),
    "send_action": ("Odeslat GIF", "Send a GIF"),
    "send_target_title": ("Kam poslat?", "Where to send?"),
    "send_source_title": ("Odeslat GIF z…", "Send a GIF from…"),
    "send_source_collection": ("Ze sbírky", "From my collection"),
    "incoming_import_success": ("GIF byl importován do sbírky", "GIF imported into your collection"),
    "detail_preview_loaded": ("Náhled GIFu načten", "GIF preview loaded"),
    "detail_send_to_backpack": ("Odeslat do panelu", "Send to panel"),
    "detail_edit_for_backpack": ("Upravit pro panel", "Edit for panel"),
    "common_close": ("Zavřít", "Close"),
    "library_remove_title": ("Smazat GIF z telefonu?", "Delete GIF from the phone?"),
    "library_problem_corrupt": ("GIF je poškozený nebo používá nepodporované funkce.",
                                "The GIF is damaged or uses unsupported features."),
}


def ui(key, language):
    """Label for [key] in "cs" or "en"."""
    return UI_LABELS[key][0 if language == "cs" else 1]


def selected_app_language(tree):
    parents = {child: parent for parent in tree.iter("node") for child in parent}
    language_tags = {
        "Podle systému": "system", "System default": "system",
        "Čeština": "cs", "English": "en",
    }
    for node in tree.iter("node"):
        language = language_tags.get(node.get("text", ""))
        parent = parents.get(node)
        if language and parent is not None and parent.get("checked") == "true":
            return language
    return None


class Smoke:
    def __init__(self, serial=None):
        self.base = ["adb"] + (["-s", serial] if serial else [])
        self.checks = []
        self.dump_path = f"/sdcard/batoh-smoke-{int(time.time())}.xml"
        self.log_since = None
        self.fixture_uris = []
        # Generated titles whose MediaStore insert started but whose URI is not registered yet.
        self.pending_titles = []
        self.grant_media_permission = False
        self.current_step = "initializing"

    def adb(self, *args, timeout=30, attempts=3):
        for attempt in range(attempts):
            result = subprocess.run(self.base + list(args), capture_output=True, text=True, timeout=timeout)
            if not result.returncode:
                return result.stdout
            if "more than one device" in result.stderr:
                # A second transport (e.g. wireless ADB of the same phone) appeared mid-run.
                # Retrying cannot help; the caller must pass a serial or set ANDROID_SERIAL.
                raise SmokeError("More than one ADB device: pass a serial or set ANDROID_SERIAL")
            # Transient transport hiccups (reconnects, offline flaps) are retried briefly.
            if attempt + 1 < attempts:
                time.sleep(1.0)
        # Do not include arbitrary device output, serials, paths or credentials in reports.
        raise SmokeError(f"ADB operation failed: {args[0]}")

    def record(self, name, status="passed", detail=None):
        self.current_step = name
        entry = {"name": name, "status": status}
        if detail:
            entry["detail"] = detail
        self.checks.append(entry)
        say(f"{datetime.datetime.now().strftime('%H:%M:%S')} {status}: {name}")

    def tree(self):
        self.adb("shell", "rm", "-f", self.dump_path)
        output = self.adb("shell", "uiautomator", "dump", self.dump_path, timeout=20)
        if "dumped to:" not in output:
            raise ET.ParseError("UIAutomator produced no fresh hierarchy")
        return ET.fromstring(self.adb("exec-out", "cat", self.dump_path))

    @staticmethod
    def labels(tree):
        return [node.get(key, "") for node in tree.iter("node")
                if node.get("package") == PACKAGE for key in ("text", "content-desc")]

    @staticmethod
    def matches_label(node, label):
        description = node.get("content-desc", "")
        return (node.get("text") == label or description == label
                or description.startswith(label + ","))

    @staticmethod
    def localized_label(labels, czech, english):
        # Controls with a state suffix ("Panel, Nepřipojeno, …") match like matches_label does.
        for label in (czech, english):
            if label in labels or any(item.startswith(label + ",") for item in labels):
                return label
        raise SmokeError("Expected localized control is missing")

    def wait(self, predicate, description, timeout=20):
        self.current_step = description
        started = time.monotonic()
        deadline = time.monotonic() + timeout
        next_notice = started + 10
        while time.monotonic() < deadline:
            try:
                tree = self.tree()
                if any(node.get("package") == PACKAGE for node in tree.iter("node")) and predicate(tree):
                    return tree
            except (ET.ParseError, subprocess.TimeoutExpired):
                pass
            if time.monotonic() >= next_notice:
                say("Still checking the phone UI…")
                next_notice += 10
            time.sleep(0.4)
        raise SmokeError(f"UI timeout: {description} (unlock phone and handle permission dialogs manually)")

    def settled_tree(self, description="app screen", timeout=20):
        """A hierarchy showing the app; unlike tree(), retries failed dumps and screen transitions."""
        return self.wait(lambda _: True, description, timeout)

    def wait_key(self, key):
        """Wait until the control [key] from UI_LABELS is shown; returns (hierarchy, shown label)."""
        texts = UI_LABELS[key]
        tree = self.wait(lambda tree: any(node.get("package") == PACKAGE and self.matches_label(node, label)
                                          for node in tree.iter("node") for label in texts),
                         " / ".join(texts))
        return tree, self.localized_label(self.labels(tree), *texts)

    def see(self, label, timeout=20):
        return self.wait(
            lambda tree: any(node.get("package") == PACKAGE and self.matches_label(node, label)
                             for node in tree.iter("node")),
            label,
            timeout,
        )

    def see_matching(self, pattern, timeout=20):
        """Wait until some label matches the regular expression [pattern] (text with a variable part)."""
        regex = re.compile(pattern)
        return self.wait(lambda tree: any(regex.fullmatch(label) for label in self.labels(tree)), pattern, timeout)

    def click_key(self, key):
        """Tap the control whose text is [key] from UI_LABELS, in whichever language is shown."""
        self.click(self.wait_key(key)[1])

    def see_any(self, labels, timeout=20):
        """Wait until any of [labels] (the same text in several languages) is on screen."""
        return self.wait(lambda tree: any(label in self.labels(tree) for label in labels), " / ".join(labels), timeout)

    def click(self, label):
        # Always query fresh bounds from a node belonging to this app.
        tree = self.wait(
            lambda tree: any(self.clickable_node(tree, node) is not None for node in tree.iter("node")
                             if node.get("package") == PACKAGE and self.matches_label(node, label)),
            "enabled control: " + label,
        )
        matching_nodes = [node for node in tree.iter("node") if node.get("package") == PACKAGE
                          and self.matches_label(node, label)]
        for node in matching_nodes:
            if self.tap_node(tree, node):
                return
        raise SmokeError(f"No enabled app control: {label}")

    @staticmethod
    def clickable_node(tree, node):
        parents = {child: parent for parent in tree.iter() for child in parent}
        while node.get("clickable") != "true" and node in parents:
            node = parents[node]
        if node.get("package") != PACKAGE or node.get("enabled") != "true" or node.get("clickable") != "true":
            return None
        return node

    def tap_node(self, tree, node):
        node = self.clickable_node(tree, node)
        if node is None:
            return False
        coords = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
        if coords:
            left, top, right, bottom = map(int, coords.groups())
            if right > left and bottom > top:
                self.adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))
                return True
        return False

    def click_related(self, title, button_description):
        tree = self.see(title)
        parents = {child: parent for parent in tree.iter() for child in parent}
        title_node = next(node for node in tree.iter("node") if node.get("package") == PACKAGE
                          and self.matches_label(node, title))
        node = title_node
        while node in parents:
            candidates = [child for child in node.iter("node") if child.get("package") == PACKAGE
                          and (child.get("content-desc") or "").split(", ")[0] == button_description]
            if len(candidates) == 1 and self.tap_node(tree, candidates[0]):
                return
            node = parents[node]
        raise SmokeError("Could not identify send button belonging to the valid fixture card")

    def screen_size(self):
        if not hasattr(self, "_screen_size"):
            match = re.search(r"(\d+)x(\d+)", self.adb("shell", "wm", "size"))
            self._screen_size = (int(match.group(1)), int(match.group(2))) if match else (1080, 2400)
        return self._screen_size

    def swipe_up(self):
        width, height = self.screen_size()
        self.adb("shell", "input", "swipe", str(width // 2), str(int(height * 0.75)),
                 str(width // 2), str(int(height * 0.3)))

    def read_panel_state(self, attempts=6):
        """Collect labels while scrolling: on tall screens brightness and display sit below the fold."""
        seen = []
        for _ in range(attempts):
            seen += self.labels(self.settled_tree("backpack display state response"))
            if backpack_panel_state(seen) is not None:
                return seen
            self.swipe_up()
        raise SmokeError("UI timeout: backpack display state response")

    def scroll_to(self, label, attempts=6):
        """Scroll a list down until a control with [label] is on screen; returns that hierarchy."""
        for _ in range(attempts):
            tree = self.settled_tree("scrolling to " + label)
            if any(node.get("package") == PACKAGE and self.matches_label(node, label)
                   for node in tree.iter("node")):
                return tree
            self.swipe_up()
        return self.see(label)

    def tab(self, key):
        """Tap a bottom-bar tab by its label in whichever language is currently shown."""
        tree, label = self.wait_key(key)
        if self.tab_is_selected(tree, label):
            return label  # the active tab is not exposed as clickable; nothing to do
        self.click(label)
        return label

    @classmethod
    def tab_is_selected(cls, tree, label):
        parents = {child: parent for parent in tree.iter() for child in parent}
        for node in tree.iter("node"):
            if node.get("package") != PACKAGE or not cls.matches_label(node, label):
                continue
            while node is not None and node.tag == "node":
                if node.get("selected") == "true" and node.get("clickable") != "true":
                    return True
                node = parents.get(node)
        return False

    def open_tool_and_return(self, label, more_label):
        """A tool row must leave the tab bar (full-screen route) and Back must land on More again."""
        self.click(label)
        self.wait(lambda tree: not any(node.get("package") == PACKAGE and self.matches_label(node, more_label)
                                       for node in tree.iter("node")),
                  "full-screen tool route hides the bottom bar", timeout=15)
        self.back()
        self.see(more_label)

    def back(self):
        self.wait(lambda _: True, "app before Back")
        self.adb("shell", "input", "keyevent", "KEYCODE_BACK")

    def crash_check(self):
        if not self.log_since:
            return
        logs = self.adb("logcat", "-b", "crash", "-d", "-v", "threadtime", "-T", self.log_since)
        # Crash buffer contains complete Java/native crash blocks; package identity narrows failures.
        if PACKAGE in logs and re.search(r"FATAL EXCEPTION|Fatal signal|>>>.*" + re.escape(PACKAGE) + r".*<<<", logs):
            raise SmokeError("Application Java/native crash recorded during this smoke run")
        if not self.adb("shell", "pidof", PACKAGE, "||", "true").strip():
            raise SmokeError("Application process disappeared during smoke run")
        self.record("no Java/native fatal crash during run")

    def seed_fixtures(self, metadata, cancel_upload=False):
        sdk = int(self.adb("shell", "getprop", "ro.build.version.sdk").strip())
        if sdk < 29:
            raise SmokeError("--fixtures MediaStore seeding requires Android 10 or newer")
        permission = "READ_MEDIA_IMAGES" if sdk >= 33 else "READ_EXTERNAL_STORAGE"
        if not re.search(r"android\.permission\." + permission + r":\s*granted=true", metadata):
            if not self.grant_media_permission:
                raise SmokeError("--fixtures requires full image read permission (a fresh install does not have it); "
                                 "grant it in app settings or pass --grant-media-permission")
            self.adb("shell", "pm", "grant", PACKAGE, "android.permission." + permission)
            self.record("image read permission granted to the app (stays granted)", detail=permission)
        prefix = "BatohSmoke_" + uuid.uuid4().hex[:12]
        fixtures = []
        fixtures_to_seed = [("valid", unique_gif(prefix[-12:])), ("malformed", MALFORMED_GIF)]
        if cancel_upload:
            fixtures_to_seed.append(("cancel", make_cancel_gif(int(prefix[-12:], 16))))
        for suffix, data in fixtures_to_seed:
            title = prefix + "_" + suffix + ".gif"
            self.pending_titles.append(title)
            # Never retried: a second insert would leave an extra row behind.
            output = self.adb("shell", "content", "insert", "--uri", "content://media/external/images/media",
                              "--bind", "_display_name:s:" + title, "--bind", "mime_type:s:image/gif",
                              "--bind", "relative_path:s:Pictures/GifPack", "--bind", "is_pending:i:1", attempts=1)
            match = re.search(r"content://media/[^\s]+/\d+", output)
            if match:
                uri = match.group(0)
            else:
                # Android 16's content CLI does not print insert's returned URI.
                # Match only this generated name, including unpublished pending rows.
                uris = self.titled_rows(title)
                if len(uris) != 1:
                    raise SmokeError("MediaStore fixture insert could not be verified")
                uri = uris[0]
            # Register each exact URI immediately, even if the subsequent write fails.
            self.fixture_uris.append(uri)
            self.pending_titles.remove(title)
            result = subprocess.run(self.base + ["shell", "content", "write", "--uri", uri],
                                    input=data, capture_output=True, timeout=30)
            write_output = result.stdout + result.stderr
            if result.returncode or b"Error" in write_output or b"Exception" in write_output:
                raise SmokeError("MediaStore fixture write failed")
            self.adb("shell", "content", "update", "--uri", uri, "--bind", "is_pending:i:0")
            fixtures.append((title, suffix))
        self.record(f"{len(fixtures)} isolated MediaStore fixtures inserted")
        return fixtures

    def titled_rows(self, title):
        """URIs of the rows, pending ones included, with exactly this generated display name."""
        rows = self.adb("shell", "content", "query", "--uri",
                        "content://media/external/images/media?includePending=1",
                        "--projection", "_id", "--where", f"\"_display_name = '{title}'\"")
        return ["content://media/external/images/media/" + row_id for row_id in re.findall(r"\b_id=(\d+)\b", rows)]

    def fixture_checks(self, fixtures):
        # Newest library rows are the two fixtures; no share/upload/send control is clicked.
        for title, kind in fixtures:
            self.see(title)
            self.click(title)
            if kind != "malformed":
                self.wait(lambda tree: any(label in self.labels(tree) for label in
                                           ("Náhled GIFu načten", "GIF preview loaded")),
                          "valid GIF preview loaded")
                if any(label in self.labels(self.settled_tree(self.current_step)) for label in
                       (DETAIL_ERROR, "Could not display the GIF. The file may be damaged; try downloading it again.")):
                    raise SmokeError("Valid fixture failed to decode")
                self.record("valid 64x64 GIF detail decode completes")
            else:
                # Broken library items open the removal dialog with the reason (since v50). The harness
                # only checks the text and presses Cancel; it never confirms a deletion.
                self.wait(lambda tree: any(label in self.labels(tree) for label in
                                           UI_LABELS["library_remove_title"]),
                          "malformed GIF removal dialog")
                self.wait(lambda tree: any(label in self.labels(tree) for label in
                                           UI_LABELS["library_problem_corrupt"]),
                          "malformed GIF friendly reason")
                self.click(self.localized_label(self.labels(self.settled_tree(self.current_step)), "Zrušit", "Cancel"))
                self.record("malformed GIF shows friendly reason and removal is cancelled")
            self.crash_check()
            # A broken item opens only a dialog (already cancelled above): Back would leave the library.
            if kind != "malformed":
                self.back()
            self.wait(lambda tree: any(label in self.labels(tree) for label in UI_LABELS["library_title"]),
                      "collection after GIF detail")
        self.record("fixture gallery/detail navigation remains responsive")

    def cleanup_fixtures(self):
        failed = False
        # An insert that failed or could not be verified may still have created its row.
        for title in self.pending_titles:
            try:
                self.fixture_uris.extend(uri for uri in self.titled_rows(title) if uri not in self.fixture_uris)
            except (RuntimeError, subprocess.SubprocessError, OSError):
                failed = True
        for uri in self.fixture_uris:
            try:
                self.adb("shell", "content", "delete", "--uri", uri)
                remaining = self.adb("shell", "content", "query", "--uri", uri + "?includePending=1",
                                     "--projection", "_id")
                if "No result found" not in remaining:
                    failed = True
            except (RuntimeError, subprocess.SubprocessError, OSError):
                failed = True
        if self.fixture_uris or failed:
            self.record("cleanup only this run's inserted fixture URIs", "failed" if failed else "passed")
        return not failed

    def ensure_panel_connected(self, language):
        """The run starts with a force-stop, which drops the panel link; a real send needs it back.

        Without a link the app only does a short scan and answers "no panel in range" even
        when the panel is on, so the upload tests connect from the Panel tab first.
        """
        connected = ("Panel připojen", "Panel connected")
        self.tab("navigation_panel")
        if not any(label in connected for label in self.labels(self.settled_tree("panel screen"))):
            self.click("Připojit panel" if language == "cs" else "Connect panel")
        self.see_any(connected, timeout=45)
        self.record("panel connected for the real upload")

    def upload_fixture(self, title):
        self.click_related(title, "Odeslat GIF do panelu")
        self.see("Panel")
        self.see("Hotovo — obrázek je v panelu", timeout=90)
        self.see(title)
        self.record("real valid fixture upload reports confirmed success")
        self.back()
        self.see_any(UI_LABELS["library_title"])
        self.click("Domů")
        self.click("Panel")
        self.see("Hotovo — obrázek je v panelu")
        self.see(title)
        self.record("successful upload result persists after leaving and reopening backpack UI")
        self.back()
        self.see_any(UI_LABELS["home_search_hint"])
        self.tab("navigation_library")
        self.see_any(UI_LABELS["library_title"])

    def cancel_and_retry_upload(self, title):
        self.click_related(title, "Odeslat GIF do panelu")
        self.see("Panel")
        self.wait(lambda tree: has_upload_progress(self.labels(tree)),
                  "upload progress", timeout=90)
        self.click("Zrušit nahrávání")
        self.see("Nahrávání zrušeno", timeout=30)
        self.record("in-flight upload cancels without reporting success")
        self.click("Zkusit znovu")
        self.see("Hotovo — obrázek je v panelu", timeout=180)
        self.see(title)
        self.record("cancelled upload reconnects and succeeds when retried")
        self.back()
        self.see_any(UI_LABELS["library_title"])
        self.click("Domů")
        self.click("Panel")
        self.see("Hotovo — obrázek je v panelu")
        self.see(title)
        self.record("retried upload result persists after navigation")
        self.back()
        self.see_any(UI_LABELS["home_search_hint"])
        self.tab("navigation_library")
        self.see_any(UI_LABELS["library_title"])

    def imported_rows(self, title):
        # Names contain only our generated ASCII UUID prefix, never arbitrary user input.
        prefix = title.removesuffix(".gif") + "_"
        if not re.fullmatch(r"BatohSmoke_[0-9a-f]+_(valid|malformed)_", prefix):
            raise SmokeError("Unexpected fixture prefix")
        output = self.adb("shell", "content", "query", "--uri", "content://media/external/images/media",
                          "--projection", "_id:_display_name", "--where", f'"_display_name LIKE \'{prefix}%\'"')
        return set("content://media/external/images/media/" + match.group(1)
                   for match in re.finditer(r"_id=(\d+),\s*_display_name=" + re.escape(prefix), output))

    def import_checks(self, seeded):
        for title, kind in seeded:
            if kind not in ("valid", "malformed"):
                continue
            uri = self.fixture_uris[next(i for i, fixture in enumerate(seeded) if fixture[0] == title)]
            before = self.imported_rows(title)
            if kind == "valid":
                self.adb("shell", "am", "force-stop", PACKAGE)
            self.adb("shell", "am", "start", "-n", PACKAGE + "/" + ACTIVITY,
                     "-a", "android.intent.action.SEND", "-t", "image/gif",
                     "--eu", "android.intent.extra.STREAM", uri, "-f", "0x20000001")
            try:
                if kind == "valid":
                    send_states = ("Příprava GIFu…", "Preparing GIF…", "Připojování panelu…",
                                   "Connecting to panel…", "Odesílání:", "Uploading:",
                                   "Hotovo — obrázek je v panelu", "Done — image is on the panel",
                                   "Nahrávání selhalo", "Upload failed",
                                   "Tento GIF už v panelu je", "This GIF is already on the panel")
                    # SendTargetSheet is a ModalBottomSheet in a separate window above the Activity
                    # snackbar, so uiautomator may only see the sheet until it is dismissed.
                    tree = self.wait(
                        lambda t: any(label in self.labels(t) for label in UI_LABELS["incoming_import_success"])
                        or any(label in self.labels(t) for label in UI_LABELS["send_target_title"])
                        or any(label.startswith(send_states) for label in self.labels(t)),
                        "shared GIF import banner, target choice or upload state", timeout=30
                    )
                    if any(label in self.labels(tree) for label in UI_LABELS["send_target_title"]):
                        self.back()
                    self.see_any(UI_LABELS["incoming_import_success"])
                    self.record("cold ACTION_SEND imports valid GIF and opens the send step")
                else:
                    self.wait(lambda tree: has_shared_import_error(self.labels(tree)), "malformed import error")
                    self.see_any(UI_LABELS["library_title"])
                    self.record("warm ACTION_SEND rejects malformed GIF with visible error")
            finally:
                after = self.imported_rows(title)
                added = after - before
                # Track own copied rows before any assertion so failures still clean them up.
                self.fixture_uris.extend(sorted(added))
            if kind == "valid" and len(added) != 1:
                raise SmokeError("Valid import did not create exactly one own library copy")
            if kind == "malformed" and added:
                raise SmokeError("Malformed import unexpectedly copied data into the library")
            self.crash_check()
            if kind == "valid" and any(label in self.labels(self.settled_tree(self.current_step)) for label in UI_LABELS["send_target_title"]):
                self.back()  # Dismiss only the target sheet, if it opened.
            # Close the persistent status banner through its app-labelled action.
            self.click_key("common_close")
            if kind == "valid":
                self.tab("navigation_library")
                self.see_any(UI_LABELS["library_title"])
        self.record("import validation creates only valid copy; malformed creates no row")

    def run(self, apk=None, hardware=False, fixtures=False, upload=False, imports=False,
            cancel_upload=False, locale_sweep=False):
        try:
            state = self.adb("get-state", attempts=1).strip()
        except SmokeError as error:
            if "More than one" in str(error):
                raise
            state = "none"
        if state != "device":
            state = state if state in ("none", "offline", "unauthorized", "bootloader", "recovery") else "unknown"
            raise SmokeError("No usable ADB device (state: %s): connect the phone, unlock it, accept the "
                               "USB debugging prompt and pass --serial or set ANDROID_SERIAL" % state)
        if apk:
            output = self.adb("install", "-r", str(apk), timeout=120)
            if "Success" not in output:
                raise SmokeError("APK update install failed")
            self.record("APK installed as update, data retained")
        metadata = self.adb("shell", "dumpsys", "package", PACKAGE)
        name = re.search(r"versionName=(\S+)", metadata)
        code = re.search(r"versionCode=(\d+)", metadata)
        if not name or not code:
            raise SmokeError("Package/version metadata unavailable: is the target package installed? (see --package)")
        version = f"{name.group(1)} ({code.group(1)})"
        seeded = self.seed_fixtures(metadata, cancel_upload) if fixtures else []
        self.log_since = self.adb("shell", "date '+%m-%d %H:%M:%S.000'").strip()
        # Start from a known disconnected session; never clear data or uninstall.
        self.adb("shell", "am", "force-stop", PACKAGE)
        self.adb("shell", "am", "start", "-n", PACKAGE + "/" + ACTIVITY)
        # The first screen can take a while after a cold start.
        home = self.wait_key("navigation_home")[1]
        language = "cs" if home == "Domů" else "en"
        if language != "cs" and (hardware or upload or cancel_upload):
            raise SmokeError("--hardware, --upload and --cancel-upload need the app in Czech")
        more = ui("navigation_more", language)
        library = ui("navigation_library", language)
        backpack = ui("navigation_panel", language)
        # The picker button lives on the backpack screen, not on Home: choose its text by language.
        send_label = ui("send_action", language)

        self.see(ui("home_search_hint", language))
        self.record("home dashboard opens with search entry")
        for key in ("navigation_search", "navigation_panel", "navigation_library", "navigation_more"):
            self.see(ui(key, language))
        self.record("bottom bar shows Home, Search, Panel, Collection, More")
        self.click(more)
        self.scroll_to(ui("more_section_tools", language))
        self.open_tool_and_return("Video → GIF", more)
        self.open_tool_and_return(ui("home_text_banner_button", language), more)
        self.record("More: tool rows open full-screen routes and Back returns")
        self.scroll_to(ui("home_settings_language", language))
        self.record("More: settings are inline (no dialog)")
        self.scroll_to(("Verze: " if language == "cs" else "Version: ") + version)
        self.record("displayed version matches installed APK", detail=version)
        self.click(library)
        self.see(ui("library_title", language))
        self.record("library opens")
        if seeded:
            self.fixture_checks(seeded)
        if imports:
            self.import_checks(seeded)
        if upload or cancel_upload:
            self.ensure_panel_connected(language)
            self.tab("navigation_library")
            self.see(ui("library_title", language))
        if upload:
            self.upload_fixture(next(title for title, kind in seeded if kind == "valid"))
        if cancel_upload:
            self.cancel_and_retry_upload(next(title for title, kind in seeded if kind == "cancel"))
        self.click(backpack)
        tree = self.see(send_label)
        labels = self.labels(tree)
        if any(re.search(r"rotac|zrcadl|Hardcoded MAC|Target:", label, re.I) for label in labels):
            raise SmokeError("Removed experimental controls remain visible")
        if any(label in labels for label in ("Skrýt diagnostiku", "Hide diagnostics")):
            raise SmokeError("Diagnostics are expanded by default")
        self.record("backpack UI has one send button and collapsed diagnostics")
        self.click(send_label)
        self.see_any(UI_LABELS["send_source_title"])
        self.click(ui("send_source_collection", language))
        self.see("Klepnutím na obrázek ho nahraješ do panelu." if language == "cs"
                 else "Tap a GIF to upload it to your panel.")
        self.record("picker opens app library (not external phone picker)")
        self.back()
        self.see(send_label)
        self.record("picker cancels without selecting or uploading")
        # Verify the static "Search GIFs" shortcut deep link (warm start from the Panel tab).
        self.adb("shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", "gifpack://search", PACKAGE)
        self.see(ui("search_categories_heading", language), timeout=30)
        self.see(ui("search_hint", language), timeout=30)
        self.record("search deep link (gifpack://search) opens Search")
        self.tab("navigation_panel")
        self.see(send_label)
        if hardware:
            if "Panel připojen" not in self.labels(self.settled_tree("panel screen")):
                self.click("Připojit panel")
            self.see("Panel připojen", timeout=40)
            state_labels = self.read_panel_state()
            panel_state = backpack_panel_state(state_labels)
            if has_backpack_command_error(state_labels):
                raise SmokeError("Clock sync or display state command failed")
            self.record("clock sync and display state query completed",
                        detail=f"brightness={panel_state[0]}/10; {panel_state[1]}")
            # Open the Effects gallery and close it without tapping any tile (nothing is uploaded).
            self.scroll_to(ui("effects_open", language))
            self.click(ui("effects_open", language))
            self.see(ui("effects_title", language), timeout=20)
            self.see(ui("effect_plasma", language), timeout=20)
            self.scroll_to(ui("effect_rainbow", language))
            self.back()
            self.see(ui("effects_open", language), timeout=20)
            self.record("Effects gallery opens and shows new animations (no send)")
            # Since v63 the clear action lives in the collapsed "Advanced" section.
            if "Smazat obsah batohu" not in self.labels(self.settled_tree("panel controls")):
                self.scroll_to("Pokročilé")
                self.click("Pokročilé")
                self.scroll_to("Smazat obsah batohu")
            self.click("Smazat obsah batohu")
            self.see("Smazat obsah batohu?")
            self.wait(lambda tree: any("GIFy v knihovně telefonu zůstanou zachované" in label
                                      for label in self.labels(tree)), "deletion explanation")
            self.click("Zrušit")
            self.wait(lambda tree: "Smazat obsah batohu?" not in self.labels(tree), "cancel deletion")
            self.record("delete confirmation opens and cancels (no deletion command)")
            self.crash_check()
        else:
            self.record("hardware connection/deletion confirmation", "skipped", "Use --hardware with the backpack present")
        if locale_sweep:
            self.locale_sweep(seeded)
        remaining = "navigation during transfer and physical image quality"
        if not upload and not cancel_upload:
            remaining = "actual upload, upload cancel/retry, " + remaining
        elif not cancel_upload:
            remaining = "upload cancel/retry, " + remaining
        if not fixtures:
            remaining = "GIF decoding, " + remaining
        self.record(remaining, "manual", "See tools/APK_SMOKE.md")
        self.crash_check()

    def open_language_settings(self):
        """Open the More tab and scroll to the language choice; returns the hierarchy showing it."""
        self.tab("navigation_more")
        labels = self.labels(self.wait(
            lambda tree: any(label in self.labels(tree) for label in UI_LABELS["more_section_tools"]),
            "More screen"))
        language = "cs" if UI_LABELS["more_section_tools"][0] in labels else "en"
        return self.scroll_to(ui("home_settings_language", language))

    def locale_sweep(self, fixtures):
        settings_tree = self.open_language_settings()
        original_language = selected_app_language(settings_tree)
        if original_language not in {"system", "cs", "en"}:
            raise SmokeError("Could not determine app language to restore after locale sweep")
        original_home_label = "Home" if "Home" in self.labels(settings_tree) else "Domů"
        completed = False
        try:
            for language, chip in (("en", "English"), ("cs", "Čeština")):
                # The selected chip is not clickable, so only switch when another language is active.
                if selected_app_language(self.open_language_settings()) != language:
                    self.click(chip)
                self.see(ui("more_section_tools", language), timeout=30)
                self.record(f"{ {'en': 'English', 'cs': 'Czech'}[language] } More screen opens")
                self.walk_main_screens(language, fixtures)
            completed = True
        finally:
            if completed:
                self.restore_app_language(original_language, original_home_label)
            else:
                self.restore_language_after_failure(original_language, original_home_label)

    def restore_language_after_failure(self, original_language, original_home_label):
        """Best effort from any screen; must not replace the failure that is already propagating."""
        failed_step = self.current_step
        try:
            # The failure may have left a screen without the tab bar: start from the top again.
            self.adb("shell", "am", "force-stop", PACKAGE)
            self.adb("shell", "am", "start", "-n", PACKAGE + "/" + ACTIVITY)
            self.restore_app_language(original_language, original_home_label)
        except (RuntimeError, subprocess.SubprocessError, OSError, ET.ParseError):
            self.record("restore original app language (set it by hand)", "failed", original_language)
        self.current_step = failed_step

    def walk_main_screens(self, language, fixtures):
        """Visit the tabs and the editor in one language; the harness is on a screen with the tab bar."""
        names = {"cs": "Czech", "en": "English"}[language]
        czech = language == "cs"
        self.tab("navigation_search")
        self.see(ui("search_categories_heading", language), timeout=30)
        self.see(ui("search_hint", language), timeout=30)
        self.record(f"{names} search screen shows the categories")
        self.tab("navigation_library")
        self.see(ui("library_title", language), timeout=30)
        self.record(f"{names} collection screen opens")
        valid_fixture = next((title for title, kind in fixtures if kind == "valid"), None)
        if valid_fixture:
            edit = "Upravit pro panel" if czech else "Edit for panel"
            self.click(valid_fixture)
            self.see("Náhled GIFu načten" if czech else "GIF preview loaded", timeout=20)
            self.see(edit, timeout=20)
            self.record(f"{names} GIF detail screen opens")
            self.click(edit)
            self.see("Upravit GIF pro panel" if czech else "Edit GIF for panel", timeout=20)
            self.see_matching(r"Náhled výsledku · \d+ × \d+" if czech else r"Result preview · \d+ × \d+", timeout=30)
            self.see("Otočení" if czech else "Rotation", timeout=20)
            self.record(f"{names} GIF editor screen opens")
            self.back()
            self.back()
            self.see(ui("library_title", language), timeout=20)
        self.tab("navigation_panel")
        self.see(ui("send_action", language), timeout=20)
        self.record(f"{names} backpack screen opens")
        self.tab("navigation_home")
        self.see(ui("home_search_hint", language), timeout=20)
        self.record(f"{names} home dashboard opens")
        self.crash_check()

    def restore_app_language(self, original_language, original_home_label):
        tree = self.open_language_settings()
        english_ui = "Home" in self.labels(tree)
        if selected_app_language(tree) != original_language:
            self.click({
                "system": "System default" if english_ui else "Podle systému",
                "cs": "Čeština",
                "en": "English",
            }[original_language])
        original = "en" if original_home_label == "Home" else "cs"
        self.see(ui("more_section_tools", original), timeout=30)
        self.see(original_home_label, timeout=30)
        self.record("Original app language restored", detail=original_language)


def interrupt_on_termination():
    """Turn SIGTERM and a closed terminal into KeyboardInterrupt, so that cleanup still runs.

    Returns the replaced handlers.
    """
    numbers = [getattr(signal, name) for name in ("SIGTERM", "SIGHUP") if hasattr(signal, name)]
    # An ignored signal (nohup) stays ignored.
    previous = {number: signal.getsignal(number) for number in numbers
                if signal.getsignal(number) not in (signal.SIG_IGN, None)}

    def interrupt(*_):
        for number in previous:
            signal.signal(number, signal.SIG_IGN)  # do not interrupt the cleanup itself
        raise KeyboardInterrupt

    for number in previous:
        signal.signal(number, interrupt)
    return previous


def main():
    global PACKAGE
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="ADB serial; omit with exactly one connected phone")
    parser.add_argument("--apk", type=Path, help="Update-install an APK using adb install -r")
    parser.add_argument("--hardware", action="store_true", help="Connect real backpack; test deletion dialog CANCEL only")
    parser.add_argument("--fixtures", action="store_true", help="Seed two isolated valid/malformed GIFs, test details, delete ONLY seeded row URIs")
    parser.add_argument("--upload", action="store_true", help="Requires --fixtures: send valid fixture to the REAL backpack and test persistent success")
    parser.add_argument("--cancel-upload", action="store_true", help="Requires --fixtures: cancel a larger real upload, retry, and test persistent success")
    parser.add_argument("--locale-sweep", action="store_true", help="Visit English app screens, then restore the selected app language")
    parser.add_argument("--import", dest="imports", action="store_true", help="Requires --fixtures: test cold/warm ACTION_SEND valid and invalid import; clean only own copies")
    parser.add_argument("--output", type=Path, default=ROOT / "artifacts" / "apk-smoke", help="Report directory (local, ignored by Git)")
    parser.add_argument("--package", default=PACKAGE,
                        help="Application id under test (default: SMOKE_PACKAGE or %(default)s)")
    parser.add_argument("--grant-media-permission", action="store_true",
                        help="Requires --fixtures: grant the app image read access if missing; it stays granted")
    args = parser.parse_args()
    if not re.fullmatch(r"[A-Za-z]\w*(\.[A-Za-z]\w*)+", args.package, re.ASCII):
        parser.error("--package / SMOKE_PACKAGE is not a valid application id")
    if args.grant_media_permission and not args.fixtures:
        parser.error("--grant-media-permission requires --fixtures")
    PACKAGE = args.package
    if (args.upload or args.cancel_upload) and not args.fixtures:
        parser.error("--upload and --cancel-upload require --fixtures")
    if args.imports and not args.fixtures:
        parser.error("--import requires --fixtures")
    smoke = Smoke(args.serial)
    smoke.grant_media_permission = args.grant_media_permission
    report = {"package": PACKAGE, "status": "failed", "started_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(), "hardware_enabled": args.hardware,
              "fixtures_enabled": args.fixtures}
    report["upload_enabled"] = args.upload
    report["cancel_upload_enabled"] = args.cancel_upload
    report["import_enabled"] = args.imports
    report["locale_sweep_enabled"] = args.locale_sweep
    exit_code = 0
    previous_handlers = interrupt_on_termination()
    try:
        smoke.run(args.apk, args.hardware, args.fixtures, args.upload, args.imports, args.cancel_upload,
                  args.locale_sweep)
        report["status"] = "passed"
    except KeyboardInterrupt:
        exit_code = 130
        report["status"] = "interrupted"
        report["last_step"] = getattr(smoke, "current_step", "unknown")
        say("Interrupted; cleaning up", sys.stderr)
    except Exception as error:
        exit_code = 1
        # Only SmokeError messages are written by the harness. Other exceptions can contain device
        # output, paths or user data, so only their type is kept.
        report["error"] = str(error) if isinstance(error, SmokeError) else "Smoke run failed"
        report["error_type"] = type(error).__name__
        report["last_step"] = getattr(smoke, "current_step", "unknown")
        say(f"{report['error']} ({report['error_type']}); last step: {report['last_step']}", sys.stderr)
        try:
            smoke.crash_check()
        except (RuntimeError, subprocess.SubprocessError, OSError) as crash_error:
            report["crash_check_error"] = (str(crash_error) if isinstance(crash_error, SmokeError)
                                           else type(crash_error).__name__)
            say(f"Crash check: {report['crash_check_error']}", sys.stderr)
    finally:
        if not smoke.cleanup_fixtures():
            exit_code = 1
            report["status"] = "failed"
            report["cleanup_error"] = "Could not remove this run's inserted fixture rows; retry ADB connection"
            say(report["cleanup_error"], sys.stderr)
        report["checks"] = smoke.checks
        args.output.mkdir(parents=True, exist_ok=True)
        destination = args.output / (datetime.datetime.now().strftime("%Y%m%d-%H%M%S") + ".json")
        destination.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
        say(f"Report: {destination.resolve()}")
        try:
            smoke.adb("shell", "rm", "-f", smoke.dump_path)
        except (RuntimeError, subprocess.SubprocessError, OSError):
            pass
        for number, handler in previous_handlers.items():
            signal.signal(number, handler)
    return exit_code


if __name__ == "__main__":
    sys.exit(main())
