import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { lstat, readFile, readdir, realpath } from "node:fs/promises";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { parseArgs } from "node:util";

import { load } from "cheerio";

const defaultRepoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const canonicalSiteOrigin = "https://store.mobilenativefoundation.org";
const localReferenceOrigin = "https://reference.invalid";
const stockKotlinPlaygroundScript =
  "https://unpkg.com/kotlin-playground@1/dist/playground.min.js";
// main.js differs from stock Dokka only by the reviewed Hugeicons substitutions
// in sync-reference-icons.mjs; every other executable byte remains upstream.
const approvedStockDokkaScriptSha256 = Object.freeze({
  "store6-core/scripts/main.js": "f864ae3f272fbc128b184c9669ca50bdde18a0692907bdc613f0cf07472dd1cf",
  "store6-core/scripts/navigation-loader.js": "10880a206be17a3f5f2bb61af7fb2c83ba2ef1939477870badb08e02c3062868",
  "store6-core/scripts/platform-content-handler.js": "62da13cd4807ecc5ff9b18cb9f5dbb7cb3c0f7f8681cf1651ff0a96b135cb987",
  "store6-core/scripts/prism.js": "73995d49b765f3938d508a956eba6f74fead5133b78c2a351f6da226c8b93290",
  "store6-core/scripts/safe-local-storage_blocking.js": "259d21ed2a2d01a0cb5ae9fb1fcc4ec0851c8950e19994f29aeb745b03bad294",
  "store6-core/scripts/sourceset_dependencies.js": "b8b80dbd67e158a3c79f068f2acadbb58adea5f404ab6ecef4084b8d26b52215",
  "store6-core/ui-kit/ui-kit.min.js": "850086e62c237c4137fb8cbda71662c3dabe886b4507cd862164bfe69103c914",
  "store6-mutations/scripts/main.js": "f864ae3f272fbc128b184c9669ca50bdde18a0692907bdc613f0cf07472dd1cf",
  "store6-mutations/scripts/navigation-loader.js": "10880a206be17a3f5f2bb61af7fb2c83ba2ef1939477870badb08e02c3062868",
  "store6-mutations/scripts/platform-content-handler.js": "62da13cd4807ecc5ff9b18cb9f5dbb7cb3c0f7f8681cf1651ff0a96b135cb987",
  "store6-mutations/scripts/prism.js": "73995d49b765f3938d508a956eba6f74fead5133b78c2a351f6da226c8b93290",
  "store6-mutations/scripts/safe-local-storage_blocking.js": "259d21ed2a2d01a0cb5ae9fb1fcc4ec0851c8950e19994f29aeb745b03bad294",
  "store6-mutations/scripts/sourceset_dependencies.js": "9052b52386e990b93f3d9af40e2ccfb6084518ecec86efbdedf39282a6cceb9a",
  "store6-mutations/ui-kit/ui-kit.min.js": "850086e62c237c4137fb8cbda71662c3dabe886b4507cd862164bfe69103c914",
});
const approvedDokkaScriptPaths = new Set(
  Object.keys(approvedStockDokkaScriptSha256).map((key) => key.slice(key.indexOf("/") + 1)),
);
const approvedDokkaScriptBasenames = new Set(
  [...approvedDokkaScriptPaths].map((scriptPath) => path.posix.basename(scriptPath)),
);
const moduleContracts = [
  {
    siblingHref: "/reference/store6-mutations/index.html",
    slug: "store6-core",
  },
  {
    siblingHref: "/reference/store6-core/index.html",
    slug: "store6-mutations",
  },
];
const internalTrackerPattern = new RegExp(
  `\\b(?:${["ST", "ORE"].join("")}-\\d+|${["T", "6"].join("")}[ab]?|${[
    "Lin",
    "ear",
  ].join("")})\\b`,
);
const durablePublicSurfacePatterns = [
  internalTrackerPattern,
  /\b(?:TD|FS|RISK|RD)-\d+\b/,
  /\bD\d+\s*=\s*[A-Za-z]\b/,
  /docs\/v6\//,
  /\bIssue 0\d\d\b/,
];
const localPrivateFilesystemPathPattern =
  /(?:\/(?:Users|private|tmp)\/|[A-Za-z]:[\\/]+Users[\\/]+|file:\/\/)/i;
