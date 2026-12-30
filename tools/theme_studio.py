"""Local HyperCar theme editor. Run with Python 3.10+."""
import base64
import hashlib
import io
import json
import os
import re
import sys
import tempfile
import threading
import zipfile
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from theme_catalog import ROOT, check, unique, validate, value_count

UI = Path(__file__).with_name("theme_editor")
THEME_API = 3
THEMES = Path(sys._MEIPASS) / "themes" if getattr(sys, "frozen", False) else ROOT
PREFIX = "hypercar://theme/v1/"
IMAGE_LIMIT = 4 << 20
FILE_LIMIT = 2 * IMAGE_LIMIT + (128 << 10)


def encode(value):
    return json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode()


def b64(data):
    return base64.b64encode(data).decode()


def digest(data):
    return hashlib.sha256(data).hexdigest()


def templates():
    return [json.loads(p.read_bytes()) for folder in ("builtin/desktops", "community")
            for p in sorted((THEMES / f"v{THEME_API}" / folder).glob("*.json"))]


def export_theme(theme, images, kind):
    check(theme["id"] not in {t["id"] for t in templates()}, "ID 已被商店占用，请生成新 ID")
    check(kind in ("json", "link", "package"), "format")
    validate(theme)
    theme = dict(theme, api=THEME_API)
    files = {}
    if images:
        check(kind == "package" and {"day"} <= images.keys() <= {"day", "night"}, "带图主题请导出主题包")
        wall = {}
        for mode, encoded in images.items():
            data = base64.b64decode(encoded, validate=True)
            check(data.startswith(b"\xff\xd8") and len(data) <= IMAGE_LIMIT, "JPEG ≤ 4 MiB")
            name = mode + ".jpg"
            files[name] = data
            wall[mode] = dict(image=name, bytes=len(data), sha256=digest(data))
        theme = dict(theme, wallpaper=wall)
    raw = encode(theme)
    check(len(raw) <= 32768 and value_count(theme) <= 4096, "主题超过 32 KiB 或 4096 个值")
    if kind == "json":
        return b64(raw)
    if not files:
        payload = base64.urlsafe_b64encode(zlib.compress(raw)).decode().rstrip("=")
        link = PREFIX + digest(raw) + "/" + payload
        return link if kind == "link" else b64(link.encode())
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("theme.json", raw)
        for name, data in files.items():
            archive.writestr(name, data)
    return b64(buf.getvalue())


def import_theme(raw):
    check(0 < len(raw) <= FILE_LIMIT, "文件大小")
    images = {}
    if raw.startswith(b"PK"):
        with zipfile.ZipFile(io.BytesIO(raw)) as archive:
            names = archive.namelist()
            check(2 <= len(names) <= 3 and len(names) == len(set(names)), "ZIP 清单")

            def read(name, limit):
                info = archive.getinfo(name)
                check(info.compress_type in (0, 8) and 0 < info.file_size <= limit, "ZIP 条目")
                with archive.open(info) as stream:
                    return stream.read(limit + 1)

            raw = read("theme.json", 32768)
            theme = json.loads(raw.decode(), object_pairs_hook=unique)
            wall = theme.pop("wallpaper")
            check(theme["api"] in (2, 3) and {"day"} <= wall.keys() <= {"day", "night"}, "wallpaper")
            used = {"theme.json"}
            for mode, ref in wall.items():
                name = ref["image"]
                check(re.fullmatch(r"[\w-]{1,59}\.(jpeg|jpg|png|webp)", name, re.ASCII), "图片名")
                data = read(name, IMAGE_LIMIT)
                check(ref == dict(image=name, bytes=len(data), sha256=digest(data)), "壁纸校验")
                used.add(name)
                images[mode] = b64(data)
            check(used == set(names), "ZIP 清单")
            if theme["api"] != 3:
                theme["api"] = 2 if "materials" in theme or "sideDock" in theme else 1
    else:
        if raw.startswith(PREFIX.encode()):
            check(len(raw) <= 45000, "链接长度")
            sha, payload = raw.decode().strip()[len(PREFIX):].split("/")
            decoder = zlib.decompressobj()
            compressed = base64.urlsafe_b64decode(payload + "===")
            check(base64.urlsafe_b64encode(compressed).decode().rstrip("=") == payload, "链接编码")
            raw = decoder.decompress(compressed, 32769)
            check(decoder.eof and not decoder.unused_data and sha == digest(raw), "链接校验")
        check(len(raw) <= 32768, "32 KiB")
        theme = json.loads(raw.decode("utf-8-sig"), object_pairs_hook=unique)
    check(len(raw) <= 32768, "32 KiB")
    validate(theme)
    return dict(theme=theme, images=images)


