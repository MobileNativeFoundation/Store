type AgentPage = { title: string; canonicalUrl: string };

const INSTALL_COMMAND = "npx --yes skills add https://github.com/MobileNativeFoundation/Store/tree/store6/plugins/store";

export function createAgentChatUrl(client: "chatgpt" | "claude", markdownUrl: string) {
  const url = new URL(client === "chatgpt" ? "https://chatgpt.com/" : "https://claude.ai/new");
  if (client === "chatgpt") url.searchParams.set("hints", "search");
  url.searchParams.set("q", `Read ${markdownUrl}. I want to ask questions about this Store 6 documentation. If you cannot access the page, ask me to paste its Markdown.`);
  return url.toString();
}

export function createAgentSetupPrompt(page: AgentPage) {
  return `# Set up Store 6 agent skills

Install the Store 6 skills in this project for the agent that you run as. Follow the project's instructions, run the commands yourself when you can, and report only results that you observed.

## 1. Check the project

Find the project directory and the Store 6 version that the project declares. A SNAPSHOT version can change, so it does not identify a source revision. Check that Node.js is 22.20 or newer with \`node --version\`. Then list the available skills without installing them:

\`\`\`sh
${INSTALL_COMMAND} --list
\`\`\`

If the command fails or lists no Store 6 skills, stop and report the result. Do not install from another repository.

## 2. Install the skills

Choose the skills that fit the project:

- building-a-store6-data-layer: design a data layer with no Store 4 or Store 5 code to migrate.
- migrating-to-store6: translate Store 4 or Store 5 code.
- syncing-offline-writes-with-store6: queue writes offline and send them in the background.
- testing-store6-code: test code that uses a store.

Run this command from the project directory. Replace SKILLS with the names that you chose, separated by spaces. Replace AGENT with your agent's name, for example claude-code, codex, cursor, or github-copilot:

\`\`\`sh
${INSTALL_COMMAND} --skill SKILLS --agent AGENT --yes
\`\`\`

The command installs from the store6 branch, which can change.

## 3. Verify the setup

Read each installed SKILL.md. Its last line names the Store 6 release that its API was verified against. Compare that release with the project's version, and report a difference before you generate code.

Report the installed paths, the commit in skills-lock.json, and any remaining steps. If your agent loads skills only at the start of a session, ask for a new session. Store 6 does not publish an MCP server.

## Resources

- Agent skills: https://store.mobilenativefoundation.org/docs/store6/agents/agent-skills
- Markdown index: https://store.mobilenativefoundation.org/llms.txt
- Documentation manifest: https://store.mobilenativefoundation.org/llms/store6-manifest.json
- Current page: ${page.title}, ${page.canonicalUrl}
`;
}
