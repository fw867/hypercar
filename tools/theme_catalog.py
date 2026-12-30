"""Build the public preview index without fetching or running any theme code."""
import hashlib
import json
import re
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1] / "themes"
BUILTIN = {"liquid", "crystal", "minimal", "aurora", "gt", "gt_vertical", "lagoon", "classic_split"}
BASE = {"api", "id", "name", "author", "version", "description", "style"}
REQUIRED = {"dock", "map", "music", "app"}


def check(ok, field):
    if not ok:
        raise ValueError(f"invalid {field}")


def unique(pairs):
    obj = dict(pairs)
    check(len(obj) == len(pairs), "duplicate property")
    return obj


def value_count(value):
    # Same budget as readThemeJson, including the root but excluding property names.
    if isinstance(value, dict):
        return 1 + sum(map(value_count, value.values()))
    if isinstance(value, list):
        return 1 + sum(map(value_count, value))
    return 1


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


def numeric(obj, field, lo, hi, fraction=False):
    n = obj.get(field, lo)
    check((type(n) is int or (fraction and type(n) is float)) and lo <= n <= hi, field)


def rgba(text):
    check(re.fullmatch("#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?", text), "RGBA")


def fill(f, edge=False):
    allowed = {"type", "color", "colors", "nightColor", "nightColors", "angle", "centerX", "centerY", "radius", "opacity"}
    check(f.keys() <= allowed | ({"width"} if edge else set()), "fill")
    check(("color" in f) != ("colors" in f) and not ("nightColor" in f and "nightColors" in f), "palette")
    colors = f.get("colors", [f.get("color")])
    night = f.get("nightColors", [f["nightColor"]] if "nightColor" in f else colors)
    check(isinstance(colors, list) and isinstance(night, list) and 1 <= len(colors) == len(night) <= 6, "stops")
    for value in colors + night:
        rgba(value)
    if "type" in f:
        check(f["type"] in (("solid",) if len(colors) == 1 else ("linear", "radial")), "fill type")
    for k in ("centerX", "centerY", "opacity"):
        numeric(f, k, 0, 100)
    numeric(f, "angle", 0, 360)
    numeric(f, "radius", 1, 200)
    numeric(f, "width", 0, 4, True)


def material(m):
    check(m.keys() <= {"background", "radius", "border", "blur", "refraction", "highlight", "innerGlow",
                       "shadow", "texture", "motion", "speed", "sweepWidth", "sweepIntensity"}, "material")
    fill(m["background"])
    if "border" in m:
        fill(m["border"], True)
    if "innerGlow" in m:
        glow = m["innerGlow"]
        check(glow.keys() <= {"color", "radius"}, "innerGlow")
        rgba(glow["color"])
        numeric(glow, "radius", 1, 24)
    h = m.get("highlight", {})
    check(h.keys() <= {"angle", "intensity"}, "highlight")
    numeric(h, "angle", 0, 360)
    numeric(h, "intensity", 0, 1, True)
    numeric(m, "refraction", 0, 1, True)
    numeric(m, "radius", 0, 48)
    numeric(m, "blur", 0, 32)
    numeric(m, "shadow", 0, 16)
    numeric(m, "speed", 1, 4)
    numeric(m, "sweepWidth", 5, 100)
    numeric(m, "sweepIntensity", 0, 1, True)
    check(m.get("texture", "none") in ("none", "grain", "brushed"), "texture")
    check("motion" not in m or m["motion"] in ("pulse", "sweep"), "motion")


