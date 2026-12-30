// Mirror ThemeRenderBudget in normalized coordinates, separately for each page.
function themeBudget(theme, sidebar = false) {
  let passes = 0,
    covered = 0,
    animated = 0,
    layers = 0,
    motions = 0;
  function account(key, p, art, material = theme.materials?.[p.material]) {
    const area = (b) => (b ? b[2] * b[3] : 0);
    const size = Math.max(area(p.box), area(p.portraitBox));
    const m = material;
    let cost = 0;
    if (m) {
      cost = 1;
      if (m.blur > 0) cost++;
      if (m.refraction > 0) cost++;
      if (m.texture && m.texture !== "none") cost++;
      if (
        (m.highlight && (m.highlight.intensity ?? 0.25) > 0) ||
        m.motion === "pulse"
      )
        cost++;
      if (m.motion === "sweep") cost++;
      if (m.border && (m.border.width ?? 1) > 0) cost++;
      if (m.innerGlow) cost += 4;
      if (m.shadow > 0) cost += 3;
      if (m.motion) {
        animated += size;
        motions++;
      }
    } else {
      const rim = (p.border ?? 1) > 0 ? 1 : 0;
      if (key === "map" || key === "app" || p.finish === "clear") cost = rim;
      else cost = (p.finish ?? "glass") === "glass" ? 5 : 1 + rim;
    }
    passes += cost;
    covered += size * cost;
    if (!art) return;
    const [w, h] = art.viewBox;
    layers += art.layers.length;
    for (const layer of art.layers) {
      const points = (layer.path.match(/\d+/g) || []).map(Number);
      let left = w,
        right = 0,
        top = h,
        bottom = 0;
      for (let i = 0; i < points.length; i += 2) {
        left = Math.min(left, points[i]);
        right = Math.max(right, points[i]);
        top = Math.min(top, points[i + 1]);
        bottom = Math.max(bottom, points[i + 1]);
      }
      covered += Math.ceil((size * (right - left) * (bottom - top)) / (w * h));
    }
  }
  if (sidebar) {
    const rail = theme.sideDock;
    if (rail) account("sideDock", rail);
    if (rail && theme.page) {
      const raw = theme.materials?.[theme.page.material ?? rail.material];
      const m = raw && { ...raw, motion: null, blur: 0, refraction: 0, shadow: 0, texture: "none" };
      const area = ([, , w, h]) => w * h;
      const size = Math.max(area(rail.box), area(rail.portraitBox || rail.box));
      const before = passes;
      account("page", { ...rail, finish: rail.finish === "clear" ? "clear" : "matte",
        box: [0, 0, 1000, 1000], portraitBox: null }, null, m);
      const cost = passes - before;
      covered = Math.max(cost * 1000000, covered - cost * size);
    }
  } else {
    for (const [key, p] of Object.entries(theme.widgets || {})) account(key, p);
    for (const art of theme.illustrations || []) account(null, art.panel, art);
  }
  const reasons = [];
  if (passes > 64) reasons.push("材质绘制超过 64 次");
  if (covered > 8000000) reasons.push("累计绘制面积超过 8 屏");
  if (animated > 1000000) reasons.push("动效面积超过 1 屏");
  if (layers > 96) reasons.push("矢量图超过 96 层");
  return { passes, covered, animated, layers, motions, reasons };
}

function simplifiedPanel(p, m) {
  if (!m)
    return {
      ...p,
      border: 0,
      finish: (p.finish ?? "glass") === "glass" ? "matte" : p.finish,
    };
  const fill = m.background;
  const day = fill.color ?? fill.colors[0];
  return {
    ...p,
    finish: "matte",
    border: 0,
    opacity: fill.opacity ?? 100,
    day,
    night: fill.nightColor ?? fill.nightColors?.[0] ?? day,
  };
}

// Reuse two small tiles while dragging panels on high-resolution screens.
const textures = new Map();
function textureTile(kind) {
  if (!textures.has(kind)) {
    const tile = document.createElement("canvas");
    tile.width = tile.height = 64;
    const c = tile.getContext("2d");
    let seed = 7;
    const step = kind === "brushed" ? 64 : 1;
    for (let y = 0; y < 64; y++)
      for (let x = 0; x < 64; x += step) {
        seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
        c.fillStyle = seed & 256 ? "white" : "black";
        c.globalAlpha = (seed % 22) / 255;
        c.fillRect(x, y, step, 1);
      }
    textures.set(kind, tile);
  }
  return textures.get(kind);
}

