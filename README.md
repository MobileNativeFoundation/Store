# Store documentation site

The `docs` branch holds the source of [store.mattramotar.dev](https://store.mattramotar.dev), which
will move to `store.mobilenativefoundation.org`. It covers Store 5 and Store 6. The site uses the
Next.js 16 App Router, headless Fumadocs, and HeroUI v3.

The library source is on other branches of this repository: `main` for Store 5 and `store6` for
Store 6. This branch holds none of the library source. To change the site, open a pull request
against `docs`.

## Workflows

| Workflow | Starts on | Purpose |
|---|---|---|
| `docs-verify.yml` | Pull requests to `docs` and pushes to `docs` | Builds and tests the site. After a push passes, deploys it to Vercel |
| `docs-drift.yml` | Manual run after a Store 6 release | Moves the Store 6 pages and API reference to the release and opens a pull request |

GitHub offers manual runs only for workflows on the default branch. A file named `docs-drift.yml`
on `main` starts the workflow of the same name on this branch.

Both workflows need the `HEROUI_AUTH_TOKEN` repository secret. GitHub doesn't share secrets with
pull requests from forks, so `docs-verify.yml` fails at the build step for those pull requests. A
maintainer can push the change to a branch in this repository to run the checks.

`docs-drift.yml` also needs the repository setting **Allow GitHub Actions to create and approve
pull requests**. GitHub holds the `docs-verify.yml` run for the pull request that it opens until a
maintainer selects **Approve workflows to run**.

## Redirects

`lib/legacy-redirects.mjs` lists the addresses that the previous docs site served and this site
doesn't. `evidence/live-url-inventory.txt` lists the pages in the previous site's sitemap. Every page
in that list keeps its address.

## Site address

`origin` in `scripts/agent-docs/config.json` is the address that the site puts in the links it gives
to agents and search engines: the page menu, the `llms` files, `sitemap.xml`, and `robots.txt`. It
must be the address that serves this site. To change it:

1. Set `origin` to one of the addresses in `SITE_ORIGINS` in `scripts/agent-docs/links.mjs`.
2. Change the address in the example prompt in `content/docs/store6/agents/overview.mdx` and at the
   top of this README.
3. In `../Store6`, check out the `revision` in `evidence/T4-store6-source-lock.json`. Then run
   `node scripts/build-agent-docs.mjs` and
   `node scripts/sync-store6-docs.mjs --source-root ../Store6`.
4. Run `node scripts/check-claims.mjs --source-root ../Store6 --reconcile-all`, because step 3
   changes a file whose hash the claims record.

Links from the API reference to this site are relative to the site root, so they don't change.

## Package mode

The package mode is **PRO**. `@heroui-pro/react` and its required peer packages
are installed. See `evidence/T0-package-mode.md` for the resolved versions.

## Ports

| Script | Command | Port |
|---|---|---|
| `pnpm dev` | `next dev -p 3111` | `3111` |
| `pnpm start` | `next start -p 3222` | `3222` |

Run `pnpm build` for a production build. The build does not start a server.

## Agent access

The homepage, documentation pages, and diagram gallery serve Markdown at their
usual URLs when the request prefers `Accept: text/markdown`. HTML is the default.
Negotiation honors quality values and exclusions and returns `406` when neither
format is acceptable. Both variants include `Accept` in `Vary` along with encoding
and Next.js navigation headers.

The production build reuses the source-synchronized Store6 Markdown corpus byte
for byte. For other pages, it generates Markdown from prerendered content,
retaining code, tables, callouts, diagram descriptions, and inactive tab content.
The generated route inventory and `public/agent-markdown/` files are ignored by
Git. Run `pnpm build` after content changes; use `pnpm start` to verify the generated
responses. Markdown export is a production-build step, not a live development
renderer. New MDX components must have their complete content verified by the
exporter before the build will publish them.

Next.js 16.3 overwrites proxy `Vary` headers when serving HTML. The final build step
merges the required keys into each negotiated page's prerender metadata while
preserving existing metadata. This integration depends on Next's build format;
the build and HTTP checks must pass when upgrading Next. Serve the completed
`pnpm build` output, including the generated public files and finalized metadata.

Unknown page URLs return `404` with recovery links. Markdown requests and ordinary
command-line requests receive a short Markdown body; browsers receive the styled
404 page. Unknown `/api` paths and unsupported search methods return RFC 9457
`application/problem+json`, including a stable error code and a resolution hint.

- `/llms.txt` is the existing source-synchronized documentation index.
- `/sitemap.xml` lists the homepage, documentation pages, and diagram gallery.
- `/robots.txt` permits crawling and identifies the sitemap.
- `/openapi.json` describes the existing static `/api/search` index, its supported
  methods, and error format. The site does not expose a hosted Store data API.

After `pnpm build`, run the contract suite with Node.js 22.18 or newer:

```sh
node --test scripts/*.test.mjs
```

With the production server running, verify every page, generated Markdown
variant, public file, API method, and recovery response:

```sh
node scripts/verify-agent-readiness.mjs http://127.0.0.1:3222
```

The same verifier accepts a deployment URL. Run it against the matching deployed
build to verify CDN content negotiation and cache headers before rerunning an
agent-readiness audit.

## Deployment

After a push to `docs` passes every check, the `deploy` job in `docs-verify.yml` uploads the source
to the Vercel project `mattramotar/store6`. Vercel builds the site and serves it in production.
Pull requests don't get a preview.

The job signs in with a GitHub identity token, so the repository stores no Vercel token. The Vercel
team has an [OIDC policy](https://vercel.com/docs/cli/oidc) that accepts the token. The policy
must have these values:

| Field | Value |
|---|---|
| Issuer | `https://token.actions.githubusercontent.com` |
| `aud` claim | `https://github.com/MobileNativeFoundation` |
| `sub` claim | `repo:MobileNativeFoundation/Store:ref:refs/heads/docs` |
| `repository` claim | `MobileNativeFoundation/Store` |
| `ref` claim | `refs/heads/docs` |
| Project | `store6` |
| Command | `deploy` |
| Token lifetime | At least 30 minutes, because the job waits for the build on Vercel |

If the **Sign in to Vercel** step fails, check the issuer and the claims. If the **Build and deploy
on Vercel** step fails with a permissions error or an expired token, check the project, the command,
and the token lifetime.

The Vercel project also needs the `HEROUI_AUTH_TOKEN` environment variable.

To deploy again without a new commit, rerun the `deploy` job of the latest run for a push to `docs`.
Rerunning an older run puts that older commit in production. GitHub allows reruns for 30 days after
the first run.

## Required CSS configuration

Keep these imports in this order in `app/globals.css`:

```css
@import "tailwindcss";
@import "@heroui/styles";
@import "@heroui-pro/react/css";
```

`postcss.config.mjs` must configure `@tailwindcss/postcss`; otherwise the
Tailwind transform does not run.

## Theme

`app/globals.css` holds the light tokens in `:root` and the dark tokens in
`[data-theme="dark"]`. Map a site token that points to another variable in
`@theme inline`. Declare a token that holds its own value and changes with the
theme in `@theme static`, because `@theme inline` copies the value into each
utility.

`lib/theme.ts` sets `data-theme` before the first paint and saves the reader's
choice. Do not add a `dark` class to the root element. Mintlify's stylesheet
replaces every code token color under `html.dark`.

## Fumadocs boundary

The site uses `fumadocs-core` and `fumadocs-mdx` without `fumadocs-ui`.
`lib/source.ts` owns the loader at `/docs`, and `source.config.ts` owns the MDX
source under `content/docs`. Keep `fumadocs-core@16.12.1` and
`fumadocs-mdx@15.2.0` pinned because the scaffold verifies that pairing.

pnpm build-script allowances live in `package.json` under
`pnpm.onlyBuiltDependencies`. Do not use the interactive
`pnpm approve-builds` command.

## Layout

- `content/docs/`: MDX content served under `/docs`.
- `lib/source.ts`: the shared Fumadocs loader with `baseUrl: "/docs"`.
- `mdx-components.tsx`: the shared MDX component map.
- `app/(docs)/docs/[[...slug]]/page.tsx`: the documentation catch-all route.
- `app/globals.css`: the CSS entry and token insertion boundary.
- `evidence/`: source locks, ownership ledgers, claim and snippet manifests, and other verification inputs.

Keep verification inputs and maintained contracts in Git. Build logs, browser dumps, and routine
screenshots from local runs stay in ignored artifact directories. CI run outputs belong in workflow
artifacts. The `design-revision` and `sidebar-navigation` directories under `evidence/` are local
run archives and are not required to build or verify the site.

Check the claims against a checkout of the Store 6 source:

```sh
node scripts/check-claims.mjs --source-root ../Store6
```

The script that updates the pinned source revision runs the same check:

```sh
node scripts/repin-store6-lock.mjs --source-root ../Store6
```

Store6 anchors are checked against the pinned source revision and checkout bytes.
An optional full-commit `revision` on a Store6 claim anchor or snippet entry pins
that evidence independently of the shared source lock. Evidence at a different
revision is checked against immutable Git blobs, including whole-file claim hashes
and exact snippet regions. The commit must exist in the source repository; missing
commits, files, and symlink sources fail verification. Use an explicit revision
only for a guide that identifies that source version. CI's full Store6 clone
includes the published branches containing these pins. For an existing local
checkout, fetch a missing pin before running the checks:

```sh
git -C ../Store6 fetch origin b123c95a373f3629c23e797cb97e2bca18bb260a
```

Each site anchor is checked against a hash of the whole file, which the claims
ledger records.
