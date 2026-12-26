"""Build the public preview index without fetching or running any theme code."""
import hashlib
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1] / "themes"
BUILTIN = {"liquid", "crystal", "minimal", "aurora", "gt", "gt_vertical"}
BASE = {"api", "id", "name", "author", "version", "description", "style"}
REQUIRED = {"dock", "map", "music", "app"}


def check(ok, field):
    if not ok:
        raise ValueError(f"invalid {field}")


def unique(pairs):
    obj = dict(pairs)
    check(len(obj) == len(pairs), "duplicate property")
    return obj


def bounds(box):
    check(isinstance(box, list) and len(box) == 4, "box")
    x, y, w, h = box
    check(all(type(v) is int for v in box) and 0 <= x < x+w <= 1000 and 0 <= y < y+h <= 1000, "box")


def drawing(art, widgets):
    check(art.keys() == {"panel", "viewBox", "layers"}, "illustration")
    for key in ("box", "portraitBox"):
        box = art["panel"].get(key, art["panel"]["box"])
        bounds(box)
        x, y, w, h = box
        for slot in ("map", "dock"):
            a, b, c, d = widgets[slot].get(key, widgets[slot]["box"])
            check(x+w <= a or a+c <= x or y+h <= b or b+d <= y, "illustration overlaps " + slot)
    view = art["viewBox"]
    check(isinstance(view, list) and len(view) == 2 and all(type(n) is int and 1 <= n <= 2048 for n in view), "viewBox")
    check(isinstance(art["layers"], list) and 1 <= len(art["layers"]) <= 48, "layers")
    count = 0
    for layer in art["layers"]:
        check({"path", "day"} <= layer.keys() <= {"path", "day", "night"}, "layer")
        for key in layer.keys() - {"path"}:
            check(re.fullmatch("#[0-9a-fA-F]{6}", layer[key]), key)
        check(len(layer["path"]) <= 4096, "path")
        tokens = layer["path"].split(" ")
        check(tokens[0] == "M" and tokens[-1] == "Z", "closed path")
        i = commands = 0
        while i < len(tokens):
            op = tokens[i]
            check(op in ("M", "L", "Q", "C", "Z") and (op == "M") == (i == 0)
                  and (op == "Z") == (i == len(tokens)-1), "command")
            n = {"M": 2, "L": 2, "Q": 4, "C": 6, "Z": 0}[op]
            for k in range(n):
                value = tokens[i+1+k]
                check(re.fullmatch("[0-9]{1,4}", value) and int(value) <= view[k % 2], "point")
            i += n + 1
            commands += 1
        check(3 <= commands <= 128, "commands")
        count += commands
    return count


def validate(item):
    check(BASE <= item.keys() <= BASE | {"horizontalDock", "insetCover", "widgets", "dayAccent", "nightAccent", "illustrations"}, "fields")
    check(item["style"] in {"liquid", "crystal", "minimal"}, "style")
    check(type(item["api"]) is int and item["api"] == 1, "api")
    check(type(item["version"]) is int and 1 <= item["version"] <= 999999, "version")
    for field, limit in (("name", 32), ("author", 48), ("description", 180)):
        value = item[field]
        check(isinstance(value, str) and value.strip() and len(value.encode("utf-16-le")) <= limit * 2
              and not re.search(r"[\x00-\x1f\x7f-\x9f\u202a-\u202e]", value), field)
    for flag in ("horizontalDock", "insetCover"):
        check(type(item.get(flag, False)) is bool, flag)
    widgets = item.get("widgets", {})
    if "widgets" in item:
        check(REQUIRED <= widgets.keys() <= REQUIRED | {"album", "clock", "weather", "lyrics", "speed", "compass"}, "widgets")
    panels = list(widgets.items())
    if "illustrations" in item:
        art = item["illustrations"]
        check(widgets and isinstance(art, list) and 1 <= len(art) <= 4, "illustrations")
        check(sum(drawing(a, widgets) for a in art) <= 512, "drawing budget")
        panels.extend((None, a["panel"]) for a in art)
    if any("portraitBox" in p for _, p in panels):
        check(all("portraitBox" in widgets[k] for k in REQUIRED), "incomplete portrait layout")
    for name, widget in panels:
        allowed = {"box", "portraitBox", "finish", "radius", "border", "opacity", "font", "day", "night"}
        if "portraitBox" in widget:
            bounds(widget["portraitBox"])
        if name is None:
            allowed.remove("font")
        if name in ("speed", "compass"):
            allowed.add("dial")
            check(widget.get("dial", "standard") in ("gt", "standard"), "dial")
        if name in ("music", "app"):
            allowed.add("collapseHandle")
            handle = widget.get("collapseHandle", {})
            check(handle.keys() <= {"visible", "box", "collapsedBox"}, name)
            check(type(handle.get("visible", True)) is bool, name)
            for key in ("box", "collapsedBox"):
                if key in handle:
                    bounds(handle[key])
        if name == "weather":
            allowed.update({"days", "icons"})
            check(type(widget.get("icons", False)) is bool, "icons")
            days = widget.get("days", 1)
            check(type(days) is int and days in (1, 3, 7), "days")
        check(widget.keys() <= allowed, name)
        check(widget.get("finish", "glass") in {"glass", "solid", "matte", "clear"}, "finish")
        bounds(widget["box"])
        for field, lo, hi in (("radius", 0, 48), ("opacity", 0, 100), ("border", 0, 4), ("font", 70, 150)):
            v = widget.get(field, lo)
            check(type(v) is int and lo <= v <= hi, field)
    for obj in [item, *(p for _, p in panels)]:
        for field in ("day", "night", "dayAccent", "nightAccent"):
            if field not in obj:
                continue
            color = obj[field]
            check(re.fullmatch("#[0-9a-fA-F]{6}", color), field)
            channels = [int(color[i:i+2], 16) / 255 for i in (1, 3, 5)]
            linear = [c / 12.92 if c <= .04045 else ((c + .055) / 1.055) ** 2.4 for c in channels]
            luminance = sum(v * k for v, k in zip(linear, (.2126, .7152, .0722)))
            check(luminance >= .48 if field in ("day", "nightAccent") else luminance <= .17, field)


def build():
    entries, seen = [], set()
    for folder in ("builtin/desktops", "community"):
        for file in sorted((ROOT / folder).glob("*.json")):
            check(not file.is_symlink() and file.stat().st_size <= 32768, file)
            data = file.read_bytes()
            item = json.loads(data.decode("utf-8"), object_pairs_hook=unique)
            key = item["id"]
            check(re.fullmatch("[a-z][a-z0-9_-]{0,39}", key) and file.stem == key and key not in seen, file)
            check((key in BUILTIN) == (folder == "builtin/desktops"), file)
            seen.add(key)
            validate(item)
            entries.append(dict(preview=item, size=len(data), sha256=hashlib.sha256(data).hexdigest()))
    check(BUILTIN <= seen and len(entries) <= 128, "catalog")
    result = (json.dumps(dict(api=1, themes=entries), ensure_ascii=False, separators=(",", ":")) + "\n").encode()
    check(len(result) <= 512 * 1024, "index size")
    return result


if __name__ == "__main__":
    output = ROOT / "catalog.json"
    contents = build()
    if "--check" in sys.argv:
        check(output.read_bytes() == contents, "catalog.json, run python tools/theme_catalog.py")
    else:
        output.write_bytes(contents)
    print(f"Verified {len(json.loads(contents)['themes'])} themes.")