const executableAssetExtensionPattern =
  /\.(?:js|mjs|cjs|jsx|ts|tsx|wasm|sh|bash|zsh|fish|command|bat|cmd|ps1|py|pyc|rb|pl|php|cgi|exe|com|dll|dylib|so|jar|class|dex|apk|ipa|app)$/i;
const strictUtf8Decoder = new TextDecoder("utf-8", { fatal: true });
const placeholderReferencePattern =
  /API Reference Unavailable|This page is not generated API documentation|Generated API documentation is currently unavailable|replace its placeholder directory/i;
const inlineDokkaBootstraps = [
  /^\s*document\s*\.\s*documentElement\s*\.\s*classList\s*\.\s*replace\s*\(\s*"no-js"\s*,\s*"js"\s*\)\s*;?\s*$/,
  /^\s*var\s+pathToRoot\s*=\s*"(?:\.\.\/)*"\s*;?\s*$/,
];
const stockDokkaDarkModeBootstrap = `const storage = localStorage.getItem("dokka-dark-mode")
if (storage == null) {
    const osDarkSchemePreferred = window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches
    if (osDarkSchemePreferred === true) {
        document.getElementsByTagName("html")[0].classList.add("theme-dark")
    }
} else {
    const savedDarkMode = JSON.parse(storage)
    if(savedDarkMode === true) {
        document.getElementsByTagName("html")[0].classList.add("theme-dark")
    }
}`;
const stockDokkaV2DarkModeBootstrap = `const storage = localStorage.getItem("dokka-dark-mode")
if (storage == null) {
    const osDarkSchemePreferred = window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches
    if (osDarkSchemePreferred === true) {
        document.getElementsByTagName("html")[0].classList.add("theme-dark")
    }
} else {
    const savedDarkMode = JSON.parse(storage)
    if (savedDarkMode === true) {
        document.getElementsByTagName("html")[0].classList.add("theme-dark")
    }
}`;
const normalizedStockInlineDokkaScripts = new Set([
  normalizeInlineScript(stockDokkaDarkModeBootstrap),
  normalizeInlineScript(stockDokkaV2DarkModeBootstrap),
]);

// Candidate resource contract from the supported Store6 Dokka customization proposal.
// Updating these hashes requires reviewing regenerated CSS/logo against that source.
const tidalAssetSha256 = Object.freeze({
  "styles/store-reference.css": "4ef8bbdd7f9e10add671f7e625c3e615c9e802d32b338699b1edf2d5484e2d9a",
  "images/logo-icon.svg": "db0f47312813ca7786d5e05b63035495b654dfd3275ed95b28c40d9fd4f481c6",
});

