"use strict";
const $ = (id) => document.getElementById(id),
  canvas = document.querySelector("canvas"),
  dialog = document.querySelector("dialog");
const THEME_API = Number($("themeApi").querySelector("b").textContent);
const names = {
  map: "导航地图",
  music: "音乐",
  app: "应用窗口",
  dock: "Dock 栏",
  sideDock: "侧栏 Dock",
  clock: "时钟",
  weather: "天气",
  speed: "车速",
  compass: "指南针",
  lyrics: "歌词",
  album: "相册",
};
const icons = {
  map: "M2 5l7-3 6 3 7-3v17l-7 3-6-3-7 3zM9 2v17m6-14v17",
  music: "M9 17V5l12-3v13M9 17a3 3 0 1 1-3-3h3M21 15a3 3 0 1 1-3-3h3",
  app: "M3 4h18v16H3zM3 9h18",
  dock: "M2 7h20v10H2zM6 12h1m4 0h2m4 0h1",
  sideDock: "M3 2h7v20H3zM6 7h1m-1 5h1m-1 5h1M14 4h7v16h-7",
  clock: "M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0M12 6v6l4 2",
  weather: "M6 18a4 4 0 1 1 0-8 6 6 0 0 1 12 1 3.5 3.5 0 0 1 0 7z",
  speed: "M2 17a10 10 0 1 1 20 0M12 15l5-7",
  compass: "M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0M8 17l2-7 7-3-3 7z",
  lyrics: "M3 5h18M3 12h16M3 19h10",
  album: "M3 4h18v16H3zM3 17l5-5 3 3 5-6 5 6",
};
const required = ["map", "music", "app", "dock"],
  panes = ["music", "app"];
let theme,
  templates,
  images = {},
  aliases = {},
  selected = "music",
  pane = "music",
  tab = "panel",
  dark = false,
  drag,
  toastTimer;
const undo = [],
  redo = [];
const clone = structuredClone,
  clamp = (n, a, b) => Math.min(b, Math.max(a, n));
function node(parent, tag, txt, cls) {
  let e = document.createElement(tag);
  if (txt != null) e.textContent = txt;
  if (cls) e.className = cls;
  parent.append(e);
  return e;
}
function btn(parent, title, fn, cls) {
  let e = node(parent, "button", title, cls);
  e.onclick = fn;
  return e;
}
function row(parent) {
  return node(parent, "div", null, "row");
}
function message(msg) {
  $("toast").textContent = msg;
  $("toast").hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => ($("toast").hidden = true), 3800);
}
function modal(title) {
  let body = $("dialogBody");
  body.replaceChildren();
  dialog.style.width = "460px";
  node(body, "h2", title);
  dialog.showModal();
  return body;
}
function snapshot() {
  return {
    theme: clone(theme),
    aliases: { ...aliases },
    images: { ...images },
    selected,
    pane,
    width: canvas.width,
    height: canvas.height,
  };
}
function remember() {
  if (theme) undo.push(snapshot());
  if (undo.length > 50) undo.shift();
  redo.length = 0;
  draftChanged();
}
function travel(from, to) {
  if (!from.length) return;
  to.push(snapshot());
  const state = from.pop();
  ({ theme, aliases, images, selected, pane } = state);
  resize(state.width, state.height);
}
$("undo").onclick = () => travel(undo, redo);
$("redo").onclick = () => travel(redo, undo);
const artAt = (k) =>
  k.startsWith("@") ? theme.illustrations[+k.slice(1)] : null;
let previewLyrics = false;
const panel = (k) =>
  k === "page" ? theme.page :
  k === "sideDock" ? theme.sideDock : artAt(k)?.panel || theme.widgets[k];
const label = (k) => k === "page" ? "二级页面" : names[k] || "矢量图 " + (+k.slice(1) + 1);
const keys = () => [
  ...Object.keys(theme.widgets),
  ...(theme.sideDock ? ["sideDock"] : []),
  ...(theme.illustrations || []).map((_, i) => "@" + i),
];
const layout = (w = canvas.width, h = canvas.height) =>
  h > w && theme.widgets.map.portraitBox ? "portraitBox" : "box";
function layoutName() {
  if (canvas.width === canvas.height) return "方屏 · 按横屏布局";
  if (canvas.width > canvas.height) return "横屏布局";
  return layout() === "portraitBox" ? "竖屏布局" : "竖屏 · 通用布局";
}
const coords = (k) => panel(k)[layout()] || panel(k).box;
function pixels(b, w, h) {
  const [x, y, a, d] = b,
    l = Math.floor((x * w) / 1000),
    t = Math.floor((y * h) / 1000);
  return [
    l,
    t,
    Math.max(1, Math.floor(((x + a) * w) / 1000) - l),
    Math.max(1, Math.floor(((y + d) * h) / 1000) - t),
  ];
}
function visible(t = theme, surface = canvas, active = pane) {
  if (t === theme && selected === "sideDock" && t.sideDock)
    return [
      [
        "sideDock",
        t.sideDock,
        pixels(coords("sideDock"), surface.width, surface.height),
      ],
    ];
  // Keep paint order and hit testing in sync with DesktopWidgets.
  const widgets = ["speed", "compass", "clock", "weather", "album", "lyrics"]
    .filter((key) => t.widgets[key])
    .map((key) => [key, t.widgets[key]]);
  const art = (t.illustrations || []).map((a, i) => ["@" + i, a.panel, a]);
  return [
    ["map", t.widgets.map],
    ...art,
    ...widgets,
    [active, t.widgets[active]],
    ["dock", t.widgets.dock],
  ].map(([key, p, drawing]) => [
    key,
    p,
    pixels(
      (surface.height > surface.width && p.portraitBox) || p.box,
      surface.width,
      surface.height,
    ),
    drawing,
  ]);
}
function checkLayout(w, h) {
  const key = layout(w, h),
    dp = density(w, h),
    boxes = {};
  for (let [k, p] of Object.entries(theme.widgets)) {
    const [x, y, a, b] = pixels(p[key] || p.box, w, h);
    boxes[k] = { x, y, r: x + a, b: y + b, w: a, h: b };
  }
  const { dock, map } = boxes;
  const side = theme.sideDock;
  if (side) {
    const [x, , width, height] = pixels(side[key] || side.box, w, h);
    const minimum = Math.max(86, side.buttonSize ?? 60);
    if (width < minimum * dp || height < 200 * dp)
      return "侧栏 Dock 至少需要 " + minimum + "×200 dp";
    if (w - x - width - Math.round((side.gap ?? 0) * dp) < 240 * dp)
      return "侧栏 Dock 右侧至少要为页面留出 240 dp";
  }
  for (let [k, [a, b]] of Object.entries({
    music: [210, 212],
    app: [200, 164],
    dock: theme.horizontalDock
      ? [240, Math.max(68, theme.widgets.dock.buttonSize ?? 60)]
      : [Math.max(86, theme.widgets.dock.buttonSize ?? 60), 200],
  }))
    if (boxes[k].w < a * dp || boxes[k].h < b * dp)
      return label(k) + " 至少需要 " + a + "×" + b + " dp";
  const hits = (a, b) => a.x < b.r && b.x < a.r && a.y < b.b && b.y < a.b;
  for (let k in boxes)
    if (!["map", "dock"].includes(k) && hits(boxes[k], dock))
      return label(k) + " 与 Dock 重叠";
  // Match DesktopLayout.usableMap in both alternate pane states.
  for (let state of panes) {
    const blocks = Object.keys(boxes)
      .filter((k) => k !== "map" && (!panes.includes(k) || k === state))
      .map((k) => boxes[k])
      .filter((b) => hits(map, b));
    const side = Math.ceil(44 * dp),
      x = map.x + Math.floor((map.w - side) / 2),
      y = map.y + Math.floor((map.h - side) / 2);
    const tops = [map.y, ...blocks.filter((b) => b.b <= y).map((b) => b.b)];
    const bottoms = [
      map.b,
      ...blocks.filter((b) => b.y >= y + side).map((b) => b.y),
    ];
    if (
      !tops.some((top) =>
        bottoms.some((bottom) => {
          if (bottom - top < 155 * dp) return false;
          let l = map.x,
            r = map.r;
          for (let b of blocks) {
            if (b.y >= bottom || b.b <= top) continue;
            if (b.r <= x) l = Math.max(l, b.r);
            else if (b.x >= x + side) r = Math.min(r, b.x);
            else return false;
          }
          return r - l >= 270 * dp;
        }),
      )
    )
      return label(state) + "模式下地图中心受挡或净空不足 270×155 dp";
  }
}
function density(w = canvas.width, h = canvas.height) {
  return layout(w, h) === "portraitBox"
    ? clamp(Math.min(w / 540, h / 960), 0.75, 3)
    : clamp(Math.min(w / 1280, h / 480), 0.75, 2);
}
function currentIssue() {
  return checkLayout(canvas.width, canvas.height);
}
function referenceWarnings() {
  const sizes = [[1280, 480]];
  if (theme.widgets.map.portraitBox) sizes.push([540, 960]);
  return sizes.flatMap(([w, h]) => {
    if (w === canvas.width && h === canvas.height) return [];
    const problem = checkLayout(w, h);
    return problem ? [w + "×" + h + " · " + problem] : [];
  });
}
function draw() {
  const w = canvas.width,
    h = canvas.height,
    stage = $("stage"),
    scale = Math.max(
      0.01,
      Math.min((stage.clientWidth - 48) / w, (stage.clientHeight - 48) / h),
    );
  Object.assign($("frame").style, {
    width: w * scale + "px",
    height: h * scale + "px",
  });
  $("scale").textContent = layoutName() + " · " + Math.round(scale * 100) + "%";
  paint(
    canvas,
    theme,
    visible(),
    dark,
    ((dark && images.night) || images.day)?.bitmap,
    density(),
    false,
    selected === "music" && previewLyrics,
  );
  const [x, y, a, b] = coords(selected);
  Object.assign($("selection").style, {
    left: x / 10 + "%",
    top: y / 10 + "%",
    width: a / 10 + "%",
    height: b / 10 + "%",
    display: tab === "panel" ? "block" : "none",
  });
  const issue = currentIssue();
  $("status").textContent = issue
    ? "⚠ " + issue
    : "✓ 布局检查通过　·　模拟数据";
  $("status").className = issue ? "warn" : "";
  updateTitle();
  $("undo").disabled = !undo.length;
  $("redo").disabled = !redo.length;
}
function resize(w, h) {
  canvas.width = clamp(Math.round(w), 240, 4096);
  canvas.height = clamp(Math.round(h), 240, 4096);
  $("width").value = canvas.width;
  $("height").value = canvas.height;
  $("size").value = canvas.width + "×" + canvas.height;
  if ($("size").selectedIndex < 0) $("size").value = "";
  refresh();
  draftChanged();
}
$("size").onchange = () => {
  if ($("size").value) resize(...$("size").value.split("×"));
};
$("width").onchange = $("height").onchange = () =>
  resize(+$("width").value, +$("height").value);
