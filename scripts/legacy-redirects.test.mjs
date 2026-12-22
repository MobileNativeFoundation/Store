import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import test from "node:test";

import { legacyRedirects } from "../lib/legacy-redirects.mjs";

const ROOT = resolve(import.meta.dirname, "..");
const routes = JSON.parse(readFileSync(resolve(ROOT, "lib/agent-routes.generated.json"), "utf8"));
const previousUrls = readFileSync(resolve(ROOT, "evidence/live-url-inventory.txt"), "utf8").trim().split(/\r?\n/);
const redirects = legacyRedirects(previousUrls);

test("every page of the previous site keeps its address", () => {
  assert.equal(previousUrls.length, 37);
  for (const url of previousUrls) assert.ok(routes.pages.includes(new URL(url).pathname), url);
});

test("redirects cover addresses that this site doesn't serve and end at a real page", () => {
  const sources = redirects.map(({ source }) => source);
  assert.equal(new Set(sources).size, sources.length, "each address has one redirect");
  const markdownFiles = routes.markdown.map((path) => `/agent-markdown/${path === "/" ? "index" : path.slice(1)}.md`);
  for (const { source, destination, permanent } of redirects) {
    assert.equal(permanent, true, source);
    assert.ok(!source.startsWith("/reference"), `${source} is an API reference address`);
    assert.ok(!routes.pages.includes(source) && !routes.publicFiles.includes(source), `${source} hides a page`);
    if (destination.startsWith("https://")) continue;
    assert.ok(routes.pages.includes(destination) || markdownFiles.includes(destination), `${source} -> ${destination}`);
  }
});

test("each page of the previous site has a redirect for its Markdown address", () => {
  const sources = new Set(redirects.map(({ source }) => source));
  for (const url of previousUrls) assert.ok(sources.has(`${new URL(url).pathname}.md`), url);
});

test("no page loads images from the previous site's host", () => {
  for (const path of routes.markdown.filter((route) => route.startsWith("/docs/"))) {
    const file = ["", "/index"].map((suffix) => resolve(ROOT, `content${path}${suffix}.mdx`));
    const source = file.map((name) => { try { return readFileSync(name, "utf8"); } catch { return ""; } }).join("");
    assert.notEqual(source, "", path);
    assert.doesNotMatch(source, /mintcdn\.com/, path);
  }
});
