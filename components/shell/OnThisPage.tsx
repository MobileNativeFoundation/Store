import type { TOCItemType } from "fumadocs-core/toc";
import { isValidElement, type ReactNode } from "react";

import { PageOutline, type TocEntry } from "@/components/shell/PageOutline";

/** Preserve heading nesting even when a page skips a heading level. */
export function getTocEntries(items: TOCItemType[]): TocEntry[] {
  const ancestors: number[] = [];
  return items.map((item) => {
    while (ancestors.length && ancestors.at(-1)! >= item.depth) ancestors.pop();
    ancestors.push(item.depth);
    return { url: item.url, title: toPlainText(item.title), level: ancestors.length };
  });
}

/**
 * The page outline. Heading titles become plain text here on the server, because
 * React can send title elements to the browser as references that hold no text yet.
 */
export function OnThisPage({ items, compact = false }: { items: TOCItemType[]; compact?: boolean }) {
  if (items.length === 0) return null;
  return <PageOutline compact={compact} entries={getTocEntries(items)} />;
}

function toPlainText(value: ReactNode): string {
  if (typeof value === "string" || typeof value === "number") return String(value);
  if (Array.isArray(value)) return value.map(toPlainText).join("");
  if (isValidElement<{ children?: ReactNode }>(value)) return toPlainText(value.props.children);
  return "";
}