export async function verifyReferenceTree({ root = defaultRepoRoot, theme = "legacy" } = {}) {
  assert.ok(["legacy", "tidal"].includes(theme), `unsupported reference theme: ${theme}`);
  const repoRoot = path.resolve(root);
  const repoRootReal = await realpath(repoRoot);
  const publicRoot = path.join(repoRoot, "public");
  const publicRootReal = await assertOwnedDirectory({
    containmentRoot: repoRootReal,
    repoRoot,
    target: publicRoot,
  });
  const referenceRoot = path.join(publicRoot, "reference");
  const referenceRootReal = await assertOwnedDirectory({
    containmentRoot: publicRootReal,
    repoRoot,
    target: referenceRoot,
  });
  let htmlFilesChecked = 0;
  let referenceFiles = 0;
  let scriptsChecked = 0;
  let customThemePagesChecked = 0;

  for (const contract of moduleContracts) {
    const moduleRoot = path.join(referenceRoot, contract.slug);
    const moduleRootReal = await assertOwnedDirectory({
      containmentRoot: referenceRootReal,
      repoRoot,
      target: moduleRoot,
    });
    await assertOwnedRegularFile({
      containmentRoot: moduleRootReal,
      repoRoot,
      target: path.join(moduleRoot, "index.html"),
    });
    const files = await collectModuleFiles(moduleRoot, repoRoot);
    referenceFiles += files.length;

    const entrypoint = files.find(({ relative }) => relative === "index.html");
    assert.notEqual(
      entrypoint,
      undefined,
      `public/reference/${contract.slug}/index.html must be an existing regular file`,
    );

    let entrypointDetails;
    for (const file of files.filter(({ relative }) => relative.endsWith(".html"))) {
      const details = await verifyHtmlFile({
        theme,
        absoluteFile: file.absolute,
        moduleRoot,
        moduleRootReal,
        moduleSlug: contract.slug,
        relativeFile: file.relative,
        repoRoot,
      });
      htmlFilesChecked += 1;
      scriptsChecked += details.scriptsChecked;
      customThemePagesChecked += details.customThemeChecked ? 1 : 0;
      if (file.relative === "index.html") entrypointDetails = details;
    }

    for (const file of files) {
      await verifyGeneratedAsset({ file, moduleSlug: contract.slug, repoRoot });
    }

    assert.notEqual(entrypointDetails, undefined, `${contract.slug}/index.html must be HTML`);
    verifyEntrypoint({ contract, details: entrypointDetails });
  }

  await verifyIntegrationInvariants(repoRoot);

  return {
    verificationMode: theme === "tidal" ? "tidal-customization" : "legacy-integrity",
    customThemePagesChecked,
    htmlFilesChecked,
    moduleRootsChecked: moduleContracts.length,
    referenceFiles,
    scriptsChecked,
  };
}

async function assertOwnedDirectory({ containmentRoot, repoRoot, target }) {
  const label = toRepoRelative(repoRoot, target);
  const metadata = await lstatOrNull(target);
  assert.notEqual(metadata, null, `${label} must be an existing directory`);
  assert.equal(metadata.isSymbolicLink(), false, `${label} must not be a symlink`);
  assert.equal(metadata.isDirectory(), true, `${label} must be a directory`);
  const resolved = await realpath(target);
  assertRealpathContained(containmentRoot, resolved, label);
  return resolved;
}

async function assertOwnedRegularFile({ containmentRoot, repoRoot, target }) {
  const label = toRepoRelative(repoRoot, target);
  const metadata = await lstatOrNull(target);
  assert.notEqual(metadata, null, `${label} must be an existing regular file`);
  assert.equal(metadata.isSymbolicLink(), false, `${label} must not be a symlink`);
  assert.equal(metadata.isFile(), true, `${label} must be a regular file`);
  const resolved = await realpath(target);
  assertRealpathContained(containmentRoot, resolved, label);
  return resolved;
}

async function collectModuleFiles(moduleRoot, repoRoot) {
  const files = [];

  async function walk(directory, relativeDirectory = "") {
    const entries = await readdir(directory, { withFileTypes: true });
    entries.sort(({ name: left }, { name: right }) => left.localeCompare(right));

    for (const entry of entries) {
      const relative = path.posix.join(relativeDirectory, entry.name);
      const absolute = path.join(directory, entry.name);
      const label = toRepoRelative(repoRoot, absolute);
      const metadata = await lstat(absolute);

      assert.equal(metadata.isSymbolicLink(), false, `${label} must not be a symlink`);
      if (metadata.isDirectory()) {
        await walk(absolute, relative);
        continue;
      }

      assert.equal(metadata.isFile(), true, `${label} must be a regular file`);
      files.push({ absolute, mode: metadata.mode, relative });
    }
  }

  await walk(moduleRoot);
  return files;
}

async function verifyGeneratedAsset({ file, moduleSlug, repoRoot }) {
  const label = toRepoRelative(repoRoot, file.absolute);
  const bytes = await readFile(file.absolute);
  assert.equal((file.mode & 0o111) === 0, true, `unexpected executable asset ${label}`);
  if (file.relative.endsWith(".js")) {
    verifyStockDokkaScript({ bytes, label, moduleSlug, relativePath: file.relative });
  } else {
    assert.equal(
      executableAssetExtensionPattern.test(file.relative),
      false,
      `unexpected executable asset ${label}`,
    );
  }

  let source;
  try {
    source = strictUtf8Decoder.decode(bytes);
  } catch {
    return;
  }

  assert.equal(
    /\bdata-unresolved-link\b/i.test(source),
    false,
    `data-unresolved-link found in generated text asset ${label}`,
  );
  assert.equal(
    placeholderReferencePattern.test(source),
    false,
    `placeholder reference notice found in generated text asset ${label}`,
  );
  for (const pattern of durablePublicSurfacePatterns) {
    assert.equal(
      pattern.test(source),
      false,
      `durable public-surface token ${pattern.source} found in ${label}`,
    );
  }
  assert.equal(
    localPrivateFilesystemPathPattern.test(source),
    false,
    `local or private filesystem path found in ${label}`,
  );
}

