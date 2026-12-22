import type * as PageTree from "fumadocs-core/page-tree";

import { StoreLockup } from "@/components/brand/StoreLockup";
import { CommandSearch } from "@/components/shell/CommandSearch";
import { MobileNav } from "@/components/shell/MobileNav";
import { SidebarFooter } from "@/components/shell/SidebarFooter";
import { SidebarToggle } from "@/components/shell/SidebarToggle";
import { ThemeSwitch } from "@/components/shell/ThemeSwitch";
import type { DocsVersion } from "@/lib/nav";

export type TopNavProps = {
  currentPath: string;
  sidebarId: string;
  tree: PageTree.Root;
  version: DocsVersion;
};

/** 64px header beside the sidebar. Below 1024px it also carries the menu button and the brand. */
export function TopNav({ currentPath, sidebarId, tree, version }: TopNavProps) {
  return (
    <header className="bg-background sticky top-0 z-40 flex h-16 shrink-0 items-center gap-3 px-4 sm:px-6">
      <SidebarToggle controls={sidebarId} />
      <MobileNav
        currentPath={currentPath}
        footer={<SidebarFooter currentPath={currentPath} />}
        tree={tree}
        version={version}
      />
      <StoreLockup className="lg:hidden" />
      <div className="ms-auto flex shrink-0 items-center gap-2">
        <CommandSearch version={version} />
        <ThemeSwitch className="hidden sm:flex" />
      </div>
    </header>
  );
}
