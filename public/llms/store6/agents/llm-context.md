# LLM context

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/agents/llm-context

Markdown: https\://store.mobilenativefoundation.org/llms/store6/agents/llm-context.md

Source kind: site-authored; source path: content/docs/store6/agents/llm-context.mdx

Find Markdown guides and understand their recorded source identity.

## Find the right amount of documentation

[/llms.txt](https://store.mobilenativefoundation.org/llms.txt) is the discovery index. It links to individual guides and the complete Store 6
guide corpus. It does not contain the complete documentation itself.

Use **View as Markdown** from a page's dropdown or open a URL such as
[/llms/store6/quickstart.md](https://store.mobilenativefoundation.org/llms/store6/quickstart.md). **Copy Markdown** copies that complete Markdown
document, including its title and source information, when your browser permits clipboard access.

**Copy Prompt** copies Store 6 environment setup instructions: check skill availability, install
the skill in the project, and verify discovery and documentation retrieval. Paste it into your coding agent.

The dropdown also links to editor setup guides and opens ChatGPT or Claude with the page's public
Markdown URL in a prompt. These chats use the public site, so they cannot read unpublished local
preview changes. If the page is unavailable to the chat, paste its content with **Copy Markdown**.

For a tool with a larger context window, [/llms-full.txt](https://store.mobilenativefoundation.org/llms-full.txt) contains all Store 6 guides
and agent setup pages. It excludes Store 5 documentation and generated Dokka API HTML. Links to
those references remain available.

## Read the provenance

[/llms/store6-manifest.json](https://store.mobilenativefoundation.org/llms/store6-manifest.json) records the bundle identity, Store 6 source
revision, exact page hashes, and canonical and Markdown URLs.

* A page synced from Store (`kind` is `source-synced`) records its upstream path, revision, and source file hash.
* A page written for this site (`kind` is `site-authored`) records its documentation source path and hash. Its
  `sourceRevision` is `null`.

The page hash describes the emitted Markdown bytes. The bundle identity also includes the inputs
that supply component text and diagrams. The [skill](https://store.mobilenativefoundation.org/llms/store6/agents/agent-skills.md) checks these
identities before returning retrieved pages.

## Follow links and select context

Links between complete Store 6 guides lead to Markdown when possible. Links to specific sections
keep their canonical HTML destinations so the section anchors remain usable. API links continue
to the generated reference documentation.

Select the guides for the task: the read and lifetime contracts for a first repository, freshness
for refresh behavior, adapter documentation for persistence, or the journal and restart guides for
durable mutations. Ask for citations to the applicable contracts and keep the project's actual
source revision or dependency coordinate in the prompt.

## Update references deliberately

The live guides can change as their sources change. Reopen the index when selecting new context.
If an installed skill reports `BUNDLE_MISMATCH`, select an explicitly updated, matching skill
release or supply matching documentation. The skill does not silently replace its recorded bundle.
