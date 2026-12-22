import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import { runInNewContext } from "node:vm";

import { loadFixtureModule } from "./mintlify-test-utils.mjs";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");
const css = read("app/globals.css");

/** Merge the hex tokens from every rule whose selector list matches exactly. */
function tokens(...selectors) {
  const values = {};
  for (const selector of selectors) {
    const start = css.indexOf(`\n${selector} {`);
    assert.ok(start >= 0, `missing rule: ${selector}`);
    const body = css.slice(start, css.indexOf("\n}", start));
    for (const [, name, value] of body.matchAll(/--([\w-]+):\s*(#[0-9A-F]{6})\b/gi)) values[name] = value;
  }
  return values;
}

function luminance(hex) {
  const [red, green, blue] = hex.slice(1).match(/../g).map((pair) => {
    const channel = Number.parseInt(pair, 16) / 255;
    return channel <= 0.04045 ? channel / 12.92 : ((channel + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * red + 0.7152 * green + 0.0722 * blue;
}

function contrast(first, second) {
  const [light, dark] = [luminance(first), luminance(second)].sort((a, b) => b - a);
  return (light + 0.05) / (dark + 0.05);
}

const themes = {
  light: tokens(":root, .store-docs", "@theme static"),
  dark: tokens('[data-theme="dark"], [data-theme="dark"] .store-docs', '[data-theme="dark"]'),
};

for (const [name, theme] of Object.entries(themes)) {
  test(`${name} theme text clears 4.5:1 and control borders clear 3:1`, () => {
    const pairs = [
      ...["background", "surface", "surface-secondary"].flatMap((surface) => [
        ["foreground", surface],
        ["muted", surface],
      ]),
      ["accent", "background"],
      ["accent", "surface"],
      ["accent-foreground", "accent"],
      ["accent-foreground", "accent-hover"],
      ["accent-soft-foreground", "accent-soft"],
      ["default-foreground", "default"],
      ["segment-foreground", "segment"],
      ["success-soft-foreground", "success-soft"],
      ["warning-soft-foreground", "warning-soft"],
      ["danger-soft-foreground", "danger-soft"],
      ...["foreground", "keyword", "string", "function", "type", "comment"].map((role) => [
        `color-store-code-${role}`,
        "color-store-code-surface",
      ]),
    ];
    for (const [text, surface] of pairs) {
      assert.ok(theme[text] && theme[surface], `${text} on ${surface}: missing token`);
      const ratio = contrast(theme[text], theme[surface]);
      assert.ok(ratio >= 4.5, `${text} on ${surface}: ${ratio.toFixed(2)}`);
    }
    for (const surface of ["background", "surface"]) {
      const ratio = contrast(theme["control-border"], theme[surface]);
      assert.ok(ratio >= 3, `control-border on ${surface}: ${ratio.toFixed(2)}`);
    }
  });
}

test("the head script restores the saved theme and sidebar before paint", async () => {
  const { preferenceScript } = await loadFixtureModule("lib/theme.ts");

  function run({ stored = {}, systemDark = false, blocked = false }) {
    const dataset = {};
    runInNewContext(preferenceScript, {
      document: { documentElement: { dataset } },
      localStorage: {
        getItem(key) {
          if (blocked) throw new Error("SecurityError");
          return stored[key] ?? null;
        },
      },
      matchMedia: () => ({ matches: systemDark }),
    });
    return dataset;
  }

  assert.deepEqual(run({}), { theme: "light" });
  assert.deepEqual(run({ systemDark: true }), { theme: "dark" });
  assert.deepEqual(run({ blocked: true, systemDark: true }), { theme: "dark" });
  assert.deepEqual(run({ stored: { "store-docs-theme": "light" }, systemDark: true }), { theme: "light" });
  assert.deepEqual(run({ stored: { "store-docs-theme": "dark" } }), { theme: "dark" });
  assert.deepEqual(run({ stored: { "store-docs-theme": "unknown" } }), { theme: "light" });
  assert.deepEqual(run({ stored: { "store-docs-sidebar": "collapsed" } }), { theme: "light", sidebar: "collapsed" });
});

test("a theme choice applies to the page when the browser blocks storage", async () => {
  const dataset = {};
  const blocked = () => {
    throw new Error("SecurityError");
  };
  globalThis.document = { documentElement: { dataset } };
  globalThis.window = {
    dispatchEvent: () => true,
    localStorage: { getItem: blocked, setItem: blocked },
    matchMedia: () => ({ matches: false }),
  };
  try {
    const { readThemePreference, saveThemePreference } = await loadFixtureModule("lib/theme.ts");
    assert.equal(readThemePreference(), "system");
    saveThemePreference("dark");
    assert.equal(dataset.theme, "dark");
    assert.equal(readThemePreference(), "dark");
  } finally {
    delete globalThis.document;
    delete globalThis.window;
  }
});

test("Mintlify prose colors follow the site theme", () => {
  const mintlify = read("node_modules/@mintlify/components/dist/styles.css");
  const names = new Set(mintlify.match(/--tw-prose-(?!invert)[\w-]+(?=:)/g));
  const colors = [...names].filter((name) => !name.endsWith("-shadows"));
  assert.ok(colors.includes("--tw-prose-bold"));
  for (const name of colors) assert.match(css, new RegExp(`${name}: var\\(--`), name);
});

test("the site icon passes the route proxy", () => {
  assert.match(read("app/icon.svg"), /<svg\b/);
  assert.match(read("scripts/generate-agent-routes.mjs"), /"\/icon\.svg"/);
});
