# Agent skills

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/agents/agent-skills

Markdown: https\://store.mobilenativefoundation.org/llms/store6/agents/agent-skills.md

Source kind: site-authored; source path: content/docs/store6/agents/agent-skills.mdx

Install the Store 6 skills in your project and use them with your coding agent.

The Store plugin has four skills for coding agents. Each one lists the Store 6 API that a task needs,
names common mistakes, and links to the matching pages of this documentation.

| Skill                                | Use it to                                                                                          |
| ------------------------------------ | -------------------------------------------------------------------------------------------------- |
| `building-a-store6-data-layer`       | Design a Store 6 data layer when you have no Store 4 or Store 5 code to migrate.                   |
| `migrating-to-store6`                | Translate Store 4 or Store 5 code to the Store 6 API.                                              |
| `syncing-offline-writes-with-store6` | Queue writes offline, resolve conflicts, and send the writes in the background on Android and iOS. |
| `testing-store6-code`                | Test code that uses a store, and check custom storage with the contract kits.                      |

## Install in your project

You need Node.js 22.20 or newer and a coding agent that supports the
[Agent Skills format](https://agentskills.io/specification). From your project directory, run the
[skills CLI](https://github.com/vercel-labs/skills):

```sh
npx skills add https://github.com/MobileNativeFoundation/Store/tree/store6/plugins/store
```

Select the skills that you need, your coding agent, and project scope. Then start a new agent
session in that project. To see the skills without installing them, add `--list` to the command.

To choose the agent in the command, add `--agent` with one of these names:

| Agent          | Name             | Installs to      |
| -------------- | ---------------- | ---------------- |
| Claude Code    | `claude-code`    | `.claude/skills` |
| Codex          | `codex`          | `.agents/skills` |
| Cursor         | `cursor`         | `.agents/skills` |
| GitHub Copilot | `github-copilot` | `.agents/skills` |

### Cursor

```sh
npx skills add https://github.com/MobileNativeFoundation/Store/tree/store6/plugins/store --agent cursor
```

Start a new agent session, and then find the skills under **Customize > Skills** or in the slash menu.

### VS Code

The skills work with GitHub Copilot in VS Code:

```sh
npx skills add https://github.com/MobileNativeFoundation/Store/tree/store6/plugins/store --agent github-copilot
```

Start a new Copilot chat, type `/`, and select a skill. If the skills don't appear, see
[VS Code's agent skills guide](https://code.visualstudio.com/docs/agent-customization/agent-skills).

## Use a skill

Describe your task, and the agent can load the skill that matches it. You can also name the skill:

* **Claude Code:** type `/` and the skill name, for example `/migrating-to-store6`.
* **Codex:** type `$` and the skill name, or select it from `/skills`.
* **Cursor and VS Code:** select the skill from the slash menu.

State the behavior you want and the platforms you support. Ask the agent to say which checks it ran.

## Match your Store 6 version

The command installs from the `store6` branch, so the skills can describe API that is newer than your
Store 6 version. The last line of each `SKILL.md` names the release that its API was verified against,
and says whether any parts need a later one. Compare it with the version that your project declares.

If the versions differ, ask the agent to check each API against the Store 6 source or documentation
for your version. The skills say where to find the API list for each release.

To install the same skills every time, put a full commit hash in place of `store6` in the address.
This one is the commit of 6.0.0-alpha03:

```sh
npx skills add https://github.com/MobileNativeFoundation/Store/tree/d12bafa9f39d40e4af966a316dc1bd6ca444d4c1/plugins/store
```

The CLI records the commit that it installed in `skills-lock.json`.

## Source and license

The skills are in [`plugins/store`](https://github.com/MobileNativeFoundation/Store/tree/store6/plugins/store)
in the Store repository, under the Apache 2.0 license.