def validate(item):
    check(type(item) is dict and type(item.get("api")) is int and item["api"] in (1, 2, 3), "api")
    check(value_count(item) <= 4096, "theme value count")
    enhanced = item["api"] == 3
    extra = {"materials", "wallpaper", "sideDock"} if item["api"] in (2, 3) else set()
    if enhanced:
        extra.add("page")
        # Stock layouts may omit widgets.
    check(BASE <= item.keys() <= BASE | extra | {"horizontalDock", "insetCover", "widgets", "dayAccent", "nightAccent", "illustrations"}, "fields")
    check(item["style"] in {"liquid", "crystal", "minimal"}, "style")
    check(enhanced or not extra or extra & item.keys(), "api")
    check(re.fullmatch("[a-z][a-z0-9_-]{0,39}", item["id"]), "id")
    materials = item.get("materials", {})
    if "materials" in item:
        check(type(materials) is dict and 1 <= len(materials) <= 16, "materials")
    for name, m in materials.items():
        check(re.fullmatch("[a-zA-Z][a-zA-Z0-9_-]{0,39}", name), "material id")
        material(m)
    if "wallpaper" in item:
        wall = item["wallpaper"]
        check({"day"} <= wall.keys() <= {"day", "night"}, "wallpaper")
        for layer in wall.values():
            fill(layer)
    check(type(item["version"]) is int and 1 <= item["version"] <= 999999, "version")
    for field, limit in (("name", 32), ("author", 48), ("description", 180)):
        value = item[field]
        check(isinstance(value, str) and value.strip() and len(value.encode("utf-16-le")) <= limit * 2
              and not re.search(r"[\x00-\x1f\x7f-\x9f\u2028-\u202e\u2066-\u2069]", value), field)
    for flag in ("horizontalDock", "insetCover"):
        check(type(item.get(flag, False)) is bool, flag)
    widgets = item.get("widgets", {})
    if "widgets" in item:
        check(type(widgets) is dict and REQUIRED <= widgets.keys() <= REQUIRED | {"album", "clock", "weather", "lyrics", "speed", "compass"}, "widgets")
        check(all(type(panel) is dict for panel in widgets.values()), "widget")
    panels = list(widgets.items())
    if "illustrations" in item:
        art = item["illustrations"]
        check(widgets and isinstance(art, list) and 1 <= len(art) <= 4, "illustrations")
        check(sum(drawing(a, widgets) for a in art) <= 512, "drawing budget")
        panels.extend((None, a["panel"]) for a in art)
    if "sideDock" in item:
        check(widgets and type(item["sideDock"]) is dict, "sideDock requires widgets")
        panels.append(("sideDock", item["sideDock"]))
    if any("portraitBox" in p for _, p in panels):
        check(all("portraitBox" in widgets[k] for k in REQUIRED), "incomplete portrait layout")
    used = [p["material"] for _, p in panels if "material" in p]
    if "page" in item:
        page = item["page"]
        check("sideDock" in item and type(page) is dict and
              page.keys() <= {"followSideDock", "marginTop", "marginBottom", "marginRight", "material"}, "page")
        check(type(page.get("followSideDock", True)) is bool, "followSideDock")
        for field in ("marginTop", "marginBottom", "marginRight"):
            numeric(page, field, 0, 150)
        if "material" in page:
            used.append(page["material"])
    check(all(type(ref) is str for ref in used) and set(used) == set(materials), "material references")
    # The side rail replaces the home screen, so motion budgets are per page.
    check(sum("motion" in materials[p["material"]] for name, p in panels
              if name != "sideDock" and "material" in p) <= 3, "motion budget")
    for name, widget in panels:
        allowed = {"box", "portraitBox", "finish", "radius", "border", "opacity", "font", "day", "night"}
        if "material" in widget:
            allowed = (allowed - {"finish", "border", "opacity", "day", "night"}) | {"material"}
        if "portraitBox" in widget:
            bounds(widget["portraitBox"])
        if name is None:
            allowed.remove("font")
        if name in ("dock", "sideDock"):
            allowed.update({"buttonSize", "iconSpacing", "iconRadius", "iconFit", "iconFrame"})
            numeric(widget, "buttonSize", 48, 88)
            numeric(widget, "iconSpacing", 0, 36)
            numeric(widget, "iconRadius", 0, 36)
            check(widget.get("iconFit", "crop") in ("crop", "fit"), "iconFit")
            check(type(widget.get("iconFrame", True)) is bool, "iconFrame")
            if name == "sideDock":
                allowed.remove("font")
                allowed.update({"gap", "alignment"})
                numeric(widget, "gap", 0, 96)
                check(widget.get("alignment", "start") in ("start", "center", "end", "evenly"), "alignment")
            else:
                allowed.add("statusWidth")
                numeric(widget, "statusWidth", 0, 320)
                if enhanced:
                    for name_dp, limit in (("dividerSpacing", 24), ("dividerHeight", 64), ("horizontalPadding", 24)):
                        allowed.add(name_dp)
                        numeric(widget, name_dp, 0, limit)
        if name == "music":
            allowed.update({"coverSize", "contentAlign", "contentVertical"})
            numeric(widget, "coverSize", 0, 160)
            if enhanced:
                allowed.update({"coverPosition", "textAlign", "trackLayout", "lyricsHeader"})
                check(widget.get("coverPosition", "auto") in ("auto", "left"), "coverPosition")
                check(widget.get("textAlign", "auto") in ("auto", "start", "center"), "textAlign")
                check(widget.get("trackLayout", "title_artist") in ("title_artist", "title_lyrics", "lyrics_title"), "trackLayout")
                check(type(widget.get("lyricsHeader", False)) is bool, "lyricsHeader")
            check(widget.get("contentAlign", "start") in ("start", "center"), "contentAlign")
            check(widget.get("contentVertical", "center") in ("top", "center", "bottom"), "contentVertical")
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