$("swap").onclick = () => resize(canvas.height, canvas.width);
$("night").onclick = () => {
  dark = true;
  refresh();
};
$("day").onclick = () => {
  dark = false;
  refresh();
};
for (let id of ["panel", "global", "wall"])
  $(id).onclick = () => {
    tab = id;
    $("right").scrollTop = 0;
    refresh();
  };
function select(k) {
  selected = k;
  if (panes.includes(k)) pane = k;
  tab = "panel";
  $("right").scrollTop = 0;
  refresh();
}
function boundedBox(b) {
  const w = clamp(Math.round(b[2]), 1, 1000),
    h = clamp(Math.round(b[3]), 1, 1000);
  return [
    clamp(Math.round(b[0]), 0, 1000 - w),
    clamp(Math.round(b[1]), 0, 1000 - h),
    w,
    h,
  ];
}
function setBox(b) {
  panel(selected)[layout()] = boundedBox(b);
}
const frame = $("frame");
frame.onpointerdown = (e) => {
  if (e.button !== 0 || drag) return;
  const rect = frame.getBoundingClientRect(),
    x = ((e.clientX - rect.left) * canvas.width) / rect.width,
    y = ((e.clientY - rect.top) * canvas.height) / rect.height;
  const resize = e.target === $("selection");
  const hit = visible()
    .reverse()
    .find(([, , [a, b, w, h]]) => x >= a && x < a + w && y >= b && y < b + h);
  if (!resize && !hit) return;
  if (!resize) select(hit[0]);
  drag = {
    x: e.clientX,
    y: e.clientY,
    box: coords(selected),
    rect,
    resize,
    id: e.pointerId,
  };
  frame.setPointerCapture(e.pointerId);
};
frame.onpointermove = (e) => {
  if (!drag || drag.id !== e.pointerId) return;
  let dx = Math.round(((e.clientX - drag.x) * 1000) / drag.rect.width),
    dy = Math.round(((e.clientY - drag.y) * 1000) / drag.rect.height);
  if (!drag.changed) {
    if (!dx && !dy) return;
    remember();
    drag.changed = true;
  }
  let [x, y, w, h] = drag.box;
  setBox(
    drag.resize
      ? [x, y, Math.min(1000 - x, w + dx), Math.min(1000 - y, h + dy)]
      : [x + dx, y + dy, w, h],
  );
  draw();
  coords(selected).forEach((v, i) => ($("box" + i).value = v));
};
frame.onlostpointercapture = () => {
  if (drag?.changed) draftChanged();
  drag = null;
  refresh();
};
document.onkeydown = (e) => {
  if (
    dialog.open ||
    drag ||
    ["INPUT", "TEXTAREA", "SELECT"].includes(e.target.tagName)
  )
    return;
  if (e.ctrlKey && ["z", "y"].includes(e.key)) {
    e.preventDefault();
    $(e.key === "z" ? "undo" : "redo").click();
  }
  const delta = {
    ArrowLeft: [-1, 0],
    ArrowRight: [1, 0],
    ArrowUp: [0, -1],
    ArrowDown: [0, 1],
  }[e.key];
  if (delta && tab === "panel") {
    e.preventDefault();
    remember();
    setBox(
      coords(selected).map(
        (v, i) => v + (delta[i] || 0) * (e.shiftKey ? 10 : 1),
      ),
    );
    refresh();
  }
};
function layers() {
  let root = $("layers");
  root.replaceChildren();
  node(root, "h3", "画布组件");
  function item(k, add) {
    let button = btn(
      root,
      "",
      () => {
        if (add) {
          remember();
          if (k === "sideDock") {
            const side = clone(theme.widgets.dock);
            delete side.font;
            for (const key of ["statusWidth", "dividerSpacing", "dividerHeight", "horizontalPadding"])
              delete side[key];
            side.gap = 8;
            side.buttonSize = 60;
            side.box = [8, 20, 72, 960];
            if (theme.widgets.map.portraitBox)
              side.portraitBox = [12, 12, 170, 976];
            const box = side[layout()];
            const rail = Math.ceil(88 * density());
            box[2] = Math.max(box[2], Math.ceil((rail * 1000) / canvas.width));
            theme.sideDock = side;
          } else theme.widgets[k] = { box: [340, 70, 180, 180] };
        }
        select(k);
      },
      !add && k === selected && tab === "panel" ? "active" : "",
    );
    let svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
    svg.setAttribute("viewBox", "0 0 24 24");
    let path = document.createElementNS(svg.namespaceURI, "path");
    path.setAttribute("d", icons[k] || icons.album);
    svg.append(path);
    button.append(svg, label(k));
    node(
      button,
      "small",
      add ? "＋" : panes.includes(k) && k !== pane ? "备用" : "",
    );
  }
  keys().forEach((k) => item(k, false));
  node(root, "h3", "添加组件");
  Object.keys(names)
    .filter((k) => !panel(k))
    .forEach((k) => item(k, true));
  if ((theme.illustrations?.length || 0) < 4)
    btn(root, "＋　矢量图", () => {
      remember();
      let list = (theme.illustrations ??= []);
      list.push({
        viewBox: [100, 100],
        panel: { box: [710, 30, 90, 140], finish: "clear", border: 0 },
        layers: [
          {
            path: "M 50 0 L 100 100 L 50 74 L 0 100 Z",
            day: "#167DA0",
            night: "#90EBFF",
          },
        ],
      });
      select("@" + (list.length - 1));
    });
}
function refresh() {
  for (const k of ["panel", "global", "wall"])
    $(k).classList.toggle("active", tab === k);
  $("night").classList.toggle("active", dark);
  $("day").classList.toggle("active", !dark);
  layers();
  inspect();
  draw();
}

