# Store plugin

Skills for developers using Store.

This package is an Agent Plugin directory: `plugin.json` at the plugin root and skills as immediate children of `skills/`.

## Skills

- `building-a-store6-data-layer`: design a new Store 6 data layer (keys, freshness, persistence, platform consumption) when there is no Store 4 or Store 5 code to migrate.
- `migrating-to-store6`: translate Store 4 or Store 5 code to the Store 6 API.

## Maintenance

Skill content derives from this repository's source and documentation. Every API spelling is verified against a named commit, which the "Last verified" line at the bottom of each SKILL.md records. When `main` moves in ways that touch a documented surface, verify the spellings again, update the stamp, and bump the version in `plugin.json`.
