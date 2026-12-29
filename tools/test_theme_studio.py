"""Run with python -m unittest discover -s tools -p test_theme_studio.py."""
import base64
import io
import json
import socket
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import MagicMock, patch
from urllib.parse import urlsplit
from urllib.request import urlopen

from theme_studio import DraftStore, b64, encode, export_theme, import_theme, run_editor, templates


class DraftTest(unittest.TestCase):
    def test_draft_round_trip_preserves_unused_materials_and_last_edit(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "test" / "draft.json"
            store = DraftStore(path)
            self.assertIsNone(store.read())
            draft = dict(format=1, theme=dict(materials={"Sea": {"background": {"color": "#FFFFFF"}}}),
                         aliases={"Sea": "海蓝"}, images={"day": "encoded"}, width=2736, height=800)
            store.write(encode(draft))
            self.assertEqual(DraftStore(path).read(), draft)
            with self.assertRaises(ValueError):
                store.write(b'{}')
            with patch.object(Path, "replace", side_effect=OSError("busy")), self.assertRaises(OSError):
                store.write(encode(dict(draft, width=1920)))
            self.assertEqual(store.read(), draft)
            self.assertEqual(list(path.parent.iterdir()), [path])
            store.write(encode(dict(draft, width=1440)), final=True)
            store.write(encode(draft))
            self.assertEqual(DraftStore(path).read()["width"], 1440)


class WindowLifetimeTest(unittest.TestCase):
    def test_server_lifetime_follows_window(self):
        for fail in (False, True):
            gui = MagicMock(settings={})

            def message_loop(**kwargs):
                url = gui.create_window.call_args.args[1]
                with urlopen(url + "templates", timeout=2) as response:
                    self.assertEqual(json.load(response), templates())
                if fail:
                    raise RuntimeError("window failed")

            gui.start.side_effect = message_loop
            with self.subTest(fail=fail), patch.dict("sys.modules", webview=gui):
                if fail:
                    with self.assertRaisesRegex(RuntimeError, "window failed"):
                        run_editor()
                else:
                    run_editor()
                endpoint = urlsplit(gui.create_window.call_args.args[1])
                with socket.socket() as probe:
                    probe.settimeout(0.3)
                    self.assertNotEqual(probe.connect_ex((endpoint.hostname, endpoint.port)), 0)


class StudioTest(unittest.TestCase):
    def setUp(self):
        self.theme = next(t for t in templates() if t["id"] == "lagoon")
        self.theme["id"] = "studio_demo"

    def test_all_templates_round_trip(self):
        for t in templates():
            with self.subTest(template=t["id"]):
                with self.assertRaises(ValueError):
                    export_theme(t, {}, "json")
                t["id"] = "test_" + t["id"]
                link = export_theme(t, {}, "link")
                package = base64.b64decode(export_theme(t, {}, "package"))
                self.assertEqual(package, link.encode())
                for raw in [package, base64.b64decode(export_theme(t, {}, "json"))]:
                    self.assertEqual(import_theme(raw), dict(theme=t, images={}))

    def test_shared_sweep_and_dock_layout_round_trip(self):
        t = self.theme
        side = t["sideDock"] = dict(box=[8, 20, 72, 960], material="tide", gap=8, alignment="center",
                                    iconFrame=False, iconFit="fit", iconRadius=12, iconSpacing=4)
        dock, music = t["widgets"]["dock"], t["widgets"]["music"]
        dock.update(buttonSize=68, statusWidth=160)
        music.update(coverSize=96, contentAlign="center", contentVertical="bottom")
        tide = t["materials"]["tide"]
        tide.update(sweepWidth=50, sweepIntensity=0.25)
        self.assertEqual(import_theme(export_theme(t, {}, "link").encode())["theme"], t)
        for panel, key, value in [(side, "gap", -1), (side, "alignment", "left"), (side, "statusWidth", 120),
                                  (dock, "iconFrame", 1), (dock, "gap", 8), (tide, "sweepWidth", 0),
                                  (tide, "sweepIntensity", 2), (music, "coverSize", 161)]:
            with self.subTest(field=key), patch.dict(panel, {key: value}), self.assertRaises(ValueError):
                export_theme(t, {}, "json")

    def test_sidebar_keeps_material_and_does_not_replace_home_dock(self):
        side = dict(box=[8, 20, 72, 960], buttonSize=68, material="tide", radius=22)
        self.theme["sideDock"] = side
        link = export_theme(self.theme, {}, "link")
        self.assertEqual(import_theme(link.encode())["theme"], self.theme)
        for invalid in [dict(buttonSize=47), dict(buttonSize=89), dict(buttonSize=True),
                        dict(font=100), dict(material="missing"), dict(finish="clear")]:
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                export_theme(dict(self.theme, sideDock={**side, **invalid}), {}, "json")

    def test_standalone_sidebar_survives_picture_import(self):
        theme = next(t for t in templates() if t["api"] == 1 and "widgets" in t)
        theme.update(id="studio_side", sideDock=dict(box=[8, 20, 72, 960]))
        with self.assertRaises(ValueError):
            export_theme(theme, {}, "json")
        theme["api"] = 2
        photos = {"day": b64(b"\xff\xd8day")}
        raw = base64.b64decode(export_theme(theme, photos, "package"))
        self.assertEqual(import_theme(raw), dict(theme=theme, images=photos))

    def test_pictures_and_manifest(self):
        photos = {"day": b64(b"\xff\xd8day"), "night": b64(b"\xff\xd8night")}
        for kind in ["json", "link"]:
            with self.assertRaises(ValueError):
                export_theme(self.theme, photos, kind)
        for files in [dict(day=photos["day"]), photos]:
            data = base64.b64decode(export_theme(self.theme, files, "package"))
            self.assertEqual(import_theme(data)["images"], files)
            with zipfile.ZipFile(io.BytesIO(data)) as archive:
                entries = {k: archive.read(k) for k in archive.namelist()}
            self.assertEqual(json.loads(entries["theme.json"])["api"], 2)
            self.assertIn("wallpaper", self.theme)
            entries["day.jpg"] += b"x"
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w") as archive:
                for name, payload in entries.items():
                    archive.writestr(name, payload)
            with self.assertRaises(ValueError):
                import_theme(buf.getvalue())

    def test_invalid_link_layout_and_duplicate_fields(self):
        link = export_theme(self.theme, {}, "link")
        with self.assertRaises(ValueError):
            import_theme(link.replace("/v1/", "/v1/0").encode())
        with self.assertRaises(ValueError):
            import_theme(b'{"id":1,"id":2}')
        self.theme["widgets"]["map"]["box"] = [1, 0, 1000, 1000]
        with self.assertRaises(ValueError):
            export_theme(self.theme, {}, "json")


if __name__ == "__main__":
    unittest.main()