// Inspector controls bind to the current undo snapshot.
const root = $("inspector");
function heading(s) {
  node(root, "hr");
  node(root, "h3", s);
}
function action(parent, title, fn) {
  return btn(parent, title, () => {
    remember();
    fn();
    refresh();
  });
}
function field(parent, title, obj, key, fallback, min, max, step = 1) {
  const type =
    min != null
      ? "number"
      : String(fallback).startsWith("#")
        ? "color"
        : "text";
  let label = node(parent, "label", title),
    e = node(label, "input");
  e.type = type;
  if (type === "number") {
    e.min = min;
    e.max = max;
    e.step = step;
  }
  const v = obj[key] ?? fallback;
  e.value = type === "color" ? v.slice(0, 7) : v;
  e.onchange = () => {
    remember();
    if (type === "number") {
      obj[key] = clamp(Math.round(Number(e.value) / step) * step, min, max);
      e.value = obj[key];
    } else obj[key] = e.value + (type === "color" ? v.slice(7) : "");
    draw();
  };
  return e;
}
function choice(parent, title, choices, value, fn) {
  let e = node(node(parent, "label", title), "select");
  for (let [key, name] of Object.entries(choices)) e.add(new Option(name, key));
  e.value = value;
  e.onchange = () => {
    remember();
    fn(e.value);
    refresh();
  };
  return e;
}
function toggle(title, obj, k, fallback = false) {
  choice(
    root,
    title,
    { true: "开启", false: "关闭" },
    obj[k] ?? fallback,
    (v) => (obj[k] = v === "true"),
  );
}
function advanced(title, data, apply) {
  btn(root, title, () => {
    const body = modal(title),
      e = node(body, "textarea");
    e.rows = 15;
    e.value = JSON.stringify(data, null, 2);
    const error = node(body, "p");
    error.id = "error";
    btn(
      body,
      "校验并应用",
      async () => {
        const old = snapshot();
        try {
          const value = JSON.parse(e.value);
          apply(value);
          await send("/import", JSON.stringify(output()));
          undo.push(old);
          redo.length = 0;
          draftChanged();
          dialog.close();
          refresh();
        } catch (err) {
          theme = old.theme;
          inspect();
          error.textContent = err.message;
        }
      },
      "primary",
    );
  });
}
function palette(f, night = false) {
  const plural = night ? "nightColors" : "colors",
    single = night ? "nightColor" : "color";
  return f[plural] || [f[single]];
}
function gradient(f, dual) {
  const day = palette(f),
    night = f.nightColors || f.nightColor ? palette(f, true) : [...day];
  function update(type, count) {
    delete f.color;
    delete f.nightColor;
    f.type = type;
    f.colors = Array.from({ length: count }, (_, i) => day[i] || "#72cfde");
    if (dual || f.nightColors || night[0] !== day[0])
      f.nightColors = f.colors.map((_, i) => night[i] || "#172441");
  }
  const type = f.type || (day.length === 1 ? "solid" : "linear");
  choice(
    root,
    "填充",
    { solid: "纯色", linear: "线性渐变", radial: "径向渐变" },
    type,
    (v) => update(v, v === "solid" ? 1 : Math.max(2, day.length)),
  );
  if (type !== "solid")
    choice(
      root,
      "色标数量",
      { 2: 2, 3: 3, 4: 4, 5: 5, 6: 6 },
      day.length,
      (v) => update(type, +v),
    );
  for (let i = 0; i < day.length; i++) {
    const r = row(root);
    field(
      r,
      (dual ? "日间 " : "色标 ") + (i + 1),
      f.colors || f,
      f.colors ? i : "color",
      "#ffffff",
    );
    if (dual) {
      if (!f.nightColors && !f.nightColor) {
        let e = field(r, "夜间 " + (i + 1), night, i, "#18263a");
        e.onchange = () => {
          remember();
          night[i] = e.value;
          f.nightColors = night;
          refresh();
        };
      } else
        field(
          r,
          "夜间 " + (i + 1),
          f.nightColors || f,
          f.nightColors ? i : "nightColor",
          "#18263a",
        );
    }
  }
  const r = row(root);
  field(r, "不透明度 %", f, "opacity", 100, 0, 100);
  if (type === "linear") field(r, "角度 °", f, "angle", 0, 0, 360);
  if (type === "radial") {
    field(r, "半径 %", f, "radius", 80, 1, 200);
    let xy = row(root);
    for (let axis of ["X", "Y"])
      field(xy, "中心 " + axis, f, "center" + axis, 50, 0, 100);
  }
}
function materialUsers(name) {
  return [...keys(), ...(theme.page ? ["page"] : [])].filter((k) => panel(k).material === name);
}
function materialTitle(name) {
  return Object.hasOwn(aliases, name) ? aliases[name] + " · " + name : name;
}
function useMaterial(p, key) {
  for (const prop of ["finish", "day", "night", "border", "opacity"])
    delete p[prop];
  p.material = key;
}
function nameMaterial(p, oldName) {
  const creating = !oldName;
  const body = modal(creating ? "新建独立材质" : "重命名材质");
  let n = 1;
  while (Object.hasOwn(theme.materials || {}, "custom" + n)) n++;
  const id = node(node(body, "label", "材质 ID · 随主题导出"), "input");
  id.value = oldName || "custom" + n;
  id.maxLength = 40;
  const alias = node(
    node(body, "label", "显示名称 · 可选，仅保存在本机草稿"),
    "input",
  );
  alias.placeholder = "例如：海蓝玻璃";
  alias.maxLength = 40;
  alias.value =
    oldName && Object.hasOwn(aliases, oldName) ? aliases[oldName] : "";
  const error = node(body, "p");
  error.id = "error";
  btn(
    body,
    creating ? "创建并使用" : "保存名称",
    () => {
      const name = id.value.trim();
      if (!/^[A-Za-z][A-Za-z0-9_-]{0,39}$/.test(name)) {
        error.textContent =
          "请以英文字母开头，仅使用英文字母、数字、下划线和短横线。";
        return;
      }
      if (name !== oldName && Object.hasOwn(theme.materials || {}, name)) {
        error.textContent = "此材质 ID 已存在";
        return;
      }
      remember();
      const list = (theme.materials ??= {});
      if (creating) {
        list[name] = p.material
          ? clone(list[p.material])
          : {
              background: {
                color: p.day || "#f4f8ff",
                nightColor: p.night || "#101926",
                opacity:
                  p.finish === "solid"
                    ? 100
                    : p.finish === "clear"
                      ? 0
                      : (p.opacity ?? 86),
              },
              border: { color: "#ffffff88", width: p.border ?? 1 },
            };
        useMaterial(p, name);
      } else if (name !== oldName) {
        list[name] = list[oldName];
        for (const k of materialUsers(oldName)) panel(k).material = name;
        delete list[oldName];
        delete aliases[oldName];
      }
      if (alias.value.trim()) aliases[name] = alias.value.trim();
      else delete aliases[name];
      dialog.close();
      refresh();
      if (!creating) manageMaterials();
    },
    "primary",
  );
  id.select();
}
function removeMaterials(names) {
  remember();
  for (const name of names) {
    for (const key of materialUsers(name)) delete panel(key).material;
    delete theme.materials[name];
    delete aliases[name];
  }
  if (!Object.keys(theme.materials).length) delete theme.materials;
  refresh();
  manageMaterials();
}
function manageMaterials() {
  const body = modal("材质管理");
  const list = Object.keys(theme.materials || {});
  const unused = list.filter((name) => !materialUsers(name).length);
  node(
    body,
    "p",
    "已引用 " +
      (list.length - unused.length) +
      " / 16 · 未使用的材质保留在草稿中，导出时自动排除。",
  );
  btn(body, "清理未使用材质（" + unused.length + "）", () =>
    removeMaterials(unused),
  ).disabled = !unused.length;
  if (!list.length)
    node(body, "p", "选择组件，在「组件材质」中选择「新建独立材质」。");
  for (const name of list) {
    const item = node(body, "div", null, "material-item");
    const users = materialUsers(name);
    node(item, "b", materialTitle(name));
    node(
      item,
      "p",
      users.length ? "引用组件 · " + users.map(label).join("、") : "未使用",
    );
    btn(item, "查看参数", () => {
      const view = modal(materialTitle(name));
      const code = node(view, "textarea");
      code.rows = 15;
      code.readOnly = true;
      code.value = JSON.stringify(theme.materials[name], null, 2);
      btn(view, "返回材质列表", manageMaterials);
    });
    btn(item, "重命名", () => nameMaterial(null, name));
    btn(item, "删除", () => {
      const confirm = modal("删除材质");
      node(
        confirm,
        "p",
        "确定删除「" +
          materialTitle(name) +
          "」？" +
          (users.length
            ? users.map(label).join("、") + " 将改用默认玻璃材质。"
            : ""),
      );
      btn(confirm, "取消", manageMaterials);
      btn(confirm, "确认删除", () => removeMaterials([name]));
    });
  }
}
$("materials").onclick = manageMaterials;
function material(p) {
  const options = {
    glass: "液态玻璃",
    matte: "雾面",
    solid: "不透明",
    clear: "透明",
  };
  for (let name of Object.keys(theme.materials || {}))
    options[":" + name] = "共享 · " + materialTitle(name);
  options.new = "＋ 新建独立材质";
  const picker = choice(
    root,
    "组件材质",
    options,
    p.material ? ":" + p.material : p.finish || "glass",
    (v) => {
      if (v.startsWith(":")) {
        useMaterial(p, v.slice(1));
      } else {
        delete p.material;
        p.finish = v;
      }
    },
  );
  const change = picker.onchange;
  picker.onchange = () => {
    if (picker.value !== "new") return change();
    picker.value = p.material ? ":" + p.material : p.finish || "glass";
    nameMaterial(p);
  };
  let m = theme.materials?.[p.material];
  let r = row(root);
  field(
    r,
    "圆角 dp",
    p,
    "radius",
    m ? (m.radius ?? 20) : selected === "map" ? 0 : 20,
    0,
    48,
  );
  if (!m) {
    field(r, "描边 dp", p, "border", 1, 0, 4);
    if (!["solid", "clear"].includes(p.finish))
      field(root, "不透明度 %", p, "opacity", 86, 0, 100);
    if (p.finish !== "clear") {
      let colors = row(root);
      field(colors, "日间底色", p, "day", "#f4f8ff");
      field(colors, "夜间底色", p, "night", "#101926");
    }
  } else {
    node(
      root,
      "p",
      "编辑将同步到所有引用 " + p.material + " 的组件。可新建独立材质后调整。",
    );
    gradient(m.background, true);
    let a = row(root);
    field(a, "壁纸磨砂强度", m, "blur", 0, 0, 32);
    field(a, "阴影 dp", m, "shadow", 0, 0, 16);
    let b = row(root);
    field(b, "折射", m, "refraction", 0, 0, 1, 0.01);
    field(b, "动效速度", m, "speed", 1, 1, 4);
    choice(
      root,
      "纹理",
      { none: "无", grain: "细颗粒", brushed: "拉丝" },
      m.texture || "none",
      (v) => (m.texture = v),
    );
    choice(
      root,
      "动效 · 首页最多三个组件",
      { none: "无", pulse: "呼吸", sweep: "扫光" },
      m.motion || "none",
      (v) => {
        if (v === "none") delete m.motion;
        else m.motion = v;
      },
    );
    if (m.motion === "sweep") {
      node(root, "p", "扫光沿面板长边移动。横向从左到右，竖向从上到下。");
      const sweep = row(root);
      field(sweep, "光带宽度 %", m, "sweepWidth", 38, 5, 100);
      field(sweep, "光带强度", m, "sweepIntensity", 0.13, 0, 1, 0.01);
    }
    heading("材质细节");
    for (const [key, title, defaults] of [
      ["border", "边框", { color: "#ffffff88", width: 1 }],
      ["highlight", "高光", { angle: 90, intensity: 0.25 }],
      ["innerGlow", "内发光", { color: "#ffffff88", radius: 8 }],
    ]) {
      const detail = m[key];
      choice(
        root,
        title,
        { on: "开启", off: "关闭" },
        detail ? "on" : "off",
        (v) => {
          if (v === "off") delete m[key];
          else m[key] = defaults;
        },
      );
      if (!detail) continue;
      if (key === "border") {
        field(root, "宽度 dp", detail, "width", 1, 0, 4, 0.1);
        gradient(detail, true);
      } else if (key === "highlight") {
        const r = row(root);
        field(r, "高光角度", detail, "angle", 90, 0, 360);
        field(r, "强度", detail, "intensity", 0.25, 0, 1, 0.01);
      } else {
        const r = row(root);
        field(r, "颜色", detail, "color", "#ffffff");
        field(r, "发光半径", detail, "radius", 8, 1, 24);
      }
    }
    node(root, "p", "静态预览。折射、磨砂和动效以车机为准。");
    advanced("编辑完整材质 JSON", m, (v) => (theme.materials[p.material] = v));
  }
}
function updateTitle() {
  $("title").textContent = (theme.name || "未命名") + " · v" + theme.version;
}
$("metadata").onclick = () => {
  $("global").click();
  root.querySelector('[name="name"]').select();
};