function verifyStockDokkaScript({ bytes, label, moduleSlug, relativePath }) {
  const expectedSha256 = approvedStockDokkaScriptSha256[`${moduleSlug}/${relativePath}`];
  assert.notEqual(expectedSha256, undefined, `unexpected executable asset ${label}`);
  const actualSha256 = createHash("sha256").update(bytes).digest("hex");
  assert.equal(
    actualSha256,
    expectedSha256,
    `stock Dokka script integrity mismatch in ${label}`,
  );
}

async function verifyHtmlFile({
  theme,
  absoluteFile,
  moduleRoot,
  moduleRootReal,
  moduleSlug,
  relativeFile,
  repoRoot,
}) {
  const label = toRepoRelative(repoRoot, absoluteFile);
  const html = await readFile(absoluteFile, "utf8");
  const $ = load(html);

  assert.equal(
    /\bdata-unresolved-link\b/i.test(html),
    false,
    `data-unresolved-link found in ${label}`,
  );
  assert.equal(
    placeholderReferencePattern.test(html),
    false,
    `placeholder reference notice found in ${label}`,
  );
  assert.equal(
    internalTrackerPattern.test(html),
    false,
    `internal tracker vocabulary found in ${label}`,
  );
  assert.equal($("base").length, 0, `base element is not allowed in ${label}`);

  for (const element of $("*").toArray()) {
    for (const [attribute, value] of Object.entries(element.attribs ?? {})) {
      if (!/^on[a-z]/i.test(attribute)) continue;
      assert.equal(
        isApprovedDokkaEventHandler({ attribute, element, moduleSlug, relativeFile, value }),
        true,
        `inline event handler ${attribute} found in ${label}`,
      );
    }
  }

  const localAnchorPaths = new Set();
  for (const element of $("a[href]").toArray()) {
    const href = $(element).attr("href");
    const localPath = await verifyAnchor({
      href,
      label,
      moduleRoot,
      moduleRootReal,
      moduleSlug,
      relativeFile,
    });
    if (localPath !== null) localAnchorPaths.add(localPath);
  }

  const scripts = $("script").toArray();
  for (const element of scripts) {
    await verifyScript({
      $,
      element,
      label,
      moduleRoot,
      moduleRootReal,
      moduleSlug,
      relativeFile,
    });
  }

  let customThemeChecked = false;
  if (theme === "tidal") {
    if (relativeFile === "navigation.html") {
      assert.doesNotMatch(html, /<(?:html|head|body)(?:\s|>)/i,
        `Tidal navigation fragment must not contain a full document in ${label}`);
    } else {
      await verifyTidalPage({ $, label, moduleRoot, moduleRootReal, moduleSlug, relativeFile });
      customThemeChecked = true;
    }
  }

  return {
    customThemeChecked,
    localAnchorPaths,
    scriptsChecked: scripts.length,
    title: $("title").first().text().replace(/\s+/g, " ").trim(),
  };
}