// Dimensions are pixels inside the simulated safe area.
function fillPaint(c, f, w, h, dark) {
  const colors = (dark &&
    (f.nightColors || (f.nightColor && [f.nightColor]))) ||
    f.colors || [f.color];
  if (colors.length === 1) return colors[0];
  let a = ((f.angle || 0) * Math.PI) / 180,
    x = Math.cos(a),
    y = Math.sin(a),
    r = (w * Math.abs(x) + h * Math.abs(y)) / 2;
  let cx = (w * (f.centerX ?? 50)) / 100,
    cy = (h * (f.centerY ?? 50)) / 100;
  let g =
    f.type === "radial"
      ? c.createRadialGradient(
          cx,
          cy,
          0,
          cx,
          cy,
          (Math.max(w, h) * (f.radius ?? 80)) / 100,
        )
      : c.createLinearGradient(
          w / 2 - x * r,
          h / 2 - y * r,
          w / 2 + x * r,
          h / 2 + y * r,
        );
  colors.forEach((color, i) => g.addColorStop(i / (colors.length - 1), color));
  return g;
}
// Mirror MusicCardSpace at the editor's normal font scale, including the
// compact padding breakpoint and the playback controls below the lyrics.
function musicBounds(p, inset, w, h, dp) {
  const pad = (h < 328 * dp ? 8 : 18) * dp;
  const top = pad + 36 * dp;
  const free = Math.max(0, h - 2 * pad - (36 + 51 + 52) * dp);
  const bottom = top + free;
  const width = Math.max(dp, w - 2 * pad);
  const inline = inset && (p.coverPosition === "left" || free < (68 + (p.coverSize || 108)) * dp);
  const side = Math.min(inline ? width * .4 : width,
    inline ? free : Math.max(0, free - 68 * dp),
    p.coverSize ? p.coverSize * dp : inline ? Math.max(46 * dp, Math.min(free * .82, 108 * dp)) : free);
  const half = Math.max(side, 48 * dp) / 2;
  const center = !inline ? bottom - 24 * dp : p.contentVertical === "top" ? top + half :
    p.contentVertical === "bottom" ? bottom - half : top + free / 2;
  const x = inline ? pad : (w - side) / 2;
  const y = inline ? center - side / 2 : top + (free - 48 * dp - side) / 2;
  const left = inline ? pad + side + 8 * dp : pad;
  const labelWidth = Math.max(dp, w - pad - left - 44 * dp);
  const centered = p.textAlign === "center" ||
    (inset && (!p.textAlign || p.textAlign === "auto") && p.contentAlign === "center");
  return { pad, top, bottom, width, center, side, x, y, labelWidth, centered,
    labelX: left + (centered ? labelWidth / 2 : 0), header: !!p.lyricsHeader && free >= 112 * dp };
}

