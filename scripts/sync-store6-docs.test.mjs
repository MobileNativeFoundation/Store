import assert from "node:assert/strict";
import test from "node:test";

import agentDocs from "./agent-docs/config.json" with { type: "json" };
import { SITE_ORIGINS } from "./agent-docs/links.mjs";
import { applyLockedPublicationTransforms, applyPublishedProseEdits, rewriteAgentIndex, rewriteMarkdownLinks } from "./sync-store6-docs.mjs";

const exactText = (...parts) => parts.join("");

test("agent index maps only known Store6 pages and preserves canonical fragments", () => {
  const { origin } = agentDocs;
  const input = [
    "[Quickstart](/docs/store6/quickstart)",
    '[Named section](/docs/store6/quickstart#write-path "Section")',
    "[Full corpus](/llms-full.txt)",
    "[External](https://example.org/guide)",
    "[Swift package](https://github.com/MobileNativeFoundation/Store/blob/store6/store6-swift/README.md)",
  ].join("\n");
  assert.equal(rewriteAgentIndex(input), [
    `[Quickstart](${origin}/llms/store6/quickstart.md)`,
    `[Named section](${origin}/docs/store6/quickstart#write-path "Section")`,
    `[Full corpus](${origin}/llms-full.txt)`,
    "[External](https://example.org/guide)",
    `[Swift package](${origin}/docs/store6/guides/swift#use-the-swift-package)`,
  ].join("\n"));
});

test("links to either site origin publish the same output as links relative to the site root", () => {
  const relativeLinks = [
    "[Freshness](/docs/store6/concepts/freshness)",
    '[Retry](/docs/store6/important-defaults#retry "Retry")',
  ].join("\n");
  const rewrite = (source) => rewriteMarkdownLinks(source, "/store/llms.txt", "/store", new Map());

  for (const origin of SITE_ORIGINS) {
    const absoluteLinks = relativeLinks.replaceAll("](/", `](${origin}/`);
    assert.equal(rewrite(absoluteLinks), relativeLinks);
    assert.equal(rewriteAgentIndex(rewrite(absoluteLinks)), rewriteAgentIndex(relativeLinks));
  }

  const otherOrigins = [
    "[Foundation](https://www.mobilenativefoundation.org/docs)",
    "[Lookalike](https://store.mobilenativefoundation.org.example.org/docs)",
    "[Lookalike](https://store.mattramotar.dev.example.org/docs)",
  ].join("\n");
  assert.equal(rewrite(otherOrigins), otherOrigins);
});

test("publication prose edits preserve code, links, and unrelated source text", () => {
  const boundary = "The seam is a **freeze candidate, not frozen**, see [STABILITY.md](../STABILITY.md).";
  const code = "```kotlin\n// Preserve source punctuation, including this comment.\nval key = UserKey(\"1\")\n```";
  const source = `# SQLDelight\n\n${boundary}\n\n${code}\n`;
  const edits = {
    "sqldelight/README.md": [{ before: boundary, after: boundary.replace("**, see", "**. See") }],
  };
  assert.equal(
    applyPublishedProseEdits(source, "sqldelight/README.md", edits),
    `# SQLDelight\n\nThe seam is a **freeze candidate, not frozen**. See [STABILITY.md](../STABILITY.md).\n\n${code}\n`,
  );
  assert.equal(applyPublishedProseEdits(source, "unrelated.md", edits), source);
});

test("publication prose edits fail when a source boundary changes or repeats", () => {
  const boundary = "The seam is a **freeze candidate, not frozen**, see [STABILITY.md](../STABILITY.md).";
  const edits = { "sqldelight/README.md": [{ before: boundary, after: "replacement" }] };
  for (const source of [boundary.replace("candidate", "contract"), `${boundary}\n${boundary}`]) {
    assert.throws(
      () => applyPublishedProseEdits(source, "sqldelight/README.md", edits),
      /sqldelight\/README\.md: prose edit boundary drift/,
    );
  }
});

test("the committed prose edit set leaves styled Store sources unchanged", () => {
  const source = "# Quickstart\n\nStore needs two things from you.\n";
  assert.equal(applyPublishedProseEdits(source, "docs/store6/quickstart.md"), source);
});

