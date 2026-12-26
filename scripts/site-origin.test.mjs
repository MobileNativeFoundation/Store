import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

import config from "./agent-docs/config.json" with { type: "json" };
import { SITE_ORIGINS } from "./agent-docs/links.mjs";
import { rewriteReferenceLinks, syncReferenceLinks } from "./sync-reference-links.mjs";
import { createAgentSetupPrompt } from "../lib/agent-page-prompt.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");
const otherOrigins = SITE_ORIGINS.filter((origin) => origin !== config.origin);

test("published links for agents use only the configured site address", () => {
  assert.ok(SITE_ORIGINS.includes(config.origin));
  const outputs = {
    "llms.txt": read("public/llms.txt"),
    "llms-full.txt": read("public/llms-full.txt"),
    "store6-manifest.json": read("public/llms/store6-manifest.json"),
    "agents overview": read("content/docs/store6/agents/overview.mdx"),
    "setup prompt": createAgentSetupPrompt({
      title: "Quickstart",
      canonicalUrl: `${config.origin}/docs/store6/quickstart`,
    }),
  };
  for (const [name, text] of Object.entries(outputs)) {
    assert.ok(text.includes(`${config.origin}/`), `${name} links to ${config.origin}`);
    for (const origin of otherOrigins) assert.ok(!text.includes(origin), `${name} links to ${origin}`);
  }
});

test("reference links to this site become relative to the site root", async () => {
  const links = (prefix) => `<a href="${prefix}/reference/store6-core/index.html">core</a>`;
  for (const origin of SITE_ORIGINS) assert.equal(rewriteReferenceLinks(links(origin)), links(""));
  const external = '<a href="https://store.mattramotar.dev.example.org/docs">x</a>';
  assert.equal(rewriteReferenceLinks(external), external);

  const root = mkdtempSync(join(tmpdir(), "store6-reference-links-"));
  try {
    const page = join(root, "public/reference/store6-mutations/deep/page.html");
    mkdirSync(join(root, "public/reference/store6-core"), { recursive: true });
    mkdirSync(join(root, "public/reference/store6-mutations/deep"), { recursive: true });
    writeFileSync(page, links(SITE_ORIGINS[0]));
    assert.deepEqual(await syncReferenceLinks({ root }), { filesChanged: 1 });
    assert.equal(readFileSync(page, "utf8"), links(""));
    assert.deepEqual(await syncReferenceLinks({ root }), { filesChanged: 0 });
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
