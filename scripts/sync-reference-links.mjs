import assert from "node:assert/strict";
import { lstat, readFile, readdir, writeFile } from "node:fs/promises";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

import { SITE_ORIGINS } from "./agent-docs/links.mjs";

const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..");

/** Makes links to this site relative to the site root, so that they work on every site address. */
export function rewriteReferenceLinks(html) {
  let output = html;
  for (const origin of SITE_ORIGINS) output = output.replaceAll(`href="${origin}/`, 'href="/');
  return output;
}

export async function syncReferenceLinks({ root = repoRoot } = {}) {
  let filesChanged = 0;
  for (const slug of ["store6-core", "store6-mutations"]) {
    const moduleRoot = join(root, "public/reference", slug);
    const metadata = await lstat(moduleRoot);
    assert.ok(metadata.isDirectory() && !metadata.isSymbolicLink(), `expected real directory: ${moduleRoot}`);
    for (const entry of await readdir(moduleRoot, { recursive: true, withFileTypes: true })) {
      if (!entry.isFile() || !entry.name.endsWith(".html")) continue;
      const file = join(entry.parentPath, entry.name);
      const html = await readFile(file, "utf8");
      const output = rewriteReferenceLinks(html);
      if (output === html) continue;
      await writeFile(file, output);
      filesChanged += 1;
    }
  }
  return { filesChanged };
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  process.stdout.write(`${JSON.stringify(await syncReferenceLinks())}\n`);
}
