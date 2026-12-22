import { Fragment } from "react";
import { codeToTokens } from "shiki";

import { storeCodeTheme } from "@/lib/shiki";

const FIRST_STORE = `val users = store<UserKey, User> {
    fetcher { key -> FakeApi.getUser(key.id) }
}

users.stream(UserKey("1")).collect { result -> render(result) }
val user = users.get(UserKey("2"))`;

export async function KeyEngineTrace() {
  const { tokens } = await codeToTokens(FIRST_STORE, {
    lang: "kotlin",
    theme: storeCodeTheme,
  });

  return (
    <figure className="relative min-w-0 rounded-2xl bg-store-code-surface text-store-code-foreground shadow-surface">
      <div className="flex items-center justify-between gap-4 px-4 pt-3">
        <p className="text-xs leading-[1.125rem] text-store-code-comment">Your first Store</p>
        <span className="rounded-full bg-default px-2 py-0.5 text-xs leading-[1.125rem] text-muted">
          Illustrative shape
        </span>
      </div>
      <pre
        aria-label="Fetcher-only Store example"
        className="min-w-0 overflow-x-auto p-4 font-mono text-[0.8125rem] leading-[1.375rem] text-store-code-foreground"
        tabIndex={0}
      >
        <code>{tokens.map((line, lineIndex) => (
          <Fragment key={lineIndex}>
            {lineIndex > 0 ? "\n" : null}
            {line.map((token, tokenIndex) => (
              <span key={tokenIndex} style={{ color: token.color }}>{token.content}</span>
            ))}
          </Fragment>
        ))}</code>
      </pre>
      <figcaption className="border-t border-border px-4 py-3 text-xs leading-[1.125rem] text-muted">
        The <code className="store-inline-code">store {"{}"}</code> block is verbatim from the executable Quickstart module. The
        two read lines are simplified illustrations of the same <code className="store-inline-code">stream</code> and <code className="store-inline-code">get</code> calls.
      </figcaption>
    </figure>
  );
}
