// Run with node --test tools/test_theme_preview.cjs.
const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");
const { themes } = require("../themes/catalog-v3.json");
const preview = fs.readFileSync(
  path.join(__dirname, "theme_editor/preview.js"),
  "utf8",
);
const { themeBudget, simplifiedPanel, menuBounds, musicBounds, readablePage } = vm.runInNewContext(
  preview + "\n({themeBudget, simplifiedPanel, menuBounds, musicBounds, readablePage})",
);
const lagoon = themes.find((item) => item.preview.id === "lagoon").preview;

test("music preview keeps cover, labels and header within the available area", () => {
  const music = { coverPosition: "left", textAlign: "center", lyricsHeader: true };
  const card = (height, scale = 1) => musicBounds(music, true, 360 * scale, height * scale, scale);
  assert.equal(card(266).header, false);
  assert.equal(card(267, 2).header, true);
  assert.equal(card(327).pad, 8);
  assert.equal(card(328).pad, 18);
  const wide = card(420);
  assert.equal(wide.x, 18);
  assert.equal(wide.labelX - wide.labelWidth / 2, wide.x + wide.side + 8);
  assert.equal(wide.labelX + wide.labelWidth / 2, 360 - 18 - 44);
});

test("one unreadable gradient stop falls back only in the affected mode", () => {
  const paint = { background: { colors: ["#ffffff", "#000000"], nightColors: ["#000000", "#111111"] } };
  assert.equal(readablePage({}, paint, false), false);
  assert.equal(readablePage({}, paint, true), true);
  paint.background.nightColors[1] = "#11111150";
  assert.equal(readablePage({}, paint, true), false);
});

test("submenu follows the rail, supports independent margins and never shrinks below usable bounds", () => {
  const rail = [10, 20, 100, 460];
  const frame = (options, width = 1000) => Array.from(menuBounds(options, rail, 8, width, 500, 1));
  assert.deepEqual(frame({ marginRight: 12 }), [118, 20, 870, 460]);
  assert.deepEqual(frame({ followSideDock: false, marginTop: 50, marginBottom: 80 }), [118, 25, 882, 435]);
  assert.deepEqual(frame({ marginRight: 150 }, 400), [118, 0, 282, 500]);
});

test("the page and side rail share a rendering budget", () => {
  const t = structuredClone(themes.find(({preview}) => preview.id === "titan_flow_hyperos").preview);
  assert.equal(themeBudget(t, true).reasons.length, 0);
  t.sideDock.box[2] = 500;
  assert.ok(themeBudget(t, true).reasons.length);
  delete t.page;
  assert.equal(themeBudget(t, true).reasons.length, 0);
});

test("catalog previews stay within the car's drawing limits", () => {
  for (const { preview } of themes)
    assert.equal(themeBudget(preview).reasons.length, 0, preview.id);
});

test("sidebar and home downgrade independently, including portrait", () => {
  const theme = structuredClone(lagoon);
  theme.sideDock = { material: "tide", box: [8, 20, 72, 960] };
  assert.equal(themeBudget(theme, true).reasons.length, 0);
  theme.sideDock.portraitBox = [8, 20, 780, 960];
  assert.equal(themeBudget(theme, true).reasons.length, 1);
  assert.equal(themeBudget(theme).reasons.length, 0);
  delete theme.sideDock.portraitBox;
  const { mist, tide } = theme.materials;
  Object.assign(mist, { innerGlow: tide.innerGlow, refraction: 0.5, blur: 12 });
  tide.shadow = 8;
  assert.ok(themeBudget(theme).reasons.length);
  assert.equal(themeBudget(theme, true).reasons.length, 0);
  const before = JSON.stringify(theme);
  const reduced = simplifiedPanel(theme.widgets.music, tide);
  assert.equal(reduced.border, 0);
  assert.equal(reduced.night, tide.background.nightColors[0]);
  assert.equal(JSON.stringify(theme), before);
});

test("animated coverage, repeated materials and vector layers have separate limits", () => {
  const theme = {
    materials: { pulse: { motion: "pulse", background: { color: "#ffffff" } } },
    widgets: {
      clock: { box: [0, 0, 500, 1000], material: "pulse" },
      weather: { box: [0, 0, 500, 1000], material: "pulse" },
    },
  };
  assert.equal(themeBudget(theme).reasons.length, 0);
  theme.widgets.clock.portraitBox = [0, 0, 501, 1000];
  assert.equal(themeBudget(theme).reasons.length, 1);
  const art = {
    panel: { box: [0, 0, 10, 10], finish: "clear", border: 0 },
    viewBox: [100, 100],
    layers: Array(48).fill({ path: "M 0 0 L 50 50 L 0 50 Z" }),
  };
  const pair = themeBudget({ illustrations: [art, art] });
  assert.equal(pair.covered, 2400);
  assert.equal(pair.reasons.length, 0);
  assert.equal(
    themeBudget({ illustrations: [art, art, art] }).reasons.length,
    1,
  );
});
