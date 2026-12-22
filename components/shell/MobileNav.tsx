"use client";

import type * as PageTree from "fumadocs-core/page-tree";
import { Button } from "@heroui/react";
import { Sheet } from "@heroui-pro/react";
import { Cancel01Icon, Menu01Icon } from "@hugeicons/core-free-icons";
import { HugeiconsIcon } from "@hugeicons/react";
import { usePathname } from "next/navigation";
import { useEffect, useState, type ReactNode } from "react";

import { StoreMark } from "@/components/brand/StoreMark";
import { SideTree } from "@/components/shell/SideTree";
import { ThemeSwitch } from "@/components/shell/ThemeSwitch";
import { VersionMenu } from "@/components/shell/VersionMenu";
import type { DocsVersion } from "@/lib/nav";

export function MobileNav({
  currentPath,
  footer,
  tree,
  version,
}: {
  currentPath: string;
  footer: ReactNode;
  tree: PageTree.Root;
  version: DocsVersion;
}) {
  const [isOpen, setIsOpen] = useState(false);
  const pathname = usePathname();

  useEffect(() => {
    setIsOpen(false);
  }, [pathname]);

  return (
    <Sheet isOpen={isOpen} placement="left" onOpenChange={setIsOpen} shouldAutoFocus>
      <Sheet.Trigger>
        <Button
          aria-label="Open documentation navigation"
          className="-ms-2 size-11 shrink-0 lg:hidden"
          isIconOnly
          size="sm"
          variant="ghost"
        >
          <HugeiconsIcon aria-hidden className="size-5" icon={Menu01Icon} strokeWidth={1.5} />
        </Button>
      </Sheet.Trigger>
      <Sheet.Backdrop className="motion-reduce:animate-none motion-reduce:transition-none">
        <Sheet.Content className="w-[85vw] max-w-80 rounded-none motion-reduce:animate-none motion-reduce:transition-none">
          <Sheet.Dialog className="flex h-full flex-col p-0 [@media(max-height:36rem)]:overflow-y-auto">
            <div className="flex items-center gap-3 py-3 ps-5 pe-3">
              <StoreMark className="size-6 shrink-0" />
              <Sheet.Heading className="text-sm leading-5 font-semibold">
                <span className="sr-only">Documentation navigation</span>
                <span aria-hidden="true">Store</span>
              </Sheet.Heading>
              <VersionMenu version={version} />
              <Sheet.CloseTrigger aria-label="Close documentation navigation" className="static ms-auto size-11 shrink-0">
                <HugeiconsIcon aria-hidden className="size-4" icon={Cancel01Icon} strokeWidth={1.5} />
              </Sheet.CloseTrigger>
            </div>
            <div className="min-h-0 flex-1 overflow-y-auto px-3 pb-3 [@media(max-height:36rem)]:flex-none [@media(max-height:36rem)]:overflow-visible">
              <SideTree currentPath={currentPath} tree={tree} />
            </div>
            <div className="border-separator border-t pt-3">
              <ThemeSwitch className="mx-5 w-fit" />
              {footer}
            </div>
          </Sheet.Dialog>
        </Sheet.Content>
      </Sheet.Backdrop>
    </Sheet>
  );
}