function metadataFields(parent) {
  const group = node(parent, "div", null, "metadata");
  const fields = [];
  function input(container, key, title, limit) {
    const label = node(container, "label", title);
    const count = limit ? node(label, "small") : null;
    const e = node(label, key === "description" ? "textarea" : "input");
    e.name = key;
    e.setAttribute("aria-label", title);
    if (limit) e.maxLength = limit;
    if (key === "version") {
      e.type = "number";
      e.min = 1;
      e.max = 999999;
    }
    e.value = theme[key];
    const warning = node(label, "span", "", "warning");
    function validate() {
      const v = e.value;
      if (count) count.textContent = v.length + " / " + limit;
      let reason = "";
      if (!v.trim()) reason = "请填写" + title;
      else if (key === "version") {
        if (!Number.isInteger(e.valueAsNumber) || !e.validity.valid)
          reason = "请输入 1 至 999999 的整数";
      } else if (key === "id") {
        if (!/^[a-z][a-z0-9_-]{0,39}$/.test(v))
          reason = "以小写字母开头，仅限小写字母、数字、短横线和下划线";
        else if (templates.some((t) => t.id === v))
          reason = "商店已使用此 ID，请生成新 ID";
      } else if (/[\x00-\x1f\x7f-\x9f\u2028-\u202e\u2066-\u2069]/.test(v))
        reason = "请使用单行纯文本";
      warning.textContent = reason;
      e.classList.toggle("invalid", !!reason);
      e.setAttribute("aria-invalid", String(!!reason));
      return !reason;
    }
    let editing = false;
    e.onblur = () => {
      editing = false;
    };
    e.oninput = () => {
      if (!editing) remember();
      editing = true;
      if (key === "description" && e.value.includes("\n"))
        e.value = e.value.replace(/\n+/g, " ");
      theme[key] =
        key === "version" && e.value !== "" ? Number(e.value) : e.value;
      validate();
      updateTitle();
      draftChanged();
      $("undo").disabled = false;
      $("redo").disabled = true;
    };
    validate();
    fields.push({ e, validate });
    return e;
  }
  input(group, "name", "主题名称", 32);
  const byline = row(group);
  input(byline, "author", "作者", 48);
  input(byline, "version", "版本");
  input(group, "description", "简介", 180);
  const identity = row(group);
  const id = input(identity, "id", "主题 ID", 40);
  btn(identity, "生成新 ID", () => {
    id.value = newId();
    id.dispatchEvent(new Event("input", { bubbles: true }));
    id.focus();
  });
  return () => {
    const invalid = fields.find((f) => !f.validate());
    if (invalid) invalid.e.focus();
    return !invalid;
  };
}
function inspect() {
  root.replaceChildren();
  if (tab === "global") {
    node(root, "h2", "主题信息");
    metadataFields(root);
    heading("主题外观");
    choice(
      root,
      "基础风格",
      { minimal: "简约", crystal: "水晶", liquid: "液态玻璃" },
      theme.style,
      (v) => (theme.style = v),
    );
    let a = row(root);
    field(a, "日间强调色", theme, "dayAccent", "#106c83");
    field(a, "夜间强调色", theme, "nightAccent", "#8af1e0");
    toggle("横向 Dock", theme, "horizontalDock");
    toggle("独立专辑封面", theme, "insetCover", theme.style === "minimal");
    heading("竖屏适配");
    const portrait = theme.widgets.map.portraitBox;
    node(
      root,
      "p",
      portrait
        ? "高度大于宽度时单独编辑竖屏布局。"
        : "当前横竖屏共用布局。创建竖屏布局将自动排版，并保留横屏位置。",
    );
    action(root, portrait ? "移除竖屏布局" : "创建竖屏布局", () => {
      if (portrait) {
        for (let k of keys()) delete panel(k).portraitBox;
      } else {
        preparePortrait(theme);
        if (canvas.height <= canvas.width) resize(540, 960);
      }
    });
    return;
  }
  if (tab === "wall") {
    node(root, "h2", "主题壁纸");
    node(
      root,
      "p",
      "照片仅在本机处理，导出时转为最长边 2048 px 的 JPEG。个人壁纸在车机上优先显示。",
    );
    for (let k of ["day", "night"]) {
      let name = k === "day" ? "日间 / 共用" : "夜间";
      btn(root, (images[k] ? "更换" : "选择") + name + "图片", () =>
        pickImage(k),
      );
      if (images[k])
        action(root, "移除", () => {
          delete images[k];
          if (!images.day && images.night) {
            images.day = images.night;
            delete images.night;
          }
        });
    }
    if (images.day) {
      node(root, "p", "带图导出将替换渐变壁纸，仅支持主题包。");
      return;
    }
    heading("颜色壁纸");
    if (!theme.wallpaper)
      action(
        root,
        "添加昼夜壁纸",
        () =>
          (theme.wallpaper = clone(
            templates.find((t) => t.id === "lagoon").wallpaper,
          )),
      );
    else {
      let wall = theme.wallpaper;
      action(root, "恢复系统壁纸", () => delete theme.wallpaper);
      if (dark && !wall.night)
        action(root, "单独设置夜间", () => (wall.night = clone(wall.day)));
      node(root, "h3", dark && wall.night ? "夜间" : "日间 / 共用");
      gradient((dark && wall.night) || wall.day, false);
      advanced("编辑壁纸 JSON", wall, (v) => (theme.wallpaper = v));
    }
    return;
  }
  let k = selected,
    p = panel(k),
    art = artAt(k);
  node(root, "h2", label(k));
  let b = coords(k);
  node(root, "p", layoutName() + "位置 · 安全区千分比");
  for (let i = 0; i < 4; i += 2) {
    let r = row(root);
    for (let j = i; j < i + 2; j++) {
      let e = field(
        r,
        ["X 左", "Y 上", "W 宽", "H 高"][j],
        b,
        j,
        0,
        j < 2 ? 0 : 1,
        1000,
      );
      e.id = "box" + j;
      e.onchange = () => {
        remember();
        let copy = [...coords(k)];
        copy[j] = Number(e.value);
        setBox(copy);
        draw();
        coords(k).forEach((v, i) => ($("box" + i).value = v));
      };
    }
  }
  node(root, "p", "拖动移动，右下角缩放。方向键微调，Shift 加速。");
  if (!required.includes(k))
    action(root, "移除组件", () => {
      if (art) {
        theme.illustrations.splice(+k.slice(1), 1);
        if (!theme.illustrations.length) delete theme.illustrations;
      } else if (k === "sideDock") {
        delete theme.sideDock;
        delete theme.page;
      }
      else delete theme.widgets[k];
      selected = pane;
    });
  if (art)
    advanced(
      "编辑图层与路径",
      art,
      (v) => (theme.illustrations[+k.slice(1)] = v),
    );
  if (k === "weather") {
    choice(
      root,
      "预报天数",
      { 1: "今天", 3: "三天", 7: "七天" },
      p.days || 1,
      (v) => (p.days = +v),
    );
    toggle("天气图标", p, "icons");
  }
  if (["clock", "lyrics", "weather"].includes(k))
    field(root, "字号 %", p, "font", 100, 70, 150);
  if (["speed", "compass"].includes(k))
    choice(
      root,
      "表盘",
      { standard: "标准", gt: "GT" },
      p.dial || "standard",
      (v) => (p.dial = v),
    );
  if (k === "dock") toggle("横向排列", theme, "horizontalDock");
  if (k === "dock" || k === "sideDock") {
    const horizontal = k === "dock" && theme.horizontalDock;
    const sizes = row(root);
    field(sizes, "按钮尺寸 (dp)", p, "buttonSize", 60, 48, 88);
    if (p.alignment !== "evenly")
      field(sizes, "间距 (dp)", p, "iconSpacing", horizontal ? 10 : 0, 0, 36);
    if (horizontal) {
      field(root, "状态区最小宽度 (dp，0 自动)", p, "statusWidth", 0, 0, 320);
      const dividers = row(root);
      field(dividers, "分隔线边距 (dp)", p, "dividerSpacing", 8, 0, 24);
      field(dividers, "线高 (dp)", p, "dividerHeight", 30, 0, 64);
      field(root, "左右内边距 (dp)", p, "horizontalPadding", 12, 0, 24);
    }
    toggle("图标玻璃外框", p, "iconFrame", true);
    field(root, "图标圆角 (dp)", p, "iconRadius", 13, 0, 36);
    choice(
      root,
      "图标填充",
      { crop: "裁剪铺满", fit: "完整显示" },
      p.iconFit ?? "crop",
      (v) => (p.iconFit = v),
    );
  }
  if (k === "sideDock") {
    node(
      root,
      "p",
      "设置、全部应用和关于可单独留白。全屏投影始终保留原有尺寸。",
    );
    field(root, "与页面间隙 (dp)", p, "gap", 0, 0, 96);
    choice(
      root,
      "纵向排列",
      { start: "靠上", center: "居中", end: "靠下", evenly: "均匀分布" },
      p.alignment ?? "start",
      (v) => (p.alignment = v),
    );
    node(root, "p", "下边距由 Y 和高度决定。均匀分布时自动分配图标间距。");
    choice(root, "二级页面", { off: "默认", follow: "与侧栏等高", custom: "自定义留白" },
      !theme.page ? "off" : theme.page.followSideDock === false ? "custom" : "follow",
      (v) => {
        if (v === "off") delete theme.page;
        else (theme.page ??= {}).followSideDock = v === "follow";
      });
    if (theme.page) {
      if (theme.page.followSideDock === false) {
        const margins = row(root);
        field(margins, "上边距 (‰)", theme.page, "marginTop", 0, 0, 150);
        field(margins, "下边距 (‰)", theme.page, "marginBottom", 0, 0, 150);
      }
      field(root, "右边距 (‰)", theme.page, "marginRight", 0, 0, 150);
      const choices = { "": "沿用侧栏" };
      for (const key of Object.keys(theme.materials || {})) choices[key] = materialTitle(key);
      choice(root, "页面材质", choices, theme.page.material ?? "", (v) => {
        if (v) theme.page.material = v;
        else delete theme.page.material;
      });
      node(root, "p", "页面使用静态材质。留白后空间不足时回退到原尺寸。");
    }
    btn(root, "返回首页布局", () => select("dock"));
  }
  if (panes.includes(k)) {
    if (k === "music") {
      toggle("独立专辑封面", theme, "insetCover", theme.style === "minimal");
      choice(root, "文字对齐", { auto: "跟随图文", start: "左对齐", center: "文字区居中" },
        p.textAlign ?? "auto", (v) => (p.textAlign = v));
      choice(root, "两行内容", { title_artist: "歌名 / 歌手", title_lyrics: "歌曲 / 歌词", lyrics_title: "歌词 / 歌曲" },
        p.trackLayout ?? "title_artist", (v) => (p.trackLayout = v));
      toggle("逐句歌词顶部显示歌曲", p, "lyricsHeader");
      btn(root, previewLyrics ? "预览常规音乐卡" : "预览逐句歌词", () => {
        previewLyrics = !previewLyrics;
        refresh();
      });
    }
    if (k === "music" && (theme.insetCover ?? theme.style === "minimal")) {
      choice(root, "封面位置", { auto: "自动", left: "固定靠左" },
        p.coverPosition ?? "auto", (v) => (p.coverPosition = v));
      field(root, "封面尺寸 (dp，0 自适应)", p, "coverSize", 0, 0, 160);
      choice(
        root,
        "图文水平对齐",
        { start: "靠左", center: "居中" },
        p.contentAlign ?? "start",
        (v) => (p.contentAlign = v),
      );
      choice(
        root,
        "紧凑卡片纵向对齐",
        { top: "靠上", center: "居中", bottom: "靠下" },
        p.contentVertical ?? "center",
        (v) => (p.contentVertical = v),
      );
    }
    choice(
      root,
      "收起按钮",
      { auto: "自动", true: "显示", false: "隐藏" },
      p.collapseHandle?.visible ?? (p.collapseHandle ? true : "auto"),
      (v) => {
        if (v === "auto") delete p.collapseHandle;
        else p.collapseHandle = { ...p.collapseHandle, visible: v === "true" };
      },
    );
    const handle = p.collapseHandle;
    if (handle && handle.visible !== false) {
      for (const [key, title, x] of [
        ["box", "展开按钮", 624],
        ["collapsedBox", "恢复按钮", 950],
      ]) {
        if (!handle[key]) {
          action(root, "定位" + title, () => (handle[key] = [x, 350, 40, 160]));
          continue;
        }
        node(root, "p", title + " · 安全区千分比");
        const inputs = [];
        for (let i = 0; i < 4; i++) {
          if (i % 2 === 0) row(root);
          const e = field(
            root.lastChild,
            ["X 左", "Y 上", "W 宽", "H 高"][i],
            handle[key],
            i,
            0,
            i < 2 ? 0 : 1,
            1000,
          );
          inputs.push(e);
          e.onchange = () => {
            remember();
            handle[key][i] = Number(e.value);
            handle[key] = boundedBox(handle[key]);
            inputs.forEach((input, j) => (input.value = handle[key][j]));
            draw();
          };
        }
        action(root, "重置" + title, () => delete handle[key]);
      }
    }
  }
  heading("外观");
  if (k === "map" || k === "app")
    node(root, "p", "实时投屏仅显示圆角和描边，背景、纹理和动效不会覆盖画面。");
  if (k === "music" && !(theme.insetCover ?? theme.style === "minimal"))
    node(
      root,
      "p",
      "全幅封面会遮住材质背景。开启独立专辑封面后可看到面板动效。",
    );
  material(p);
}
function output() {
  let result = clone(theme);
  if (result.materials) {
    const used = new Set(keys().map((k) => panel(k).material));
    if (result.page?.material) used.add(result.page.material);
    for (let k in result.materials)
      if (!used.has(k)) delete result.materials[k];
    if (!Object.keys(result.materials).length) delete result.materials;
  }
  result.api = THEME_API;

  return result;
}
async function send(url, body) {
  const res = await fetch(url, { method: "POST", body });
  const data = await res.json();
  if (!res.ok) throw Error(data);
  return data;
}
function bytes(base64) {
  return Uint8Array.from(atob(base64), (c) => c.charCodeAt(0));
}
async function picture(file) {
  if (file.size > 16 * 1024 * 1024) throw Error("图片不能超过 16 MiB");
  const source = await createImageBitmap(file);
  try {
    if (
      Math.max(source.width, source.height) > 8192 ||
      source.width * source.height > 32000000
    )
      throw Error("图片超过 8192 像素或 3200 万像素");
    const scale = Math.min(1, 2048 / Math.max(source.width, source.height)),
      c = document.createElement("canvas");
    c.width = Math.max(1, Math.round(source.width * scale));
    c.height = Math.max(1, Math.round(source.height * scale));
    c.getContext("2d").drawImage(source, 0, 0, c.width, c.height);
    const data = c.toDataURL("image/jpeg", 0.9).split(",")[1];
    return { data, bitmap: await createImageBitmap(new Blob([bytes(data)])) };
  } finally {
    source.close();
  }
}
function pickImage(k) {
  if (k === "night" && !images.day) return message("请先选择日间 / 共用图片");
  const input = document.createElement("input");
  input.type = "file";
  input.accept = "image/jpeg,image/png,image/webp";
  input.onchange = async () => {
    try {
      const pic = await picture(input.files[0]);
      remember();
      images[k] = pic;
      refresh();
    } catch (err) {
      message(err.message);
    }
  };
  input.click();
}
function newId() {
  return "studio_" + crypto.randomUUID().slice(0, 8);
}
function editableTheme(source) {
  const t = clone(source);
  if (!t.widgets) {
    const fallback = t.horizontalDock ? "aurora" : "coast";
    t.widgets = clone(templates.find((item) => item.id === fallback).widgets);
  }
  return t;
}