async function verifyTidalPage({ $, label, moduleRoot, moduleRootReal, moduleSlug, relativeFile }) {
  const fail = detail => `Tidal ${detail} in ${label}`;
  function required(selector) {
    const element = $(selector);
    assert.equal(element.length, 1, fail(`requires one ${selector}`));
    for (const ancestor of element.parents().addBack().toArray()) {
      const node = $(ancestor);
      assert.equal(node.is("[hidden], [inert], [disabled], [aria-hidden=true], [aria-disabled=true]"),
        false, fail(`hidden or disabled ${selector}`));
      assert.doesNotMatch(node.attr("style") ?? "",
        /(?:display\s*:\s*none|visibility\s*:\s*(?:hidden|collapse)|opacity\s*:\s*0(?:[;\s]|$))/i,
        fail(`hidden ${selector}`));
    }
    return element;
  }
  required('header#navigation-wrapper[role="banner"]');
  const guide = required("#navigation-wrapper a#homepage-link");
  assert.equal(guide.attr("href"), "/docs/store6/overview", fail("guide target must be exact /docs/store6/overview"));
  assert.equal(guide.attr("aria-label"), "Store 6 guide", fail("guide accessible name"));
  assert.equal(guide.text().trim(), "Store guide", fail("guide visible text"));
  assert.equal(guide.attr("target") ?? "_self", "_self", fail("guide must stay in the current browsing context"));
  assert.equal(guide.is("[download], [tabindex='-1']"), false, fail("guide must remain navigable"));

  const identity = required("#navigation-wrapper a.library-name--link");
  assert.equal(identity.text().trim(), moduleSlug, fail("module identity"));
  const expectedRoot = path.posix.relative(path.posix.dirname(relativeFile), "index.html");
  assert.equal(identity.attr("href"), expectedRoot, fail("module identity root target"));
  required('#navigation-wrapper button#theme-toggle-button[type="button"]');
  required('#navigation-wrapper #searchBar[role="button"]');
  required('#navigation-wrapper button#toc-toggle[type="button"]');
  required('#navigation-wrapper #filter-section');
  assert.ok($('#filter-section button.platform-selector[data-filter][aria-pressed]').length > 0,
    fail("platform selectors missing"));
  required('#filter-section [role="combobox"][aria-controls="platform-tags-listbox"][aria-haspopup="listbox"]');
  required('#filter-section #platform-tags-listbox[role="listbox"]');
  assert.ok($('#platform-tags-listbox input[type="checkbox"][data-filter]').length > 0,
    fail("platform filter inputs missing"));
  required('nav#leftColumn');
  required('#leftColumn #toc-listbox[role="listbox"]');
  required('#leftColumn #sideMenu');
  required('#main[role="main"]');
  required('#main .breadcrumbs');
  assert.ok(required('.footer--content').text().includes("Store 6 API reference"), fail("Store footer identity"));

  const context = { label, moduleRoot, moduleRootReal, moduleSlug, relativeFile };
  async function assetTarget(href, expected) {
    assert.ok(href && !href.includes("?") && !href.includes("#"), fail(`asset target ${expected}`));
    const target = await resolveRelativeTarget({ ...context, href, kind: "Tidal asset" });
    assert.equal(target.pathname, `/reference/${moduleSlug}/${expected}`, fail(`asset must resolve to ${expected}`));
    assert.ok(target.metadata.isFile(), fail(`asset must be a regular file: ${expected}`));
    return target;
  }
  for (const asset of ["styles/style.css", "styles/main.css", "ui-kit/ui-kit.min.css", "styles/store-reference.css"]) {
    const stylesheet = required(`head link[href$="${asset}"]`);
    assert.equal(stylesheet.attr("rel")?.toLowerCase(), "stylesheet", fail(`stylesheet is not loaded: ${asset}`));
    assert.equal(stylesheet.attr("media") ?? "all", "all", fail(`stylesheet must apply to all media: ${asset}`));
    const target = await assetTarget(stylesheet.attr("href"), asset);
    if (asset in tidalAssetSha256) {
      assert.equal(createHash("sha256").update(await readFile(target.absolute)).digest("hex"),
        tidalAssetSha256[asset], fail(`asset integrity mismatch: ${asset}`));
    }
  }
  const icon = required('head link[rel="icon"]');
  const logo = await assetTarget(icon.attr("href"), "images/logo-icon.svg");
  assert.equal(createHash("sha256").update(await readFile(logo.absolute)).digest("hex"),
    tidalAssetSha256["images/logo-icon.svg"], fail("asset integrity mismatch: images/logo-icon.svg"));
  for (const scriptPath of approvedDokkaScriptPaths) {
    assert.equal($(`script[src$="${scriptPath}"]`).length, 1, fail(`stock script must remain loaded: ${scriptPath}`));
  }
}

