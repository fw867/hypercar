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
function paint(canvas, theme, boxes, dark, image, dp) {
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
  function text(s, x, y, size, color = ink, weight = 500, max = W) {
    c.fillStyle = color;
    c.font = weight + " " + size + 'px "Segoe UI","Microsoft Yahei",sans-serif';
    c.textAlign = "center";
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
  for (const [key, p, [x, y, w, h], art] of boxes) {
    c.save();
    c.translate(x, y);
    let m = theme.materials?.[p.material],
      r = (p.radius ?? m?.radius ?? (key === "map" ? 0 : 20)) * dp;
    let s = Math.min(w, h),
      font = (p.font ?? 100) / 100;
    const shape = new Path2D();
    shape.roundRect(0, 0, w, h, r);
    c.clip(shape);
    if (m || p.finish !== "clear") {
      c.globalAlpha = m
        ? (m.background.opacity ?? 100) / 100
        : p.finish === "solid"
          ? 1
          : (p.opacity ?? 86) / 100;
      c.fillStyle = m
        ? fillPaint(c, m.background, w, h, dark)
        : p[mode] || (dark ? "#132338" : "#f6fbff");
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
        c.globalAlpha = m?.highlight?.intensity ?? 0.16;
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
              angle: m?.highlight?.angle ?? 75,
            },
            w,
            h,
          ),
        );
        c.globalAlpha = 1;
      }
      if (m?.texture === "brushed")
        for (let j = 0; j < h; j += 3) rect(0, j, w, 1, 0, "#ffffff0a");
      if (m?.texture === "grain")
        for (let j = 0; j < (w * h) / 16; j++)
          rect((j * 83.71) % w, (j * 59.41) % h, 1.5, 1.5, 0, "#ffffff18");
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
        case "map":
          map(w, h);
          break;
        case "clock":
          text("09:41", w / 2, h * 0.42, s * 0.46 * font, ink, 600, w * 0.96);
          text(
            "12 月 27 日   周日",
            w / 2,
            h * 0.79,
            s * 0.17 * font,
            accent,
            500,
            w * 0.92,
          );
          break;
        case "weather": {
          let n = p.days || 1;
          if (w < 56 * dp * n || h < 90 * dp) n = 1;
          for (let j = 0; j < n; j++) {
            let a = w / n,
              b = Math.min(a, h),
              left = (j + 0.5) * a;
            text(
              (p.icons ? ["☀ ", "☁ ", "☂ "][j % 3] : "") + (23 - j) + "°",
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
          const inset = theme.insetCover ?? theme.style === "minimal",
            color = inset ? ink : "white";
          if (inset) {
            let a = Math.min(w * 0.32, h * 0.52);
            c.save();
            c.beginPath();
            c.roundRect(0.07 * w, 0.11 * h, a, a, a * 0.12);
            c.clip();
            landscape(0.07 * w, 0.11 * h, a, a);
            c.restore();
          } else {
            landscape(0, 0, w, h);
            rect(0, 0, w, h, 0, "#10142669");
          }
          let center = w * (inset ? 0.66 : 0.5);
          text(
            "Midnight Drive",
            center,
            h * 0.3,
            s * 0.112,
            color,
            650,
            w * 0.52,
          );
          text("Neon Valley", center, h * 0.47, s * 0.075, color, 400, w * 0.5);
          rect(w * 0.08, h * 0.69, w * 0.84, s * 0.015, 4, "#8a99b17a");
          rect(
            w * 0.08,
            h * 0.69,
            w * 0.38,
            s * 0.015,
            4,
            inset ? accent : color,
          );
          text(
            "◀◀       ❚❚       ▶▶",
            w * 0.5,
            h * 0.85,
            s * 0.09,
            color,
            600,
            w * 0.85,
          );
          break;
        }
        case "dock": {
          const horizontal = theme.horizontalDock,
            icons = ["⌂", "➤", "♫", "☎", "⚙", "⠿"];
          icons.forEach((ic, j) => {
            let a = (j + 0.5) / icons.length,
              b = Math.min(s, (horizontal ? w : h) / icons.length),
              cx = horizontal ? a * w : w / 2,
              cy = horizontal ? h / 2 : a * h;
            if (j === 1)
              rect(
                cx - b * 0.34,
                cy - b * 0.34,
                b * 0.68,
                b * 0.68,
                b * 0.2,
                accent,
              );
            text(
              ic,
              cx,
              cy,
              b * 0.42,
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
  const handle = active[1].collapseHandle;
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
