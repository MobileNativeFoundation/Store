import { createHash } from "node:crypto";
import { existsSync, lstatSync } from "node:fs";
import { readFile } from "node:fs/promises";
import { execFile as execFileCallback } from "node:child_process";
import { promisify } from "node:util";
import { dirname, relative, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";

import { reconcileOwnedOutputs, verifyOwnedOutputs } from "./generated-output-transaction.mjs";
import proseEdits from "./store6-prose-edits.json" with { type: "json" };
import agentDocsConfig from "./agent-docs/config.json" with { type: "json" };
import { pageIdentity, rewriteAgentLink, SITE_ORIGINS } from "./agent-docs/links.mjs";

const execFile = promisify(execFileCallback);
const ROOT = resolve(import.meta.dirname, "..");
const LOCK_PATH = resolve(ROOT, "evidence/T4-store6-source-lock.json");
const OWNED_TARGETS_PATH = "evidence/T4-owned-targets.json";
const OUTPUT_OWNER = "sync-store6-docs";
const GITHUB_ROOT = "https://github.com/MobileNativeFoundation/Store";
const GITHUB_BRANCH = "store6";
// Every link in llms.txt must stay on this site, so repository links map to the page on the topic.
const AGENT_INDEX_SITE_PAGES = new Map([
  [`${GITHUB_ROOT}/blob/store6/store6-swift/README.md`, "/docs/store6/guides/swift#use-the-swift-package"],
]);
const QUICKSTART_EXPERIMENTAL_QUOTE = [
  "> **Experimental.** `store6-mutations` is a separate artifact, and every public symbol is",
  "> `@ExperimentalStoreApi`. Add `org.mobilenativefoundation.store:store6-mutations`, on its own or",
  "> through the BOM in [Install](#install).",
  ">",
  "> The API of this module can change in any release.",
].join("\n");
const QUICKSTART_EXPERIMENTAL_CALLOUT = [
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
const IMPORTANT_DEFAULTS_EQUIVALENCE_QUOTE = [
  "> **Zero configuration and explicit expert configuration are identical in behavior.** Setting",
  "> the defaults by hand changes nothing observable. Both sides produce the same trace and the same",
  "> fetch count (`zeroConfig_and_expertConfig_observeIdenticalDefaults`). The equivalence covers",
  "> persistence, bookkeeper, freshness validator, idle cap, and dispatcher. It does not cover telemetry or",
  "> overlay, which are unset on both sides.",
].join("\n");
const IMPORTANT_DEFAULTS_EQUIVALENCE_CALLOUT = [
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

// MDX has no indented code blocks, so the compose stability snippet becomes two fenced blocks.
const COMPOSE_STABILITY_INDENTED_SNIPPET = [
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
const COMPOSE_STABILITY_FENCED_SNIPPET = [
  "```kotlin",
  "composeCompiler {",
  "    stabilityConfigurationFiles.add(",
  '        layout.projectDirectory.file("store6-stability.conf"),',
  "    )",
  "}",
  "```",
  "",
  "```text",
  "// store6-stability.conf  (mirror of the shipped file)",
  "org.mobilenativefoundation.store6.core.*",
  "org.mobilenativefoundation.store6.core.seam.*",
  "```",
].join("\n");

if (process.argv[1] && resolve(process.argv[1]) === resolve(fileURLToPath(import.meta.url))) {
  await run(parseArguments(process.argv.slice(2)));
}

async function run(options) {
  const lock = JSON.parse(await readFile(LOCK_PATH, "utf8"));
  const sourceRoot = resolve(options.sourceRoot);
  const outputs = await buildLockedOutputs(sourceRoot, lock);
  if (options.check) {
    await verifyOwnedOutputs({
      ledgerRelativePath: OWNED_TARGETS_PATH,
      outputs,
      owner: OUTPUT_OWNER,
      root: ROOT,
    });
    console.log(`checked ${outputs.size} locked Store6 outputs at ${lock.revision}`);
  } else {
    await writeStore6OutputTransaction(outputs);
    console.log(`synchronized ${outputs.size} locked Store6 outputs at ${lock.revision}`);
  }
}

async function buildLockedOutputs(sourceRoot, lock) {
  const inputs = await validateLockedInputs(sourceRoot, lock);
  const routeBySource = new Map(
    lock.sources
      .filter((entry) => entry.target.endsWith(".mdx"))
      .map((entry) => [
        resolve(sourceRoot, entry.path),
        `/${entry.target.slice("content/".length, -".mdx".length)}`,
      ]),
  );
  const outputs = new Map();
  for (const entry of lock.sources) {
    const sourcePath = resolve(sourceRoot, entry.path);
    const source = inputs.get(entry.path);
    if (entry.target.endsWith(".mdx")) {
      const transformed = transformMarkdownSource(source, sourcePath, sourceRoot, routeBySource);
      outputs.set(entry.target, transformed.output);
    } else if (entry.target === "public/llms.txt") {
      outputs.set(
        entry.target,
        ensureFinalNewline(rewriteAgentIndex(rewriteMarkdownLinks(source.replace(/\r\n/g, "\n"), sourcePath, sourceRoot, routeBySource))),
      );
    } else {
      throw new Error(`unsupported locked target: ${entry.target}`);
    }
  }
  if (outputs.size !== deriveStore6OwnedTargets(lock).length) {
    throw new Error("Store6 output census differs from the source lock");
  }
  return outputs;
}

export function deriveStore6OwnedTargets(lock) {
  if (!lock || !Array.isArray(lock.sources)) throw new Error("invalid Store6 source lock");
  const targets = lock.sources.map((entry) => entry.target).sort();
  if (new Set(targets).size !== targets.length) throw new Error("Store6 source lock has duplicate targets");
  return targets;
}

export function writeStore6OutputTransaction(outputs, options = {}) {
  return reconcileOwnedOutputs({
    ledgerRelativePath: options.ledgerRelativePath ?? OWNED_TARGETS_PATH,
    outputs,
    owner: OUTPUT_OWNER,
    root: options.root ?? ROOT,
    testHooks: options.testHooks,
  });
}

export function transformMarkdownSource(source, sourcePath, sourceRootValue, routes) {
  const normalized = source.replace(/\r\n/g, "\n");
  const sourceRelative = relative(sourceRootValue, sourcePath).split(sep).join("/");
  const publicationSafe = applyPublishedProseEdits(
    applyLockedPublicationTransforms(normalized, sourceRelative),
    sourceRelative,
  );
  const h1 = publicationSafe.match(/^#\s+([^\n]+)\n+/);
  if (!h1) throw new Error(`${sourceRelative}: expected one leading H1`);

  const title = h1[1].trim();
  let body = publicationSafe.slice(h1[0].length);
  body = body.replace(/<!--[\s\S]*?-->\s*/g, "");
  body = rewriteMarkdownLinks(body, sourcePath, sourceRootValue, routes);

  if (/^#\s+/m.test(removeFencedCode(body))) {
    throw new Error(`${sourceRelative}: body still contains an H1`);
  }

  return {
    output: `---\ntitle: ${JSON.stringify(title)}\n---\n\n${body.trim()}\n`,
    title,
  };
}

export function rewriteMarkdownLinks(source, sourcePath, sourceRootValue, routes) {
  return source.replace(/(!?\[[^\]]*\]\()([^)]+)(\))/g, (match, prefix, rawTarget, suffix) => {
    const target = rawTarget.trim();
    const titleSuffix = target.match(/\s+(?:"[^"]*"|'[^']*')$/)?.[0] ?? "";
    const destination = titleSuffix ? target.slice(0, -titleSuffix.length) : target;
    return `${prefix}${rewriteRepoUrl(destination, sourcePath, sourceRootValue, routes)}${titleSuffix}${suffix}`;
  });
}

export function rewriteAgentIndex(source) {
  const { origin } = agentDocsConfig;
  const identities = agentDocsConfig.pages.map(path => pageIdentity(path, origin));
  const routes = new Map(identities.map(identity => [identity.canonicalUrl, identity]));
  return source.replace(/(!?\[[^\]]*\]\()([^)]+)(\))/g, (_match, prefix, rawTarget, suffix) => {
    const target = rawTarget.trim();
    const titleSuffix = target.match(/\s+(?:"[^"]*"|'[^']*')$/)?.[0] ?? "";
    const linked = titleSuffix ? target.slice(0, -titleSuffix.length) : target;
    const destination = AGENT_INDEX_SITE_PAGES.get(linked) ?? linked;
    return `${prefix}${rewriteAgentLink(destination, `${origin}/llms.txt`, routes, origin)}${titleSuffix}${suffix}`;
  });
}

// Editorial changes belong to the publisher. Exact spans make source drift fail
// before generated files are written and keep code and source evidence intact.
export function applyPublishedProseEdits(source, sourceRelative, edits = proseEdits) {
  for (const { before, after } of edits[sourceRelative] ?? []) {
    if (!before || source.split(before).length - 1 !== 1) {
      throw new Error(`${sourceRelative}: prose edit boundary drift`);
    }
    source = source.replace(before, () => after);
  }
  return source;
}

export function rewriteRepoUrl(rawTarget, sourcePath, sourceRootValue, routes) {
  // Store6 sources link to site pages with a site origin so that the links also work on GitHub.
  const siteOrigin = SITE_ORIGINS.find((origin) => rawTarget.startsWith(`${origin}/`));
  if (siteOrigin) return rawTarget.slice(siteOrigin.length);
  if (rawTarget.startsWith("#") || rawTarget.startsWith("/") || /^(?:https?|mailto|tel):/i.test(rawTarget)) {
    return rawTarget;
  }

  const boundary = rawTarget.search(/[?#]/);
  const pathPart = boundary === -1 ? rawTarget : rawTarget.slice(0, boundary);
  const suffix = boundary === -1 ? "" : rawTarget.slice(boundary);
  const resolved = resolve(dirname(sourcePath), pathPart);
  const route = routes.get(resolved);
  if (route) return `${route}${suffix}`;

  if (!isWithin(sourceRootValue, resolved) || !existsSync(resolved)) {
    throw new Error(`${relative(sourceRootValue, sourcePath)}: unresolved relative link ${rawTarget}`);
  }

  const repositoryPath = relative(sourceRootValue, resolved).split(sep).join("/");
  const kind = lstatSync(resolved).isDirectory() ? "tree" : "blob";
  return `${GITHUB_ROOT}/${kind}/${GITHUB_BRANCH}/${repositoryPath}${suffix}`;
}

export function applyLockedPublicationTransforms(source, sourceRelative) {
  if (sourceRelative === "docs/store6/quickstart.md") {
    return applyExactPublicationBlock(
      source,
      sourceRelative,
      QUICKSTART_EXPERIMENTAL_QUOTE,
      QUICKSTART_EXPERIMENTAL_CALLOUT,
    );
  }
  if (sourceRelative === "docs/store6/important-defaults.md") {
    return applyExactPublicationBlock(
      source,
      sourceRelative,
      IMPORTANT_DEFAULTS_EQUIVALENCE_QUOTE,
      IMPORTANT_DEFAULTS_EQUIVALENCE_CALLOUT,
    );
  }
  if (sourceRelative === "compose/README.md") {
    return applyExactPublicationBlock(
      source,
      sourceRelative,
      COMPOSE_STABILITY_INDENTED_SNIPPET,
      COMPOSE_STABILITY_FENCED_SNIPPET,
    );
  }
  return source;
}

function applyExactPublicationBlock(source, sourceRelative, legacyBlock, currentBlock) {
  const legacyCount = source.split(legacyBlock).length - 1;
  const currentCount = source.split(currentBlock).length - 1;
  if (legacyCount === 1 && currentCount === 0) return source.replace(legacyBlock, currentBlock);
  if (legacyCount === 0 && currentCount === 1) return source;
  throw new Error(`${sourceRelative}: publication transform boundary drift`);
}

async function validateLockedInputs(sourceRootValue, sourceLock) {
  if (!sourceLock || sourceLock.schemaVersion !== 1 || !Array.isArray(sourceLock.sources)) {
    throw new Error("invalid Store6 source lock");
  }
  if (!existsSync(sourceRootValue) || !lstatSync(sourceRootValue).isDirectory()) {
    throw new Error("--source-root must identify a Store6 checkout directory");
  }

  const { stdout } = await execFile("git", ["-C", sourceRootValue, "rev-parse", "HEAD"]);
  const revision = stdout.trim();
  if (revision !== sourceLock.revision) {
    throw new Error(`Store6 revision mismatch: expected ${sourceLock.revision}, got ${revision}`);
  }

  const result = new Map();
  for (const entry of sourceLock.sources) {
    if (!entry || typeof entry.path !== "string" || typeof entry.target !== "string") {
      throw new Error("invalid Store6 source lock entry");
    }
    const sourcePath = resolve(sourceRootValue, entry.path);
    if (!isWithin(sourceRootValue, sourcePath)) throw new Error(`locked source escapes checkout: ${entry.path}`);
    const stat = lstatSync(sourcePath);
    if (!stat.isFile() || stat.isSymbolicLink()) throw new Error(`locked source is not a regular file: ${entry.path}`);
    const source = await readFile(sourcePath, "utf8");
    const digest = sha256(source);
    if (digest !== entry.sha256) {
      throw new Error(`Store6 source hash mismatch for ${entry.path}: expected ${entry.sha256}, got ${digest}`);
    }
    if (entry.markdownLinkCount !== undefined && countMarkdownLinks(source) !== entry.markdownLinkCount) {
      throw new Error(`Store6 Markdown link inventory differs for ${entry.path}`);
    }
    result.set(entry.path, source);
  }
  return result;
}

function parseArguments(argumentsList) {
  let sourceRootValue;
  let check = false;
  for (let index = 0; index < argumentsList.length; index += 1) {
    const argument = argumentsList[index];
    if (argument === "--source-root") {
      sourceRootValue = argumentsList[index + 1];
      index += 1;
    } else if (argument === "--check") {
      check = true;
    } else {
      throw new Error(`unknown argument: ${argument}`);
    }
  }
  if (!sourceRootValue) throw new Error("usage: sync-store6-docs.mjs --source-root <checkout> [--check]");
  return { check, sourceRoot: sourceRootValue };
}

function removeFencedCode(source) {
  return source.replace(/^\s*(`{3,}|~{3,})[^\n]*\n[\s\S]*?^\s*\1\s*$/gm, "");
}

function isWithin(root, path) {
  const relativePath = relative(root, path);
  return relativePath !== "" && !relativePath.startsWith(`..${sep}`) && relativePath !== "..";
}

function ensureFinalNewline(source) {
  return `${source.trimEnd()}\n`;
}

function countMarkdownLinks(source) {
  return [...source.matchAll(/!?\[[^\]]*\]\([^)]+\)/g)].length;
}

function sha256(value) {
  return createHash("sha256").update(value).digest("hex");
}