function isApprovedDokkaEventHandler({ attribute, element, moduleSlug, relativeFile, value }) {
  if (attribute !== "onclick" || element.tagName !== "button" || relativeFile !== "navigation.html") {
    return false;
  }
  const prefix = `window.handleTocButtonClick(event, '${moduleSlug}-nav-submenu`;
  if (!value.startsWith(prefix) || !value.endsWith("')")) return false;
  const suffix = value.slice(prefix.length, -2);
  return suffix === "" || /^(?:-\d+)+$/.test(suffix);
}

function verifyEntrypoint({ contract, details }) {
  const label = `public/reference/${contract.slug}/index.html`;
  assert.notEqual(details.title, "", `${label} title must be nonempty`);
  assert.equal(
    normalizeModuleName(details.title).includes(normalizeModuleName(contract.slug)),
    true,
    `${label} title must identify ${contract.slug}`,
  );

  for (const requiredHref of [contract.siblingHref, "/docs", "/docs/store6/overview"]) {
    assert.equal(
      details.localAnchorPaths.has(requiredHref),
      true,
      `${label} must contain required link ${requiredHref}`,
    );
  }
}

async function verifyAnchor({
  href,
  label,
  moduleRoot,
  moduleRootReal,
  moduleSlug,
  relativeFile,
}) {
  const source = href.trim();
  if (source.startsWith("#")) return null;

  if (source.startsWith("//") || source.includes("\\")) {
    assert.fail(`unsafe anchor href ${JSON.stringify(href)} in ${label}`);
  }

  if (hasExplicitScheme(source)) {
    const target = parseUrl(source, `unsafe anchor href ${JSON.stringify(href)} in ${label}`);
    assert.equal(
      target.protocol,
      "https:",
      `unsafe anchor href ${JSON.stringify(href)} in ${label}; external anchors require https:`,
    );
    if (target.origin === canonicalSiteOrigin) {
      assert.equal(
        target.username === "" && target.password === "",
        true,
        `unsafe anchor href ${JSON.stringify(href)} in ${label}`,
      );
      const pathname = decodedNormalizedPathname(
        target.pathname,
        `unsafe anchor href ${JSON.stringify(href)} in ${label}`,
      );
      assert.equal(
        pathname,
        target.pathname,
        `unsafe anchor href ${JSON.stringify(href)} in ${label}`,
      );
      assert.equal(
        isAllowedSitePath(pathname),
        true,
        `unsafe anchor href ${JSON.stringify(href)} in ${label}`,
      );
      return pathname;
    }
    return null;
  }

  if (source.startsWith("/")) {
    const target = parseUrl(
      source,
      `unsafe anchor href ${JSON.stringify(href)} in ${label}`,
      `${localReferenceOrigin}/`,
    );
    const pathname = decodedNormalizedPathname(
      target.pathname,
      `unsafe anchor href ${JSON.stringify(href)} in ${label}`,
    );
    assert.equal(
      pathname,
      target.pathname,
      `unsafe anchor href ${JSON.stringify(href)} in ${label}`,
    );
    assert.equal(
      isAllowedSitePath(pathname),
      true,
      `unsafe anchor href ${JSON.stringify(href)} in ${label}`,
    );
    return pathname;
  }

  const target = await resolveRelativeTarget({
    href: source,
    kind: "relative anchor",
    label,
    moduleRoot,
    moduleRootReal,
    moduleSlug,
    relativeFile,
  });
  if (target.metadata.isDirectory()) {
    const indexFile = path.join(target.absolute, "index.html");
    const indexMetadata = await lstatOrNull(indexFile);
    assert.notEqual(
      indexMetadata,
      null,
      `relative anchor directory target is missing index.html for ${JSON.stringify(href)} in ${label}`,
    );
    assert.equal(
      indexMetadata.isSymbolicLink(),
      false,
      `relative anchor directory index must not be a symlink for ${JSON.stringify(href)} in ${label}`,
    );
    assert.equal(
      indexMetadata.isFile(),
      true,
      `relative anchor directory index must be a regular file for ${JSON.stringify(href)} in ${label}`,
    );
  } else {
    assert.equal(
      target.metadata.isFile(),
      true,
      `relative anchor target must be a regular file for ${JSON.stringify(href)} in ${label}`,
    );
  }
  return target.pathname;
}

