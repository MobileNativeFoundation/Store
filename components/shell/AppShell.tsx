import type * as PageTree from "fumadocs-core/page-tree";
import type { TOCItemType } from "fumadocs-core/toc";
import type { ReactNode } from "react";

import { StoreLockup } from "@/components/brand/StoreLockup";
import { RightRail } from "@/components/shell/RightRail";
import { SideTree } from "@/components/shell/SideTree";
import { SidebarFooter } from "@/components/shell/SidebarFooter";
import { Store6Banner } from "@/components/shell/Store6Banner";
import { TopNav } from "@/components/shell/TopNav";
import { VersionMenu } from "@/components/shell/VersionMenu";
import { getDocsVersion, getVersionTrees, type DocsVersion } from "@/lib/nav";

const SIDEBAR_ID = "documentation-sidebar";

export type AppShellProps = {
  children: ReactNode;
  currentPath: string;
  pageTree: PageTree.Root;
  /** Headings for the "On this page" outline. Leave out for pages without one. */
  toc?: TOCItemType[];
  /** Set this for routes outside /docs that belong to one version's page tree. */
  version?: DocsVersion;
};

export function AppShell({
  children,
  currentPath,
  pageTree,
  toc = [],
  version = getDocsVersion(currentPath),
}: AppShellProps) {
  const tree = getVersionTrees(pageTree)[version];

  return (
    <div className="store-docs bg-background text-foreground flex min-h-dvh">
      <a className="skip-to-content" href="#main-content">Skip to content</a>
      <aside aria-label="Documentation sidebar" className="store-sidebar" id={SIDEBAR_ID}>
        <div className="flex items-center justify-between gap-2 py-4 ps-5 pe-3">
          <StoreLockup withDescriptor />
          <VersionMenu version={version} />
        </div>
        <div className="min-h-0 flex-1 overflow-y-auto px-3 pb-3">
          <SideTree currentPath={currentPath} tree={tree} />
        </div>
        <SidebarFooter currentPath={currentPath} />
      </aside>
      <div className="flex min-w-0 flex-1 flex-col">
        {version === "store6" && <Store6Banner />}
        <TopNav currentPath={currentPath} sidebarId={SIDEBAR_ID} tree={tree} version={version} />
        <main id="main-content" tabIndex={-1} className="w-full min-w-0 flex-1 px-4 pt-6 pb-12 outline-none sm:px-6 md:pt-8 md:max-xl:pe-16">
          <div className="mx-auto flex w-full max-w-[69.5rem] gap-16 max-xl:justify-center">
            {children}
            {toc.length > 0 ? <RightRail items={toc} /> : null}
          </div>
        </main>
      </div>
    </div>
  );
}