test("quickstart publication transform publishes the mutations block as a Warning callout", () => {
  const quote = [
    "> **Experimental.** `store6-mutations` is a separate artifact, and every public symbol is",
    "> `@ExperimentalStoreApi`. Add `org.mobilenativefoundation.store:store6-mutations`, on its own or",
    "> through the BOM in [Install](#install).",
    ">",
    "> The API of this module can change in any release.",
  ].join("\n");
  const callout = [
    '<Callout type="Warning">',
    "",
    "**Experimental.** `store6-mutations` is a separate artifact, and every public symbol is",
    "`@ExperimentalStoreApi`. Add `org.mobilenativefoundation.store:store6-mutations`, on its own or",
    "through the BOM in [Install](#install).",
    "",
    "The API of this module can change in any release.",
    "",
    "</Callout>",
  ].join("\n");
  const wrap = (block) => ["before", block, "after"].join("\n");

  assert.equal(applyLockedPublicationTransforms(wrap(quote), "docs/store6/quickstart.md"), wrap(callout));
  assert.equal(applyLockedPublicationTransforms(wrap(callout), "docs/store6/quickstart.md"), wrap(callout));
  assert.throws(
    () => applyLockedPublicationTransforms("before\n> an unreviewed third shape\nafter", "docs/store6/quickstart.md"),
    /docs\/store6\/quickstart\.md: publication transform boundary drift/,
  );
});

test("important-defaults publication transform wraps the zero-config quote as an Info callout", () => {
  const quote = [
    "> **Zero configuration and explicit expert configuration are identical in behavior.** Setting",
    "> the defaults by hand changes nothing observable. Both sides produce the same trace and the same",
    "> fetch count (`zeroConfig_and_expertConfig_observeIdenticalDefaults`). The equivalence covers",
    "> persistence, bookkeeper, freshness validator, idle cap, and dispatcher. It does not cover telemetry or",
    "> overlay, which are unset on both sides.",
  ].join("\n");
  const callout = [
    '<Callout type="Info">',
    "",
    "**Zero configuration and explicit expert configuration are identical in behavior.** Setting",
    "the defaults by hand changes nothing observable. Both sides produce the same trace and the same",
    "fetch count (`zeroConfig_and_expertConfig_observeIdenticalDefaults`). The equivalence covers",
    "persistence, bookkeeper, freshness validator, idle cap, and dispatcher. It does not cover telemetry or",
    "overlay, which are unset on both sides.",
    "",
    "</Callout>",
  ].join("\n");
  const wrap = (block) => ["# Important defaults", "", "intro", "", block, "", "## Freshness", ""].join("\n");

  assert.equal(
    applyLockedPublicationTransforms(wrap(quote), "docs/store6/important-defaults.md"),
    wrap(callout),
  );
  assert.equal(
    applyLockedPublicationTransforms(wrap(callout), "docs/store6/important-defaults.md"),
    wrap(callout),
  );
  assert.throws(
    () => applyLockedPublicationTransforms("# Important defaults\n\n> unreviewed\n", "docs/store6/important-defaults.md"),
    /docs\/store6\/important-defaults\.md: publication transform boundary drift/,
  );
});

test("compose publication transform fences the indented stability snippet for MDX", () => {
  const indented = [
    "    composeCompiler {",
    "        stabilityConfigurationFiles.add(",
    '            layout.projectDirectory.file("store6-stability.conf"),',
    "        )",
    "    }",
    "",
    "    // store6-stability.conf  (mirror of the shipped file)",
    "    org.mobilenativefoundation.store6.core.*",
    "    org.mobilenativefoundation.store6.core.seam.*",
  ].join("\n");
  const wrap = (block) => ["intro:", "", block, "", "after"].join("\n");
  const output = applyLockedPublicationTransforms(wrap(indented), "compose/README.md");

  assert.match(output, /```kotlin\ncomposeCompiler \{\n/);
  assert.match(output, /```text\n\/\/ store6-stability\.conf {2}\(mirror of the shipped file\)\n/);
  assert.doesNotMatch(output, /^ {4}composeCompiler/m);
  assert.equal(applyLockedPublicationTransforms(output, "compose/README.md"), output);
  assert.throws(
    () => applyLockedPublicationTransforms("intro:\n\n    unreviewed\n", "compose/README.md"),
    /compose\/README\.md: publication transform boundary drift/,
  );
});

test("sources without a publication transform pass through unchanged", () => {
  const source = "# Stability\n\nThis is the same conservative crash-window stance used for reads.\n";
  assert.equal(applyLockedPublicationTransforms(source, "STABILITY.md"), source);
});