class DraftStore:
    """The working document may contain unreferenced materials and incomplete edits."""
    def __init__(self, path):
        self.path = path
        self.lock = threading.Lock()
        self.closed = False

    def read(self):
        with self.lock:
            if not self.path.exists():
                return None
            check(self.path.stat().st_size <= 13 << 20, "草稿大小")
            return json.loads(self.path.read_bytes(), object_pairs_hook=unique)

    def write(self, data, final=False):
        with self.lock:
            if self.closed:
                return
            check(len(data) <= 13 << 20, "草稿大小")
            draft = json.loads(data, object_pairs_hook=unique)
            check(draft.get("format") == 1 and isinstance(draft.get("theme"), dict), "草稿格式")
            self.path.parent.mkdir(parents=True, exist_ok=True)
            tmp = tempfile.NamedTemporaryFile(dir=self.path.parent, delete=False)
            name = Path(tmp.name)
            try:
                with tmp:
                    tmp.write(data)
                    tmp.flush()
                    os.fsync(tmp.fileno())
                name.replace(self.path)
            finally:
                name.unlink(missing_ok=True)
            self.closed = final


class Handler(BaseHTTPRequestHandler):
    def log_message(self, format, *args):
        if sys.stderr is not None:
            super().log_message(format, *args)

    def reply(self, content, mime="application/json", status=200):
        self.send_response(status)
        self.send_header("Content-Type", mime if mime.startswith("image/") else mime + "; charset=utf-8")
        self.send_header("Content-Length", str(len(content)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Security-Policy", "default-src 'self'; img-src 'self' blob: data:; frame-ancestors 'none'; style-src 'self' 'unsafe-inline'")
        self.end_headers()
        self.wfile.write(content)

    def do_GET(self):
        if self.path == "/templates":
            return self.reply(encode(templates()))
        assets = {"/": ("index.html", "text/html"), "/style.css": ("style.css", "text/css"),
                  "/favicon.ico": ("studio.ico", "image/x-icon"),
                  "/studio.js": ("studio.js", "text/javascript"), "/preview.js": ("preview.js", "text/javascript")}
        if self.path not in assets:
            return self.send_error(404)
        name, mime = assets[self.path]
        content = (UI / name).read_bytes()
        if name == "index.html":
            content = content.replace(b"{{theme_api}}", str(THEME_API).encode("ascii"))
        self.reply(content, mime)

    def do_POST(self):
        host = f"127.0.0.1:{self.server.server_port}"
        if self.headers.get("Host") != host or self.headers.get("Origin") != "http://" + host:
            return self.send_error(403)
        try:
            size = int(self.headers["Content-Length"])
            check(0 < size <= 13 << 20, "文件大小")
            data = self.rfile.read(size)
            if self.path == "/import":
                result = import_theme(data)
            elif self.path == "/export":
                result = export_theme(**json.loads(data.decode(), object_pairs_hook=unique))
            elif self.path == "/draft/read":
                result = self.server.draft.read()
            elif self.path == "/draft/save":
                self.server.draft.write(data)
                result = True
            else:
                return self.send_error(404)
            self.reply(encode(result))
        except Exception as exc:
            self.reply(encode(str(exc)[:180] or "请检查主题字段"), status=400)


def run_editor():
    import webview

    webview.settings["ALLOW_DOWNLOADS"] = True
    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        folder = Path(os.environ.get("LOCALAPPDATA", Path.home())) / "HyperCar" / "ThemeStudio"
        server.draft = DraftStore(folder / "draft.json")
        url = f"http://127.0.0.1:{server.server_port}/"
        window = webview.create_window("HyperCar · 主题工作室", url, width=1360, height=840,
                                       min_size=(900, 580), background_color="#191d24")
        closing = threading.Event()

        def flush_and_close():
            # WebView2 executes scripts on the UI thread. Let FormClosing return first.
            try:
                raw = window.run_js("window.captureDraft?.()")
                if raw:
                    server.draft.write(raw.encode(), final=True)
            except Exception:
                if not window.create_confirmation_dialog("草稿保存失败", "尚有更改未保存。仍要退出吗？"):
                    closing.clear()
                    return
            window.destroy()

        def on_close():
            if closing.is_set() or not window.events.loaded.is_set():
                return True
            closing.set()
            threading.Thread(target=flush_and_close, daemon=True).start()
            return False

        window.events.closing += on_close
        worker = threading.Thread(target=server.serve_forever, args=(0.1,), daemon=True)
        worker.start()
        try:
            # The native message loop owns the lifetime of the loopback server.
            webview.start(gui="edgechromium", icon=str(UI / "studio.ico"))
        finally:
            server.shutdown()
            worker.join()


if __name__ == "__main__":
    run_editor()
