# Store plugin

Skills for developers using Store.

This package is an Agent Plugin directory: `plugin.json` at the plugin root and skills as immediate children of `skills/`.

## Skills

- `building-a-store6-data-layer`: design a new Store 6 data layer (keys, freshness, persistence, platform consumption) when there is no Store 4 or Store 5 code to migrate.
- `migrating-to-store6`: translate Store 4 or Store 5 code to the Store 6 API.

Each skill has a `references/task-map.md` that links the documentation pages for each task.

## Install

From your project directory, run the [skills CLI](https://github.com/vercel-labs/skills):

```sh
npx skills add https://github.com/MobileNativeFoundation/Store/tree/store6/plugins/store
```

Select one or both skills and your coding agent. The command installs from the `store6` branch, so the skills can be newer than your Store 6 version. Each SKILL.md names the release that its spellings were verified against.

## Maintenance

Skill content derives from this repository's source and documentation. Every API spelling is verified against a release tag, which the "Last verified" line at the bottom of each SKILL.md records. The reference files that name a tag must name the same one. When a release changes a documented surface, verify the spellings again, update the tag, and bump the version in `plugin.json`. When the documentation site adds, moves, or removes a page, update both task maps and check that every link returns 200.