function readablePage(page, material, dark) {
  const fill = material?.background;
  if (!fill && page.finish === "clear") return false;
  const colors = fill
    ? ((dark && (fill.nightColors || (fill.nightColor && [fill.nightColor]))) || fill.colors || [fill.color])
    : [dark ? page.night || "#101926" : page.day || "#f4f8ff"];
  const opacity = fill ? fill.opacity ?? 100 : page.finish === "solid" ? 100 : page.opacity ?? 86;
  return colors.every((hex) => {
    if (!/^#[0-9a-f]{6}([0-9a-f]{2})?$/i.test(hex)) return false;
    const channel = (i) => {
      const s = parseInt(hex.slice(i, i + 2), 16) / 255;
      return s <= .04045 ? s / 12.92 : ((s + .055) / 1.055) ** 2.4;
    };
    const light = .2126 * channel(1) + .7152 * channel(3) + .0722 * channel(5);
    const alpha = hex.length === 9 ? parseInt(hex.slice(7), 16) / 255 : 1;
    return alpha * opacity >= 50 && (light > .45) !== dark;
  });
}

function menuBounds(page, rail, gap, W, H, dp) {
  const [x, y, w, h] = rail, left = x + w + Math.round(gap * dp);
  const follow = page.followSideDock !== false;
  const top = follow ? y : Math.floor(H * (page.marginTop ?? 0) / 1000);
  const bottom = follow ? y + h : H - Math.floor(H * (page.marginBottom ?? 0) / 1000);
  const width = W - left - Math.floor(W * (page.marginRight ?? 0) / 1000);
  return width >= 240 * dp && bottom - top >= 200 * dp
    ? [left, top, width, bottom - top] : [left, 0, W - left, H];
}

function paint(canvas, theme, boxes, dark, image, dp, simplified = false, lyrics = false) {
  const c = canvas.getContext("2d"),
    W = canvas.width,
    H = canvas.height,
    mode = dark ? "night" : "day";
  const accent = theme[mode + "Accent"] || (dark ? "#8af1e0" : "#106c83"),
    ink = dark ? "#f3f8ff" : "#17273a";
  function rect(x, y, w, h, r, color) {
    c.fillStyle = color;
    c.beginPath();
    c.roundRect(x, y, w, h, r);
    c.fill();
  }
  function text(s, x, y, size, color = ink, weight = 500, max = W, align = "center") {
    c.fillStyle = color;
    c.font = weight + " " + size + 'px "Segoe UI","Microsoft Yahei",sans-serif';
    c.textAlign = align;
    c.textBaseline = "middle";
    c.fillText(s, x, y, max);
  }
  function line(points, color, width) {
    c.beginPath();
    for (const [x, y] of points) c.lineTo(x, y);
    c.lineWidth = width;
    c.strokeStyle = color;
    c.lineJoin = "round";
    c.lineCap = "round";
    c.stroke();
  }
  function landscape(x, y, w, h) {
    c.save();
    c.translate(x, y);
    c.scale(w / 200, h / 200);
    rect(
      0,
      0,
      200,
      200,
      0,
      fillPaint(
        c,
        { colors: ["#273574", "#ee87a0", "#ffce86"], angle: 90 },
        200,
        200,
      ),
    );
    rect(110, 44, 44, 44, 22, "#ffdfac");
    for (let i = 0; i < 4; i++) {
      c.beginPath();
      c.moveTo(0, 200);
      for (let j = 0; j <= 20; j++)
        c.lineTo(
          j * 10,
          91 +
            i * 23 +
            Math.sin(j * 0.43 + i * 2) * 16 +
            Math.cos(j * 7.1 + i) * 8,
        );
      c.lineTo(200, 200);
      c.fillStyle = ["#b05a83", "#603e77", "#302e60", "#141c40"][i];
      c.fill();
    }
    c.restore();
  }
  function map(w, h) {
    c.save();
    c.scale(w / 760, h / 480);
    rect(0, 0, 760, 480, 0, dark ? "#172538" : "#e4e8ec");
    c.save();
    c.translate(350, 230);
    c.rotate(-0.32);
    for (let x = -600; x < 600; x += 94)
      for (let y = -460; y < 460; y += 66) {
        const park = (x + y) % 9 === 0;
        rect(
          x,
          y,
          88,
          60,
          6,
          park ? (dark ? "#19443e" : "#b7dec5") : dark ? "#213248" : "#f7f8fa",
        );
      }
    c.restore();
    line(
      [
        [-40, 375],
        [160, 318],
        [262, 337],
        [460, 486],
        [760, 387],
        [840, 355],
      ],
      dark ? "#17486c" : "#85cafa",
      75,
    );
    for (let road of [
      [
        [-20, 105],
        [204, 210],
        [245, 480],
      ],
      [
        [60, 510],
        [270, 236],
        [620, 100],
        [800, 42],
      ],
      [
        [-20, 304],
        [410, 154],
        [780, 285],
      ],
      [
        [500, -20],
        [510, 190],
        [680, 480],
      ],
    ]) {
      line(road, dark ? "#33465a" : "#c7ced6", 16);
      line(road, dark ? "#435269" : "white", 11);
    }
    const route = [
      [381, 264],
      [354, 204],
      [510, 145],
      [499, 50],
      [620, -10],
    ];
    line(route, dark ? "#112446" : "#fff", 21);
    line(route, "#2468ff", 15);
    line(route, "#58adff", 5);
    for (let [s, x, y] of [
      ["滨江公园", 132, 262],
      ["星海大道", 609, 215],
      ["南湾路", 330, 126],
      ["湖心广场", 478, 338],
    ])
      text(s, x, y, 15, dark ? "#96acbd" : "#758195");
    rect(354, 237, 54, 54, 27, "#fff");
    rect(358, 241, 46, 46, 23, "#236dff");
    line(
      [
        [368, 277],
        [376, 250],
        [394, 270],
        [379, 267],
        [368, 277],
      ],
      "white",
      3,
    );
    c.fillStyle = "white";
    c.fill();
    rect(24, 24, 224, 85, 16, "#087864");
    text("↗", 59, 65, 42, "white");
    text("800 m", 143, 53, 28, "white", 700);
    text("进入星海大道", 151, 85, 16, "#ddfff5");
    rect(24, 399, 191, 57, 14, dark ? "#101c2c" : "white");
    text("18 分钟   12.6 km", 120, 428, 19, ink, 600);
    for (let i = 0; i < 2; i++) {
      rect(690, 342 + i * 55, 48, 48, 13, dark ? "#122134" : "white");
      text(i ? "−" : "+", 714, 366 + i * 55, 27);
    }
    c.restore();
  }
  const wall = theme.wallpaper,
    layer = wall?.[mode] || wall?.day;
  rect(0, 0, W, H, 0, dark ? "#152641" : "#c6deed");
  if (image) {
    let scale = Math.max(W / image.width, H / image.height);
    c.drawImage(
      image,
      (W - image.width * scale) / 2,
      (H - image.height * scale) / 2,
      image.width * scale,
      image.height * scale,
    );
  } else if (layer) {
    c.globalAlpha = (layer.opacity ?? 100) / 100;
    rect(0, 0, W, H, 0, fillPaint(c, layer, W, H, dark));
    c.globalAlpha = 1;
  }
  if (boxes[0]?.[0] === "sideDock" && theme.page) {
    const side = theme.sideDock, rail = boxes[0][2];
    const gap = side.gap ?? 0;
    const valid = rail[2] >= Math.max(86, side.buttonSize ?? 60) * dp && rail[3] >= 200 * dp &&
      W - rail[0] - rail[2] - Math.round(gap * dp) >= 240 * dp;
    if (!valid) {
      const margin = Math.ceil(10 * dp);
      const fallback = [margin, margin, Math.ceil(88 * dp), H - 2 * margin];
      boxes = [["sideDock", { ...theme.widgets.dock, buttonSize: 60, alignment: "start", iconSpacing: 0 }, fallback]];
    }
    const custom = valid && !simplified;
    const frame = menuBounds(custom ? theme.page : { followSideDock: false },
      boxes[0][2], valid ? gap : 0, W, H, dp);
    const page = theme.page.material ? { material: theme.page.material } : side;
    const look = custom && readablePage(page, theme.materials?.[page.material], dark)
      ? { ...page, finish: page.finish === "solid" ? "solid" : "matte" }
      : { finish: "matte", radius: 22, border: 0, day: "#f6fbff", night: "#142338" };
    if (frame[2] > 0) boxes = [...boxes, ["page", look, frame]];

  } else if (boxes[0]?.[0] === "sideDock") {
    const [x, , w] = boxes[0][2],
      left = x + w + Math.round((theme.sideDock.gap ?? 0) * dp),
      width = W - left;
    if (width > 0) {
      const side = theme.sideDock,
        material = theme.materials?.[side.material];
      const fill = material?.background;
      const base = fill
        ? (dark && (fill.nightColor ?? fill.nightColors?.[0])) ||
          fill.color ||
          fill.colors[0]
        : side[mode];
      const rim = material?.border;
      const radius = Math.min(width / 2, H / 2, 22 * dp);
      c.save();
      c.translate(left, 0);
      c.globalAlpha = (fill?.opacity ?? side.opacity ?? 86) / 100;
      rect(0, 0, width, H, radius, base || (dark ? "#142338" : "#f6fbff"));
      c.globalAlpha = 1;
      if (rim && !simplified) {
        c.strokeStyle = fillPaint(c, rim, width, H, dark);
        c.lineWidth = (rim.width ?? 1) * dp;
        if (rim.width !== 0) c.stroke();
      }
      c.restore();
      text(
        "菜单与全屏应用区域",
        left + width / 2,
        H / 2 - 16 * dp,
        24 * dp,
        ink,
        600,
        width * 0.9,
      );
      text(
        width + " × " + H + " px",
        left + width / 2,
        H / 2 + 18 * dp,
        18 * dp,
        accent,
        500,
        width * 0.9,
      );
    }
  }
  for (const [key, source, [x, y, w, h], art] of boxes) {
    if (simplified && art) continue;
    c.save();
    c.translate(x, y);
    const material = theme.materials?.[source.material],
      m = simplified ? null : key === "page" && material
        ? { ...material, shadow: 0, texture: "none", motion: null, blur: 0, refraction: 0 } : material,
      p = simplified ? simplifiedPanel(source, material) : source,
      r =
        (source.radius ??
          (material ? (material.radius ?? 20) : key === "map" ? 0 : 20)) * dp;
    let s = Math.min(w, h),
      font = (p.font ?? 100) / 100;
    const shape = new Path2D();
    shape.roundRect(0, 0, w, h, r);
    c.clip(shape);
    const frameOnly =
      key === "map" ||
      key === "app" ||
      (key === "music" && !(theme.insetCover ?? theme.style === "minimal"));
    if (!frameOnly && (m || p.finish !== "clear")) {
      c.globalAlpha = m
        ? (m.background.opacity ?? 100) / 100
        : p.finish === "solid"
          ? 1
          : (p.opacity ?? 86) / 100;
      c.fillStyle = m
        ? fillPaint(c, m.background, w, h, dark)
        : p[mode] || (dark ? "#101926" : "#f4f8ff");
      c.fill(shape);
      c.globalAlpha = 1;
      for (const [radius, color] of [
        [m?.shadow, "#0006"],
        [m?.innerGlow && (m.innerGlow.radius ?? 8), m?.innerGlow?.color],
      ]) {
        if (!radius) continue;
        c.save();
        c.shadowColor = color;
        c.shadowBlur = radius * dp;
        c.strokeStyle = color;
        c.lineWidth = Math.max(1, (radius * dp) / 3);
        c.stroke(shape);
        c.restore();
      }
      if (m?.highlight || (!m && (!p.finish || p.finish === "glass"))) {
        c.globalAlpha = m ? (m.highlight.intensity ?? 0.25) : 0.16;
        rect(
          0,
          0,
          w,
          h,
          0,
          fillPaint(
            c,
            {
              colors: ["#ffffff", "#ffffff00", "#ffffff55"],
              angle: m?.highlight?.angle ?? 90,
            },
            w,
            h,
          ),
        );
        c.globalAlpha = 1;
      }
      if (m?.texture === "brushed" || m?.texture === "grain") {
        c.fillStyle = c.createPattern(textureTile(m.texture), "repeat");
        c.fillRect(0, 0, w, h);
      }
    }
    if (art) {
      let [vw, vh] = art.viewBox,
        k = Math.min(w / vw, h / vh);
      c.save();
      c.translate((w - vw * k) / 2, (h - vh * k) / 2);
      c.scale(k, k);
      for (let l of art.layers) {
        c.fillStyle = l[mode] || l.day;
        c.fill(new Path2D(l.path));
      }
      c.restore();
    } else
      switch (key) {
        case "page":
          text("设置", w * 0.13, h * 0.12, 24 * dp, ink, 600, w * 0.2);
          for (let i = 0; i < 4; i++) {
            c.globalAlpha = i === 0 ? 0.12 : 0.05;
            rect(w * 0.02, h * (0.23 + i * 0.18), w * 0.22, h * 0.14, 14 * dp, accent);
            rect(w * 0.27, h * (0.06 + i * 0.23), w * 0.7, h * 0.19, 16 * dp, accent);
            c.globalAlpha = 1;
            text(["音乐与视频", "导航", "外观", "语音"][i], w * 0.13, h * (0.3 + i * 0.18),
              17 * dp, i === 0 ? accent : ink, 500, w * 0.19);
          }
          break;
        case "map":
          map(w, h);
          break;
        case "clock":
          text(
            "09:41",
            w / 2,
            h / 2,
            Math.min(h * 0.46, w / 3.6, 54 * dp) * font,
            ink,
            600,
            w * 0.96,
          );
          break;
        case "weather": {
          let n = p.days || 1;
          const icons = p.icons && w >= (n * 36 + 16) * dp && h >= 36 * dp;
          if (!icons && (w < 56 * dp * n || h < 90 * dp)) n = 1;
          for (let j = 0; j < n; j++) {
            let a = w / n,
              b = Math.min(a, h),
              left = (j + 0.5) * a;
            text(
              (icons ? ["☀ ", "☁ ", "☂ "][j % 3] : "") + (23 - j) + "°",
              left,
              h * 0.4,
              b * 0.36 * font,
              ink,
              600,
              a * 0.92,
            );
            text(
              ["今天", "明天", "周二", "周三", "周四", "周五", "周六"][j],
              left,
              h * 0.77,
              b * 0.19 * font,
              accent,
            );
          }
          break;
        }
        case "music": {
          const inset = theme.insetCover ?? theme.style === "minimal";
          const color = inset || lyrics ? ink : "white";
          const b = musicBounds(p, inset, w, h, dp);
          const song = "Midnight Drive · Neon Valley", lyric = "风从远方吹来";
          const pair = p.trackLayout === "title_lyrics" ? [song, lyric] :
            p.trackLayout === "lyrics_title" ? [lyric, song] : ["Midnight Drive", "Neon Valley"];
          if (!inset) {
            landscape(0, 0, w, h);
            rect(0, 0, w, h, 0, lyrics ? (dark ? "#101426db" : "#ffffffdb") : "#10142669");
          }
          if (lyrics) {
            if (b.header) text(song, w / 2, b.top + 9 * dp, 14 * dp, ink, 600, b.width);
            const start = b.top + (b.header ? 22 * dp : 0);
            const step = (b.bottom - start) / 5;
            if (step > 0) ["沿着路灯", "掠过海岸", lyric, "穿过静静的夜", "向前走"].forEach((line, i) =>
              text(line, w / 2, start + (i + .5) * step, Math.min(step * .9, (i === 2 ? 20 : 14) * dp),
                i === 2 ? accent : ink, 500, b.width));
          } else {
            if (inset && b.side > 0) {
              c.save();
              c.beginPath();
              c.roundRect(b.x, b.y, b.side, b.side, b.side * .12);
              c.clip();
              landscape(b.x, b.y, b.side, b.side);
              c.restore();
            }
            const align = b.centered ? "center" : "left";
            text(pair[0], b.labelX, b.center - 10 * dp, 21 * dp, color, 650, b.labelWidth, align);
            text(pair[1], b.labelX, b.center + 12 * dp, 13 * dp, color, 400, b.labelWidth, align);
            text("♡", w - b.pad - 22 * dp, b.center, 24 * dp, color);
          }
          rect(b.pad, b.bottom + 16 * dp, b.width, 4 * dp, 4, "#8a99b17a");
          rect(b.pad, b.bottom + 16 * dp, b.width * .45, 4 * dp, 4, accent);
          text("◀◀       ❚❚       ▶▶", w / 2, h - b.pad - 26 * dp, 20 * dp, color, 600, b.width);

          break;
        }
        case "sideDock":
        case "dock": {
          const horizontal = key === "dock" && theme.horizontalDock,
            icons = ["➤", "♫", "☎", "⚙", key === "sideDock" ? "⌂" : "⠿"];
          const b = Math.min(s, (p.buttonSize ?? 60) * dp),
            end = icons.length - 1;
          let gap = (p.iconSpacing ?? (horizontal ? 10 : 0)) * dp;
          const status = horizontal ? Math.max(p.statusWidth ?? 0, 204) * dp : 86 * dp;
          const padding = (horizontal ? (p.horizontalPadding ?? 12) : 10) * dp;
          const divider = (horizontal ? 1 + 2 * (p.dividerSpacing ?? 8) : 15) * dp;
          if (horizontal) {
            const half = Math.min(h, (p.dividerHeight ?? 30) * dp) / 2;
            const right = w - padding - b - divider / 2;
            c.save();
            c.globalAlpha = 0.22;
            for (const x of [padding + status + divider / 2, right]) {
              if (x <= right && half > 0) line([[x, h / 2 - half], [x, h / 2 + half]], ink, dp);
            }
            c.restore();
          }
          const free = Math.max(
            0,
            (horizontal ? w : h) -
              2 * padding -
              status -
              icons.length * b -
              2 * divider,
          );
          // A vertical rail contains status, two separators and the buttons.
          const even = p.alignment === "evenly";
          if (even) gap = free / (icons.length + 4);
          const rest = Math.max(0, free - (end - 1) * gap);
          const offset =
            padding +
            (even
              ? gap
              : p.alignment === "center"
                ? rest / 2
                : p.alignment === "end"
                  ? rest
                  : 0);
          if (horizontal) {
            c.save();
            c.beginPath();
            c.rect(padding, 0, Math.max(0, w - 2 * padding - b - divider), h);
            c.clip();
          }
          text(
            horizontal ? "09:41    ▴ 5G    86%" : "09:41",
            horizontal ? offset + status / 2 : w / 2,
            horizontal ? h / 2 : offset + 24 * dp,
            18 * dp,
            ink,
            600,
            horizontal ? status : w * 0.9,
          );
          if (horizontal) c.restore();
          if (!horizontal)
            text(
              "5G   86%",
              w / 2,
              offset + 53 * dp,
              13 * dp,
              ink,
              500,
              w * 0.9,
            );
          icons.forEach((ic, j) => {
            let a =
              offset +
              status +
              divider +
              b / 2 +
              j * b +
              (even ? j + 2 : Math.min(j, end - 1)) * gap;
            if (j === end)
              a = horizontal
                ? w - padding - b / 2
                : a + 15 * dp + (even ? gap : 0);
            else if (horizontal && a + b / 2 > w - padding - b - divider)
              return;
            const cx = horizontal ? a : w / 2,
              cy = horizontal ? h / 2 : a;
            if (j === 1 || p.iconFrame !== false)
              rect(
                cx - b * 0.34,
                cy - b * 0.34,
                b * 0.68,
                b * 0.68,
                (p.iconRadius ?? 13) * dp,
                j === 1 ? accent : dark ? "#ffffff20" : "#ffffff90",
              );
            text(
              ic,
              cx,
              cy,
              b * (p.iconFit === "fit" ? 0.38 : 0.42),
              j === 1 ? (dark ? "#143043" : "white") : ink,
              600,
            );
          });
          break;
        }
        case "album":
          landscape(0, 0, w, h);
          break;
        case "lyrics":
          text(
            "沿着海岸线，追逐落日余晖",
            w / 2,
            h / 2,
            s * 0.34 * font,
            ink,
            500,
            w * 0.92,
          );
          break;
        case "app":
          rect(0, 0, w, h, 0, "#20283b");
          text("▦", w / 2, h * 0.42, s * 0.26, "#9bbdff");
          text("应用窗口", w / 2, h * 0.7, s * 0.09, "white");
          break;
        default:
          if (p.dial === "gt") {
            for (let i = 0; i < 2; i++) {
              c.beginPath();
              c.arc(w / 2, h / 2, s * 0.43, 2.35, 2.35 + (i ? 1.7 : 4.72));
              c.strokeStyle = i ? accent : "#789aba66";
              c.lineWidth = s * 0.045;
              c.stroke();
            }
          }
          text(
            key === "speed" ? "86" : "↗",
            w / 2,
            h * 0.44,
            s * 0.36,
            ink,
            700,
          );
          text(
            key === "speed" ? "km/h" : "东北",
            w / 2,
            h * 0.7,
            s * 0.13,
            accent,
          );
      }
    let border = m ? (m.border ? (m.border.width ?? 1) : 0) : (p.border ?? 1);
    if (border) {
      c.globalAlpha = (m?.border?.opacity ?? 100) / 100;
      c.strokeStyle = m ? fillPaint(c, m.border, w, h, dark) : "#ffffff66";
      c.lineWidth = border * dp * 2;
      c.stroke(shape);
    }
    c.restore();
  }
  const active = boxes.find(([key]) => key === "music" || key === "app");
  const handle = active?.[1].collapseHandle;
  if (handle?.box && handle.visible !== false) {
    const [x, y, w, h] = pixels(handle.box, W, H);
    rect(x, y, w, h, Math.min(w, h) / 2, dark ? "#142339" : "#f8fbff");
    text(
      active[2][0] > x ? "›" : "‹",
      x + w / 2,
      y + h / 2,
      Math.min(w, h) * 0.8,
      accent,
    );
  }
}