// Keep Dock orientation (shared by both layouts) and reserve its own strip.
function preparePortrait(t) {
  const { map, dock, music, app } = t.widgets;
  if (map.portraitBox) return;
  const horizontal = t.horizontalDock;
  const left = horizontal ? 16 : 198,
    width = 984 - left;
  dock.portraitBox = horizontal ? [16, 896, 968, 92] : [12, 12, 170, 976];
  if (t.sideDock) t.sideDock.portraitBox = [12, 12, 170, 976];
  const extras = Object.entries(t.widgets)
    .filter(([k]) => !required.includes(k))
    .map(([, p]) => p)
    .concat((t.illustrations || []).map((a) => a.panel))
    .sort((a, b) => a.box[0] - b.box[0]);
  // Distribute the upper band over at most four cards per row.
  const rows = Math.ceil(extras.length / 4);
  const top = 12 + rows * (rows > 1 ? 114 : 172);
  extras.forEach((p, i) => {
    const row = Math.floor(i / 4),
      col = i % 4,
      count = Math.min(4, extras.length - 4 * row);
    const step = (width + 12) / count,
      height = (top - 12) / rows;
    const x = Math.round(col * step);
    p.portraitBox = [
      left + x,
      12 + row * height,
      Math.round((col + 1) * step) - x - 12,
      height - 12,
    ];
  });
  const bottom = horizontal ? 884 : 988;
  const paneTop = bottom - (horizontal ? 250 : 290);
  map.portraitBox = [left, top, width, paneTop - top - 12];
  music.portraitBox = [left, paneTop, width, bottom - paneTop];
  app.portraitBox = [...music.portraitBox];
}

