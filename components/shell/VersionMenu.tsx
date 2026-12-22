"use client";

import { Dropdown } from "@heroui/react";
import { ArrowDown01Icon, Tick02Icon } from "@hugeicons/core-free-icons";
import { HugeiconsIcon } from "@hugeicons/react";

import {
  getVersionSwitcherItem,
  versionSwitcherItems,
  type DocsVersion,
} from "@/lib/nav";

/** Version names and destinations without inferred release or support status. */
export function VersionMenu({ version }: { version: DocsVersion }) {
  const label = getVersionSwitcherItem(version).name.replace("Store ", "v");

  return (
    <Dropdown>
      <Dropdown.Trigger
        aria-label={`Documentation version: ${label}`}
        className="bg-default text-foreground hover:bg-default-hover flex h-8 pointer-coarse:h-11 shrink-0 items-center gap-1 rounded-full ps-3 pe-2 text-xs font-medium transition-colors"
      >
        {label}
        <HugeiconsIcon aria-hidden className="text-muted size-3" icon={ArrowDown01Icon} strokeWidth={1.5} />
      </Dropdown.Trigger>
      <Dropdown.Popover placement="bottom start">
        <Dropdown.Menu
          aria-label="Documentation version"
          selectedKeys={new Set([version])}
          selectionMode="single"
        >
          {versionSwitcherItems.map((item) => (
            <Dropdown.Item
              className="pointer-coarse:min-h-11"
              key={item.id}
              href={item.href}
              id={item.id}
              textValue={item.name}
            >
              <span className="truncate text-sm font-medium">{item.name}</span>
              <HugeiconsIcon
                aria-hidden
                className="ms-auto size-4 shrink-0 text-foreground opacity-0 in-data-selected:opacity-100"
                icon={Tick02Icon}
                strokeWidth={1.5}
              />
            </Dropdown.Item>
          ))}
        </Dropdown.Menu>
      </Dropdown.Popover>
    </Dropdown>
  );
}