async function verifyScript({
  $,
  element,
  label,
  moduleRoot,
  moduleRootReal,
  moduleSlug,
  relativeFile,
}) {
  const sourceAttribute = $(element).attr("src");
  const body = $(element).html() ?? "";

  if (sourceAttribute === undefined) {
    assert.equal(
      inlineDokkaBootstraps.some((pattern) => pattern.test(body)) ||
        normalizedStockInlineDokkaScripts.has(normalizeInlineScript(body)),
      true,
      `inline script in ${label} is not an approved Dokka bootstrap`,
    );
    return;
  }

  assert.equal(
    body.trim(),
    "",
    `script with src ${JSON.stringify(sourceAttribute)} in ${label} must not have inline content`,
  );
  const source = sourceAttribute.trim();
  if (hasExplicitScheme(source) || source.startsWith("//")) {
    assert.equal(
      source,
      stockKotlinPlaygroundScript,
      `external script ${JSON.stringify(sourceAttribute)} in ${label} is not approved`,
    );
    return;
  }

  assert.equal(
    source.startsWith("/") || source.includes("\\"),
    false,
    `local script ${JSON.stringify(sourceAttribute)} in ${label} must use a relative source`,
  );
  const target = await resolveRelativeTarget({
    href: source,
    kind: "local script",
    label,
    moduleRoot,
    moduleRootReal,
    moduleSlug,
    relativeFile,
  });
  assert.equal(
    target.metadata.isFile(),
    true,
    `local script ${JSON.stringify(sourceAttribute)} in ${label} must resolve to a regular file`,
  );
  const basename = path.posix.basename(target.pathname);
  assert.equal(
    basename.endsWith(".js") && approvedDokkaScriptBasenames.has(basename),
    true,
    `local script basename ${JSON.stringify(basename)} in ${label} is not approved`,
  );
  const moduleRelativePath = target.pathname.slice(`/reference/${moduleSlug}/`.length);
  assert.equal(
    approvedDokkaScriptPaths.has(moduleRelativePath),
    true,
    `local script must resolve to an approved canonical module script path in ${label}`,
  );
  verifyStockDokkaScript({
    bytes: await readFile(target.absolute),
    label: `public/reference/${moduleSlug}/${moduleRelativePath}`,
    moduleSlug,
    relativePath: moduleRelativePath,
  });
}

async function resolveRelativeTarget({
  href,
  kind,
  label,
  moduleRoot,
  moduleRootReal,
  moduleSlug,
  relativeFile,
}) {
  const pageUrl = new URL(`${localReferenceOrigin}/`);
  pageUrl.pathname = `/reference/${moduleSlug}/${relativeFile}`;
  const target = parseUrl(href, `unsafe ${kind} ${JSON.stringify(href)} in ${label}`, pageUrl);
  assert.equal(
    target.origin,
    localReferenceOrigin,
    `unsafe ${kind} ${JSON.stringify(href)} in ${label}`,
  );

  const pathname = decodedNormalizedPathname(
    target.pathname,
    `unsafe ${kind} ${JSON.stringify(href)} in ${label}`,
  );
  const moduleUrlRoot = `/reference/${moduleSlug}`;
  assert.equal(
    pathname === moduleUrlRoot || pathname.startsWith(`${moduleUrlRoot}/`),
    true,
    `${kind} escapes ${moduleSlug}: ${JSON.stringify(href)} in ${label}`,
  );

  const relativeTarget = pathname.slice(moduleUrlRoot.length).replace(/^\/+/, "");
  const absolute = path.resolve(moduleRoot, ...relativeTarget.split("/").filter(Boolean));
  const filesystemRelative = path.relative(moduleRoot, absolute);
  assert.equal(
    filesystemRelative === ".." ||
      filesystemRelative.startsWith(`..${path.sep}`) ||
      path.isAbsolute(filesystemRelative),
    false,
    `${kind} escapes ${moduleSlug}: ${JSON.stringify(href)} in ${label}`,
  );

  const metadata = await lstatOrNull(absolute);
  assert.notEqual(
    metadata,
    null,
    `${kind} target is missing for ${JSON.stringify(href)} in ${label}`,
  );
  assert.equal(
    metadata.isSymbolicLink(),
    false,
    `${kind} target must not be a symlink for ${JSON.stringify(href)} in ${label}`,
  );
  const resolved = await realpath(absolute);
  assertRealpathContained(moduleRootReal, resolved, `${kind} target ${JSON.stringify(href)}`);
  return { absolute, metadata, pathname };
}