function newThemeDialog() {
  const body = modal("新建主题");
  dialog.style.width = "590px";
  const template = node(node(body, "label", "起始模板"), "select");
  template.id = "template";
  for (const t of templates) template.add(new Option(t.name, t.id));
  template.value = "lagoon";
  const cards = row(body);
  const currentPortrait = canvas.height > canvas.width;
  let portrait = currentPortrait;
  const sizes = ["1920×720", "1080×1920"];
  sizes[Number(currentPortrait)] = canvas.width + "×" + canvas.height;
  const choices = [false, true].map((vertical) => {
    const button = btn(cards, "", () => choose(vertical), "orientation");
    const sample = node(button, "canvas");
    node(button, "span", vertical ? "竖屏" : "横屏");
    return { button, sample };
  });
  const preset = node(node(body, "label", "屏幕尺寸 · 像素"), "select");
  const note = node(body, "p");
  const actions = row(body);
  btn(actions, "取消", () => dialog.close());
  const create = btn(
    actions,
    "创建主题",
    () => {
      const t = editableTheme(source());
      if (portrait) preparePortrait(t);
      dialog.close();
      loadTheme(t, {}, true, preset.value.split("×").map(Number));
    },
    "primary",
  );
  function source() {
    return templates.find((t) => t.id === template.value);
  }
  function choose(vertical) {
    portrait = vertical;
    choices.forEach(({ button }, i) => {
      const active = Boolean(i) === portrait;
      button.classList.toggle("active", active);
      button.setAttribute("aria-pressed", String(active));
    });
    preset.replaceChildren();
    for (const option of $("size").options) {
      if (!option.value) continue;
      const [w, h] = option.value.split("×").map(Number);
      if (h > w === portrait)
        preset.add(new Option(option.value, option.value));
    }
    const current = canvas.width + "×" + canvas.height;
    if (currentPortrait === portrait && !$("size").value)
      preset.add(new Option(current, current));
    preset.value = sizes[Number(portrait)];
    create.textContent = portrait ? "创建竖屏主题" : "创建横屏主题";
    preview();
  }
  function preview() {
    const t = editableTheme(source());
    preparePortrait(t);
    choices.forEach(({ sample }, i) => {
      const [w, h] = sizes[i].split("×").map(Number);
      const scale = Math.min(1, 1280 / Math.max(w, h));
      sample.width = Math.round(w * scale);
      sample.height = Math.round(h * scale);
      const density = Math.min(
        sample.width / (i ? 540 : 1280),
        sample.height / (i ? 960 : 480),
      );
      paint(sample, t, visible(t, sample, "music"), dark, null, density);
    });
    note.textContent =
      (!source().widgets ? "标准主题将转为可编辑分栏。" : "") +
      (portrait
        ? "保留横屏布局，竖屏位置可单独调整。"
        : "进入编辑器后可在「主题」中单独适配竖屏。") +
      "尺寸可在画布上方自定义。";
  }
  template.onchange = preview;
  preset.onchange = () => {
    sizes[Number(portrait)] = preset.value;
    preview();
  };
  choose(portrait);
}
// An installed legacy ID remains reserved on the phone until the user removes
// that installation. Export an independent copy without replacing its files.
function upgradeLegacyDraft(t) {
  if (t.api !== 1 && t.api !== 2) return false;
  t.api = THEME_API;
  t.id = newId();
  message(`旧格式已转为 API ${THEME_API} 副本，已生成新 ID。请核对预览后导出，原主题仍保留。`);
  return true;
}
function loadTheme(t, pics = {}, copy = true, size) {
  remember();
  theme = editableTheme(t);
  previewLyrics = false;
  aliases = {};
  images = pics;
  const upgraded = upgradeLegacyDraft(theme);
  if (copy && !upgraded) {
    theme.id = newId();
    theme.version = 1;
    theme.name =
      theme.name.slice(0, 27).replace(/[\ud800-\udbff]$/, "") + " · 副本";
    theme.author = "Studio";
  }
  if (!upgraded && !t.widgets) message("标准布局已转换为可编辑分栏布局");
  selected = pane = "music";
  tab = "panel";
  $("right").scrollTop = 0;
  resize(...(size ?? (t.widgets?.map.portraitBox ? [540, 960] : [1920, 720])));
}
$("open").onclick = () => {
  let body = modal("导入主题");
  node(
    body,
    "p",
    "打开 JSON、.hctheme 或粘贴分享链接。商店主题会自动生成副本。",
  );
  let input = node(body, "input");
  input.type = "file";
  input.accept = ".json,.hctheme";
  let area = node(body, "textarea");
  area.placeholder = "hypercar://theme/v1/… 或主题 JSON";
  let error = node(body, "p");
  error.id = "error";
  btn(
    body,
    "打开主题",
    async () => {
      try {
        let file = input.files[0];
        if (file?.size > 8519680) throw Error("文件过大");
        let data = await send("/import", file || area.value.trim()),
          pics = {};
        for (let [k, v] of Object.entries(data.images))
          pics[k] = await picture(new Blob([bytes(v)]));
        loadTheme(
          data.theme,
          pics,
          templates.some((t) => t.id === data.theme.id),
        );
        dialog.close();
      } catch (err) {
        error.textContent = "导入失败 · " + err.message;
      }
    },
    "primary",
  );
};
function download(blob, name) {
  const a = document.createElement("a");
  a.href = URL.createObjectURL(blob);
  a.download = name;
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 30000);
}
function previewCanvas(budget) {
  if (!budget.reasons.length) return canvas;
  const sample = document.createElement("canvas");
  sample.width = canvas.width;
  sample.height = canvas.height;
  paint(
    sample,
    theme,
    visible(),
    dark,
    ((dark && images.night) || images.day)?.bitmap,
    density(),
    true,
    selected === "music" && previewLyrics,
  );
  return sample;
}
function png(sample) {
  sample.toBlob((blob) =>
    download(blob, theme.id + (dark ? "-night" : "-day") + ".png"),
  );
}
$("preview").onclick = () => {
  let body = modal(theme.name + " · " + canvas.width + " × " + canvas.height);
  dialog.style.width = "92vw";
  const img = node(body, "img");
  const budget = themeBudget(theme, selected === "sideDock");
  let sample = previewCanvas(budget);
  img.src = sample.toDataURL();
  if (budget.reasons.length)
    node(
      body,
      "p",
      budget.reasons.join("、") + "。预览和 PNG 已按车机规则简化，原稿不变。",
    );
  node(body, "p", "示意图使用模拟数据，实际布局和材质以车机为准。");
  btn(body, "保存 PNG", () => png(sample), "primary");
  btn(body, "切换昼夜", () => {
    dark = !dark;
    refresh();
    sample = previewCanvas(budget);
    img.src = sample.toDataURL();
  });
};
$("export").onclick = () => {
  let body = modal("导出与分享");
  const home = themeBudget(theme);
  const issue =
    currentIssue() || (home.motions > 3 ? "首页最多允许 3 个组件使用动效" : "");
  const sharedPortrait = canvas.height > canvas.width && layout() === "box";
  const verdict = node(body, "div", null, "verdict");
  verdict.classList.toggle("warn", !!issue || sharedPortrait);
  node(
    verdict,
    "b",
    canvas.width + " × " + canvas.height + " px · " + layoutName(),
  );
  node(
    verdict,
    "div",
    issue ? "请调整后再导出 · " + issue : "当前尺寸布局检查通过",
  );
  let confirmed = !sharedPortrait;
  for (const [name, budget] of [
    ["首页", home],
    ["侧栏", themeBudget(theme, true)],
  ]) {
    if (!budget.reasons.length) continue;
    verdict.classList.add("warn");
    const change =
      name === "首页" ? "简化材质并隐藏边框和矢量图" : "简化材质并隐藏边框";
    node(
      verdict,
      "div",
      name +
        " · " +
        budget.reasons.join("、") +
        "。车机会" +
        change +
        "，导出文件保留原稿。",
    );
  }
  if (sharedPortrait) {
    node(verdict, "div", "此主题没有独立竖屏布局。自动排版会保留横屏位置。");
    btn(verdict, "自动生成竖屏布局", () => {
      remember();
      preparePortrait(theme);
      dialog.close();
      refresh();
      message("已生成竖屏布局，请检查画布后再导出。");
    });
    if (!issue) {
      const confirm = btn(verdict, "确认沿用通用布局", () => {
        confirmed = true;
        confirm.textContent = "✓ 已确认沿用通用布局";
        confirm.disabled = true;
        actions.disabled = false;
      });
    }
  }
  for (const warning of referenceWarnings())
    node(body, "p", "其他尺寸提醒 · " + warning);
  const validate = metadataFields(body);
  dialog.addEventListener(
    "close",
    () => {
      if (tab === "global") inspect();
    },
    { once: true },
  );
  node(
    body,
    "p",
    images.day
      ? "带图主题仅通过文件分享。请确认壁纸可以公开。"
      : "在手机主题商店右上角选择导入，打开文件或粘贴完整链接。",
  );
  const actions = node(body, "fieldset", null, "row"),
    error = node(body, "p");
  actions.disabled = !!issue || !confirmed;
  error.id = "error";
  const link = node(body, "textarea");
  link.hidden = true;
  link.readOnly = true;
  body.querySelector(".metadata").oninput = () => {
    link.hidden = true;
    error.textContent = "";
  };
  async function save(kind) {
    error.textContent = "";
    if (!confirmed || currentIssue() || !validate()) return;
    try {
      const payload = Object.fromEntries(
        Object.entries(images).map(([k, v]) => [k, v.data]),
      );
      const data = await send(
        "/export",
        JSON.stringify({ theme: output(), images: payload, kind }),
      );
      if (kind === "link") {
        link.hidden = false;
        link.value = data;
        link.select();
        try {
          await navigator.clipboard.writeText(data);
          error.textContent = "链接已复制";
        } catch {
          error.textContent = "请选择并复制下方链接";
        }
      } else {
        const file = new File(
          [bytes(data)],
          theme.id + (kind === "json" ? ".json" : ".hctheme"),
          { type: "application/octet-stream" },
        );
        download(file, file.name);
        error.textContent =
          "已请求下载 " +
          file.name +
          "。如需修改已安装的主题，请先在「主题」中生成新 ID。";
        if (navigator.canShare?.({ files: [file] })) {
          btn(error, "系统分享", async () => {
            try {
              await navigator.share({ title: theme.name, files: [file] });
            } catch (err) {
              if (err.name !== "AbortError")
                error.textContent = "请直接分享下载的文件。";
            }
          });
        }
      }
    } catch (err) {
      const hint = {
        day: "日间底色需要更亮",
        night: "夜间底色需要更暗",
        dayAccent: "日间强调色需要更暗",
        nightAccent: "夜间强调色需要更亮",
        id: "ID 以小写字母开头，限小写字母、数字、_ 和 -，最长 40 位",
        "motion budget": "首页最多三个组件使用动效",
        "illustration overlaps map": "矢量图不能与地图重叠",
        "illustration overlaps dock": "矢量图不能与 Dock 重叠",
      };
      error.textContent =
        "导出失败 · " +
        (hint[err.message.replace("invalid ", "")] || err.message);
    }
  }
  btn(actions, "主题包", () => save("package"), "primary");
  if (!images.day) {
    btn(actions, "JSON", () => save("json"));
    btn(actions, "复制链接", () => save("link"));
  }
  btn(body, "保存预览 PNG", () =>
    png(
      previewCanvas(selected === "sideDock" ? themeBudget(theme, true) : home),
    ),
  );
};
let draftReady = false,
  draftRevision = 0,
  savedRevision = 0,
  draftTimer;
