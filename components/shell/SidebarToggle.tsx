"use client";

import { SidebarLeftIcon } from "@hugeicons/core-free-icons";
import { HugeiconsIcon } from "@hugeicons/react";
import { useSyncExternalStore } from "react";

import { SIDEBAR_STORAGE_KEY, writeStorage } from "@/lib/theme";

const SIDEBAR_EVENT = "store-docs-sidebar-change";

function subscribe(onChange: () => void) {
  window.addEventListener(SIDEBAR_EVENT, onChange);
  return () => window.removeEventListener(SIDEBAR_EVENT, onChange);
}

const isExpanded = () => document.documentElement.dataset.sidebar !== "collapsed";

/** Shows or hides the docked sidebar. The root layout restores the saved state before paint. */
export function SidebarToggle({ controls }: { controls: string }) {
  const expanded = useSyncExternalStore(subscribe, isExpanded, () => true);

  function toggle() {
    if (expanded) document.documentElement.dataset.sidebar = "collapsed";
    else delete document.documentElement.dataset.sidebar;
    writeStorage(SIDEBAR_STORAGE_KEY, expanded ? "collapsed" : "expanded");
    window.dispatchEvent(new Event(SIDEBAR_EVENT));
  }

  return (
    <button
      aria-controls={controls}
      aria-expanded={expanded}
      aria-label="Sidebar"
      className="text-foreground hover:bg-default hidden size-8 pointer-coarse:size-11 shrink-0 items-center justify-center rounded-full transition-colors lg:flex"
      onClick={toggle}
      type="button"
    >
      <HugeiconsIcon aria-hidden className="size-4" icon={SidebarLeftIcon} strokeWidth={1.5} />
    </button>
  );
}