function normalizeInlineScript(source) {
  return source
    .replace(/\r\n?/g, "\n")
    .split("\n")
    .map((line) => line.trim())
    .filter(Boolean)
    .join("\n");
}

function decodedNormalizedPathname(pathname, failureMessage) {
  let decoded = pathname;
  for (let pass = 0; pass < 5; pass += 1) {
    let next;
    try {
      next = decodeURIComponent(decoded);
    } catch {
      assert.fail(failureMessage);
    }
    if (next === decoded) {
      assert.equal(decoded.includes("\0"), false, failureMessage);
      return path.posix.normalize(decoded);
    }
    decoded = next;
  }
  assert.fail(failureMessage);
}

function isAllowedSitePath(pathname) {
  if (pathname === "/docs" || pathname.startsWith("/docs/")) return true;
  return moduleContracts.some(({ slug }) => {
    const root = `/reference/${slug}`;
    return pathname === root || pathname.startsWith(`${root}/`);
  });
}

function hasExplicitScheme(value) {
  return /^[a-z][a-z\d+.-]*:/i.test(value);
}

function parseUrl(value, failureMessage, base) {
  try {
    return base === undefined ? new URL(value) : new URL(value, base);
  } catch {
    assert.fail(failureMessage);
  }
}

function normalizeModuleName(value) {
  return value
    .normalize("NFKD")
    .replace(/\p{Mark}/gu, "")
    .toLowerCase()
    .replace(/[^a-z\d]+/g, "");
}

function assertRealpathContained(containmentRoot, target, label) {
  const relative = path.relative(containmentRoot, target);
  assert.equal(
    relative === ".." || relative.startsWith(`..${path.sep}`) || path.isAbsolute(relative),
    false,
    `${label} realpath must remain within ${containmentRoot}`,
  );
}

async function verifyIntegrationInvariants(repoRoot) {
  const navSource = await readFile(path.join(repoRoot, "lib", "nav.ts"), "utf8");
  assert.match(
    navSource,
    /href:\s*["']\/reference\/store6-core\/index\.html["'],\s*label:\s*["']Reference["']/,
    "lib/nav.ts must retain the Reference href",
  );

  for (const relativePath of [
    "public/reference/index.html",
    "app/reference",
    "app/reference-note",
  ]) {
    const target = path.join(repoRoot, ...relativePath.split("/"));
    assert.equal(
      await lstatOrNull(target),
      null,
      `forbidden shadow route must remain absent: ${relativePath}`,
    );
  }

  const nextConfig = await readFile(path.join(repoRoot, "next.config.mjs"), "utf8");
  // legacy-redirects.test.mjs checks that the previous site's redirects leave /reference alone.
  const otherConfig = nextConfig.replace("async redirects() {\n    return legacyRedirects(previousUrls);\n  },", "");
  assert.equal(
    /\bredirects\s*(?:\(|:)/.test(otherConfig),
    false,
    "reference integration must not add a redirect",
  );
}

async function lstatOrNull(target) {
  try {
    return await lstat(target);
  } catch (error) {
    if (error?.code === "ENOENT") return null;
    throw error;
  }
}

function toRepoRelative(repoRoot, target) {
  return path.relative(repoRoot, target).split(path.sep).join("/");
}

const invokedPath = process.argv[1] === undefined ? null : path.resolve(process.argv[1]);
if (invokedPath === fileURLToPath(import.meta.url)) {
  const { values } = parseArgs({
    options: { root: { type: "string" }, theme: { type: "string" } },
    strict: true,
    allowPositionals: false,
  });
  console.log(JSON.stringify(await verifyReferenceTree(values)));
}