def build(api=1):
    entries, seen = [], set()
    source = ROOT / "v3" if api == 3 else ROOT
    for folder in ("builtin/desktops", "community"):
        for file in sorted((source / folder).glob("*.json")):
            check(not file.is_symlink() and file.stat().st_size <= 32768, file)
            data = file.read_bytes()
            item = json.loads(data.decode("utf-8"), object_pairs_hook=unique)
            key = item["id"]
            check(re.fullmatch("[a-z][a-z0-9_-]{0,39}", key) and file.stem == key, file)
            check((key in BUILTIN) == (folder == "builtin/desktops"), file)
            validate(item)
            check((item["api"] == 3) == (api == 3), file)
            check(key not in seen, file)
            seen.add(key)
            if item["api"] > api:
                continue
            entries.append(dict(preview=item, size=len(data), sha256=hashlib.sha256(data).hexdigest()))
    check(BUILTIN <= seen and len(entries) <= 128, "catalog")

    catalog = dict(api=1, themes=entries)
    check(value_count(catalog) <= 65536, "catalog value count")
    result = (json.dumps(catalog, ensure_ascii=False, separators=(",", ":")) + "\n").encode()
    check(len(result) <= 512 * 1024, "index size")
    return result


def pack(source, day, night=None):
    item = json.loads(source.read_text(encoding="utf-8"), object_pairs_hook=unique)
    validate(item)
    item["api"] = 3
    files = {}
    wall = {}
    for mode, path in (("day", day), ("night", night)):
        if path is None:
            continue
        ext = path.suffix.lower()
        check(ext in (".jpg", ".jpeg", ".png", ".webp") and 0 < path.stat().st_size <= 4194304, "image")
        data = path.read_bytes()
        name = mode + ext
        files[name] = data
        wall[mode] = dict(image=name, bytes=len(data), sha256=hashlib.sha256(data).hexdigest())
    item["wallpaper"] = wall
    check(value_count(item) <= 4096, "theme value count")
    raw = json.dumps(item, ensure_ascii=False, separators=(",", ":")).encode()
    check(len(raw) <= 32768, "theme.json")
    out = source.with_suffix(".hctheme")
    with zipfile.ZipFile(out, "x", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("theme.json", raw)
        for name, data in files.items():
            archive.writestr(name, data)
    print(out)


if __name__ == "__main__":
    if sys.argv[1:2] == ["--pack"]:
        check(len(sys.argv) in (4, 5), "--pack theme.json day.jpg [night.jpg]")
        pack(*map(Path, sys.argv[2:]))
    else:
        for version, name in [(1, "catalog.json"), (2, "catalog-v2.json"), (3, "catalog-v3.json")]:
            output = ROOT / name
            contents = build(version)
            if "--check" in sys.argv:
                check(output.read_bytes() == contents, name + ", run python tools/theme_catalog.py")
            else:
                output.write_bytes(contents)
            print(f"Verified {len(json.loads(contents)['themes'])} themes in {name}.")