let writes = Promise.resolve();
function draftChanged() {
  if (!draftReady) return;
  draftRevision++;
  $("draft").textContent = "草稿待保存";
  clearTimeout(draftTimer);
  draftTimer = setTimeout(saveDraft, 500);
}
function draftData() {
  const photos = Object.fromEntries(
    Object.entries(images).map(([key, v]) => [key, v.data]),
  );
  return JSON.stringify({
    format: 1,
    theme,
    aliases,
    images: photos,
    width: canvas.width,
    height: canvas.height,
    selected,
    pane,
    dark,
  });
}
// The native close handler also flushes edits made during the debounce interval.
window.captureDraft = () => {
  document.activeElement?.blur();
  return draftReady && draftRevision !== savedRevision ? draftData() : null;
};
function saveDraft() {
  if (!draftReady) return;
  clearTimeout(draftTimer);
  const revision = draftRevision;
  $("draft").textContent = "保存中…";
  writes = writes
    .then(async () => {
      if (revision !== draftRevision) return;
      await send("/draft/save", draftData());
      savedRevision = revision;
      if (revision === draftRevision) {
        $("draft").textContent = "✓ 草稿已保存";
        $("draft").classList.remove("warn");
      }
    })
    .catch((err) => {
      $("draft").textContent = "保存失败 · 重试";
      $("draft").classList.add("warn");
      message(err.message);
    });
}
async function restoreDraft(d) {
  if (
    d.format !== 1 ||
    !required.every((k) => Array.isArray(d.theme.widgets[k]?.box))
  )
    throw Error("草稿格式不支持");
  const photos = {};
  for (const [key, data] of Object.entries(d.images)) {
    if (!["day", "night"].includes(key)) throw Error("草稿图片错误");
    photos[key] = {
      data,
      bitmap: await createImageBitmap(new Blob([bytes(data)])),
    };
  }
  theme = d.theme;
  const upgraded = upgradeLegacyDraft(theme);
  images = photos;
  aliases = d.aliases || {};
  pane = panes.includes(d.pane) ? d.pane : "music";
  selected = keys().includes(d.selected) ? d.selected : pane;
  dark = !!d.dark;
  resize(d.width, d.height);
  $("draft").textContent = "✓ 草稿已恢复";
  return upgraded;
}
async function start() {
  templates = await (await fetch("/templates")).json();
  $("newTheme").onclick = newThemeDialog;
  try {
    const draft = await send("/draft/read", "{}");
    if (draft && await restoreDraft(draft)) {
      draftReady = true;
      draftChanged();
    }
  } catch (err) {
    theme = null;
    message("无法恢复上次草稿 · " + err.message);
  }
  if (!theme) loadTheme(templates.find((t) => t.id === "lagoon"));
  draftReady = true;
  $("draft").onclick = saveDraft;
  new ResizeObserver(draw).observe($("stage"));
}
start().catch((err) => message(err.message));
