// Run with node --test tools/test_theme_preview.cjs.
const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");
const { themes } = require("../themes/catalog-v2.json");
const preview = fs.readFileSync(
  path.join(__dirname, "theme_editor/preview.js"),
  "utf8",
);
const { themeBudget, simplifiedPanel } = vm.runInNewContext(
  preview + "\n({themeBudget, simplifiedPanel})",
);
const lagoon = themes.find((item) => item.preview.id === "lagoon").preview;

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
