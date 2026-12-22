import type { TOCItemType } from "fumadocs-core/toc";

import { OnThisPage } from "@/components/shell/OnThisPage";

/** Persistent outline beside the article on wide screens. */
export function RightRail({ items }: { items: TOCItemType[] }) {
  return (
    <aside
      aria-label="Page details"
      className="sticky top-24 hidden max-h-[calc(100svh-7rem)] w-60 shrink-0 self-start overflow-y-auto xl:block"
    >
      <OnThisPage items={items} />
    </aside>
  );
}
